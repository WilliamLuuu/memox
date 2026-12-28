package cool.hin.memox.data.sync

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

enum class SyncState {
    IDLE,
    SYNCING,
    COMPLETED,
}

/**
 * 灵动岛要展示的一帧状态。
 *
 * [message] 为空时由 UI 使用默认的同步文案；非空时直接展示该文案，供「批量压缩图片」这类
 * 非同步的长任务复用灵动岛显示自己的进度。
 */
data class SyncUiState(val state: SyncState, val message: String? = null)

/**
 * Process-wide observable for the current sync status. The sync workers post updates here so
 * the UI (e.g. the "Dynamic Island" indicator in MainActivity) can react without polling.
 */
object SyncStatus {

    private val _state = MutableLiveData(SyncUiState(SyncState.IDLE))
    val state: LiveData<SyncUiState> = _state

    private var generation = 0L

    @Synchronized
    internal fun startWorker(): Long {
        val run = ++generation
        _state.postValue(SyncUiState(SyncState.SYNCING))
        return run
    }

    @Synchronized
    internal fun finishWorker(run: Long, completed: Boolean) {
        if (generation != run) return
        _state.postValue(SyncUiState(if (completed) SyncState.COMPLETED else SyncState.IDLE))
    }

    /** 非同步的长任务进行中（转圈 + 自定义文案），如批量压缩存量图片。 */
    @Synchronized
    fun setBusy(message: String) {
        generation++
        _state.postValue(SyncUiState(SyncState.SYNCING, message))
    }

    /** 非同步的长任务完成（对勾 + 自定义文案），若干秒后自动收起。 */
    @Synchronized
    fun setDone(message: String) {
        generation++
        _state.postValue(SyncUiState(SyncState.COMPLETED, message))
    }
}
