package cool.hin.memox.utils

import androidx.lifecycle.MutableLiveData
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.note.ImageReferences
import cool.hin.memox.presentation.view.misc.NotNullLiveData

class ActionMode {

    val enabled = NotNullLiveData(false)
    val loading = NotNullLiveData(false)
    val count = NotNullLiveData(0)
    private val images = ImageReferences()
    val selectedNotes = HashMap<Long, BaseNote>()
    val selectedIds = selectedNotes.keys
    val closeListener = MutableLiveData<Event<Set<Long>>>()
    var addListener: (() -> Unit)? = null

    private fun refresh() {
        count.value = selectedNotes.size
        enabled.value = selectedNotes.size != 0
    }

    fun add(id: Long, baseNote: BaseNote) {
        if (selectedNotes.put(id, baseNote) == null) images.add(baseNote.images)
        else images.replace(selectedNotes.values)
        refresh()
    }

    fun add(baseNotes: Collection<BaseNote>) {
        baseNotes.forEach { selectedNotes[it.id] = it }
        images.replace(selectedNotes.values)
        refresh()
        addListener?.invoke()
    }

    fun remove(id: Long) {
        if (selectedNotes.remove(id)?.images?.isNotEmpty() == true) images.replace(selectedNotes.values)
        refresh()
    }

    fun close(notify: Boolean) {
        val previous = HashSet(selectedIds)
        selectedNotes.clear()
        images.close()
        refresh()
        if (notify && selectedNotes.size == 0) {
            closeListener.value = Event(previous)
        }
    }

    fun updateSelected(availableItemIds: List<Long>?) {
        selectedNotes.keys
            .filter { availableItemIds?.contains(it) == false }
            .forEach { selectedNotes.remove(it) }
        images.replace(selectedNotes.values)
        refresh()
    }

    fun isEnabled() = enabled.value

    // We assume selectedNotes.size is 1
    fun getFirstNote() = selectedNotes.values.first()

    fun isEmpty() = selectedNotes.values.isEmpty()
}
