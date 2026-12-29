package cool.hin.memox.data.sync

import android.content.Context
import cool.hin.memox.data.dao.LabelDao
import cool.hin.memox.data.model.Label
import cool.hin.memox.data.model.NoteTombstone
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import org.json.JSONArray
import org.json.JSONObject

internal const val V2_ROOT = "memoX/v2"

/** A listed object disappearing or changing during a read invalidates the snapshot. */
internal fun SyncStore.readListed(directory: String, file: RemoteFile): RemoteData {
    val data = read("$directory/${file.name}") ?: throw SyncConflict()
    if (file.etag != null && data.etag != null && file.etag != data.etag) throw SyncConflict()
    if (file.size >= 0 && data.bytes.size.toLong() != file.size) throw SyncConflict()
    return data
}

/** A metadata file is compared by value. JSON field order and lastSyncTime do not cause writes. */
internal class SyncDocument<T>(
    private val name: String,
    private val store: SyncStore,
    private val cache: SyncMetaCache,
    listing: Map<String, RemoteFile>,
    local: T,
    empty: T,
    decode: (JSONObject) -> T,
    private val encode: (T) -> JSONObject,
) {
    private val file = listing[name]
    private var tag = file?.etag
    val remote: T = when {
        file == null -> empty
        cache.matches(file, stamp(local)) -> local
        else -> {
            val data = store.readListed(V2_ROOT, file)
            tag = data.etag ?: tag
            decode(JSONObject(data.bytes.decodeToString(throwOnInvalidSequence = true)))
        }
    }
    val exists: Boolean get() = file != null

    private fun stamp(value: T) = fingerprint(encode(value).toString())

    fun publish(value: T) {
        if (value == remote) {
            if (file != null) cache.record(name, tag, file.size, stamp(value))
            return
        }
        val json = encode(value)
        val hash = fingerprint(json.toString())
        if (name == "sync_meta.json") json.put("lastSyncTime", System.currentTimeMillis())
        val bytes = json.toString().toByteArray()
        val written = store.write("$V2_ROOT/$name", bytes, tag, createOnly = file == null)
        cache.record(name, written, bytes.size.toLong(), hash)
    }
}

internal data class Deletion(val deletedAt: Long, val version: Long)

internal fun Map<String, NoteTombstone>.deletions(): Map<String, Deletion> =
    mapValues { (_, item) -> Deletion(item.deletedAt, item.version) }

internal fun decodeDeletions(json: JSONObject): Map<String, Deletion> {
    require(json.getInt("schema") == 2) { "Unsupported deletion metadata" }
    val array = json.getJSONArray("tombstones")
    val result = mutableMapOf<String, Deletion>()
    for (i in 0 until array.length()) {
        val item = array.getJSONObject(i)
        val uuid = item.getString("uuid")
        require(isNoteUuid(uuid)) { "Invalid deletion identity" }
        val stamp = Deletion(item.getLong("deletedAt"), item.optLong("version", 0))
        if ((result[uuid]?.deletedAt ?: -1) < stamp.deletedAt) result[uuid] = stamp
    }
    return result
}

internal fun encodeDeletions(deletions: Map<String, Deletion>): JSONObject {
    val array = JSONArray()
    for ((uuid, stamp) in deletions.toSortedMap()) {
        array.put(JSONObject().put("uuid", uuid).put("deletedAt", stamp.deletedAt).put("version", stamp.version))
    }
    return JSONObject().put("schema", 2).put("tombstones", array)
}

internal data class SyncLabels(val labels: Set<String>, val hidden: Set<String>) {
    fun encode() = JSONObject().put("labels", JSONArray(labels.sorted())).put("hiddenLabels", JSONArray(hidden.sorted()))

    companion object {
        fun decode(json: JSONObject): SyncLabels {
            fun strings(array: JSONArray): Set<String> = (0 until array.length()).mapTo(linkedSetOf()) { array.getString(it) }
            return SyncLabels(strings(json.getJSONArray("labels")), strings(json.optJSONArray("hiddenLabels") ?: JSONArray()))
        }
    }
}

private fun Set<String>.applyHiddenChanges(before: Set<String>, after: Set<String>): Set<String> =
    if (before == after) this else (this + (after - before)) - (before - after)

/** Hidden labels use a per-target three-way merge so that an explicit unhide can propagate. */
internal class LabelMerge(
    context: Context,
    target: String,
    private val dao: LabelDao,
    private val mode: SyncMode,
    private val document: SyncDocument<SyncLabels>,
    private val local: SyncLabels,
) {
    private val preferences = MemoXPreferences.getInstance(context)
    private val bases = context.getSharedPreferences("v2-hidden-labels", Context.MODE_PRIVATE)
    private val key = fingerprint(target)
    private val base = bases.getStringSet(key, emptySet()).orEmpty()
    private val merged = when {
        !document.exists -> local
        mode == SyncMode.DOWNLOAD -> document.remote
        else -> {
            val remote = document.remote
            val hidden = remote.hidden.applyHiddenChanges(base, local.hidden)
            SyncLabels(local.labels + remote.labels, hidden)
        }
    }

    val changed get() = (mode != SyncMode.DOWNLOAD && merged != document.remote) ||
        (mode != SyncMode.UPLOAD && merged != local)

    fun publish() {
        if (mode != SyncMode.DOWNLOAD) document.publish(merged)
    }

    suspend fun apply() {
        if (mode == SyncMode.DOWNLOAD && !document.exists) return
        if (mode != SyncMode.UPLOAD) {
            if (mode == SyncMode.DOWNLOAD) {
                dao.deleteAll()
                dao.insert(merged.labels.toList().asReversed().mapIndexed { i, value -> Label(value, i) })
            } else if (merged.labels != local.labels) {
                val start = (dao.getMaxOrder() ?: -1) + 1
                dao.insert((merged.labels - local.labels).mapIndexed { i, value -> Label(value, start + i) })
            }
            if (merged.hidden != local.hidden) {
                // Replay edits made during I/O. Only the published set is the next common base.
                preferences.labelsHidden.update { current -> merged.hidden.applyHiddenChanges(local.hidden, current) }
            }
        }
        if (base != merged.hidden && (mode != SyncMode.UPLOAD || merged.hidden == local.hidden)) {
            bases.edit().putStringSet(key, merged.hidden).apply()
        }
    }
}
