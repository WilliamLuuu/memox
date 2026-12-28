package cool.hin.memox.data.sync.onedrive

import android.content.ContextWrapper
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.sync.SyncResult
import cool.hin.memox.data.sync.V2SyncService
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** UI and worker entry points. The shared engine owns reconciliation and serializes writers. */
class OneDriveSyncService(private val context: ContextWrapper) {
    suspend fun sync() = V2SyncService.oneDrive(context).sync()
    suspend fun upload() = V2SyncService.oneDrive(context).upload()
    suspend fun download() = V2SyncService.oneDrive(context).download()
    suspend fun deleteRemoteNotes(notes: Collection<BaseNote>) = V2SyncService.oneDrive(context).deleteRemoteNotes(notes)

    suspend fun testConnection(): SyncResult = withContext(Dispatchers.IO) {
        try {
            if (OneDriveAuthHelper.ensureSyncAccount(context).isEmpty()) return@withContext SyncResult.Error("OneDrive not signed in")
            OneDriveStore(context).testConnection()
            SyncResult.Success("Connection successful")
        } catch (e: IOException) {
            SyncResult.Error(e.message ?: "Connection failed")
        } catch (e: java.security.GeneralSecurityException) {
            SyncResult.Error("OneDrive credentials are unavailable")
        }
    }
}
