package cool.hin.memox.data.sync

import android.content.ContextWrapper
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.sync.github.GitHubClient
import cool.hin.memox.utils.SUBFOLDER_AUDIOS
import cool.hin.memox.utils.SUBFOLDER_FILES
import cool.hin.memox.utils.SUBFOLDER_IMAGES
import cool.hin.memox.utils.getCurrentAudioDirectory
import cool.hin.memox.utils.getCurrentFilesDirectory
import cool.hin.memox.utils.getCurrentImagesDirectory
import cool.hin.memox.utils.getPrivateAttachmentsRoot
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import java.io.Closeable
import java.io.File
import java.io.IOException

private data class AttachmentPath(val folder: String, val name: String, val encrypted: Boolean) {
    init {
        require(name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }) {
            "Invalid attachment name"
        }
    }
    val directory get() = "$V2_ROOT/attachments/${folder.lowercase()}"
    val filename get() = if (encrypted) "$name.enc" else name
    val path get() = "$directory/$filename"
}

private fun BaseNote.attachments(): List<AttachmentPath> {
    if (images.isEmpty() && files.isEmpty() && audios.isEmpty()) return emptyList()
    val sealed = protection.isEncrypted
    return buildList {
        images.forEach { add(AttachmentPath(SUBFOLDER_IMAGES, it.localName, sealed)) }
        files.forEach { add(AttachmentPath(SUBFOLDER_FILES, it.localName, sealed)) }
        audios.forEach { add(AttachmentPath(SUBFOLDER_AUDIOS, it.name, sealed)) }
    }
}

internal fun BaseNote.missingFiles(context: ContextWrapper): Set<String> =
    attachments().filterNot { it.destination(context).isFile }.mapTo(mutableSetOf()) { fingerprint(it.path) }

private fun AttachmentPath.destination(context: ContextWrapper): File {
    val dir = when (folder) {
        SUBFOLDER_IMAGES -> context.getCurrentImagesDirectory()
        SUBFOLDER_FILES -> context.getCurrentFilesDirectory()
        else -> context.getCurrentAudioDirectory()
    }
    return File(dir, filename)
}

private fun AttachmentPath.alternate(context: ContextWrapper): File? {
    val root = if (MemoXPreferences.getInstance(context).dataInPublicFolder.value) {
        context.getPrivateAttachmentsRoot()
    } else context.externalMediaDirs.firstOrNull() ?: return null
    return File(File(root, folder), filename).takeIf { it.isFile }
}

/** Directory indexes are lazy. Only attachments retired by this operation are deletion candidates. */
internal class SyncAttachments(private val context: ContextWrapper, private val store: SyncStore) : Closeable {
    private val listed = mutableMapOf<String, MutableMap<String, RemoteFile>>()
    private val staged = mutableMapOf<File, File>()
    private val installed = mutableMapOf<File, File?>()
    private val retired = mutableSetOf<AttachmentPath>()

    private fun files(ref: AttachmentPath) = listed.getOrPut(ref.directory) {
        store.list(ref.directory).associateByTo(mutableMapOf()) { it.name }
    }

    val pending = mutableMapOf<String, Set<String>>()
    val transferred get() = staged.isNotEmpty()

    private fun changedEncryption(ref: AttachmentPath, source: BaseNote, previous: BaseNote?): Boolean {
        if (!ref.encrypted) return false
        val current = source.payload?.attachments?.get(ref.name) ?: throw IOException("Missing encrypted attachment metadata")
        return current != previous?.payload?.attachments?.get(ref.name)
    }

    fun upload(note: BaseNote, previous: BaseNote?) {
        for (ref in note.attachments()) {
            val index = files(ref)
            val remote = index[ref.filename]
            // Only persistent files are eligible. A decrypted session cache is never a sync source.
            val current = ref.destination(context)
            val changed = changedEncryption(ref, note, previous)
            // Never replace a deferred remote file with a stale copy in the other storage location.
            val file = when {
                current.isFile -> current
                current in staged || pending[note.uuid]?.contains(fingerprint(ref.path)) == true ||
                    DeferredAttachments.isQueued(context, note.uuid, ref.path) -> null
                else -> ref.alternate(context)
            }
            if (file == null) {
                if (remote != null && !changed) continue
                throw IOException("Local attachment is missing")
            }
            if (ref.encrypted && note.payload?.attachments?.get(ref.name)?.size != file.length()) {
                throw IOException("Incomplete encrypted attachment")
            }
            if (remote?.size == file.length() && !changed) continue
            if (store is GitHubClient && file.length() > GitHubClient.MAX_BLOB_BYTES) {
                throw IOException("GitHub attachment exceeds 16 MiB")
            }
            val tag = store.write(ref.path, file.readBytes(), remote?.etag, createOnly = remote == null)
            index[ref.filename] = RemoteFile(ref.filename, file.length(), tag)
        }
        if (previous != null) retire(previous)
    }

    fun download(note: BaseNote, previous: BaseNote?, lazy: Boolean = false, requested: Set<String>? = null) {
        val missing = mutableSetOf<String>()
        for (ref in note.attachments()) {
            if (requested != null && fingerprint(ref.path) !in requested) continue
            val file = ref.destination(context)
            if (file in staged) continue
            val remote = files(ref)[ref.filename] ?: throw IOException("Remote attachment is missing")
            val changed = changedEncryption(ref, note, previous)
            val expected = if (ref.encrypted) note.payload!!.attachments.getValue(ref.name).size else remote.size
            if (remote.size >= 0 && expected != remote.size) throw IOException("Incomplete encrypted attachment")
            if (file.isFile && file.length() == expected && !changed) continue
            // A replacement must not leave a stale local file masquerading as the new one.
            if (lazy && !note.locked && !ref.encrypted && !file.exists()) {
                missing.add(fingerprint(ref.path))
                continue
            }
            val data = store.readListed(ref.directory, remote)
            if (expected >= 0 && data.bytes.size.toLong() != expected) throw IOException("Incomplete attachment")
            val temp = File.createTempFile("sync-", ".part", file.parentFile)
            staged[file] = temp
            temp.writeBytes(data.bytes)
        }
        if (missing.isNotEmpty() || DeferredAttachments.pending(context, note.uuid)) pending[note.uuid] = missing
    }

    fun retire(note: BaseNote) {
        retired.addAll(note.attachments())
    }

    fun removeRetired(remaining: Collection<BaseNote>) {
        if (retired.isEmpty()) return
        for (note in remaining) {
            retired.removeAll(note.attachments().toSet())
            if (retired.isEmpty()) return
        }
        for (ref in retired) {
            val file = files(ref)[ref.filename] ?: continue
            store.delete(ref.path, file.etag)
        }
    }

    fun install() {
        for ((file, temp) in staged) {
            val backup = if (file.exists()) {
                val path = File(temp.path + ".bak")
                if (!file.renameTo(path)) throw IOException("Cannot back up attachment")
                path
            } else null
            installed[file] = backup
            if (!temp.renameTo(file)) throw IOException("Cannot install attachment")
        }
    }

    /** Keep old files until Room commits, including when multiple files are replaced together. */
    fun commit() {
        installed.values.forEach { it?.delete() }
        installed.clear()
    }

    fun removeLocalCopies(removed: List<BaseNote>, remaining: Collection<BaseNote>) {
        val unused = removed.flatMapTo(mutableSetOf()) { it.attachments() }
        for (note in remaining) {
            if (unused.isEmpty()) return
            for (ref in note.attachments()) unused.remove(ref)
        }
        unused.forEach { it.destination(context).delete() }
    }

    override fun close() {
        for ((file, backup) in installed) {
            file.delete()
            if (backup != null && !backup.renameTo(file)) throw IOException("Cannot restore previous attachment")
        }
        staged.values.forEach { it.delete() }
    }
}
