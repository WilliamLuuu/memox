package cool.hin.memox.data.sync

import android.content.ContextWrapper
import androidx.room.withTransaction
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.NoteTombstone
import cool.hin.memox.data.model.stableNoteUuid
import cool.hin.memox.data.security.NoteCrypto
import cool.hin.memox.data.security.SecuritySession
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val NOTES = "$V2_ROOT/notes"
private val uuidPattern = Regex("[a-zA-Z0-9_-]{16,128}")
internal fun isNoteUuid(value: String) = '-' in value && uuidPattern.matches(value)
private val BaseNote.clock get() = "$version:$modifiedTimestamp"

// Bulk label, folder and color edits do not always bump a note's logical clock.
private fun BaseNote.stamp(bytes: ByteArray? = null): String {
    val bare = images.isEmpty() && files.isEmpty() && audios.isEmpty() && !protection.isEncrypted
    // The storage layout is transport metadata. Keep the same edit baseline across upgrades.
    val canonical = if (bytes != null && payload?.attachments.isNullOrEmpty()) bytes
        else V2NoteCodec.encode(this, versionedFiles = false)
    return "$clock:$bare:${fingerprint(canonical)}"
}
private val BaseNote.filename get() = "$uuid.json"

/** One reconciliation. Cached hits stand for actual remote rows, never for absent files. */
internal class V2Sync(
    private val context: ContextWrapper,
    private val db: MemoXDatabase,
    private val store: SyncStore,
    private val target: String,
    private val checkTarget: () -> Unit = {},
) {
    private val notes = db.getBaseNoteDao()
    private val tombstones = db.getTombstoneDao()
    private val cache = SyncMetaCache(context.cacheDir, target)
    private val changes = mutableMapOf<String, BaseNote?>()
    private val remote = mutableMapOf<String, BaseNote>()
    private val tags = mutableMapOf<String, String?>()
    private val localEdits = mutableSetOf<String>()
    private val remoteEdits = mutableSetOf<String>()
    private val conflicts = mutableListOf<BaseNote>()
    private val remoteCopies = mutableListOf<BaseNote>()
    private val stagedCopies = mutableMapOf<String, BaseNote>()
    private val legacySealed = mutableSetOf<String>()

    private suspend fun checkpoint() {
        currentCoroutineContext().ensureActive()
        checkTarget()
    }

    suspend fun run(mode: SyncMode): SyncSummary {
        val (local, before) = db.withTransaction {
            val rows = notes.getAllForSync().associateByTo(mutableMapOf()) { it.uuid }
            rows.remove("")?.let { old ->
                notes.insertSafe(context, old)
                val assigned = requireNotNull(notes.get(old.id))
                rows[assigned.uuid] = assigned
            }
            rows to tombstones.getAll().associateBy { it.uuid }
        }
        if (mode == SyncMode.UPLOAD && local.isEmpty()) return SyncSummary()
        // An incoming edit can replace the same UUID. Check ownership before reading another target.
        val queued = DeferredAttachments.queued(context)
        for (uuid in queued) {
            val note = local[uuid] ?: continue
            if (!DeferredAttachments.belongsTo(context, uuid, target) && note.missingFiles(context).isNotEmpty()) {
                throw IOException("Pending attachments belong to another account")
            }
        }
        val root = store.list(V2_ROOT).associateBy { it.name }
        val meta = SyncDocument("sync_meta.json", store, cache, root, before.deletions(), emptyMap(),
            ::decodeDeletions, ::encodeDeletions)
        val labelDao = db.getLabelDao()
        val localLabels = SyncLabels(labelDao.getArrayOfAll().toSet(), MemoXPreferences.getInstance(context).labelsHidden.getFreshValue())
        val labelFile = SyncDocument("labels.json", store, cache, root, localLabels, SyncLabels(emptySet(), emptySet()),
            SyncLabels.Companion::decode, SyncLabels::encode)
        val labels = LabelMerge(context, target, labelDao, mode, labelFile, localLabels)
        val merged = meta.remote.toMutableMap()
        for ((uuid, deletion) in before.deletions()) {
            if (deletion.deletedAt > (merged[uuid]?.deletedAt ?: -1)) merged[uuid] = deletion
        }
        readNotes(local, mode, merged.keys)
        if (mode == SyncMode.DOWNLOAD && remote.isEmpty()) throw IOException("No notes found on server")
        val deferred = mutableSetOf<String>()
        val protectedDeletes = mutableSetOf<String>()
        val deletes = mutableListOf<BaseNote>()
        for ((uuid, deletion) in merged.toMap()) {
            val here = local[uuid]
            val there = remote[uuid]
            if ((here?.modifiedTimestamp ?: 0) > deletion.deletedAt || (there?.modifiedTimestamp ?: 0) > deletion.deletedAt) {
                merged.remove(uuid)
                continue
            }
            if (mode == SyncMode.DOWNLOAD) continue
            if (before[uuid]?.protectedContent == true || there?.protection?.isEncrypted == true ||
                here?.protection?.isEncrypted == true) {
                if (!SecuritySession.appUnlocked) {
                    deferred.add(uuid)
                    continue
                }
                protectedDeletes.add(uuid)
            }
            if (here != null && mode == SyncMode.BOTH) changes[uuid] = null
            if (there != null) deletes.add(there)
        }

        val uploads = (conflicts + remoteCopies + stagedCopies.values).toMutableList()
        for ((uuid, here) in local) {
            if (uuid in merged || mode == SyncMode.DOWNLOAD || uuid in remoteEdits || uuid in stagedCopies) continue
            require(isNoteUuid(uuid)) { "Invalid local note identity" }
            val there = remote[uuid]
            if (there == null || uuid in localEdits || SyncOrdering.isLocalNewer(here.version, here.modifiedTimestamp, there.version, there.modifiedTimestamp)) {
                uploads.add(here)
            }
        }
        if (mode != SyncMode.UPLOAD) {
            for ((uuid, there) in remote) {
                if (uuid in merged) continue
                val here = local[uuid]
                if (mode == SyncMode.DOWNLOAD || here == null || uuid in remoteEdits ||
                    SyncOrdering.isRemoteNewer(here.version, here.modifiedTimestamp, there.version, there.modifiedTimestamp)) {
                    changes[uuid] = there.copy(id = here?.id ?: 0)
                }
            }
        }

        val lazy = mode == SyncMode.BOTH && SyncJournal.lazyAttachments(context)
        val filesChanged = SyncAttachments(context, store, legacySealed).use { attachments ->
            for (uuid in queued) {
                val here = local[uuid]
                if (here == null || (uuid in changes && changes[uuid] == null)) {
                    attachments.pending[uuid] = emptySet()
                    continue
                }
                if (uuid in changes || uuid in merged) continue
                val missing = here.missingFiles(context)
                if (missing.isEmpty()) {
                    attachments.pending[uuid] = emptySet()
                } else if (!lazy && mode == SyncMode.BOTH) {
                    checkpoint()
                    attachments.download(here, here, requested = missing)
                }
            }
            for (copy in remoteCopies) {
                checkpoint()
                attachments.download(copy, null)
            }
            // A losing local edit moves to a new UUID, possibly the copy retained after a 412.
            // Preserve its online files even when the winning note has removed those references.
            if (queued.isNotEmpty() && (conflicts.isNotEmpty() || stagedCopies.isNotEmpty())) {
                val paths = DeferredAttachments.queuedPaths(context, target)
                for (copy in conflicts + stagedCopies.values) {
                    checkpoint()
                    attachments.download(copy, null, lazy, requested = paths)
                }
            }
            for ((uuid, incoming) in changes) {
                checkpoint()
                if (incoming != null && uuid !in stagedCopies) attachments.download(incoming, local[uuid], lazy)
            }
            for (note in uploads) {
                checkpoint()
                val previous = remote[note.uuid]
                val bytes = V2NoteCodec.encode(note)
                // Remote conflict copies already reference files in the current snapshot.
                if (remoteCopies.none { it === note }) attachments.upload(note, previous)
                val path = "$NOTES/${note.filename}"
                val tag = try {
                    store.write(path, bytes, tags[note.uuid], createOnly = note.uuid !in tags)
                } catch (e: SyncConflict) {
                    preserveConflict(note, path)
                    throw e
                }
                val stamp = note.stamp(bytes)
                cache.record(note.filename, tag, bytes.size.toLong(), if (note.protection.isEncrypted) "$stamp:sealed" else stamp)
                remote[note.uuid] = note
            }
            checkpoint()
            labels.publish()
            if (mode != SyncMode.DOWNLOAD) {
                // Make the deletion visible before removing the file, so an interrupted WebDAV
                // operation cannot turn the missing file into an instruction to re-upload it.
                val published = merged.toMutableMap()
                for (uuid in deferred) {
                    val old = meta.remote[uuid]
                    if (old == null) published.remove(uuid) else published[uuid] = old
                }
                fun checkUnlocked() {
                    if (protectedDeletes.isNotEmpty() && !SecuritySession.appUnlocked) throw SyncConflict()
                }
                checkUnlocked()
                meta.publish(published)
                for (note in deletes) {
                    checkpoint()
                    checkUnlocked()
                    store.delete("$NOTES/${note.filename}", tags[note.uuid])
                    attachments.retire(note)
                    remote.remove(note.uuid)
                }
                attachments.removeRetired(remote.values, local.values)
                checkUnlocked()
            }
            checkpoint()
            store.finish()
            checkpoint()
            if (protectedDeletes.isNotEmpty() && !SecuritySession.appUnlocked) throw SyncConflict()
            applyLocalChanges(local, before, merged, deferred, mode, attachments, labels)
            attachments.transferred
        }
        cache.save()
        val deleted = changes.values.count { it == null }
        return SyncSummary(uploads.size, changes.size - deleted, deleted,
            conflicts.size + remoteCopies.size + stagedCopies.size, deferred.size,
            changed = uploads.isNotEmpty() || changes.isNotEmpty() || deletes.isNotEmpty() || filesChanged ||
                labels.changed || (mode != SyncMode.DOWNLOAD && (merged != meta.remote || merged != before.deletions())))
    }

    private suspend fun readNotes(local: Map<String, BaseNote>, mode: SyncMode, deletions: Set<String>) {
        val listing = store.list(NOTES)
        val disputed = mutableSetOf<String>()
        val rejected = mutableMapOf<String, BaseNote>()
        for (file in listing) {
            if (!file.name.endsWith(".json")) continue
            val uuid = file.name.removeSuffix(".json")
            if (!isNoteUuid(uuid)) continue
            val here = local[uuid]
            val previous = cache.previousStamp(file.name)
            val old = previous?.removeSuffix(":sealed")
            val sameRemote = cache.unchanged(file)
            tags[uuid] = file.etag
            if (mode != SyncMode.DOWNLOAD && here != null && sameRemote && old != null) {
                if (old.startsWith("${here.clock}:") && old == here.stamp()) {
                    cache.retain(file.name)
                    if (here.protection.isEncrypted && previous == old) legacySealed.add(uuid)
                    remote[uuid] = here
                    continue
                }
                // A strong validator plus the last agreed clock suffices for text-only uploads.
                // Attachments and pending deletes always need the actual previous references.
                val fields = old.split(':', limit = 4)
                val version = fields.getOrNull(0)?.toLongOrNull()
                val time = fields.getOrNull(1)?.toLongOrNull()
                if (uuid !in deletions && fields.getOrNull(2) == "true" && version != null && time != null &&
                    SyncOrdering.isLocalNewer(here.version, here.modifiedTimestamp, version, time)) continue
            }
            checkpoint()
            val data = store.readListed(NOTES, file)
            val note = V2NoteCodec.decode(data.bytes, uuid, legacySealed)
            val tag = data.etag ?: file.etag
            remote[uuid] = note
            tags[uuid] = tag
            val stamp = note.stamp()
            if (here != null && uuid !in deletions && mode != SyncMode.DOWNLOAD) {
                val current = here.stamp()
                if (current != stamp) {
                    when {
                        old == stamp && here.clock == note.clock -> localEdits.add(uuid)
                        old == current && here.clock == note.clock -> remoteEdits.add(uuid)
                        (old != null && old != stamp && old != current) || (old == null && here.clock == note.clock) -> {
                            if (mode == SyncMode.UPLOAD || here.protection.isEncrypted || note.protection.isEncrypted) {
                                throw ConcurrentNoteEdits()
                            }
                            disputed.add(uuid)
                        }
                    }
                    if (mode == SyncMode.BOTH && !note.protection.isEncrypted && !here.protection.isEncrypted &&
                        uuid !in localEdits && uuid !in remoteEdits) {
                        val expected = note.rejectedCopy()
                        val saved = local[expected.uuid]
                        if (saved != null && saved.uuid !in deletions && saved.stamp() == expected.stamp()) {
                            rejected[uuid] = saved
                        }
                    }
                }
            }
            // An upload-only pass must not accept an unseen remote edit as a common baseline.
            if (mode == SyncMode.UPLOAD && (here == null || here.clock != note.clock || uuid in remoteEdits)) {
                cache.retain(file.name)
            } else {
                val sealed = note.protection.isEncrypted && uuid !in legacySealed
                cache.record(file.name, tag, file.size, if (sealed) "$stamp:sealed" else stamp)
            }
        }
        // A server may already contain the losing revision even though the preceding sync
        // failed before the local transaction. Resolve only after reading the entire listing.
        for ((uuid, saved) in rejected) {
            if (reuseConflictCopy(remote.getValue(uuid), local.getValue(uuid), saved)) {
                disputed.remove(uuid)
                disputed.remove(saved.uuid)
            }
        }
        for (uuid in disputed) {
            val here = local.getValue(uuid)
            val other = remote.getValue(uuid)
            val localWins = SyncOrdering.isLocalNewer(here.version, here.modifiedTimestamp, other.version, other.modifiedTimestamp)
            val loser = if (localWins) other else here
            val winner = if (localWins) here else other
            if (!localWins) remoteEdits.add(uuid)
            val identity = "v2-merge:${loser.stamp()}:${winner.stamp()}"
            var slot = 0L
            while (true) {
                val key = stableNoteUuid(identity, slot++)
                if (key in deletions) continue
                val copy = loser.conflictCopy(key)
                val existing = remote[key] ?: local[key]
                if (existing != null) {
                    if (existing.stamp() == copy.stamp()) break
                    continue // An edited copy owns its UUID.
                }
                if (localWins) remoteCopies.add(copy) else conflicts.add(copy)
                break
            }
        }
    }

    private fun BaseNote.conflictCopy(copyUuid: String) = copy(
        id = 0, uuid = copyUuid, title = if (title.isBlank()) "Conflict" else "$title (conflict)",
    )

    // A 412 saves the other writer's revision locally. Its UUID can hold the losing revision
    // on retry, including when a previous attempt already published that exact copy.
    private fun BaseNote.rejectedCopy() = conflictCopy(stableNoteUuid("v2-conflict:${stamp()}", 0L))

    private fun reuseConflictCopy(other: BaseNote, here: BaseNote, saved: BaseNote): Boolean {
        val localWins = SyncOrdering.isLocalNewer(here.version, here.modifiedTimestamp, other.version, other.modifiedTimestamp)
        val losing = if (localWins) saved else here.conflictCopy(saved.uuid).copy(id = saved.id)
        val published = remote[saved.uuid]
        if (published == null) {
            stagedCopies[saved.uuid] = losing
            if (!localWins) changes[saved.uuid] = losing
        } else {
            if (published.stamp() != losing.stamp()) return false
            if (!localWins) remoteEdits.add(saved.uuid)
        }
        if (!localWins) remoteEdits.add(here.uuid)
        return true
    }

    /** A protected envelope is bound to its UUID and cannot be renamed into a conflict copy. */
    private suspend fun preserveConflict(local: BaseNote, path: String) {
        val fresh = store.read(path) ?: return
        val other = V2NoteCodec.decode(fresh.bytes, local.uuid)
        if (other.protection.isEncrypted || local.protection.isEncrypted) return
        val copy = other.rejectedCopy()
        SyncAttachments(context, store).use {
            it.download(other, local)
            checkpoint()
            db.withTransaction {
                if (notes.getByUuid(copy.uuid) != null || tombstones.get(copy.uuid) != null) return@withTransaction
                it.install()
                notes.insertSafe(context, copy)
                db.getFolderDao().ensureFolder(other.folderId)
            }
            it.commit()
        }
    }

    private suspend fun applyLocalChanges(
        local: Map<String, BaseNote>,
        before: Map<String, NoteTombstone>,
        merged: Map<String, Deletion>,
        deferred: Set<String>,
        mode: SyncMode,
        attachments: SyncAttachments,
        labels: LabelMerge,
    ) {
        DeferredAttachments.commitWithNotes(context, target, attachments.pending) {
            commitRows(local, before, merged, deferred, mode, attachments, labels)
            attachments.commit()
        }
        val removed = mutableListOf<BaseNote>()
        for ((uuid, note) in changes) {
            val old = local[uuid] ?: continue
            if (old.protection.isEncrypted) NoteCrypto.clearSession(context, uuid)
            if (note == null || old.protection.isEncrypted != note.protection.isEncrypted) removed.add(old)
        }
        if (removed.isNotEmpty()) attachments.removeLocalCopies(removed, notes.getAllForSync())
    }

    private suspend fun commitRows(
        local: Map<String, BaseNote>,
        before: Map<String, NoteTombstone>,
        merged: Map<String, Deletion>,
        deferred: Set<String>,
        mode: SyncMode,
        attachments: SyncAttachments,
        labels: LabelMerge,
    ) {
        db.withTransaction {
            // Never replace a note edited or deleted while the network was busy.
            for (copy in conflicts + remoteCopies) {
                if (notes.getByUuid(copy.uuid) != null || tombstones.get(copy.uuid) != null) throw SyncConflict()
            }
            for (uuid in changes.keys) {
                val current = notes.getByUuid(uuid)
                val initial = local[uuid]
                if (current != initial || current?.clock != initial?.clock || current?.payload != initial?.payload ||
                    current?.contentFormat != initial?.contentFormat || current?.protection != initial?.protection ||
                    tombstones.get(uuid) != before[uuid]) throw SyncConflict()
            }
            attachments.install()
            for (copy in conflicts) notes.insertSafe(context, copy)
            for (copy in remoteCopies) {
                notes.insertSafe(context, copy)
                db.getFolderDao().ensureFolder(copy.folderId)
            }
            for ((uuid, note) in changes) {
                if (note == null) notes.deleteByUuid(uuid)
                else {
                    notes.insertSafe(context, note)
                    db.getFolderDao().ensureFolder(note.folderId)
                }
            }
            if (mode != SyncMode.DOWNLOAD) {
                for (uuid in before.keys + merged.keys) {
                    if (uuid in deferred) continue
                    val deletion = merged[uuid]
                    val old = before[uuid]
                    val applied = deletion?.let { NoteTombstone(uuid, it.deletedAt, it.version, pendingRemote = false,
                        protectedContent = old?.protectedContent == true || local[uuid]?.protection?.isEncrypted == true) }
                    if (applied == old || tombstones.get(uuid) != old) continue
                    if (applied == null) tombstones.removeSuperseded(uuid, requireNotNull(old).deletedAt)
                    else tombstones.upsert(applied)
                }
            }
            labels.apply()
        }
    }
}
