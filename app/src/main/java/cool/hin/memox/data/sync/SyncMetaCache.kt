package cool.hin.memox.data.sync

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Disposable proof that a particular remote revision matched local state. Never contains bodies. */
internal class SyncMetaCache(directory: File, target: String) {
    private val file = File(directory, "v2-sync-index.json").toOkioPath()
    private val scope = fingerprint(target)
    private val previous = load()
    private val next = JSONObject()
    private var dirty = false

    private fun load(): JSONObject {
        try {
            val root = JSONObject(FileSystem.SYSTEM.read(file) { readUtf8() })
            if (root.optString("scope") == scope) return root.getJSONObject("entries")
        } catch (_: IOException) {
            // A first sync, cache eviction or interrupted write requires a fresh comparison.
        } catch (_: JSONException) {
            // The index is never authoritative.
        }
        return JSONObject()
    }

    fun previousStamp(name: String): String? = previous.optJSONArray(name)?.optString(2)?.ifEmpty { null }

    fun unchanged(file: RemoteFile): Boolean {
        val old = previous.optJSONArray(file.name) ?: return false
        return !file.etag.isNullOrBlank() && file.size >= 0 && old.optString(0) == file.etag &&
            old.optLong(1, -1) == file.size
    }

    fun matches(file: RemoteFile, stamp: String): Boolean {
        if (!unchanged(file) || previousStamp(file.name) != stamp) return false
        next.put(file.name, previous.getJSONArray(file.name))
        return true
    }

    fun record(name: String, tag: String?, size: Long, stamp: String) {
        // Even without a validator the previous digest can distinguish concurrent edits after a GET.
        if (matches(RemoteFile(name, size, tag), stamp)) return
        dirty = true
        next.put(name, JSONArray().put(tag.orEmpty()).put(size).put(stamp))
    }

    fun retain(name: String) {
        previous.optJSONArray(name)?.let { next.put(name, it) }
    }

    /** Publish only after the entire sync succeeded. Rebuilding also prunes deleted UUIDs. */
    fun save() {
        if (!dirty && next.length() == previous.length()) return
        val temp = file.parent!! / "${file.name}.tmp"
        try {
            FileSystem.SYSTEM.write(temp) {
                writeUtf8(JSONObject().put("scope", scope).put("entries", next).toString())
            }
            FileSystem.SYSTEM.atomicMove(temp, file)
        } catch (_: IOException) {
            // Keep the last complete index. The next single writer truncates any partial temp file.
        }
    }
}

internal fun fingerprint(value: String) = fingerprint(value.toByteArray())

internal fun fingerprint(value: ByteArray): String =
    android.util.Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(value),
        android.util.Base64.NO_WRAP,
    )
