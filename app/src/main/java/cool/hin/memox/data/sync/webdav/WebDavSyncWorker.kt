package cool.hin.memox.data.sync.webdav

import android.content.Context
import android.content.ContextWrapper
import androidx.work.WorkerParameters
import cool.hin.memox.data.sync.SyncWorker
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences

class WebDavSyncWorker(context: Context, params: WorkerParameters) :
    SyncWorker(context, params, MemoXPreferences.PROVIDER_WEBDAV) {
    override suspend fun sync(context: ContextWrapper) = V2SyncService.webDav(context).sync()
}
