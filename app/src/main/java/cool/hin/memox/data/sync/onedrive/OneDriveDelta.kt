package cool.hin.memox.data.sync.onedrive

import cool.hin.memox.data.sync.RemoteFile
import java.io.File
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class IncompleteListing : IOException("Incomplete OneDrive listing")

internal fun JSONObject.itemId(): String = text("id")?.takeIf { it.isDriveName() } ?: throw IncompleteListing()
internal fun JSONObject.itemName(): String = text("name")?.takeIf { it.isDriveName() } ?: throw IncompleteListing()

private fun JSONObject.number(key: String): Long? = when (val value = opt(key)) {
    is Long -> value
    is Int -> value.toLong()
    else -> null
}?.takeIf { it >= 0 }

internal fun JSONObject.remoteFile(): RemoteFile {
    if (optJSONObject("file") == null || has("folder") || has("remoteItem") || has("deleted")) throw IncompleteListing()
    return RemoteFile(itemName(), number("size") ?: throw IncompleteListing(), strongTag())
}

internal class DriveFolder(item: JSONObject) {
    val id = item.itemId()
    val drive = item.optJSONObject("parentReference")?.text("driveId")
    val count = item.optJSONObject("folder")?.number("childCount")
    init {
        if (item.optJSONObject("folder") == null || item.has("deleted") || item.has("remoteItem")) throw IncompleteListing()
    }
}

/** Graph can switch from /me/drive to /drives/{id}, but never accept a drive-wide delta. */
internal class ListingRoute(val first: HttpUrl, private val folder: DriveFolder?, private val delta: Boolean) {
    private val paths = buildSet {
        add(first.pathSegments)
        if (folder != null) {
            val action = if (delta) "delta" else "children"
            add(driveUrl.pathSegments + listOf("items", folder.id, action))
            if (folder.drive != null && folder.drive.isDriveName()) {
                add(listOf("v1.0", "drives", folder.drive, "items", folder.id, action))
            }
        }
    }

    fun continuation(value: String?): HttpUrl {
        val url = value?.toHttpUrlOrNull() ?: throw IncompleteListing()
        if (!url.isHttps || url.host != driveUrl.host || url.port != driveUrl.port || url.username.isNotEmpty() ||
            url.password.isNotEmpty() || url.fragment != null) throw IncompleteListing()
        // Graph can percent-encode a driveItem ID differently on successive pages.
        val path = url.pathSegments
        val cursorKeys = setOf("token", "skiptoken", "deltatoken")
        fun valid(value: String?) = !value.isNullOrBlank() && !value.equals("latest", ignoreCase = true)
        // Graph may use a token function instead of a query parameter. Never accept a new
        // filtered snapshot, a drive-wide route, or a token that jumps past unseen changes.
        val scoped = path in paths && url.querySize == 1 &&
            url.queryParameterName(0).removePrefix("$").lowercase() in cursorKeys && valid(url.queryParameterValue(0))
        val action = path.last()
        val parameter = delta && url.querySize == 0 && action.startsWith("delta(token=") &&
            action.endsWith(')') && '/' !in action && '\\' !in action &&
            valid(action.substringAfter("(token=").dropLast(1).trim('\'')) && path.dropLast(1) + "delta" in paths
        if (!scoped && !parameter) throw IncompleteListing()
        return url
    }

    /** Consume all pages before the caller can publish anything. A 404 on a later page is fatal. */
    fun pages(client: OneDriveClient, start: HttpUrl = first, visit: (JSONObject) -> Unit): HttpUrl? {
        var url = start
        val seen = mutableSetOf<HttpUrl>()
        while (seen.size < 1_000 && seen.add(url)) {
            val page = client.execute(Request.Builder().url(url)) { response ->
                when {
                    response.code == 200 -> try {
                        JSONObject(response.body?.string() ?: throw IncompleteListing())
                    } catch (_: JSONException) {
                        throw IncompleteListing()
                    }
                    delta && response.code in listOf(400, 404, 405, 410, 501) -> throw IncompleteListing()
                    !delta && seen.size == 1 && response.isMissing() -> null
                    else -> response.fail()
                }
            } ?: return null
            val entries = page.optJSONArray("value") ?: throw IncompleteListing()
            for (i in 0 until entries.length()) visit(entries.optJSONObject(i) ?: throw IncompleteListing())
            if (page.has("@odata.nextLink")) {
                if (page.has("@odata.deltaLink")) throw IncompleteListing()
                url = continuation(page.text("@odata.nextLink"))
            } else {
                if (delta) return continuation(page.text("@odata.deltaLink"))
                if (page.has("@odata.deltaLink")) throw IncompleteListing()
                return first
            }
        }
        throw IncompleteListing()
    }
}

/** A cursor is usable only together with the complete direct-child snapshot it describes. */
internal class OneDriveDelta(directory: File, private val client: OneDriveClient) {
    private val cache = File(directory, "onedrive-notes-delta.json").toOkioPath()
    private class Snapshot(val scope: String, val link: HttpUrl, val files: MutableMap<String, RemoteFile>)
    private var pending: Snapshot? = null
    private var invalidate = false

    fun discard() {
        pending = null
        invalidate = true
    }

    fun list(folder: DriveFolder): List<RemoteFile> {
        val count = folder.count ?: throw IncompleteListing()
        val scope = "${client.account}\u0000${folder.drive.orEmpty()}\u0000${folder.id}".encodeUtf8().sha256().hex()
        val first = driveUrl.newBuilder().addPathSegment("items").addPathSegment(folder.id).addPathSegment("delta").build()
        val route = ListingRoute(first, folder, delta = true)
        val previous = if (invalidate) null else load(scope, route)
        val files = previous?.files ?: linkedMapOf()
        var changed = false
        val link = route.pages(client, previous?.link ?: first) { entry ->
            val id = entry.itemId()
            when {
                id == folder.id -> {
                    if (entry.has("deleted") || entry.optJSONObject("folder") == null || entry.itemName() != "notes") {
                        throw IncompleteListing()
                    }
                }
                entry.has("deleted") || entry.has("@removed") -> {
                    if (entry.optJSONObject("deleted") == null && entry.optJSONObject("@removed") == null) throw IncompleteListing()
                    if (files.remove(id) != null) changed = true
                }
                else -> {
                    // A delta may contain descendants or incomplete changes. Never infer membership by name.
                    val parent = entry.optJSONObject("parentReference") ?: throw IncompleteListing()
                    if (parent.text("id") != folder.id || (folder.drive != null && parent.has("driveId") &&
                        parent.text("driveId") != folder.drive)) throw IncompleteListing()
                    val file = entry.remoteFile()
                    if (file.etag == null) throw IncompleteListing()
                    if (files.put(id, file) != file) changed = true
                }
            }
        } ?: throw IncompleteListing()
        if (files.size.toLong() != count || files.values.mapTo(HashSet()) { it.name.lowercase() }.size != files.size) {
            throw IncompleteListing()
        }
        // Keep the pre-write snapshot. The next delta will also contain our own writes and deletions.
        if (changed || link != previous?.link) pending = Snapshot(scope, link, files)
        invalidate = false
        return files.values.toList()
    }

    private fun load(scope: String, route: ListingRoute): Snapshot? {
        try {
            val saved = JSONObject(FileSystem.SYSTEM.read(cache) { readUtf8() })
            if (saved.text("scope") != scope) return null
            val link = route.continuation(saved.text("link"))
            val items = saved.getJSONArray("items")
            if (saved.number("count") != items.length().toLong()) return null
            val files = linkedMapOf<String, RemoteFile>()
            for (i in 0 until items.length()) {
                val entry = items.getJSONObject(i)
                val file = RemoteFile(entry.itemName(), entry.number("size") ?: return null, entry.strongTag() ?: return null)
                if (files.put(entry.itemId(), file) != null) return null
            }
            return Snapshot(scope, link, files)
        } catch (_: IOException) {
            return null
        } catch (_: JSONException) {
            return null
        }
    }

    fun finish() {
        try {
            if (invalidate) FileSystem.SYSTEM.delete(cache, mustExist = false)
            val snapshot = pending ?: return
            val items = JSONArray()
            for ((id, file) in snapshot.files) {
                items.put(JSONObject().put("id", id).put("name", file.name).put("size", file.size).put("eTag", file.etag))
            }
            val saved = JSONObject().put("scope", snapshot.scope).put("link", snapshot.link.toString())
                .put("count", items.length()).put("items", items)
            val temp = cache.parent!! / "${cache.name}.tmp"
            FileSystem.SYSTEM.write(temp) { writeUtf8(saved.toString()) }
            FileSystem.SYSTEM.atomicMove(temp, cache)
            pending = null
        } catch (_: IOException) {
            // A cache eviction or failed write only costs a fresh scan on the next run.
        }
    }
}
