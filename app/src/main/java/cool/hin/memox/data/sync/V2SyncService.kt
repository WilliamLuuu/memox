package cool.hin.memox.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.room.withTransaction
import cool.hin.memox.R
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.sync.github.GitHubClient
import cool.hin.memox.data.sync.onedrive.OneDriveAuthHelper
import cool.hin.memox.data.sync.onedrive.OneDriveStore
import cool.hin.memox.data.sync.webdav.WebDavClient
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.EventListener

internal enum class SyncMode { BOTH, UPLOAD, DOWNLOAD }

/** UI and workers share one writer. A new transport (and snapshot) is created per operation. */
internal class V2SyncService(
    private val context: ContextWrapper,
    private val provider: String,
    private val ensureAccount: (Context) -> String = OneDriveAuthHelper::ensureSyncAccount,
) {
    private val prefs = MemoXPreferences.getInstance(context)
    private val database get() = MemoXDatabase.getDatabase(context, observePreferences = false).value

    companion object {
        private val writer = Mutex()
        private val deletions = Mutex()

        // A remote deletion cannot be retracted by a Snackbar undo, especially for sealed notes.
        // Acquire this before the writer. Compression and local editing can continue during undo.
        suspend fun <T> withStableDeletions(block: suspend () -> T): T = deletions.withLock { block() }

        private suspend fun <T> withSyncWriter(block: suspend () -> T): T =
            withStableDeletions { withWriter(block) }

        suspend fun <T> withWriter(block: suspend () -> T): T = withContext(Dispatchers.IO) {
            writer.withLock { block() }
        }

        fun webDav(context: ContextWrapper) = V2SyncService(context, PROVIDER_WEBDAV)
        fun gitHub(context: ContextWrapper) = V2SyncService(context, PROVIDER_GITHUB)
        fun oneDrive(context: ContextWrapper) = V2SyncService(context, PROVIDER_ONEDRIVE)

        suspend fun testWebDav(url: String, username: String, password: String) = attempt {
            WebDavClient(url, username, password).testConnection()
            "Connection successful"
        }

        suspend fun testGitHub(repository: String, branch: String, token: String) = attempt {
            GitHubClient(repository, branch, token).testConnection()
            "Connection successful"
        }

        private suspend fun attempt(block: suspend () -> String): SyncResult = withContext(Dispatchers.IO) {
            try {
                SyncResult.Success(block())
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                SyncResult.Error(e.message ?: "Sync failed")
            } catch (_: Exception) {
                // Parser and credential exceptions may contain private fields or note text.
                SyncResult.Error("Sync failed. Check configuration and remote file format.")
            }
        }
    }

    private fun checkTarget(requested: String) {
        if (provider != SyncJournal.active(context) || requested != SyncJournal.target(context)) {
            throw IOException("Sync target changed")
        }
    }

    private fun createStore(requested: String, events: EventListener): SyncStore {
        checkTarget(requested)
        val store = when (provider) {
            PROVIDER_GITHUB -> GitHubClient(prefs.githubRepository.getFreshValue(), prefs.githubBranch.getFreshValue(),
                prefs.githubToken.getFreshValue(), events = events)
            PROVIDER_WEBDAV -> WebDavClient(prefs.webdavUrl.getFreshValue(), prefs.webdavUsername.getFreshValue(),
                prefs.webdavPassword.getFreshValue(), cacheDir = context.cacheDir, events = events)
            PROVIDER_ONEDRIVE -> OneDriveStore(context, events)
            else -> throw IOException("Sync is disabled")
        }
        checkTarget(requested)
        return store
    }

    suspend fun sync() = execute(SyncMode.BOTH)
    suspend fun upload() = execute(SyncMode.UPLOAD)
    suspend fun download() = execute(SyncMode.DOWNLOAD)

    private suspend fun execute(mode: SyncMode): SyncResult = attempt {
        var requested = SyncJournal.target(context)
        withSyncWriter {
            checkTarget(requested)
            val traffic = SyncTraffic()
            val summary = try {
                if (provider == PROVIDER_ONEDRIVE) {
                    val account = ensureAccount(context)
                    // Only a legacy sign-in may acquire its first identity during preparation.
                    if (requested == SyncJournal.oneDriveTarget("")) requested = SyncJournal.oneDriveTarget(account)
                }
                val store = createStore(requested, traffic)
                V2Sync(context, database, store, requested) { checkTarget(requested) }.run(mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val report = traffic.report(null, e)
                if (requested == SyncJournal.target(context)) {
                    if (provider == PROVIDER_GITHUB) prefs.githubSyncFailed.save(true)
                    SyncJournal.record(context, requested, report, changed = false)
                }
                if (report.failure == SyncFailure.AUTH) throw IOException(context.getString(R.string.sync_center_auth))
                throw e
            }
            checkTarget(requested)
            val lastSync = when (provider) {
                PROVIDER_GITHUB -> prefs.githubLastSyncTime
                PROVIDER_ONEDRIVE -> prefs.onedriveLastSyncTime
                else -> prefs.webdavLastSyncTime
            }
            lastSync.save(System.currentTimeMillis())
            if (provider == PROVIDER_GITHUB && prefs.githubSyncFailed.value) prefs.githubSyncFailed.save(false)
            SyncJournal.record(context, requested, traffic.report(summary, null), summary.changed)
            context.getString(R.string.sync_run_summary, summary.uploaded, summary.downloaded,
                summary.deleted, summary.conflicts, summary.deferred)
        }
    }

    suspend fun fetchAttachments(uuid: String): Boolean {
        val result = attempt {
            if (provider == PROVIDER_ONEDRIVE) ensureAccount(context)
            val requested = SyncJournal.target(context)
            withWriter {
                if (!DeferredAttachments.pending(context, uuid)) return@withWriter
                if (!DeferredAttachments.belongsTo(context, uuid, requested)) throw IOException("Sync target changed")
                val store = createStore(requested, EventListener.NONE)
                if (!DeferredAttachments.fetch(context, database, store, requested, uuid) { checkTarget(requested) }) {
                    throw IOException("Attachment reference changed")
                }
            }
            ""
        }
        return result is SyncResult.Success
    }

    /** Record the deletion even offline. Batch the conditional deletes with the next sync. */
    suspend fun deleteRemoteNotes(notes: Collection<BaseNote>) = withContext(Dispatchers.IO) {
        val db = database
        val now = System.currentTimeMillis()
        db.withTransaction { db.getTombstoneDao().record(notes, now) }
    }
}
