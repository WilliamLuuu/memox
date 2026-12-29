package cool.hin.memox.data.note

import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.FileAttachment

/** Each editor, selection or outstanding undo owns its own set, even for a shared image. */
internal class ImageReferences : AutoCloseable {
    private val names = mutableSetOf<String>()

    companion object {
        private val active = mutableSetOf<ImageReferences>()

        fun snapshot(): MutableSet<String> = synchronized(active) {
            active.flatMapTo(mutableSetOf()) { it.names }
        }
    }

    fun add(images: List<FileAttachment>) {
        if (images.isEmpty()) return
        synchronized(active) {
            images.mapTo(names) { it.localName }
            active.add(this)
        }
    }

    fun replace(notes: Collection<BaseNote>) {
        synchronized(active) {
            names.clear()
            for (note in notes) note.images.mapTo(names) { it.localName }
            if (names.isEmpty()) active.remove(this) else active.add(this)
        }
    }

    override fun close() {
        synchronized(active) {
            active.remove(this)
            names.clear()
        }
    }
}
