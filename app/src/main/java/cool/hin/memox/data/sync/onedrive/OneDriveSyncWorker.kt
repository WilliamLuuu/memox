package cool.hin.memox.data.sync.onedrive

import android.content.Context
import android.content.ContextWrapper
import androidx.work.WorkerParameters
import cool.hin.memox.data.sync.SyncWorker
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences

class OneDriveSyncWorker(context: Context, params: WorkerParameters) :
    SyncWorker(context, params, MemoXPreferences.PROVIDER_ONEDRIVE) {
    override suspend fun sync(context: ContextWrapper) = OneDriveSyncService(context).sync()
}
