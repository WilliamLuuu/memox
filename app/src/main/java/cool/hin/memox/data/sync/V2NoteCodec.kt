package cool.hin.memox.data.sync

import cool.hin.memox.data.dao.BaseNoteDao.Companion.MAX_BODY_CHAR_LENGTH
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.ContentFormat
import cool.hin.memox.data.model.Converters
import cool.hin.memox.data.model.Folder
import cool.hin.memox.data.model.NoteProtection
import cool.hin.memox.data.model.ProtectedPayload
import org.json.JSONArray
import org.json.JSONObject

internal object V2NoteCodec {
    fun encode(note: BaseNote, versionedFiles: Boolean = true): ByteArray {
        require(note.protection.isEncrypted == (note.payload != null)) { "Invalid local protection envelope" }
        require(!note.protection.isEncrypted || note.locked && note.body.isEmpty() && note.items.isEmpty()) {
            "Cannot sync unsealed content"
        }
        val json = JSONObject()
        json.put("schema", 2)
        json.put("uuid", note.uuid)
        json.put("version", note.version)
        json.put("contentFormat", note.contentFormat.name)
        json.put("protection", note.protection.name)
        note.payload?.let {
            json.put("payload", JSONObject(it.toJson()))
            if (versionedFiles && it.attachments.isNotEmpty()) json.put("sealedFiles", 1)
        }
        json.put("type", note.type.name)
        json.put("folder", note.folder.name)
        json.put("color", note.color)
        json.put("title", note.title)
        json.put("pinned", note.pinned)
        json.put("timestamp", note.timestamp)
        json.put("modifiedTimestamp", note.modifiedTimestamp)
        json.put("labels", Converters.labelsToJson(note.labels))
        json.put("folderId", note.folderId)
        json.put("body", note.body)
        json.put("spans", Converters.spansToJson(note.spans))
        json.put("items", Converters.itemsToJson(note.items))
        json.put("images", Converters.filesToJson(note.images))
        json.put("files", Converters.filesToJson(note.files))
        json.put("audios", Converters.audiosToJson(note.audios))
        json.put("reminders", Converters.remindersToJson(note.reminders))
        json.put("isPinnedToStatus", note.isPinnedToStatus)
        json.put("locked", note.locked)
        return json.toString().toByteArray()
    }

    fun decode(bytes: ByteArray, uuid: String, legacySealed: MutableSet<String>? = null): BaseNote {
        val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        require(json.optInt("schema", 2) == 2 && json.optString("uuid", uuid) == uuid) {
            "Invalid note schema or identity"
        }
        val locked = json.optBoolean("locked", false)
        val protection =
            json.optString("protection", "")
                .takeIf { it.isNotEmpty() }
                ?.let { NoteProtection.valueOf(it) }
                ?: if (locked) NoteProtection.LEGACY_LOCK else NoteProtection.NONE
        val payload = json.optJSONObject("payload")?.let { ProtectedPayload.fromJson(it.toString()) }
        require(protection.isEncrypted == (payload != null)) { "Invalid note protection envelope" }
        if (payload != null && payload.attachments.isNotEmpty()) {
            if (!json.has("sealedFiles")) legacySealed?.add(uuid)
            else require(json.getInt("sealedFiles") == 1) { "Unknown encrypted attachment layout" }
        }
        val body = json.optString("body", "")
        require(body.length <= MAX_BODY_CHAR_LENGTH) { "Remote note exceeds the editor limit" }
        require(!protection.isEncrypted || locked && body.isEmpty()) { "Invalid encrypted note" }
        return BaseNote(
            id = 0,
            type = cool.hin.memox.data.model.Type.valueOfOrDefault(json.getString("type")),
            folder = Folder.valueOf(json.getString("folder")),
            color = json.optString("color", BaseNote.COLOR_DEFAULT),
            title = json.optString("title", ""),
            pinned = json.optBoolean("pinned", false),
            timestamp = json.getLong("timestamp"),
            modifiedTimestamp = json.optLong("modifiedTimestamp", json.getLong("timestamp")),
            labels = Converters.jsonToLabels(JSONArray(json.optString("labels", "[]"))),
            body = body,
            spans = Converters.jsonToSpans(json.optString("spans", "[]")),
            items = Converters.jsonToItems(JSONArray(json.optString("items", "[]"))),
            images = Converters.jsonToFiles(JSONArray(json.optString("images", "[]"))),
            files = Converters.jsonToFiles(JSONArray(json.optString("files", "[]"))),
            audios = Converters.jsonToAudios(JSONArray(json.optString("audios", "[]"))),
            reminders = Converters.jsonToReminders(JSONArray(json.optString("reminders", "[]"))),
            isPinnedToStatus = json.optBoolean("isPinnedToStatus", false),
            locked = locked,
            folderId = json.optString("folderId", ""),
            uuid = uuid,
            version = json.optLong("version", 0),
            contentFormat =
                runCatching { ContentFormat.valueOf(json.optString("contentFormat", "RICH_TEXT")) }
                    .getOrDefault(ContentFormat.RICH_TEXT),
            protection = protection,
            payload = payload,
        )
    }
}
