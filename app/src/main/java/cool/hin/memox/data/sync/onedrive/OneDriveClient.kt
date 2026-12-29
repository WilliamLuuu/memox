package cool.hin.memox.data.sync.onedrive

import cool.hin.memox.data.sync.RemoteData
import cool.hin.memox.data.sync.SyncConflict
import cool.hin.memox.data.sync.V2_ROOT
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

internal val driveUrl = "https://graph.microsoft.com/v1.0/me/drive".toHttpUrl()
private val binary = "application/octet-stream".toMediaType()
private val json = "application/json".toMediaType()
private val noCache = CacheControl.Builder().noStore().noCache().build()
private val tagPattern = Regex("\"[!#-~]+\"")

internal fun String.isDriveName() = isNotBlank() && this != "." && this != ".." &&
    none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

internal fun itemUrl(path: String, action: String? = null): HttpUrl {
    if (path != V2_ROOT && !path.startsWith("$V2_ROOT/") && path != V2_ROOT.substringBefore('/')) {
        throw IOException("Invalid OneDrive path")
    }
    val builder = driveUrl.newBuilder().addPathSegment("root:")
    for (segment in path.split('/')) {
        if (!segment.isDriveName()) throw IOException("Invalid OneDrive path")
        builder.addPathSegment(segment)
    }
    if (action != null) builder.encodedPath(builder.build().encodedPath + ":/" + action)
    return builder.build()
}

internal fun JSONObject.text(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
internal fun JSONObject.strongTag() = text("eTag")?.takeIf(tagPattern::matches)
private fun Response.strongTag() = headers("ETag").singleOrNull()?.takeIf(tagPattern::matches)

internal fun Response.fail(): Nothing {
    if (code == 409 || code == 412) throw SyncConflict()
    throw IOException("OneDrive ${request.method} failed (HTTP $code)")
}

internal fun Response.document(): JSONObject = try {
    JSONObject(body?.string() ?: throw IOException("Missing OneDrive response"))
} catch (_: JSONException) {
    throw IOException("Invalid OneDrive response")
}

internal fun Response.isMissing() = code == 404 && document().optJSONObject("error")?.text("code") == "itemNotFound"

private fun transferUrl(raw: String?): HttpUrl = raw?.toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
} ?: throw IOException("Invalid OneDrive transfer URL")

/** Synchronous Graph requests run on the V2 service's IO dispatcher, pinned to one sign-in. */
internal class OneDriveClient(
    private val currentAccount: () -> String,
    private val accessToken: (String) -> String?,
    httpClient: OkHttpClient,
    events: EventListener,
) {
    val account = currentAccount()
    private val http = httpClient.newBuilder().followRedirects(false).cache(null).eventListener(events).build()

    fun checkAccount() {
        if (account.isBlank()) throw IOException("OneDrive not signed in")
        if (account != currentAccount()) throw IOException("OneDrive account changed")
    }

    /** Only Graph requests get a bearer. Pre-authenticated download and session URLs never do. */
    fun <T> execute(builder: Request.Builder, graph: Boolean = true, block: (Response) -> T): T {
        checkAccount()
        if (graph) {
            val token = accessToken(account) ?: throw IOException("OneDrive not signed in")
            checkAccount()
            builder.header("Authorization", "Bearer $token")
        }
        val request = builder.cacheControl(noCache).build()
        val response = try {
            http.newCall(request).execute()
        } catch (_: IOException) {
            throw IOException("OneDrive network request failed")
        }
        return response.use(block).also { checkAccount() }
    }

    fun directory(path: String): JSONObject? = execute(Request.Builder().url(itemUrl(path))) {
        when {
            it.code == 200 -> it.document()
            it.isMissing() -> null
            else -> it.fail()
        }
    }

    fun createDirectory(path: String) {
        val parent = path.substringBeforeLast('/', "")
        val url = if (parent.isEmpty()) driveUrl.newBuilder().addPathSegments("root/children").build()
            else itemUrl(parent, "children")
        val name = path.substringAfterLast('/')
        val data = JSONObject().put("name", name).put("folder", JSONObject())
            .put("@microsoft.graph.conflictBehavior", "fail")
        val created = execute(Request.Builder().url(url).post(data.toString().toRequestBody(json))) {
            when (it.code) {
                200, 201 -> it.document()
                409 -> null
                else -> it.fail()
            }
        } ?: directory(path)
        if (created?.optJSONObject("folder") == null || created.text("name") != name) throw SyncConflict()
    }

    fun read(path: String, ifMatch: String?): RemoteData? {
        var redirect: HttpUrl? = null
        var tag: String? = null
        val direct = execute(Request.Builder().url(itemUrl(path, "content")).condition(ifMatch)) {
            tag = it.strongTag()
            when {
                it.code == 200 -> RemoteData(it.contentBytes(), tag)
                it.code == 302 -> {
                    redirect = transferUrl(it.header("Location"))
                    null
                }
                it.isMissing() -> null
                else -> it.fail()
            }
        }
        val url = redirect ?: return direct
        return execute(Request.Builder().url(url), graph = false) {
            if (it.code != 200) it.fail()
            // The CDN's validator need not be the driveItem's validator.
            RemoteData(it.contentBytes(), tag)
        }
    }

    private fun Response.contentBytes() = body?.bytes() ?: throw IOException("Missing OneDrive file")

    private fun Request.Builder.condition(ifMatch: String?, createOnly: Boolean = false) = apply {
        if (ifMatch != null) {
            if (createOnly || !tagPattern.matches(ifMatch)) throw IOException("Invalid OneDrive precondition")
            header("If-Match", ifMatch)
        } else if (createOnly) header("If-None-Match", "*")
    }

    fun delete(path: String, ifMatch: String?) {
        execute(Request.Builder().url(itemUrl(path)).condition(ifMatch).delete()) {
            if (it.code != 204 && it.code != 200 && !it.isMissing()) it.fail()
        }
    }

    fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): String? {
        val request = Request.Builder().condition(ifMatch, createOnly)
        if (bytes.size < MAX_SIMPLE_UPLOAD) {
            val url = itemUrl(path, "content").newBuilder().apply {
                if (createOnly) addQueryParameter("@microsoft.graph.conflictBehavior", "fail")
            }.build()
            return execute(request.url(url).put(bytes.toRequestBody(binary))) { it.uploaded() }
        }
        val item = JSONObject().put("name", path.substringAfterLast('/'))
            .put("@microsoft.graph.conflictBehavior", if (createOnly) "fail" else "replace")
        val data = JSONObject().put("item", item).toString().toRequestBody(json)
        val url = execute(request.url(itemUrl(path, "createUploadSession")).post(data)) {
            if (it.code != 200 && it.code != 201) it.fail()
            transferUrl(it.document().text("uploadUrl"))
        }
        var offset = 0
        while (true) {
            val length = minOf(CHUNK_SIZE, bytes.size - offset)
            val end = offset + length
            val chunk = Request.Builder().url(url).header("Content-Range", "bytes $offset-${end - 1}/${bytes.size}")
                .put(bytes.toRequestBody(binary, offset, length))
            if (end == bytes.size) {
                // Session creation checked the original eTag. Recheck it just before auto-commit.
                if (ifMatch != null) {
                    val metadata = itemUrl(path).newBuilder().addQueryParameter("\$select", "eTag").build()
                    execute(Request.Builder().url(metadata)) {
                        if (it.isMissing()) throw SyncConflict()
                        if (it.code != 200) it.fail()
                        if (it.document().strongTag() != ifMatch) throw SyncConflict()
                    }
                }
                return execute(chunk, graph = false) { it.uploaded() }
            }
            execute(chunk, graph = false) {
                if (it.code != 202) it.fail()
                val ranges = it.document().optJSONArray("nextExpectedRanges")
                if (ranges?.optString(0)?.substringBefore('-')?.toIntOrNull() != end) {
                    throw IOException("Incomplete OneDrive upload")
                }
            }
            offset = end
        }
    }

    private fun Response.uploaded(): String? = when (code) {
        200, 201 -> document().strongTag() ?: strongTag()
        204 -> strongTag()
        else -> fail()
    }

    companion object {
        private const val MAX_SIMPLE_UPLOAD = 4 * 1024 * 1024
        private const val CHUNK_SIZE = 5 * 1024 * 1024 // 16 Graph upload units of 320 KiB.
        val sharedHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS)
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES)).build()
        }
    }
}
