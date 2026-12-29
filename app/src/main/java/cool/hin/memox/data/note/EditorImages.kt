package cool.hin.memox.data.note

import cool.hin.memox.data.model.FileAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Undo can bring back any previously displayed image. Keep the reservation through queued saves. */
internal class EditorImages : AutoCloseable {
    private val held = ImageReferences()
    private val writes = Mutex()
    private var writers = 0
    private var closed = false

    @Synchronized
    fun remember(images: List<FileAttachment>) {
        if (closed) throw CancellationException("Editor closed")
        held.add(images)
    }

    suspend fun <T> write(images: List<FileAttachment>, block: suspend () -> T): T {
        synchronized(this) {
            remember(images)
            writers++
        }
        try {
            // Queue before dispatching to IO. Both incremental and full saves read the latest
            // editor state inside the lock, even after waiting behind an older save.
            return writes.withLock { withContext(Dispatchers.IO) { block() } }
        } finally {
            synchronized(this) {
                writers--
                if (closed && writers == 0) held.close()
            }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        if (writers == 0) held.close()
    }
}
