package cool.hin.memox.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.sync.github.GitHubSyncWorker
import cool.hin.memox.data.sync.onedrive.OneDriveSyncService
import cool.hin.memox.data.sync.onedrive.OneDriveSyncWorker
import cool.hin.memox.data.sync.webdav.WebDavSyncWorker
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_NONE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.util.concurrent.TimeUnit

object SyncRouter {
    private val workers = mapOf(
        PROVIDER_WEBDAV to WebDavSyncWorker::class.java,
        PROVIDER_ONEDRIVE to OneDriveSyncWorker::class.java,
        PROVIDER_GITHUB to GitHubSyncWorker::class.java,
    )

    internal fun configure(context: Context, provider: String, enabled: Boolean, autoSync: Boolean) {
        MemoXPreferences.getInstance(context).configureSync(provider, enabled, autoSync)
        SyncAlarmScheduler.schedule(context)
    }

    internal fun activeProvider(prefs: MemoXPreferences, automatic: Boolean): String {
        val provider = prefs.syncProvider.getFreshValue()
        val enabled = when (provider) {
            PROVIDER_WEBDAV -> prefs.webdavSyncEnabled.getFreshValue() &&
                (!automatic || prefs.webdavAutoSync.getFreshValue())
            PROVIDER_ONEDRIVE -> prefs.onedriveSyncEnabled.getFreshValue() &&
                (!automatic || prefs.onedriveAutoSync.getFreshValue())
            PROVIDER_GITHUB -> prefs.githubSyncEnabled.getFreshValue() &&
                (!automatic || prefs.githubAutoSync.getFreshValue())
            else -> false
        }
        return if (enabled) provider else PROVIDER_NONE
    }

    internal fun autoSyncProvider(prefs: MemoXPreferences) = activeProvider(prefs, automatic = true)

    /** Note changes, alarms and pull-to-refresh only enqueue work for an opted-in provider. */
    fun syncNow(context: Context): Boolean {
        val provider = autoSyncProvider(MemoXPreferences.getInstance(context))
        val worker = workers[provider] ?: return false
        val request = OneTimeWorkRequest.Builder(worker).setInitialDelay(5, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("${provider}_sync_immediate", ExistingWorkPolicy.REPLACE, request)
        return true
    }

    internal fun cancelInactiveWork(context: Context, active: String) {
        val manager = try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            // WorkManager may not have initialized during startup.
            return
        }
        for (provider in workers.keys) {
            if (provider != active) manager.cancelUniqueWork("${provider}_sync_immediate")
        }
        manager.cancelUniqueWork("webdav_sync_periodic")
        manager.cancelUniqueWork("onedrive_sync_periodic")
    }

    suspend fun deleteRemoteNote(context: ContextWrapper, note: BaseNote) =
        deleteRemoteNotes(context, listOf(note))

    suspend fun deleteRemoteNotes(context: ContextWrapper, notes: Collection<BaseNote>) {
        if (notes.isEmpty()) return
        val prefs = MemoXPreferences.getInstance(context)
        val provider = activeProvider(prefs, automatic = false)
        when (provider) {
            PROVIDER_WEBDAV -> V2SyncService.webDav(context).deleteRemoteNotes(notes)
            PROVIDER_GITHUB -> V2SyncService.gitHub(context).deleteRemoteNotes(notes)
            PROVIDER_ONEDRIVE -> OneDriveSyncService(context).deleteRemoteNotes(notes)
            else -> return
        }
        if (autoSyncProvider(prefs) == provider) syncNow(context)
    }
}
