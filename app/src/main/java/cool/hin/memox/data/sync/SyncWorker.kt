package cool.hin.memox.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences

abstract class SyncWorker(context: Context, params: WorkerParameters, private val provider: String) :
    CoroutineWorker(context, params) {

    protected abstract suspend fun sync(context: ContextWrapper): SyncResult

    final override suspend fun doWork(): Result {
        val prefs = MemoXPreferences.getInstance(applicationContext)
        if (SyncRouter.autoSyncProvider(prefs) != provider) return Result.success()
        val run = synchronized(SyncStatus) {
            if (isStopped) return Result.success()
            SyncStatus.startWorker()
        }
        var completed = false
        try {
            val result = sync(applicationContext as ContextWrapper)
            if (isStopped || SyncRouter.autoSyncProvider(prefs) != provider) return Result.success()
            completed = result is SyncResult.Success
            // The next alarm will try again. Never put provider error details in WorkManager or logs.
            return if (completed) Result.success() else Result.failure()
        } finally {
            SyncStatus.finishWorker(run, completed)
        }
    }
}
