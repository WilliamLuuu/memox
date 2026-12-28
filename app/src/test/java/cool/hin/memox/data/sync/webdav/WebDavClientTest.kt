package cool.hin.memox.data.sync.webdav

import cool.hin.memox.data.sync.RemoteFile
import cool.hin.memox.data.sync.SyncConflict
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavClientTest {
    private val requests = mutableListOf<Request>()
    private val notes = "memoX/v2/notes"
    private val note = "$notes/a.json"
    private val data = "{}".toByteArray()
    private val base = "/dav%20root/"
    private val collection = "<resourcetype><collection/></resourcetype>"

    private fun client(reply: (Request) -> Response): WebDavClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            reply(request)
        }.build()
        return WebDavClient("https://dav.invalid$base", "test", "test", http)
    }

    private fun Request.respond(code: Int, text: String = "", tag: String? = null): Response =
        Response.Builder()
            .request(this)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fixture")
            .apply { if (tag != null) header("ETag", tag) }
            .body(text.toResponseBody())
            .build()

    private fun member(href: String, props: String, extra: String = "") =
        """<response><href>$href</href><propstat><prop>$props</prop>
            <status>HTTP/1.1 200 OK</status></propstat>$extra</response>"""

    private fun listing(children: String = "", path: String = "$base$notes/") =
        """<multistatus xmlns="DAV:">${member(path, collection)}$children</multistatus>"""

    @Test
    fun hrefOriginAllowsEquivalentAuthorityButRejectsCredentialsAndForeignOrigins() {
        var origin = "HTTPS://DAV.INVALID:443"
        val store = client { request ->
            request.respond(207, listing(member("$origin$base$note", "<resourcetype/>")))
        }
        assertEquals("a.json", store.list(notes).single().name)
        for (invalid in listOf("http://dav.invalid:443", "https://dav.invalid:444", "//other.invalid",
            "https://user@dav.invalid", "//@dav.invalid")) {
            origin = invalid
            assertThrows(IOException::class.java) { store.list(notes) }
        }
    }

    @Test
    fun connectionAndRepeatedListingsStayReadOnlyAndReflectNewTags() {
        var tag = "one"
        val store = client { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertFalse(body.contains("getlastmodified"))
            assertTrue(body.contains("resourcetype"))
            if (request.url.encodedPath == base) {
                assertEquals("0", request.header("Depth"))
                assertFalse(body.contains("getetag"))
                request.respond(207, listing(path = base))
            } else {
                assertEquals("1", request.header("Depth"))
                assertTrue(body.contains("getetag"))
                assertTrue(body.contains("getcontentlength"))
                val file = member(
                    "https://dav.invalid$base$notes/a.json",
                    "<resourcetype/><getcontentlength>2</getcontentlength><getetag>&quot;$tag&quot;</getetag>",
                )
                request.respond(207, listing(file + member("$base$notes/folder/", collection)))
            }
        }
        store.testConnection()
        assertEquals(listOf(RemoteFile("a.json", 2, "\"one\"")), store.list(notes))
        tag = "two"
        assertEquals("\"two\"", store.list(notes).single().etag)
        store.finish()
        assertEquals(listOf("PROPFIND", "PROPFIND", "PROPFIND"), requests.map { it.method })
    }

    @Test
    fun escapedFileNamesAndOptionalMissingPropertiesRoundTripWithoutFormDecoding() {
        val dir = "memoX/v2/attachments/files"
        val encoded = "$base$dir/a+%20%23%3F%25%E4%B8%AD.bin"
        val file = member(
            encoded,
            "<resourcetype/>",
            """<propstat><prop><getetag/><getcontentlength/></prop>
                <status>HTTP/1.1 404 Not Found</status></propstat>""",
        )
        val store = client {
            if (it.method == "PROPFIND") it.respond(207, listing(file, "$base$dir/"))
            else it.respond(200, "binary", "\"v1\"")
        }
        val entry = store.list(dir).single()
        assertEquals(RemoteFile("a+ #?%中.bin", -1, null), entry)
        val read = store.read("$dir/${entry.name}")!!
        assertEquals(encoded, requests.last().url.encodedPath)
        assertArrayEquals("binary".toByteArray(), read.bytes)
        assertEquals("\"v1\"", read.etag)
    }

    @Test
    fun updatesReuseQuotedValidatorsWithNoDirectoryProbesOrReadBack() {
        val store = client {
            when (it.method) {
                "GET" -> it.respond(200, "old", "\"a,b\"")
                "PUT" -> it.respond(204, tag = "\"next\"")
                "DELETE" -> it.respond(204)
                else -> error("Unexpected ${it.method}")
            }
        }
        val tag = store.read(note)!!.etag
        val updated = store.write(note, data, ifMatch = tag)
        store.delete(note, ifMatch = updated)
        store.finish()
        assertEquals(listOf("GET", "PUT", "DELETE"), requests.map { it.method })
        assertEquals("\"a,b\"", requests[1].header("If-Match"))
        assertEquals("\"next\"", requests[2].header("If-Match"))
    }

    @Test
    fun weakMalformedOrMissingValidatorsNeverBecomePreconditions() {
        for (tag in listOf(null, "W/\"weak\"", "bare", "\"a\", \"b\"")) {
            val store = client {
                if (it.method == "PROPFIND") {
                    val props = "<resourcetype/>" + (tag?.let { value -> "<getetag>$value</getetag>" } ?: "")
                    it.respond(207, listing(member("$base$note", props)))
                } else it.respond(200, "{}", tag)
            }
            assertNull(store.list(notes).single().etag)
            assertNull(store.read(note)!!.etag)
            assertNull(store.write(note, data))
            if (tag != null) {
                assertThrows(IOException::class.java) { store.write(note, data, ifMatch = tag) }
                assertThrows(IOException::class.java) { store.delete(note, ifMatch = tag) }
            }
        }
        assertTrue(requests.none { it.header("If-Match") != null })
    }

    @Test
    fun missingListingsCreateOnlyNeededDirectoriesOnFirstWriteAndShareAncestors() {
        val files = "memoX/v2/attachments/files"
        val store = client {
            when (it.method) {
                "PROPFIND" -> it.respond(404)
                "MKCOL", "PUT" -> it.respond(201)
                else -> error("Unexpected ${it.method}")
            }
        }
        assertTrue(store.list(notes).isEmpty())
        assertTrue(store.list(files).isEmpty())
        assertEquals(listOf("PROPFIND", "PROPFIND"), requests.map { it.method })
        store.write(note, data, createOnly = true)
        store.write("$notes/b.json", data, createOnly = true)
        store.write("$files/a.txt", data, createOnly = true)
        assertEquals(
            listOf("memoX", "memoX/v2", notes, "memoX/v2/attachments", files),
            requests.filter { it.method == "MKCOL" }.map { it.url.encodedPath.removePrefix(base).trimEnd('/') },
        )
        assertEquals(10, requests.size)
        assertTrue(requests.filter { it.method == "PUT" }.all { it.header("If-None-Match") == "*" })
    }

    @Test
    fun missingParentIsVerifiedBeforeReplayingTheSameConditionalPutOnce() {
        for (code in listOf(409, 404)) {
            requests.clear()
            var attempts = 0
            val store = client {
                when (it.method) {
                    "PUT" -> if (++attempts == 1) it.respond(code) else it.respond(412)
                    "PROPFIND" -> it.respond(404)
                    "MKCOL" -> it.respond(201)
                    else -> error("Unexpected ${it.method}")
                }
            }
            assertThrows(SyncConflict::class.java) { store.write(note, data, createOnly = true) }
            assertEquals(listOf("PUT", "PROPFIND", "MKCOL", "MKCOL", "MKCOL", "PUT"), requests.map { it.method })
            assertEquals("0", requests[1].header("Depth"))
            assertEquals("$base$notes/", requests[1].url.encodedPath)
            for (request in requests.filter { it.method == "PUT" }) {
                assertEquals("*", request.header("If-None-Match"))
                assertArrayEquals(data, Buffer().also { request.body!!.writeTo(it) }.readByteArray())
            }
        }
    }

    @Test
    fun missingAncestorAndExistingDirectoriesNeedNoSpeculativeUpload() {
        val store = client {
            when (it.method) {
                "PROPFIND" -> it.respond(404)
                "MKCOL" -> if (it.url.encodedPath == "${base}memoX/") it.respond(405) else it.respond(201)
                "PUT" -> it.respond(201)
                else -> error("Unexpected ${it.method}")
            }
        }
        assertTrue(store.list("memoX/v2").isEmpty())
        store.write(note, data)
        store.write("memoX/v2/labels.json", data)
        assertEquals(listOf("PROPFIND", "MKCOL", "MKCOL", "MKCOL", "PUT", "PUT"), requests.map { it.method })
    }

    @Test
    fun refusedDirectoryCreationNeverReplaysTheUpload() {
        val store = client {
            when (it.method) {
                "PROPFIND" -> it.respond(404)
                "MKCOL" -> it.respond(405)
                "PUT" -> it.respond(409)
                else -> error("Unexpected ${it.method}")
            }
        }
        assertThrows(IOException::class.java) { store.write(note, data) }
        assertEquals(1, requests.count { it.method == "PUT" })
    }

    @Test
    fun partialTransfersAndUnsafePathsAreRejected() {
        val store = client { it.respond(206, "incomplete") }
        assertThrows(IOException::class.java) { store.read(note) }
        assertThrows(IOException::class.java) { store.write("$notes/../labels.json", data) }
        assertThrows(IOException::class.java) { store.delete("$notes/bad\\name") }
        assertEquals(listOf("GET"), requests.map { it.method })
    }

    @Test
    fun existingOrInaccessibleParentsDoNotTriggerRetries() {
        for (status in listOf(207, 403, 500)) {
            requests.clear()
            val store = client { if (it.method == "PUT") it.respond(409) else it.respond(status, listing()) }
            assertThrows(IOException::class.java) { store.write(note, data) }
            assertEquals(listOf("PUT", "PROPFIND"), requests.map { it.method })
        }
    }

    @Test
    fun onlyNotFoundMeansAbsentAndPreconditionsNeverFallBackToUnconditionalWrites() {
        val missing = client { it.respond(404) }
        assertNull(missing.read(note))
        missing.delete(note)
        assertThrows(IOException::class.java) { missing.testConnection() }
        for (code in listOf(301, 401, 403, 500, 503)) {
            val store = client { it.respond(code) }
            assertThrows(IOException::class.java) { store.list(notes) }
            assertThrows(IOException::class.java) { store.read(note) }
            assertThrows(IOException::class.java) { store.write(note, data) }
            assertThrows(IOException::class.java) { store.delete(note) }
        }
        requests.clear()
        val stale = client { it.respond(412) }
        assertThrows(SyncConflict::class.java) { stale.write(note, data, ifMatch = "\"v1\"") }
        assertThrows(SyncConflict::class.java) { stale.delete(note, ifMatch = "\"v1\"") }
        assertEquals(listOf("PUT", "DELETE"), requests.map { it.method })
    }

    @Test
    fun malformedOrPartialMultistatusNeverReturnsASubset() {
        val valid = member("$base$note", "<resourcetype/>")
        val failure = "<response><href>$base$notes/b.json</href><status>HTTP/1.1 403 Forbidden</status></response>"
        val partial = "<propstat><prop><getetag/></prop><status>HTTP/1.1 500 Error</status></propstat>"
        for (xml in listOf(
            "<html/>", "<multistatus xmlns='DAV:'/>", listing(valid).dropLast(3),
            "<!DOCTYPE multistatus>" + listing(valid),
            listing(valid + failure), listing(valid + "<response/>"),
            listing(valid + member("$base$notes/b.json", "<resourcetype/>", partial)),
            listing(valid + member("$base$notes/sub%2Fchild", "<resourcetype/>")),
            listing(valid + member("$base$notes/%GG", "<resourcetype/>")),
            listing(valid + member("$base$notes/b.json", "<getetag/>")),
            listing(valid + valid),
        )) {
            val store = client { it.respond(207, xml) }
            assertThrows(xml, IOException::class.java) { store.list(notes) }
        }
    }
}
