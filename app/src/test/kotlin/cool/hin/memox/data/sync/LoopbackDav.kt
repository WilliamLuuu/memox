package cool.hin.memox.data.sync

import cool.hin.memox.data.sync.webdav.WebDavClient
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.Headers
import okhttp3.OkHttpClient
import okio.buffer
import okio.source

/** A pre-existing v2 collection. The HTTP server can lose a response after accepting a write. */
internal class LoopbackDav : Closeable {
    private val root = "/dav/memoX/v2/"
    private val notes = "${root}notes/"
    private val metadata = "${root}sync_meta.json"
    private val contents = mutableMapOf<String, ByteArray>()
    private val revisions = mutableMapOf<String, Int>()
    private var revision = 0
    val requests = CopyOnWriteArrayList<String>()
    @Volatile var disconnected = false
    @Volatile var dropMetadataReply = false

    private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
        .callTimeout(5, TimeUnit.SECONDS).build()
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val worker = FutureTask<Unit> {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (error: SocketException) {
                if (server.isClosed) break else throw error
            }
            client.use { it.serve() }
        }
    }
    init { Thread(worker, "memoX loopback DAV").apply { isDaemon = true }.start() }
    val url = "http://127.0.0.1:${server.localPort}/dav/"
    fun client(cache: File, traffic: SyncTraffic) = WebDavClient(url, "fixture", "local", http, cache, traffic)

    private fun Socket.reply(code: Int, data: ByteArray? = null, etag: String? = null) {
        val headers = buildString {
            append("HTTP/1.1 $code Test\r\nConnection: close\r\nContent-Length: ${data?.size ?: 0}\r\n")
            if (etag != null) append("ETag: $etag\r\n")
            append("\r\n")
        }
        getOutputStream().write(headers.toByteArray())
        if (data != null) getOutputStream().write(data)
    }

    private fun tag(path: String) = "\"${revisions.getValue(path)}\""

    private fun properties(path: String, fields: String) =
        "<response><href>$path</href><propstat><prop>$fields</prop><status>HTTP/1.1 200 OK</status></propstat></response>"

    private fun Socket.serve() {
        soTimeout = 3000
        val input = getInputStream().source().buffer()
        val (requestMethod, path) = input.readUtf8LineStrict(1024).split(' ')
        val requestHeaders = Headers.Builder().apply {
            while (true) {
                val line = input.readUtf8LineStrict(4096)
                if (line.isEmpty()) break
                add(line.substringBefore(':'), line.substringAfter(':').trim())
            }
        }.build()
        val size = requestHeaders["Content-Length"]?.toLong() ?: 0L
        require(size in 0L..65536L)
        val bytes = input.readByteArray(size)
        requests.add(requestMethod)
        if (disconnected) return
        val old = contents[path]
        when (requestMethod) {
            "PROPFIND", "REPORT" -> {
                val report = requestMethod == "REPORT"
                if (path != notes && (report || path != root)) return reply(404)
                if (requestHeaders["Depth"] != (if (report) "0" else "1")) return reply(400)
                val since = if (report) {
                    bytes.decodeToString().substringAfter("<sync-token>urn:rev:").substringBefore("</sync-token>")
                        .toIntOrNull()?.takeIf { it in 0..revision } ?: return reply(403)
                } else 0
                val token = "<sync-token>urn:rev:$revision</sync-token>"
                val xml = buildString {
                    append("<multistatus xmlns='DAV:'>")
                    if (!report) append(properties(path, "<resourcetype><collection/></resourcetype>" + if (path == notes) token else ""))
                    for ((file, changed) in revisions) {
                        if (changed <= since || file.substringBeforeLast('/') + "/" != path) continue
                        val body = contents[file]
                        if (body != null) {
                            append(properties(file, "<resourcetype/><getetag>${tag(file)}</getetag><getcontentlength>${body.size}</getcontentlength>"))
                        } else if (report) append("<response><href>$file</href><status>HTTP/1.1 404 Not Found</status></response>")
                    }
                    if (report) append(token)
                    append("</multistatus>")
                }
                reply(207, xml.toByteArray())
            }
            "GET" -> {
                if (old == null) return reply(404)
                reply(200, old, tag(path))
            }
            "PUT", "DELETE" -> {
                if (path != metadata && !(path.startsWith(notes) && path.endsWith(".json"))) return reply(403)
                if (old == null && requestHeaders["If-None-Match"] != "*") return reply(412)
                if (old != null && requestHeaders["If-Match"] != tag(path)) return reply(412)
                revisions[path] = ++revision
                if (requestMethod == "DELETE") {
                    contents.remove(path)
                    return reply(204)
                }
                contents[path] = bytes
                if (path == metadata && dropMetadataReply) {
                    dropMetadataReply = false
                    return
                }
                reply(if (old == null) 201 else 204, etag = tag(path))
            }
            else -> reply(405)
        }
    }

    override fun close() {
        server.close()
        http.connectionPool.evictAll()
        worker.get(5, TimeUnit.SECONDS)
    }
}
