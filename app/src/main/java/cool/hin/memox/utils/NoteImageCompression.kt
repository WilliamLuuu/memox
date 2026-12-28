package cool.hin.memox.utils

import androidx.room.withTransaction
import cool.hin.memox.data.MemoXDatabase
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The sync writer owns the storage root. Encode outside Room, then update only live references. */
internal suspend fun MemoXDatabase.compressNoteImages(
    directory: File,
    onProgress: ((Int, Int) -> Unit)? = null,
): Int {
    val dao = getBaseNoteDao()
    val candidates = linkedMapOf<String, String>()
    for (note in dao.getNoteImages()) {
        if (note.protection.isEncrypted) continue
        for (image in note.images) {
            val name = image.localName
            if (name in candidates || name.isBlank() || '/' in name || '\\' in name) continue
            val file = File(directory, name)
            if (file.isFile && file.length() > ImageCompressor.THRESHOLD_BYTES) candidates[name] = image.mimeType
        }
    }
    onProgress?.invoke(0, candidates.size)
    val staged = mutableMapOf<String, ImageCompressor.CompressedFile>()
    val used = mutableSetOf<String>()
    val retained = mutableSetOf<String>()
    var committed = false
    try {
        var done = 0
        for ((name, mime) in candidates) {
            currentCoroutineContext().ensureActive()
            ImageCompressor.compressFile(File(directory, name), mime)?.let { staged[name] = it }
            onProgress?.invoke(++done, candidates.size)
        }
        if (staged.isEmpty()) return 0
        currentCoroutineContext().ensureActive()
        // Do not let cancellation between commit and cleanup remove newly referenced files.
        withContext(NonCancellable) {
            withTransaction {
                val now = System.currentTimeMillis()
                for (note in dao.getNoteImages()) {
                    if (note.protection.isEncrypted) {
                        note.images.forEach { retained.add(it.localName) }
                        continue
                    }
                    if (note.images.none { it.localName in staged }) continue
                    val images = note.images.map { image ->
                        val result = staged[image.localName] ?: return@map image
                        used.add(image.localName)
                        val original = if (image.mimeType == result.mimeType) image.originalName
                            else image.originalName.substringBeforeLast('.') + "." + result.extension
                        image.copy(localName = result.localName, originalName = original, mimeType = result.mimeType)
                    }
                    dao.updateImages(note.id, images, now)
                }
            }
            committed = true
        }
        return used.size
    } finally {
        for ((name, output) in staged) {
            if (!committed || name !in used) File(directory, output.localName).delete()
            else if (name !in retained) File(directory, name).delete()
        }
    }
}
