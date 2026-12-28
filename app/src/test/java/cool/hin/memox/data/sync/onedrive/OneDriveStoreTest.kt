package cool.hin.memox.data.sync.onedrive

import cool.hin.memox.data.sync.RemoteFile
import cool.hin.memox.data.sync.SyncConflict
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OneDriveStoreTest {
    @get:Rule val cache = TemporaryFolder()
    private val root = "memoX/v2"
    private val notes = "$root/notes"
    private val graph = "https://graph.microsoft.com/v1.0/me/drive"
    private val folder = "$graph/root:/$notes"
    private val delta = "$graph/items/notes-id/delta"
    private val children = "$folder:/children"
    private val cursor = "$delta?token=one"
    private var account = "first"
    private val requests = mutableListOf<Request>()
    private val missing = """{"error":{"code":"itemNotFound"}}"""

    private fun item(id: String, name: String = id, tag: String = id) =
        """{"id":"$id","name":"$name.json","file":{},"eTag":"\"$tag\"","size":3,"parentReference":{"id":"notes-id"}}"""

    private fun page(vararg entries: String, next: String? = null, link: String? = null) =
        JSONObject("""{"value":[${entries.joinToString()}]}""").apply {
            if (next != null) put("@odata.nextLink", next)
            if (link != null) put("@odata.deltaLink", link)
        }.toString()

    private fun directory(count: Int, id: String = "notes-id") =
        """{"id":"$id","name":"notes","folder":{"childCount":$count},"parentReference":{"driveId":"drive-id"}}"""

    private fun Request.reply(body: String = "", code: Int = 200, location: String? = null) = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(code).message("Status")
        .body(body.toResponseBody()).apply { if (location != null) header("Location", location) }.build()

    private fun store(handler: Request.(String) -> Response): OneDriveStore {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests += req
            if (req.url.host == "graph.microsoft.com") {
                assertEquals("Bearer $account", req.header("Authorization"))
            } else assertNull(req.header("Authorization"))
            req.handler(req.url.toString())
        }.build()
        return OneDriveStore(cache.root, { account }, { it }, client)
    }

    @Test fun pagedSnapshotSurvivesReopenAndAppliesChangesById() {
        val next = "$delta?\$skiptoken=page%2B2"
        val newer = "$delta?token=two"
        val initial = store { url -> when (url) {
            "$graph/root:/$root:/children" -> reply(page(directory(3)))
            delta -> reply(page(item("a"), item("b"), next = next))
            next -> reply(page(item("c"), link = cursor))
            else -> error("Unexpected request $url")
        } }
        initial.list(root)
        assertEquals(listOf("a.json", "b.json", "c.json"), initial.list(notes).map { it.name })
        initial.finish()
        val update = store { url -> when (url) {
            folder -> reply(directory(3))
            cursor -> reply(page(item("a", "changed", "new"), """{"id":"b","deleted":{}}""", item("d"), link = newer))
            else -> error("Unexpected request $url")
        } }
        val expected = setOf(RemoteFile("changed.json", 3, "\"new\""), RemoteFile("c.json", 3, "\"c\""), RemoteFile("d.json", 3, "\"d\""))
        assertEquals(expected, update.list(notes).toSet())
        update.finish()
        val unchanged = store { url -> when (url) {
            folder -> reply(directory(3))
            newer -> reply(page(link = newer))
            else -> error("Unexpected request $url")
        } }
        assertEquals(expected, unchanged.list(notes).toSet())
    }

    private fun seed() {
        val client = store { url -> when (url) {
            folder -> reply(directory(1))
            delta -> reply(page(item("a"), link = cursor))
            else -> error("Unexpected request $url")
        } }
        assertEquals(listOf("a.json"), client.list(notes).map { it.name })
        client.finish()
    }

    @Test fun expiredCursorRescansOnlyNotesAndNeverTreatsMissingContinuationAsEmpty() {
        seed()
        val next = "$children?skiptoken=next"
        val client = store { url -> when (url) {
            folder -> reply(directory(2))
            cursor -> reply(code = 410)
            children -> reply(page(item("x"), next = next))
            next -> reply(page(item("y")))
            else -> error("Unexpected request $url")
        } }
        assertEquals(listOf("x.json", "y.json"), client.list(notes).map { it.name })
        client.finish()
        val broken = store { url -> when (url) {
            folder -> reply(directory(2))
            delta -> reply(code = 400)
            children -> reply(page(item("x"), next = next))
            next -> reply(missing, 404)
            else -> error("Unexpected request $url")
        } }
        assertThrows(IOException::class.java) { broken.list(notes) }
    }

    @Test fun permissionFailureDoesNotCommitPartialDeltaOrExposeErrors() {
        seed()
        val next = "$delta?token=page2"
        for (status in listOf(401, 403, 429, 503)) {
            val broken = store { url -> when (url) {
                folder -> reply(directory(1))
                cursor -> reply(page("""{"id":"a","deleted":{}}""", next = next))
                next -> reply("private details", status)
                else -> error("Unexpected request $url")
            } }
            val failure = assertThrows(IOException::class.java) { broken.list(notes) }
            assertTrue(failure.message.orEmpty().contains(status.toString()))
            assertFalse(failure.message.orEmpty().contains("private details"))
        }
        val retry = store { url -> when (url) {
            folder -> reply(directory(1))
            cursor -> reply(page(link = cursor))
            else -> error("Unexpected request $url")
        } }
        assertEquals(listOf("a.json"), retry.list(notes).map { it.name })
    }

    @Test fun unsafeOrIncompleteDeltaFallsBackWithoutFollowingForeignOrDriveWideLinks() {
        for (invalid in listOf(
            page(item("a"), next = "https://example.org/next"),
            page(item("a"), next = "$graph/root/delta?token=x"),
            page(item("a"), link = "https://graph.microsoft.com:8443/v1.0/me/drive/items/notes-id/delta?token=x"),
            page(item("a"), next = delta),
            page(item("a"), link = "$delta?token=latest"),
            page(item("a"), link = "$delta?\$filter=changed"),
            page(item("a"), link = "$delta?token="),
            page(item("a")),
            page(link = cursor),
            page(item("a").replace("notes-id", "another-parent"), link = cursor),
            page("""{"id":"a"}""", link = cursor),
        )) {
            val client = store { url -> when (url) {
                folder -> reply(directory(1))
                delta -> reply(invalid)
                children -> reply(page(item("complete")))
                else -> error("Unexpected request $url")
            } }
            assertEquals(listOf("complete.json"), client.list(notes).map { it.name })
        }
    }

    @Test fun unsupportedDeltaCannotHideMissingOrDuplicateChildrenOrLeakBearer() {
        for (invalid in listOf(
            "{}", page(item("a")), page(item("a"), item("a")),
            page(item("a"), next = "https://example.org/next"),
            page(item("a"), next = children),
            page(item("a"), item("b", "a")),
            page(item("a"), item("b").replace("eTag", "cTag")),
            page(item("a"), """{"name":"b.json"}"""),
        )) {
            val client = store { url -> when (url) {
                folder -> reply(directory(2))
                delta -> reply(code = 501)
                children -> reply(invalid)
                else -> error("Unexpected request $url")
            } }
            assertThrows(IOException::class.java) { client.list(notes) }
        }
    }

    @Test fun equivalentEscapedItemIdsKeepTheServerCursorAndOnlyTheOriginalFolder() {
        val first = "$graph/items/ABC!123/delta"
        val next = "$graph/items/ABC%21123/delta?skiptoken=p2"
        val end = "$graph/items/ABC%21123/delta(token='p3')"
        val client = store { url -> when (url) {
            folder -> reply(directory(1, "ABC!123"))
            first -> reply(page(next = next))
            next -> reply(page(item("saved").replace("notes-id", "ABC!123"), link = end))
            else -> error("Unexpected continuation $url")
        } }
        assertEquals("saved.json", client.list(notes).single().name)
        client.finish()
        val reopened = store { url -> when (url) {
            folder -> reply(directory(1, "ABC!123"))
            end -> reply(page(link = end))
            else -> error("Cursor was lost: $url")
        } }
        assertEquals("saved.json", reopened.list(notes).single().name)
    }

    @Test fun aFailedSyncMustReplayTheLastCompletedCursor() {
        seed()
        val interrupted = store { url -> when (url) {
            folder -> reply(directory(1))
            cursor -> reply(page(item("a", "renamed"), link = "$delta?token=new"))
            else -> error("Unexpected request $url")
        } }
        assertEquals("renamed.json", interrupted.list(notes).single().name)
        val retry = store { url -> when (url) {
            folder -> reply(directory(1))
            cursor -> reply(page(item("a", "renamed"), link = "$delta?token=new"))
            else -> error("Unexpected request $url")
        } }
        assertEquals("renamed.json", retry.list(notes).single().name)
    }

    @Test fun accountChangesDuringCredentialRefreshAbortBeforeSendingAnything() {
        val client = OneDriveStore(cache.root, { account }, { account = "another"; account },
            OkHttpClient.Builder().addInterceptor { error("Unexpected Graph request") }.build())
        assertThrows(IOException::class.java) { client.testConnection() }
    }

    @Test fun listingAndReadsRejectChangesBeforeUsingTheContent() {
        val client = store { url -> when (url) {
            folder -> reply(directory(1))
            delta -> reply(page(item("a"), link = cursor))
            "$folder/a.json:/content" -> {
                assertEquals("\"a\"", header("If-Match"))
                reply(code = 412)
            }
            else -> error("Unexpected request $url")
        } }
        client.list(notes)
        assertThrows(SyncConflict::class.java) { client.read("$notes/a.json") }
    }

    @Test fun switchingAccountsOrReplacingTheFolderCannotReuseTheOldSnapshot() {
        seed()
        val stale = store { error("Used the previous account") }
        account = "second"
        assertThrows(IOException::class.java) { stale.read("$notes/a.json") }
        assertThrows(IOException::class.java) { stale.finish() }
        val other = store { url -> when (url) {
            folder -> reply(directory(1))
            delta -> reply(page(item("other"), link = cursor))
            else -> error("Unexpected request $url")
        } }
        assertEquals(listOf("other.json"), other.list(notes).map { it.name })
        other.finish()
        val replaced = store { url -> when (url) {
            folder -> reply(directory(0, "replacement"))
            "$graph/items/replacement/delta" -> reply(page(link = "$url?token=new"))
            else -> error("Unexpected request $url")
        } }
        assertTrue(replaced.list(notes).isEmpty())
    }

    @Test fun onlyCreatesMissingParentsWhenWritingAndReturnsGraphTags() {
        val client = store { url -> when (url) {
            graph -> reply("""{"id":"drive-id"}""")
            folder, "$graph/root:/$root", "$graph/root:/memoX" -> reply(missing, 404)
            "$graph/root/children", "$graph/root:/memoX:/children", "$graph/root:/$root:/children" -> {
                assertEquals("POST", method)
                val data = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())
                assertEquals("fail", data.getString("@microsoft.graph.conflictBehavior"))
                reply("""{"id":"dir","name":"${data.getString("name")}","folder":{}}""", 201)
            }
            else -> {
                assertTrue(url.startsWith("$folder/a%20%23%25.json:/content"))
                assertEquals("*", header("If-None-Match"))
                assertEquals("PUT", method)
                reply("""{"eTag":"\"written\""}""", 201)
            }
        } }
        client.testConnection()
        assertTrue(client.list(notes).isEmpty())
        assertTrue(requests.all { it.method == "GET" })
        assertEquals("\"written\"", client.write("$notes/a #%.json", byteArrayOf(1), createOnly = true))
        assertEquals(3, requests.count { it.method == "POST" })
    }

    @Test fun writeAndDeleteConflictsAreDistinctFromNotFoundAndPermissions() {
        val path = "$notes/a.json"
        val client = store { url -> when {
            url == folder -> reply(directory(1))
            method == "DELETE" -> {
                assertEquals("\"old\"", header("If-Match"))
                reply(code = 412)
            }
            method == "PUT" && header("If-None-Match") == "*" -> reply(code = 409)
            method == "PUT" -> {
                assertEquals("\"old\"", header("If-Match"))
                reply(code = 412)
            }
            else -> error("Unexpected request $url")
        } }
        assertThrows(SyncConflict::class.java) { client.write(path, byteArrayOf(1), "\"old\"") }
        assertThrows(SyncConflict::class.java) { client.write(path, byteArrayOf(1), createOnly = true) }
        assertThrows(SyncConflict::class.java) { client.delete(path, "\"old\"") }
        val absent = store { reply(missing, 404) }
        absent.delete(path)
        assertNull(absent.read(path))
        assertThrows(IOException::class.java) { store { reply(code = 403) }.read(path) }
        assertThrows(IOException::class.java) { store { reply(code = 404) }.list(notes) }
    }

    @Test fun onlyCompletesChunkedReplacementWhileTheOriginalRevisionStillExists() {
        val upload = "https://files.example.org/session"
        val path = "$root/attachments/files/large.bin"
        val bytes = ByteArray(5 * 1024 * 1024 + 1)
        var committed = 0
        for (tag in listOf("changed", null, "old")) {
            var firstChunk = false
            val client = store { url -> when {
                url.endsWith("/files") -> reply("""{"id":"dir","name":"files","folder":{}}""")
                url.endsWith("/createUploadSession") -> {
                    assertEquals("\"old\"", header("If-Match"))
                    reply("""{"uploadUrl":"$upload"}""")
                }
                url == upload && !firstChunk -> {
                    firstChunk = true
                    reply("""{"nextExpectedRanges":["5242880-"]}""", 202)
                }
                url.substringBefore('?') == "$graph/root:/$path" -> {
                    assertTrue(firstChunk)
                    assertEquals("GET", method)
                    if (tag == null) reply(missing, 404) else reply("""{"eTag":"\"$tag\""}""")
                }
                url == upload -> {
                    committed++
                    reply("""{"eTag":"\"new\""}""", 200)
                }
                else -> error("Unexpected request $url")
            } }
            if (tag == "old") assertEquals("\"new\"", client.write(path, bytes, "\"old\""))
            else assertThrows(SyncConflict::class.java) { client.write(path, bytes, "\"old\"") }
        }
        assertEquals(1, committed)
    }

    @Test fun redirectsAndUploadChunksNeverCarryTheGraphToken() {
        val download = "https://files.example.org/download"
        val upload = "https://files.example.org/upload"
        val attachment = "$root/attachments/files/example.bin"
        val bytes = ByteArray(5 * 1024 * 1024 + 1)
        val client = store { url -> when {
            url.endsWith("/content") -> reply(code = 302, location = download)
            url == download -> reply("abc").newBuilder().header("ETag", "\"cdn-only\"").build()
            url.endsWith("/files") -> reply("""{"id":"dir","name":"files","folder":{}}""")
            url.endsWith("/createUploadSession") -> {
                assertEquals("*", header("If-None-Match"))
                val data = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())
                assertEquals("fail", data.getJSONObject("item").getString("@microsoft.graph.conflictBehavior"))
                reply("""{"uploadUrl":"$upload"}""")
            }
            url == upload -> when (header("Content-Range")) {
                "bytes 0-5242879/5242881" -> reply("""{"nextExpectedRanges":["5242880-"]}""", 202)
                "bytes 5242880-5242880/5242881" -> reply("""{"eTag":"\"complete\""}""", 201)
                else -> error("Wrong chunk range")
            }
            else -> error("Unexpected request $url")
        } }
        val data = requireNotNull(client.read(attachment))
        assertEquals("abc", data.bytes.decodeToString())
        assertNull(data.etag)
        assertEquals("\"complete\"", client.write(attachment, bytes, createOnly = true))
    }
}
