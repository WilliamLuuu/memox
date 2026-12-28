package cool.hin.memox.data.sync.webdav

import cool.hin.memox.data.sync.RemoteData
import cool.hin.memox.data.sync.RemoteFile
import cool.hin.memox.data.sync.SyncConflict
import cool.hin.memox.data.sync.SyncStore
import cool.hin.memox.data.sync.V2_ROOT
import cool.hin.memox.data.sync.webdav.WebDavIndex.Snapshot
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

internal class WebDavClient(
    serverUrl: String,
    username: String,
    password: String,
    httpClient: OkHttpClient = sharedHttpClient,
    cacheDir: File? = null,
    events: EventListener = EventListener.NONE,
) : SyncStore {
    private val http = httpClient.newBuilder().followRedirects(false).cache(null).apply {
        if (events !== EventListener.NONE) eventListener(events)
    }.build()
    private val base = serverUrl.trim().toHttpUrlOrNull() ?: throw IOException("Invalid WebDAV URL")
    private val auth = Credentials.basic(username, password)
    private val index = cacheDir?.let { WebDavIndex(it, "$base\u0000$username") }
    private val directories = mutableMapOf<String, Boolean>()

    override fun testConnection() {
        if (propfind("", listChildren = false) == null) throw IOException("WebDAV directory not found")
    }

    override fun list(path: String): List<RemoteFile> {
        if (index == null || path != NOTES) return propfind(path, listChildren = true)?.files?.values?.toList().orEmpty()
        return index.refresh { previous ->
            val delta = previous?.token?.let { report(previous, it) }
            delta ?: propfind(path, listChildren = true, requestToken = true)
        }
    }

    override fun read(path: String): RemoteData? {
        val request = request(path).get().build()
        return http.newCall(request).execute().use { response ->
            when (response.code) {
                404 -> null
                200 -> {
                    val bytes = response.body?.bytes() ?: throw IOException("Missing GET body")
                    rememberDirectory(path.substringBeforeLast('/'))
                    RemoteData(bytes, response.strongTag())
                }
                else -> response.fail()
            }
        }
    }

    override fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): String? {
        if (createOnly && ifMatch != null) throw IOException("Conflicting PUT preconditions")
        val put = request(path, ifMatch)
            .apply { if (createOnly) header("If-None-Match", "*") }
            .put(bytes.toRequestBody(binary))
            .build()
        val parent = path.substringBeforeLast('/')
        prepareIfMissing(parent)
        val failure = http.newCall(put).execute().use { response ->
            if (response.code != 404 && response.code != 409) return response.uploaded(parent)
            response.code
        }
        // A conflict can be unrelated to directory creation. Verify before replaying the same PUT.
        if (propfind(parent, listChildren = false) != null) throw IOException("PUT failed (HTTP $failure)")
        prepareIfMissing(parent)
        return http.newCall(put).execute().use { it.uploaded(parent) }
    }

    private fun Response.uploaded(parent: String): String? {
        if (code != 200 && code != 201 && code != 204) fail()
        rememberDirectory(parent)
        return strongTag()
    }

    override fun delete(path: String, ifMatch: String?) {
        val request = request(path, ifMatch).delete().build()
        http.newCall(request).execute().use {
            if (it.code != 200 && it.code != 204 && it.code != 404) it.fail()
        }
    }

    // PUT and DELETE take effect immediately. Keep the snapshot paired with its original token so
    // the next REPORT includes both our writes and any changes made concurrently by another client.
    override fun finish() = Unit

    private fun request(path: String, ifMatch: String? = null, directory: Boolean = false): Request.Builder {
        val url = base.newBuilder()
        if (path.isNotEmpty()) {
            for (segment in path.split('/')) {
                if (segment.isEmpty() || segment == "." || segment == ".." || '\\' in segment || '\u0000' in segment) {
                    throw IOException("Invalid WebDAV path")
                }
                url.addPathSegment(segment)
            }
        }
        if (directory) url.addPathSegment("")
        val builder = Request.Builder().url(url.build()).header("Authorization", auth)
        if (ifMatch != null) {
            if (!strongTagPattern.matches(ifMatch)) throw IOException("Invalid strong ETag")
            builder.header("If-Match", ifMatch)
        }
        return builder
    }

    private fun Response.fail(): Nothing {
        if (code == 412) throw SyncConflict()
        throw IOException("${request.method} failed (HTTP $code)")
    }

    private fun Response.strongTag() = headers("ETag").singleOrNull()?.takeIf(strongTagPattern::matches)

    private fun propfind(path: String, listChildren: Boolean, requestToken: Boolean = false): Snapshot? {
        val body = when {
            requestToken -> syncListingBody
            listChildren -> listingBody
            else -> probeBody
        }
        val request = request(path, directory = true)
            .header("Depth", if (listChildren) "1" else "0")
            .method("PROPFIND", body)
            .build()
        http.newCall(request).execute().use { response ->
            // Older implementations sometimes reject an unknown property instead of returning a 404 propstat.
            if (!requestToken || response.code !in unsupportedProperties) return when (response.code) {
                404 -> {
                    synchronized(this) {
                        val prefix = "$path/"
                        directories.keys.removeAll { it.startsWith(prefix) }
                        directories[path] = false
                    }
                    null
                }
                207 -> {
                    val xml = response.body?.string() ?: invalidListing()
                    val snapshot = parseListing(xml, request.url.toUri(), listChildren)
                    rememberDirectory(path)
                    snapshot
                }
                else -> response.fail()
            }
        }
        return propfind(path, listChildren)
    }

    private fun report(previous: Snapshot, initialToken: String): Snapshot? {
        val visited = mutableSetOf<String>()
        var token = initialToken
        while (visited.size < MAX_PAGES && visited.add(token)) {
            val request = request(NOTES, directory = true).header("Depth", "0")
                .method("REPORT", reportBody(token)).build()
            val page = http.newCall(request).execute().use { response ->
                when (response.code) {
                    207 -> try {
                        mergePage(response.body?.string() ?: invalidListing(), request.url.toUri(), previous.files)
                    } catch (_: IOException) {
                        // Never return the partially mutated in-memory map, even if a later page fails.
                        return null
                    }
                    401, 429 -> response.fail()
                    else -> return null
                }
            }
            // Only an empty final response may repeat the token we sent.
            if (page.token in visited && (page.changed || page.token != token)) return null
            if (!page.more) {
                rememberDirectory(NOTES)
                return if (page.token == initialToken) previous else Snapshot(page.token, previous.files)
            }
            token = page.token
        }
        return null
    }

    @Synchronized
    private fun rememberDirectory(path: String) {
        var dir = path
        while (dir.isNotEmpty() && directories.put(dir, true) != true) dir = dir.substringBeforeLast('/', "")
    }

    // Serialize only directory setup across parallel attachment uploads.
    @Synchronized
    private fun prepareIfMissing(parent: String) {
        if (directories[parent] == true) return
        if (directories.any { (path, exists) -> !exists && (path == parent || parent.startsWith("$path/")) }) {
            createDirectory(parent)
        }
    }

    private fun createDirectory(path: String) {
        if (path.isEmpty() || directories[path] == true) return
        createDirectory(path.substringBeforeLast('/', ""))
        val request = request(path, directory = true).method("MKCOL", null).build()
        val alreadyMapped = http.newCall(request).execute().use {
            when (it.code) {
                200, 201, 204 -> false
                405 -> true
                else -> it.fail()
            }
        }
        // An existing ancestor is normal. A previously missing target may have raced another client.
        if (alreadyMapped && directories[path] == false && propfind(path, listChildren = false) == null) {
            throw IOException("WebDAV directory creation refused (HTTP 405)")
        }
        directories[path] = true
    }

    private companion object {
        val sharedHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .build()
        }
        const val NOTES = "$V2_ROOT/notes"
        const val MAX_PAGES = 256
        val unsupportedProperties = setOf(400, 415, 422, 501)
        val strongTagPattern = Regex("\"[!#-~]*\"")
        val binary = "application/octet-stream".toMediaType()
        val xmlType = "application/xml; charset=utf-8".toMediaType()
        val probeBody = propfindBody("")
        val listingBody = propfindBody("<getetag/><getcontentlength/>")
        val syncListingBody = propfindBody("<getetag/><getcontentlength/><sync-token/>")

        fun propfindBody(fields: String) =
            """<propfind xmlns="DAV:"><prop><resourcetype/>$fields</prop></propfind>""".toRequestBody(xmlType)

        fun reportBody(token: String) = """<sync-collection xmlns="DAV:">
            <sync-token>${token.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</sync-token>
            <sync-level>1</sync-level><prop><resourcetype/><getetag/><getcontentlength/></prop>
            </sync-collection>""".toRequestBody(xmlType)

        fun invalidListing(): Nothing = throw IOException("Invalid or incomplete WebDAV listing")

        fun multistatus(xml: String): Element {
            // Android's XML factory does not consistently support the disallow-doctype feature.
            // Parse the same decoded characters we checked, so no DTD can supply external entities.
            if ("<!DOCTYPE" in xml) invalidListing()
            val root = try {
                val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                factory.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
            } catch (e: SAXException) {
                throw IOException("Invalid WebDAV XML", e)
            } catch (e: ParserConfigurationException) {
                throw IOException("Cannot parse WebDAV XML", e)
            }
            if (root.namespaceURI != "DAV:" || root.localName != "multistatus") invalidListing()
            return root
        }

        fun parseListing(xml: String, base: URI, listChildren: Boolean): Snapshot {
            val files = mutableMapOf<String, RemoteFile>()
            val seen = mutableSetOf<String>()
            var token: String? = null
            for (response in multistatus(xml).children()) {
                if (response.localName == "responsedescription") continue
                if (response.localName != "response") invalidListing()
                val name = memberName(base, response.required("href").textContent.trim())
                if (!seen.add(name) || (!listChildren && name.isNotEmpty())) invalidListing()
                response.parseFile(name)?.let { files[name] = it }
                if (name.isEmpty()) {
                    for (group in response.children("propstat")) {
                        if (group.status() == "200") {
                            val property = group.required("prop").children("sync-token").singleOrNull() ?: continue
                            token = property.token()
                        }
                    }
                }
            }
            if ("" !in seen) invalidListing()
            return Snapshot(token, files)
        }

        class Page(val token: String, val more: Boolean, val changed: Boolean)

        fun mergePage(xml: String, base: URI, files: MutableMap<String, RemoteFile>): Page {
            val root = multistatus(xml)
            val token = root.required("sync-token").token() ?: invalidListing()
            val seen = mutableSetOf<String>()
            var more = false
            for (response in root.children()) {
                when (response.localName) {
                    "responsedescription", "sync-token" -> continue
                    "response" -> Unit
                    else -> invalidListing()
                }
                val name = memberName(base, response.required("href").textContent.trim())
                if (!seen.add(name)) invalidListing()
                if (name.isEmpty()) {
                    if (response.status() != "507" || response.children("propstat").any()) invalidListing()
                    response.required("error").required("number-of-matches-within-limits")
                    more = true
                    continue
                }
                val entry = if (response.children("status").any()) {
                    if (response.status() != "404" || response.children("propstat").any() ||
                        response.children("error").any()) invalidListing()
                    null
                } else response.parseFile(name)
                if (entry == null) files.remove(name) else files[name] = entry
            }
            return Page(token, more, seen.isNotEmpty())
        }

        fun Element.token() = textContent.trim().takeIf { it.isNotEmpty() && children().none() }

        fun Element.status() = statusPattern.matchEntire(required("status").textContent.trim())
            ?.groupValues?.get(1) ?: invalidListing()

        fun Element.parseFile(name: String): RemoteFile? {
            if (children("status").any() || children("error").any()) invalidListing()
            var collection: Boolean? = null
            var size = -1L
            var tag: String? = null
            val properties = mutableSetOf<String>()
            for (group in children("propstat")) {
                val status = group.status()
                val props = group.required("prop").children()
                if (status != "200" && props.none()) invalidListing()
                for (prop in props) {
                    if (!properties.add(prop.localName)) invalidListing()
                    if (status != "200") {
                        if (prop.localName == "sync-token" && (status == "404" || status == "403")) continue
                        if (status != "404" || (prop.localName != "getetag" && prop.localName != "getcontentlength")) invalidListing()
                        continue
                    }
                    when (prop.localName) {
                        "resourcetype" -> collection = prop.children("collection").any()
                        "getcontentlength" -> {
                            val value = prop.textContent.trim()
                            if (value.isNotEmpty()) size = value.toLongOrNull()?.takeIf { it >= 0 } ?: invalidListing()
                        }
                        "getetag" -> tag = prop.textContent.trim().takeIf(strongTagPattern::matches)
                    }
                }
            }
            return when (collection) {
                true -> null
                false -> if (name.isEmpty()) invalidListing() else RemoteFile(name, size, tag)
                null -> invalidListing()
            }
        }

        val statusPattern = Regex("HTTP/\\d+(?:\\.\\d+)?\\s+(\\d{3})(?:\\s+.*)?")

        fun Element.required(name: String): Element = children(name).singleOrNull() ?: invalidListing()

        fun Element.children(name: String? = null): Sequence<Element> = sequence {
            var node = firstChild
            while (node != null) {
                if (node is Element) {
                    if (node.namespaceURI == "DAV:") {
                        if (name == null || node.localName == name) yield(node)
                    } else if (localName == "multistatus" && node.localName == "response") {
                        invalidListing()
                    }
                }
                node = node.nextSibling
            }
        }

        private fun URI.effectivePort() = when {
            port != -1 -> port
            scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }

        fun memberName(base: URI, href: String): String {
            val uri = try {
                URI(href)
            } catch (e: URISyntaxException) {
                throw IOException("Invalid WebDAV href", e)
            }
            // URI.path decodes percent escapes exactly once and preserves a literal '+'.
            val path = uri.path ?: invalidListing()
            if (path.isEmpty() || uri.rawPath.contains("%2f", ignoreCase = true) || '\\' in path ||
                '\u0000' in path || '\uFFFD' in path || uri.query != null || uri.fragment != null ||
                path.split('/').any { it == "." || it == ".." }) invalidListing()
            val target = base.resolve(uri)
            if (target.rawUserInfo != null || target.host == null ||
                !base.scheme.equals(target.scheme, ignoreCase = true) ||
                !base.host.equals(target.host, ignoreCase = true) ||
                base.effectivePort() != target.effectivePort()) invalidListing()
            val resolved = target.path.removeSuffix("/")
            if (resolved == base.path.removeSuffix("/")) return ""
            if (!resolved.startsWith(base.path)) invalidListing()
            val name = resolved.substring(base.path.length)
            if (name.isEmpty() || '/' in name) invalidListing()
            return name
        }
    }
}
