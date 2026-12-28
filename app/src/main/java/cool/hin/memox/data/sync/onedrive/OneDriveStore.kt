package cool.hin.memox.data.sync.onedrive

import android.content.Context
import cool.hin.memox.data.sync.RemoteFile
import cool.hin.memox.data.sync.SyncConflict
import cool.hin.memox.data.sync.SyncStore
import cool.hin.memox.data.sync.V2_ROOT
import java.io.File
import java.io.IOException
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request

private const val NOTES = "$V2_ROOT/notes"

/** One V2 operation, with no directory creation on the read path. */
internal class OneDriveStore(
    cacheDirectory: File,
    currentAccount: () -> String,
    accessToken: (String) -> String?,
    httpClient: OkHttpClient = OneDriveClient.sharedHttpClient,
    events: EventListener = EventListener.NONE,
) : SyncStore {
    constructor(context: Context, events: EventListener = EventListener.NONE) : this(
        context.cacheDir,
        { OneDriveAuthHelper.syncAccount(context) },
        { account -> OneDriveAuthHelper.accessToken(context, account) },
        events = events,
    )

    private val client = OneDriveClient(currentAccount, accessToken, httpClient, events)
    private val delta = OneDriveDelta(cacheDirectory, client)
    private val directories = mutableMapOf<String, Boolean>()
    private var notesFolder: DriveFolder? = null
    private val listed = mutableMapOf<String, String>()

    override fun testConnection() {
        client.execute(Request.Builder().url(driveUrl)) {
            if (it.code != 200) it.fail()
            if (it.document().text("id") == null) throw IOException("Invalid OneDrive response")
        }
    }

    override fun list(path: String): List<RemoteFile> {
        val files = snapshot(path)
        for (file in files) {
            val tag = file.etag ?: throw IncompleteListing()
            listed["$path/${file.name}"] = tag
        }
        return files
    }

    private fun snapshot(path: String): List<RemoteFile> {
        if (path != NOTES) return children(path, null)
        // The normal V2 root listing already included this folder's ID and direct child count.
        val folder = notesFolder ?: client.directory(path)?.let(::DriveFolder)
        notesFolder = null
        if (folder == null) {
            directories[path] = false
            delta.discard()
            return emptyList()
        }
        remember(path)
        return try {
            delta.list(folder)
        } catch (_: IncompleteListing) {
            delta.discard()
            children(path, folder)
        }
    }

    private fun children(path: String, folder: DriveFolder?): List<RemoteFile> {
        val route = ListingRoute(itemUrl(path, "children"), folder, delta = false)
        val files = mutableListOf<RemoteFile>()
        val ids = mutableSetOf<String>()
        val names = mutableSetOf<String>()
        var notes: DriveFolder? = null
        val result = route.pages(client) { entry ->
            val name = entry.itemName()
            if (!ids.add(entry.itemId()) || !names.add(name.lowercase())) throw IncompleteListing()
            val parent = entry.optJSONObject("parentReference")
            if (folder != null && parent != null && parent.text("id") != folder.id) throw IncompleteListing()
            if (entry.has("folder")) {
                val child = DriveFolder(entry)
                if (path == V2_ROOT && name == "notes") notes = child
            } else {
                files.add(entry.remoteFile())
            }
        }
        if (result == null) {
            if (folder != null) throw SyncConflict()
            directories[path] = false
        } else {
            if (folder?.count != null && ids.size.toLong() != folder.count) throw IncompleteListing()
            remember(path)
        }
        if (path == V2_ROOT) notesFolder = notes
        return files
    }

    private fun remember(path: String) {
        var current = path
        while (current.isNotEmpty() && directories.put(current, true) != true) {
            current = current.substringBeforeLast('/', "")
        }
    }

    private fun ensureDirectory(path: String) {
        if (path.isEmpty() || directories[path] == true) return
        if (directories[path] == null) {
            val item = client.directory(path)
            if (item != null) {
                if (item.optJSONObject("folder") == null || item.has("remoteItem")) throw SyncConflict()
                remember(path)
                return
            }
        }
        ensureDirectory(path.substringBeforeLast('/', ""))
        client.createDirectory(path)
        directories[path] = true
    }

    override fun read(path: String) = client.read(path, listed[path])

    override fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): String? {
        itemUrl(path) // Validate the complete path before creating any parents.
        ensureDirectory(path.substringBeforeLast('/'))
        // A 412 is followed by an unconditional read to preserve the concurrent edit.
        listed.remove(path)
        return client.write(path, bytes, ifMatch, createOnly)
    }

    override fun delete(path: String, ifMatch: String?) = client.delete(path, ifMatch)

    override fun finish() {
        client.checkAccount()
        delta.finish()
    }
}
