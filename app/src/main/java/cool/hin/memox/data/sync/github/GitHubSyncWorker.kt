package cool.hin.memox.data.sync.github

import android.content.Context
import android.content.ContextWrapper
import androidx.work.WorkerParameters
import cool.hin.memox.data.sync.SyncWorker
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences

class GitHubSyncWorker(context: Context, params: WorkerParameters) :
    SyncWorker(context, params, MemoXPreferences.PROVIDER_GITHUB) {
    override suspend fun sync(context: ContextWrapper) = V2SyncService.gitHub(context).sync()
}
