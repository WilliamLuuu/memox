package cool.hin.memox.data.sync.github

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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubClientTest {
    private val base = "https://api.github.com/repos/me/journal"
    private val branch = "mobile/笔记#2"
    private val encoded = "mobile%2F%E7%AC%94%E8%AE%B0%232"
    private val ref = "refs/heads/$branch"
    private val parent = "a".repeat(40)
    private val root = "b".repeat(40)
    private val newRoot = "c".repeat(40)
    private val commit = "d".repeat(40)
    private val emptyBlob = "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391"
    private val helloBlob = "ce013625030ba8dba906f756967f9e9ca394464a" // hello\n
    private val binarySha = "3ef260874e10276a06352ad4e740c03b8897b3ac"
    private val binary = byteArrayOf(0, -1, -128, 32, 7, 1)
    private val notes = "memoX/v2/notes"
    private val note = "$notes/861ab5ad-9862-48fb-9400-ac950f416527.json"
    private val attachment = "memoX/v2/attachments/files/100% #1 资料.bin"
    private val labels = "memoX/v2/labels.json"
    private val token = "local-fixture"
    private val calls = mutableListOf<String>()
    private val bodies = mutableListOf<JSONObject>()
    private var repository = """{"id":41,"private":true,"visibility":"private","full_name":"Me/journal"}"""
    private var tip = parent
    private var onCommit: () -> Unit = {}
    private var tree = listing()
    private var branchCode = 200
    private var refCode = 200
    private var blob = "hello\n".toByteArray()
    private var blobCode = 200

    private fun file(path: String, sha: String = emptyBlob, size: Long = 0) =
        """{"path":"$path","type":"blob","mode":"100644","sha":"$sha","size":$size}"""

    private fun listing(vararg entries: String) =
        """{"sha":"$root","truncated":false,"tree":[${entries.joinToString()}]}"""

    private fun Request.reply(body: ByteArray, code: Int = 200): Response =
        Response.Builder()
            .request(this)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Status")
            .body(body.toResponseBody())
            .build()

    private fun client(): GitHubClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer $token", request.header("Authorization"))
            assertTrue(request.cacheControl.noStore)
            assertTrue(request.url.toString().startsWith(base))
            val route = request.method + " " + request.url.toString().removePrefix(base)
            calls.add(route)
            request.body?.let {
                val buffer = Buffer()
                it.writeTo(buffer)
                bodies.add(JSONObject(buffer.readUtf8()))
            }
            fun json(text: String, code: Int = 200) = request.reply(text.toByteArray(), code)
            when (route) {
                "GET " -> json(repository)
                "GET /branches/$encoded" -> json(
                    """{"name":"$branch","commit":{"sha":"$tip","commit":{"tree":{"sha":"$root"}}}}""",
                    branchCode,
                )
                "GET /git/trees/$root?recursive=1" -> json(tree)
                "GET /git/blobs/$binarySha" -> request.reply(binary)
                "GET /git/blobs/$helloBlob" -> {
                    assertEquals("application/vnd.github.raw+json", request.header("Accept"))
                    request.reply(blob, blobCode)
                }
                "POST /git/blobs" -> json("""{"sha":"$binarySha"}""", 201)
                "POST /git/trees" -> json("""{"sha":"$newRoot"}""", 201)
                "POST /git/commits" -> json("""{"sha":"$commit"}""", 201).also { onCommit() }
                "PATCH /git/refs/heads/$encoded" -> json(
                    """{"ref":"$ref","object":{"sha":"$commit"}}""",
                    refCode,
                )
                else -> error("Unexpected request $route")
            }
        }.build()
        return GitHubClient("me/journal", branch, token, http)
    }

    @Test
    fun connectionChecksPrivateRepoAndEncodedBranchWithoutWriting() {
        client().testConnection()
        assertEquals(listOf("GET ", "GET /branches/$encoded"), calls)
        branchCode = 404
        assertThrows(IOException::class.java) { client().write(note, "{}".toByteArray()) }
        assertEquals(4, calls.size)
    }

    @Test
    fun refusesPublicAmbiguousOrDifferentRepositoryBeforeUploading() {
        for (metadata in listOf(
            """{"id":41,"private":false,"full_name":"me/journal"}""",
            """{"id":41,"private":"true","full_name":"me/journal"}""",
            """{"id":41,"private":true,"visibility":"internal","full_name":"me/journal"}""",
            """{"id":41,"private":true,"full_name":"other/journal"}""",
            """{"private":true,"full_name":"me/journal"}""",
        )) {
            repository = metadata
            assertThrows(IOException::class.java) { client().write(attachment, byteArrayOf(42)) }
        }
        assertEquals(List(5) { "GET " }, calls)
    }

    @Test fun visibilityOrIdentityChangeBlocksBothInlineAndBinaryUpload() {
        val original = repository
        for (replacement in listOf(original.replace("true", "false"), original.replace("41", "42"))) {
            repository = original
            val store = client()
            store.write(note, blob)
            repository = replacement
            assertThrows(IOException::class.java) { store.write(attachment, binary) }
            assertThrows(IOException::class.java) { store.finish() }
            assertTrue(bodies.isEmpty())
        }
    }

    @Test fun changedVisibilityOrRewoundBranchBeforePublicationNeverMovesTheRef() {
        val original = repository
        for (change in listOf({ repository = original.replace("true", "false") }, { tip = "0".repeat(40) })) {
            repository = original
            val store = client()
            store.write(note, blob)
            onCommit = change
            assertThrows(IOException::class.java) { store.finish() }
            assertFalse(calls.any { it.startsWith("PATCH ") })
        }
        assertEquals(2, calls.count { it == "POST /git/commits" })
    }

    @Test
    fun rejectsRedirectsAndDoesNotExposeResponseOrToken() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            chain.request().reply(token.toByteArray(), 302).newBuilder()
                .message(token)
                .header("Location", "https://example.org/$token")
                .build()
        }.build()
        val failure = assertThrows(IOException::class.java) {
            GitHubClient("me/journal", branch, token, http).testConnection()
        }
        assertFalse(failure.stackTraceToString().contains(token))
        assertTrue(failure.message.orEmpty().contains("302"))
    }

    @Test
    fun refusesUntrustedInputAndNeverEscapesManagedFiles() {
        for (repo in listOf("../notes", "https://evil.invalid/x", "a/b?x", "a/.git", "a/b/c")) {
            assertFalse(repo, GitHubClient.isValidRepository(repo))
        }
        for (name in listOf("../main", "a/./b", "//main", "a.lock", "a~1", "a@{1}", "a\\b")) {
            assertFalse(name, GitHubClient.isValidBranch(name))
        }
        val store = client()
        for (path in listOf("README", "$notes/../a.json", "$notes/a\\b.json", "$attachment/..",
            "memoX/v2/attachments/files/.git", "memoX/v2/attachments/files/a\u0000b")) {
            assertThrows(IOException::class.java) { store.write(path, byteArrayOf(1)) }
            assertThrows(IOException::class.java) { store.delete(path) }
            assertThrows(IOException::class.java) { store.read(path) }
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun pinsTreeOnceReadsByBlobAndDistinguishesAbsentFromFailedDownload() {
        tree = listing(file(note), file(attachment, helloBlob, 6), file(labels), file("README.md"))
        val store = client()
        assertEquals(listOf(RemoteFile(note.substringAfterLast('/'), 0, emptyBlob)), store.list(notes))
        assertEquals(helloBlob, store.list(attachment.substringBeforeLast('/')).single().etag)
        assertTrue(store.list("memoX/v2/attachments/images").isEmpty())
        assertEquals(listOf(RemoteFile("labels.json", 0, emptyBlob)), store.list("memoX/v2"))
        assertNull(store.read("memoX/v2/sync_meta.json"))
        val downloaded = store.read(attachment)!!
        assertEquals(helloBlob, downloaded.etag)
        assertArrayEquals(blob, downloaded.bytes)
        assertEquals(4, calls.size)
        blobCode = 404
        assertThrows(IOException::class.java) { store.read(attachment) }
        blobCode = 200
        blob = "wrong\n".toByteArray()
        assertThrows(IOException::class.java) { store.read(attachment) }
        blob = byteArrayOf(1)
        assertThrows(IOException::class.java) { store.read(attachment) }
    }

    @Test
    fun rejectsPartialMalformedOrUnsafeTreesBeforePublishing() {
        for (broken in listOf(
            listing().replace("false", "true"),
            listing().replace("\"truncated\":false,", ""),
            listing().replace(root, parent),
            listing(file(note), file(note)),
            listing(file(note).replace("100644", "120000")),
            listing(file(notes)),
            listing(file(note, "garbage")),
            listing(file("$notes/../labels.json")),
            listing(file(note, size = -1)),
            listing(file(note)).dropLast(1),
        )) {
            tree = broken
            assertThrows(IOException::class.java) { client().write(attachment, byteArrayOf(42)) }
        }
        assertTrue(bodies.isEmpty())
    }

    @Test
    fun identicalDataRevertedCreatesAndFailedConditionsNeverPublish() {
        tree = listing(file(note, helloBlob, 6))
        val store = client()
        assertThrows(SyncConflict::class.java) { store.write(note, blob, createOnly = true) }
        assertThrows(SyncConflict::class.java) { store.write(labels, blob, ifMatch = helloBlob) }
        assertThrows(SyncConflict::class.java) { store.delete(note, emptyBlob) }
        assertEquals(helloBlob, store.write(note, blob, ifMatch = helloBlob))
        store.delete(attachment)
        val tag = store.write(labels, "[]".toByteArray(), createOnly = true)
        store.delete(labels, tag)
        store.finish()
        assertTrue(bodies.isEmpty())
    }

    @Test
    fun batchesSmallNotesAndDeletionWithOneParentAndOneNonForcedRefUpdate() {
        tree = listing(file(note), file(labels), file("README.md"))
        val store = client()
        store.delete(labels, emptyBlob)
        assertNull(store.read(labels))
        val value = """{"text":"你好\n\""}"""
        val tag = store.write(note, value.toByteArray(), ifMatch = emptyBlob)
        assertEquals(tag, store.read(note)!!.etag)
        assertArrayEquals(value.toByteArray(), store.read(note)!!.bytes)
        repeat(300) { index ->
            store.write("$notes/861ab5ad-9862-48fb-9400-${index.toString().padStart(12, '0')}.json",
                "{\"index\":$index}".toByteArray(), createOnly = true)
        }
        assertTrue(bodies.isEmpty())
        store.finish()
        store.finish()
        assertEquals(listOf("POST /git/trees", "POST /git/commits", "PATCH /git/refs/heads/$encoded"),
            calls.filterNot { it.startsWith("GET ") })
        assertEquals(root, bodies[0].getString("base_tree"))
        val changes = bodies[0].getJSONArray("tree")
        assertEquals(302, changes.length())
        val byPath = (0 until changes.length()).map { changes.getJSONObject(it) }
            .associateBy { it.getString("path") }
        assertFalse(byPath.containsKey("README.md"))
        assertEquals(JSONObject.NULL, byPath.getValue(labels).get("sha"))
        assertEquals(value, byPath.getValue(note).getString("content"))
        assertFalse(byPath.getValue(note).has("sha"))
        assertEquals(newRoot, bodies[1].getString("tree"))
        assertEquals("[\"$parent\"]", bodies[1].getJSONArray("parents").toString())
        assertEquals(commit, bodies[2].getString("sha"))
        assertFalse(bodies[2].getBoolean("force"))
    }

    @Test
    fun publishesBinaryAttachmentByShaAndPreservesItsLiteralName() {
        val store = client()
        assertEquals(binarySha, store.write(attachment, binary))
        store.finish()
        assertEquals("base64", bodies.first().getString("encoding"))
        assertEquals("AP+AIAcB", bodies.first().getString("content"))
        val entry = bodies[1].getJSONArray("tree").getJSONObject(0)
        assertEquals(attachment, entry.getString("path"))
        assertEquals(binarySha, entry.getString("sha"))
        assertFalse(entry.has("content"))
        tree = listing(file(attachment, binarySha, 6))
        val nextSession = client()
        assertArrayEquals(binary, nextSession.read(attachment)!!.bytes)
        nextSession.write(attachment, binary)
        nextSession.finish()
        assertEquals(1, calls.count { it == "POST /git/blobs" })
    }

    @Test
    fun refusesOversizedAttachmentBeforeRequestingBlob() {
        tree = listing(file(attachment, binarySha, GitHubClient.MAX_BLOB_BYTES + 1L))
        assertThrows(IOException::class.java) { client().read(attachment) }
        assertFalse(calls.any { "/git/blobs" in it })
    }

    @Test
    fun refRejectionIsAConflictWithoutRetryOrForce() {
        for (code in listOf(409, 422)) {
            refCode = code
            val store = client()
            store.write(labels, "[]".toByteArray())
            assertThrows(SyncConflict::class.java) { store.finish() }
            assertFalse(bodies.last().getBoolean("force"))
        }
        assertEquals(2, calls.count { it.startsWith("PATCH ") })
    }
}
