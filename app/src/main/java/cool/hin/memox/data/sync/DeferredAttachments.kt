package cool.hin.memox.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.room.withTransaction
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.BaseNote
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Durable download intents, separate from the disposable validators and from exported settings. */
internal object DeferredAttachments {
    private fun state(context: Context) = context.getSharedPreferences("v2-deferred-files", Context.MODE_PRIVATE)

    fun pending(context: Context, uuid: String) = state(context).contains(uuid)

    fun queued(context: Context): Set<String> = state(context).all.keys

    fun queuedPaths(context: Context, target: String): Set<String> {
        val prefs = state(context)
        val scope = fingerprint(target)
        return buildSet {
            for (uuid in prefs.all.keys) {
                val record = prefs.getStringSet(uuid, null) ?: continue
                if (scope in record) addAll(record)
            }
            remove(scope)
        }
    }

    fun isQueued(context: Context, uuid: String, path: String): Boolean =
        state(context).getStringSet(uuid, null)?.contains(fingerprint(path)) == true

    fun belongsTo(context: Context, uuid: String, target: String): Boolean =
        state(context).getStringSet(uuid, null)?.contains(fingerprint(target)) == true

    fun hasPending(context: ContextWrapper, notes: List<BaseNote>): Boolean {
        val pending = state(context)
        return notes.any { pending.contains(it.uuid) && it.missingFiles(context).isNotEmpty() }
    }

    /** A crash on either side of the Room commit must leave all live references fetchable.
     * Surplus paths are harmless: fetch intersects the intent with the current note. */
    suspend fun commitWithNotes(
        context: Context,
        target: String,
        entries: Map<String, Set<String>>,
        applyNotes: suspend () -> Unit,
    ) {
        if (entries.isEmpty()) return applyNotes()
        val prefs = state(context)
        val scope = fingerprint(target)
        val previous = entries.keys.associateWith { prefs.getStringSet(it, null).orEmpty() }
        val next = entries.mapValues { (_, paths) -> if (paths.isEmpty()) paths else paths + scope }
        val prepared = next.mapValues { (uuid, record) ->
            val old = previous.getValue(uuid)
            if (record.isEmpty()) old else if (scope in old) record + old else record
        }
        fun persist(records: Map<String, Set<String>>) {
            val editor = prefs.edit()
            for ((uuid, record) in records) {
                if (record.isEmpty()) editor.remove(uuid) else editor.putStringSet(uuid, record)
            }
            if (!editor.commit()) throw IOException("Cannot save attachment download intents")
        }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            var committed = false
            try {
                if (prepared != previous) persist(prepared)
                applyNotes()
                committed = true
            } finally {
                val keep = if (committed) next else previous
                if (keep != prepared) persist(keep)
            }
        }
    }

    /** Called under the same writer lock as sync. Never fetch a file added by a later local edit. */
    suspend fun fetch(
        context: ContextWrapper,
        db: MemoXDatabase,
        store: SyncStore,
        target: String,
        uuid: String,
        checkTarget: () -> Unit = {},
    ): Boolean {
        val pending = state(context).getStringSet(uuid, null) ?: return true
        if (fingerprint(target) !in pending) return false
        val dao = db.getBaseNoteDao()
        val note = dao.getByUuid(uuid) ?: return false
        if (note.protection.isEncrypted) return false
        SyncAttachments(context, store).use { files ->
            files.download(note, note, requested = pending)
            currentCoroutineContext().ensureActive()
            db.withTransaction {
                checkTarget()
                val current = dao.getByUuid(uuid) ?: throw SyncConflict()
                if (current.protection != note.protection || current.images != note.images ||
                    current.files != note.files || current.audios != note.audios) throw SyncConflict()
                files.install()
            }
            files.commit()
        }
        state(context).edit().remove(uuid).apply()
        return true
    }
}
