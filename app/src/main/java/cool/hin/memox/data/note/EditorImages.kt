package cool.hin.memox.data.note

import cool.hin.memox.data.model.FileAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Images removed from the current text can still be restored by undo. Hold their names until
 * the editor closes and its last outstanding database write finishes. */
internal class EditorImages : AutoCloseable {
    private val names = mutableSetOf<String>()
    private var writers = 0
    private var closed = false

    companion object {
        private val active = mutableSetOf<EditorImages>()

        fun snapshot(): MutableSet<String> = synchronized(active) { active.flatMapTo(mutableSetOf()) { it.names } }
    }

    fun remember(images: List<FileAttachment>): Unit = synchronized(active) {
        if (closed) throw CancellationException("Editor closed")
        if (images.isNotEmpty()) {
            images.mapTo(names) { it.localName }
            active.add(this)
        }
    }

    suspend fun <T> write(images: List<FileAttachment>, block: suspend () -> T): T {
        synchronized(active) {
            remember(images)
            writers++
        }
        try {
            return withContext(Dispatchers.IO) { block() }
        } finally {
            synchronized(active) {
                writers--
                if (closed && writers == 0) active.remove(this)
            }
        }
    }

    override fun close() {
        synchronized(active) {
            closed = true
            if (writers == 0) active.remove(this)
        }
    }
}
