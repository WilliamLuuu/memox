package cool.hin.memox.data.sync.github

import cool.hin.memox.data.sync.RemoteData
import cool.hin.memox.data.sync.RemoteFile
import cool.hin.memox.data.sync.SyncConflict
import cool.hin.memox.data.sync.SyncStore
import cool.hin.memox.data.sync.isNoteUuid
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.ByteString.Companion.toByteString

/** A single sync against a pinned branch tip. Only finish() moves the branch. */
internal class GitHubClient(
    private val repository: String,
    private val branch: String,
    private val token: String,
    httpClient: OkHttpClient = sharedClient,
    events: EventListener = EventListener.NONE,
) : SyncStore {
    companion object {
        private const val ROOT = "memoX/v2"
        private const val NOTES = "$ROOT/notes"
        private const val ATTACHMENTS = "$ROOT/attachments"
        private val directories = setOf(
            ROOT, NOTES, "$ATTACHMENTS/images", "$ATTACHMENTS/files", "$ATTACHMENTS/audios",
        )
        const val MAX_BLOB_BYTES = 16 * 1024 * 1024
        const val HISTORY_PAGE_SIZE = 30
        private const val MAX_JSON = 8 * 1024 * 1024
        private const val INLINE_BUDGET = 2 * 1024 * 1024
        private val jsonType = "application/json".toMediaType()
        private val shaPattern = Regex("[0-9a-f]{40}")
        private val repositoryPattern =
            Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,37}[a-zA-Z0-9])?/[a-zA-Z0-9_.-]{1,100}")
        private val sharedClient by lazy {
            OkHttpClient.Builder()
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }

        fun isValidRepository(repository: String): Boolean =
            repositoryPattern.matches(repository) &&
                !repository.endsWith("/.") && !repository.endsWith("/..") &&
                !repository.endsWith(".git", ignoreCase = true)

        fun isValidBranch(branch: String): Boolean =
            branch != "@" && !branch.startsWith('-') && !branch.endsWith('.') &&
                ".." !in branch && "@{" !in branch &&
                branch.none { it.isISOControl() || it in " ~^:?*[\\" } &&
                branch.split('/').all { it.isNotEmpty() && !it.startsWith('.') && !it.endsWith(".lock") } &&
                Charsets.UTF_8.newEncoder().canEncode(branch)

        private fun blobSha(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-1")
            digest.update("blob ${bytes.size}\u0000".toByteArray())
            return digest.digest(bytes).toByteString().hex()
        }
    }

    private data class Head(val commit: String, val tree: String)
    private data class Blob(val sha: String, val size: Long, val inline: String? = null)

    private val http = httpClient.newBuilder()
        .apply { if (events !== EventListener.NONE) eventListener(events) }
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val base: HttpUrl by lazy {
        if (!isValidRepository(repository) || !isValidBranch(branch)) {
            throw IOException("Invalid GitHub repository or branch")
        }
        if (token.isEmpty() || token.any { it !in '!'..'~' }) {
            throw IOException("Invalid GitHub access token")
        }
        "https://api.github.com/repos/$repository".toHttpUrl()
    }

    private fun endpoint(path: String) = base.newBuilder().addPathSegments(path)

    private fun privateRepository(): Long {
        val repo = json(base)
        if (repo["private"] != JsonPrimitive(true) ||
            ("visibility" in repo && repo["visibility"] != JsonPrimitive("private")) ||
            !repo.string("full_name").equals(repository, ignoreCase = true)
        ) {
            throw IOException("GitHub sync requires a private repository")
        }
        val id = repo["id"] as? JsonPrimitive ?: malformed()
        return id.longOrNull?.takeIf { !id.isString && it > 0 } ?: malformed()
    }

    private val repositoryId by lazy { privateRepository() }

    private fun verifyRepository() {
        if (repositoryId != privateRepository()) throw IOException("GitHub repository changed")
    }

    private fun readHead(): Head {
        val tip = json(endpoint("branches").addPathSegment(branch).build())
        if (tip.string("name") != branch) malformed()
        val commit = tip["commit"].obj()
        return Head(commit.sha(), commit["commit"].obj()["tree"].obj().sha())
    }

    private val head by lazy {
        repositoryId
        readHead()
    }

    private val snapshot by lazy { loadTree(head.tree) }
    private val changes = mutableMapOf<String, Blob?>() // null is a staged deletion
    private var inlineBytes = 0L
    private var published = false

    override fun testConnection() {
        head
    }

    class Revision(val sha: String, val date: String, val open: () -> Snapshot?)

    class Snapshot(
        val bytes: ByteArray,
        val verify: () -> Unit,
        val attachment: (folder: String, name: String) -> ByteArray,
    )

    /** Only the path-filtered history of this branch can grant access to a historical tree. */
    fun history(uuid: String, page: Int): List<Revision> {
        require(isNoteUuid(uuid) && page > 0)
        val path = "$NOTES/$uuid.json"
        val tip = head.commit
        if (page > 1) verifyRepository()
        val url = endpoint("commits")
            .addQueryParameter("sha", tip)
            .addQueryParameter("path", path)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", HISTORY_PAGE_SIZE.toString())
            .build()
        val entries = jsonElement(url) as? JsonArray ?: malformed()
        if (entries.size > HISTORY_PAGE_SIZE) malformed()
        return entries.map { entry ->
            val row = entry.obj()
            val commit = row["commit"].obj()
            val tree = commit["tree"].obj().sha()
            val date = commit["committer"].obj().string("date")
            Revision(row.sha(), date) {
                verifyRepository()
                val files = loadTree(tree)
                files[path]?.let { note ->
                    Snapshot(readBlob(note).bytes, ::verifyRepository) { folder, name ->
                        val directory = "$ATTACHMENTS/$folder"
                        if (directory !in directories || '/' in name || !safeName(name) || name.endsWith(".enc")) {
                            throw IOException("Invalid GitHub attachment")
                        }
                        val blob = files["$directory/$name"] ?: throw IOException("Missing GitHub attachment")
                        readBlob(blob).bytes
                    }
                }
            }
        }
    }

    private fun safeName(name: String) =
        name.isNotBlank() && name != "." && name != ".." && !name.equals(".git", ignoreCase = true) &&
            name.none { it == '\\' || it.isISOControl() } &&
            (name.none { it.isSurrogate() } || Charsets.UTF_8.newEncoder().canEncode(name))

    private fun managedFile(path: String): Boolean {
        val directory = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        return when (directory) {
            ROOT -> name == "labels.json" || name == "sync_meta.json"
            NOTES -> name.length > 5 && name.endsWith(".json")
            else -> directory in directories
        }
    }

    private fun loadTree(root: String): Map<String, Blob> {
        val url = endpoint("git/trees/$root").addQueryParameter("recursive", "1").build()
        val result = json(url)
        if (result.sha() != root || result["truncated"] != JsonPrimitive(false)) {
            throw IOException("Incomplete GitHub tree. Use a smaller dedicated repository.")
        }
        val files = mutableMapOf<String, Blob>()
        val entries = result["tree"] as? JsonArray ?: malformed()
        for (item in entries) {
            val entry = item.obj()
            val path = entry.string("path")
            val type = entry.string("type")
            if (path.isEmpty()) malformed()
            if (path == "memoX" || path == ATTACHMENTS || path in directories) {
                if (type != "tree") malformed()
                continue
            }
            if (!path.startsWith("$ROOT/")) continue
            if (!path.split('/').all(::safeName)) malformed()
            if (!managedFile(path)) continue
            val mode = entry.string("mode")
            if (type != "blob" || (mode != "100644" && mode != "100755")) malformed()
            val size = entry["size"] as? JsonPrimitive ?: malformed()
            val length = size.longOrNull ?: malformed()
            if (size.isString || length < 0 || files.put(path, Blob(entry.sha(), length)) != null) {
                malformed()
            }
        }
        return files
    }

    @Synchronized
    override fun list(path: String): List<RemoteFile> {
        if (path !in directories) throw IOException("Invalid GitHub sync directory")
        val result = mutableListOf<RemoteFile>()
        for ((file, original) in snapshot) {
            if (file.substringBeforeLast('/') == path && file !in changes) {
                result.add(RemoteFile(file.substringAfterLast('/'), original.size, original.sha))
            }
        }
        for ((file, blob) in changes) {
            if (blob != null && file.substringBeforeLast('/') == path) {
                result.add(RemoteFile(file.substringAfterLast('/'), blob.size, blob.sha))
            }
        }
        return result
    }

    @Synchronized
    private fun current(path: String): Blob? {
        if (!managedFile(path) || !safeName(path.substringAfterLast('/'))) {
            throw IOException("Invalid GitHub sync path")
        }
        return if (path in changes) changes[path] else snapshot[path]
    }

    override fun read(path: String): RemoteData? = current(path)?.let(::readBlob)

    private fun readBlob(blob: Blob): RemoteData {
        if (blob.size > MAX_BLOB_BYTES) throw IOException("GitHub sync file exceeds 16 MiB")
        if (blob.inline != null) return RemoteData(blob.inline.toByteArray(), blob.sha)
        val data = request(
            endpoint("git/blobs/${blob.sha}").build(),
            rawSize = blob.size,
        )
        if (data.size.toLong() != blob.size || blobSha(data) != blob.sha) {
            throw IOException("Incomplete or corrupt GitHub blob")
        }
        return RemoteData(data, blob.sha)
    }

    @Synchronized
    override fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): String {
        if (published) throw IOException("GitHub sync session already finished")
        val previous = current(path)
        if ((createOnly && previous != null) || (ifMatch != null && previous?.sha != ifMatch)) {
            throw SyncConflict()
        }
        if (bytes.size > MAX_BLOB_BYTES) throw IOException("GitHub sync file exceeds 16 MiB")
        val sha = blobSha(bytes)
        if (sha == previous?.sha) return sha
        val original = snapshot[path]
        if (original?.sha == sha) {
            stage(path, original)
            return sha
        }
        // Attachments are immutable Git objects once uploaded. Keep only their IDs in memory.
        val inline = if (!path.startsWith("$ATTACHMENTS/") && bytes.size <= 256 * 1024 &&
            inlineBytes + bytes.size <= INLINE_BUDGET
        ) {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } else {
            verifyRepository()
            if (json(endpoint("git/blobs").build(), BlobBody(bytes)).sha() != sha) malformed()
            null
        }
        stage(path, Blob(sha, bytes.size.toLong(), inline))
        return sha
    }

    @Synchronized
    override fun delete(path: String, ifMatch: String?) {
        if (published) throw IOException("GitHub sync session already finished")
        val previous = current(path) ?: return
        if (ifMatch != null && previous.sha != ifMatch) throw SyncConflict()
        stage(path, null)
    }

    private fun stage(path: String, next: Blob?) {
        val previous = changes[path]
        if (previous?.inline != null) inlineBytes -= previous.size
        if (next?.inline != null) inlineBytes += next.size
        if (next == snapshot[path]) changes.remove(path) else changes[path] = next
    }

    @Synchronized
    override fun finish() {
        if (published || changes.isEmpty()) return
        val tree = buildJsonObject {
            put("base_tree", head.tree)
            put("tree", buildJsonArray {
                for ((path, blob) in changes) {
                    add(buildJsonObject {
                        put("path", path)
                        put("mode", "100644")
                        put("type", "blob")
                        when {
                            blob == null -> put("sha", JsonNull)
                            blob.inline != null -> put("content", blob.inline)
                            else -> put("sha", blob.sha)
                        }
                    })
                }
            })
        }
        val payload = tree.body()
        verifyRepository()
        val treeSha = json(endpoint("git/trees").build(), payload).sha()
        if (treeSha != head.tree) {
            val commit = buildJsonObject {
                put("message", "Sync memoX")
                put("tree", treeSha)
                put("parents", JsonArray(listOf(JsonPrimitive(head.commit))))
            }
            val commitSha = json(endpoint("git/commits").build(), commit.body()).sha()
            val update = buildJsonObject {
                put("sha", commitSha)
                put("force", false)
            }
            val ref = endpoint("git/refs/heads").addPathSegment(branch).build()
            // A rewind to an ancestor could otherwise pass GitHub's fast-forward check.
            verifyRepository()
            if (readHead() != head) throw SyncConflict()
            val result = json(ref, update.body(), patch = true)
            if (result.string("ref") != "refs/heads/$branch" || result["object"].obj().sha() != commitSha) {
                throw SyncConflict()
            }
        }
        published = true
    }

    private fun JsonObject.body(): RequestBody {
        val bytes = toString().toByteArray()
        if (bytes.size > MAX_JSON) throw IOException("GitHub sync tree exceeds 8 MiB")
        return bytes.toRequestBody(jsonType)
    }

    // Each non-final chunk is a multiple of three so base64 padding appears only at the end.
    private class BlobBody(private val data: ByteArray) : RequestBody() {
        private val prefix = "{\"encoding\":\"base64\",\"content\":\""
        override fun contentType() = jsonType
        override fun contentLength() = prefix.length + 4L * ((data.size + 2) / 3) + 2

        override fun writeTo(sink: BufferedSink) {
            sink.writeUtf8(prefix)
            val chunk = 3 * 8192
            for (start in data.indices step chunk) {
                sink.writeUtf8(data.toByteString(start, minOf(chunk, data.size - start)).base64())
            }
            sink.writeUtf8("\"}")
        }
    }

    private fun request(
        url: HttpUrl,
        body: RequestBody? = null,
        patch: Boolean = false,
        rawSize: Long? = null,
    ): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-store")
            .header("Authorization", "Bearer $token")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("Accept", if (rawSize == null) "application/vnd.github+json" else "application/vnd.github.raw+json")
            .apply {
                if (body != null) {
                    if (patch) patch(body) else post(body)
                }
            }
            .build()
        val response = try {
            http.newCall(request).execute()
        } catch (_: IOException) {
            throw IOException("GitHub network request failed")
        }
        response.use {
            if (patch && (response.code == 409 || response.code == 412 || response.code == 422)) {
                throw SyncConflict()
            }
            if (response.code != (if (body == null || patch) 200 else 201)) {
                // Never propagate the server's response, which can echo private request data.
                throw IOException("GitHub HTTP ${response.code}")
            }
            val source = response.body?.source() ?: malformed()
            if (source.request((rawSize ?: MAX_JSON.toLong()) + 1)) malformed()
            return source.readByteArray()
        }
    }

    private fun json(url: HttpUrl, body: RequestBody? = null, patch: Boolean = false): JsonObject =
        jsonElement(url, body, patch).obj()

    private fun jsonElement(url: HttpUrl, body: RequestBody? = null, patch: Boolean = false): JsonElement {
        val bytes = request(url, body, patch)
        return try {
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: SerializationException) {
            malformed()
        }
    }

    private fun JsonElement?.obj() = this as? JsonObject ?: malformed()

    private fun JsonObject.string(key: String): String {
        val value = this[key] as? JsonPrimitive ?: malformed()
        return if (value.isString) value.content else malformed()
    }

    private fun JsonObject.sha() = string("sha").takeIf(shaPattern::matches) ?: malformed()

    private fun malformed(): Nothing = throw IOException("Invalid GitHub response")
}
