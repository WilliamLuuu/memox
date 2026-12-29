package cool.hin.memox.data.sync

/**
 * Result of a sync operation.
 */
sealed class SyncResult {
    data class Success(val message: String) : SyncResult()
    data class Error(val message: String) : SyncResult()
}

internal data class SyncSummary(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val deleted: Int = 0,
    val conflicts: Int = 0,
    val deferred: Int = 0,
    val changed: Boolean = false,
)
