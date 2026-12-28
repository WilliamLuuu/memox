package cool.hin.memox.data.sync.webdav

import cool.hin.memox.data.sync.RemoteFile
import java.io.File
import java.io.IOException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebDavSyncCollectionTest {
    @get:Rule val cache = TemporaryFolder()
    private val notes = "memoX/v2/notes"
    private val dir = "/dav/$notes/"
    private val collection = "<resourcetype><collection/></resourcetype>"
    private val missingToken = "<propstat><prop><sync-token/></prop><status>HTTP/1.1 404 Not Found</status></propstat>"
    private val methods = mutableListOf<String>()
    private val payloads = mutableListOf<Long>()
    private var started = 0
    private val events = object : EventListener() {
        override fun callStart(call: Call) { started++ }
    }

    private fun client(
        host: String = "dav.invalid",
        account: String = "fixture-user",
        cacheDir: File? = cache.root,
        reply: (Request, String) -> Pair<Int, String>,
    ): WebDavClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            methods.add(request.method)
            val body = Buffer().also { request.body?.writeTo(it) }
            val size = body.size
            val (code, xml) = reply(request, body.readUtf8())
            val responseBody = xml.toResponseBody()
            payloads.add(size + responseBody.contentLength())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("fixture").body(responseBody).build()
        }.build()
        return WebDavClient("https://$host/dav/", account, "fixture-password", http, cacheDir, events)
    }

    private fun member(path: String, props: String, extra: String = "") =
        "<response><href>$path</href><propstat><prop>$props</prop><status>HTTP/1.1 200 OK</status></propstat>$extra</response>"

    private fun file(name: String, tag: String = "first", extra: String = "") = member(
        "$dir$name", "<resourcetype/><getetag>\"$tag\"</getetag><getcontentlength>8</getcontentlength>", extra,
    )

    private fun status(path: String, code: Int, extra: String = "") =
        "<response><href>$path</href><status>HTTP/1.1 $code</status>$extra</response>"

    private fun multi(contents: String) = "<multistatus xmlns='DAV:'>$contents</multistatus>"
    private fun full(files: String, token: String = "urn:one") =
        multi(member(dir, "$collection<sync-token>$token</sync-token>") + files)
    private fun report(changes: String, token: String) = multi("$changes<sync-token>$token</sync-token>")

    @Test
    fun unchangedAndSmallReportsReturnCompleteSnapshotsWithLessPayloadThanFullListings() {
        val files = (1..80).joinToString("") { file("$it.json", extra = missingToken) }
        val token = "https://dav.invalid/token?a=1&amp;b=2"
        val first = client { request, body ->
            assertEquals("1", request.header("Depth"))
            assertTrue(body.contains("sync-token"))
            207 to full(files + member("${dir}sub/", collection), token)
        }.list(notes)
        assertEquals((1..80).map { RemoteFile("$it.json", 8, "\"first\"") }, first)
        val unchanged = client { request, body ->
            assertEquals("0", request.header("Depth"))
            assertEquals(dir, request.url.encodedPath)
            assertTrue(body.contains("<sync-token>$token</sync-token>"))
            assertTrue(body.contains("<sync-level>1</sync-level>"))
            assertTrue(listOf("resourcetype", "getetag", "getcontentlength").all { it in body })
            207 to report("", token)
        }.list(notes)
        assertEquals(first, unchanged)
        val changes = status("${dir}1.json", 404) + file("2.json", "new") + file("a+%20b.json")
        val updated = client { _, _ -> 207 to report(changes, "urn:two") }.list(notes)
        val expected = first.drop(2) + RemoteFile("2.json", 8, "\"new\"") + RemoteFile("a+ b.json", 8, "\"first\"")
        assertEquals(expected.toSet(), updated.toSet())
        val reopened = client { _, body ->
            assertTrue(body.contains("urn:two"))
            207 to report("", "urn:two")
        }.list(notes)
        assertEquals(updated, reopened)
        val baseline = client(cacheDir = null) { _, body ->
            assertFalse("sync-token" in body)
            val oldFiles = (3..80).joinToString("") { file("$it.json") }
            207 to multi(member(dir, collection) + file("2.json", "new") + oldFiles + file("a+%20b.json"))
        }.list(notes)
        assertEquals(baseline, updated)
        assertEquals(listOf("PROPFIND", "REPORT", "REPORT", "REPORT", "PROPFIND"), methods)
        assertEquals(5, started)
        // UTF-8 request + response bodies. Application interceptors bypass on-wire EventListener byte callbacks.
        val fullBytes = payloads.last()
        println("80 WebDAV entries, request + response bodies: full=$fullBytes B, unchanged=${payloads[3]} B, 3 changes=${payloads[2]} B")
        assertTrue("Payload sizes $payloads", payloads[3] * 20 < fullBytes && payloads[2] * 10 < fullBytes)
    }

    @Test
    fun equivalentOriginDeletionAppliesWithoutFullRefresh() {
        client { _, _ -> 207 to full(file("a.json")) }.list(notes)
        val store = client { _, _ ->
            207 to report(status("https://DAV.INVALID:443${dir}a.json", 404), "urn:two")
        }
        assertTrue(store.list(notes).isEmpty())
        assertEquals(listOf("PROPFIND", "REPORT"), methods)
    }

    @Test
    fun pagedReportsKeepTheLastChangeForEachNameAndExcludeCollections() {
        client { _, _ -> 207 to full(file("a") + file("b")) }.list(notes)
        val more = status(dir, 507, "<error><number-of-matches-within-limits/></error>")
        val result = client { _, body ->
            when {
                "urn:one" in body -> 207 to report(status("${dir}a", 404) + file("c") + more, "urn:page")
                "urn:page" in body -> 207 to report(file("a", "again") + member("${dir}b/", collection), "urn:end")
                else -> error("Unexpected page")
            }
        }.list(notes)
        assertEquals(setOf(RemoteFile("a", 8, "\"again\""), RemoteFile("c", 8, "\"first\"")), result.toSet())
        assertEquals(listOf("PROPFIND", "REPORT", "REPORT"), methods)
    }

    @Test
    fun invalidExpiredAndIncompleteReportsDiscardAllChangesBeforeRefreshing() {
        val remove = status("${dir}a", 404)
        val start = file("a") + file("b")
        client { _, _ -> 207 to full(start) }.list(notes)
        for (response in listOf(
            403 to "<error xmlns='DAV:'><valid-sync-token/></error>", 404 to "", 405 to "", 410 to "", 501 to "",
            207 to multi(remove), 207 to report(remove, "urn:one"),
            207 to report(remove + status(dir, 507), "urn:one"),
            207 to report(remove + status("${dir}b", 403), "urn:next"),
            207 to report(remove + file("b") + file("b"), "urn:next"),
            207 to report(remove + file("sub%2Fa"), "urn:next"),
            207 to report(remove + "<sync-token>other</sync-token>", "urn:next"),
            207 to report(remove + "<error/>", "urn:next"),
            207 to report(remove + "<response xmlns='other' />", "urn:next"),
            207 to report(remove + "<response><href>${dir}b</href><status>HTTP/1.1 404</status><propstat/></response>", "urn:next"),
        )) {
            methods.clear()
            val result = client { request, _ ->
                if (request.method == "REPORT") response else 207 to full(start)
            }.list(notes)
            assertEquals(listOf("REPORT", "PROPFIND"), methods)
            assertEquals(listOf("a", "b"), result.map { it.name })
        }
    }

    @Test
    fun failedContinuationAndPartialFallbackNeverPublishTheFirstPage() {
        client { _, _ -> 207 to full(file("a")) }.list(notes)
        val more = status(dir, 507, "<error><number-of-matches-within-limits/></error>")
        val store = client { _, body ->
            when {
                "urn:one" in body -> 207 to report(status("${dir}a", 404) + more, "urn:page")
                "urn:page" in body -> 207 to report(more, "urn:one")
                else -> 207 to full(status("${dir}a", 403))
            }
        }
        assertThrows(IOException::class.java) { store.list(notes) }
        assertEquals(listOf("PROPFIND", "REPORT", "REPORT", "PROPFIND"), methods)
        val result = client { request, body ->
            if (request.method == "REPORT") {
                assertTrue("urn:one" in body)
                207 to report("", "urn:one")
            } else 207 to full(file("a"))
        }.list(notes)
        assertEquals("a", result.single().name)
    }

    @Test
    fun unsupportedCollectionsAndOtherDirectoriesStayOnSinglePropfindRequests() {
        val store = client { request, body ->
            val path = request.url.encodedPath
            if (path != dir) assertFalse("sync-token" in body)
            207 to multi(member(path, collection, if (path == dir) missingToken else ""))
        }
        store.testConnection()
        store.list("memoX/v2")
        repeat(2) { assertTrue(store.list(notes).isEmpty()) }
        assertEquals(List(4) { "PROPFIND" }, methods)
    }

    @Test
    fun cacheIsScopedAndDamagedOrMissingSnapshotsRequireFreshListings() {
        client { _, _ -> 207 to full(file("a"), "https://dav.invalid/marker") }.list(notes)
        val index = cache.root.walkTopDown().single { it.isFile }
        val raw = index.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(listOf("fixture-user", "fixture-password", "dav.invalid", "Basic ").any { it in raw })
        index.writeBytes(index.readBytes().dropLast(1).toByteArray())
        assertEquals("b", client { _, _ -> 207 to full(file("b")) }.list(notes).single().name)
        client(account = "another") { _, _ -> 207 to full(file("c")) }.list(notes)
        client(host = "else.invalid", account = "another") { _, _ -> 207 to full(file("d")) }.list(notes)
        assertEquals(List(4) { "PROPFIND" }, methods)
        val missing = client(host = "else.invalid", account = "another") { _, _ -> 404 to "" }
        assertTrue(missing.list(notes).isEmpty())
        assertTrue(missing.list(notes).isEmpty())
        assertEquals(listOf("REPORT", "PROPFIND", "PROPFIND"), methods.takeLast(3))
    }

    @Test
    fun olderOverlappingReportCannotOverwriteANewerCursor() {
        client { _, _ -> 207 to full(file("a")) }.list(notes)
        val older = client { _, _ ->
            val newer = client { _, body ->
                assertTrue("urn:one" in body)
                207 to report(file("b"), "urn:newer")
            }.list(notes)
            assertEquals(listOf("a", "b"), newer.map { it.name })
            207 to report(file("a", "older"), "urn:older")
        }.list(notes)
        assertEquals("\"older\"", older.single().etag)
        val result = client { _, body ->
            assertTrue("urn:newer" in body)
            207 to report("", "urn:newer")
        }.list(notes)
        assertEquals(listOf("a", "b"), result.map { it.name })
    }

    @Test
    fun legacyServerCanRejectTheOptionalPropertyWithoutLosingFiles() {
        val result = client { _, body ->
            if ("sync-token" in body) 400 to "" else 207 to multi(member(dir, collection) + file("a"))
        }.list(notes)
        assertEquals("a", result.single().name)
        assertEquals(listOf("PROPFIND", "PROPFIND"), methods)
    }

    @Test
    fun successfulWritesKeepTheOriginalCursorSoConcurrentServerChangesAreNotSkipped() {
        val store = client { request, _ ->
            when (request.method) {
                "PROPFIND" -> 207 to full(file("a"))
                "PUT", "DELETE" -> 204 to ""
                else -> error("Unexpected request")
            }
        }
        store.list(notes)
        store.write("$notes/b", "private fixture body".toByteArray(), createOnly = true)
        store.delete("$notes/a", "\"first\"")
        store.finish()
        val snapshot = client { _, body ->
            assertTrue("urn:one" in body)
            207 to report(status("${dir}a", 404) + file("b", "remote") + file("other"), "urn:end")
        }.list(notes)
        assertEquals(listOf(RemoteFile("b", 8, "\"remote\""), RemoteFile("other", 8, "\"first\"")), snapshot)
        assertEquals(listOf("PROPFIND", "PUT", "DELETE", "REPORT"), methods)
    }
}
