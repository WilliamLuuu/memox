package cool.hin.memox.data.sync.github

import android.content.ContextWrapper
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import cool.hin.memox.R
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.ContentFormat
import cool.hin.memox.data.model.Folder
import cool.hin.memox.data.model.Label
import cool.hin.memox.data.model.NoteProtection
import cool.hin.memox.data.model.newNoteUuid
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.data.sync.V2NoteCodec
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.data.sync.isNoteUuid
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.utils.getCurrentAudioDirectory
import cool.hin.memox.utils.getCurrentFilesDirectory
import cool.hin.memox.utils.getCurrentImagesDirectory
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One browser session. Revisions and restore actions stay bound to its original target. */
internal class GitHubHistory(
    private val context: ContextWrapper,
    private val currentDatabase: () -> MemoXDatabase = { MemoXDatabase.getDatabase(context, observePreferences = false).value },
    private val credential: () -> String = { MemoXPreferences.getInstance(context).githubToken.getFreshValue() },
    client: (String, String, String) -> GitHubClient = { repo, branch, token -> GitHubClient(repo, branch, token) },
) {
    class TargetChanged : IOException()
    class Protected : IOException()
    class Note(val uuid: String, val title: String, val deleted: Boolean, val locked: Boolean, val time: Long)
    class Version(val sha: String, val date: String, val preview: suspend () -> Preview?)
    class Preview(
        val title: String,
        val body: String,
        val markdown: Boolean,
        val attachments: Int,
        val restore: suspend () -> Unit,
    )

    private val prefs = MemoXPreferences.getInstance(context)
    private val db = currentDatabase()
    private val publicStorage = prefs.dataInPublicFolder.value
    // The preference may have changed before Room's replacement instance is posted.
    private val matchesStorage = db.openHelper.databaseName?.let { name ->
        context.getDatabasePath(name) == MemoXDatabase.getCurrentDatabaseFile(context)
    } ?: true
    private val repo = prefs.githubRepository.getFreshValue()
    private val branch = prefs.githubBranch.getFreshValue()
    private val token = credential()
    private val github by lazy { client(repo, branch, token) }

    fun checkTarget() {
        if (!matchesStorage || currentDatabase() !== db || prefs.dataInPublicFolder.getFreshValue() != publicStorage ||
            prefs.syncProvider.getFreshValue() != PROVIDER_GITHUB || !prefs.githubSyncEnabled.getFreshValue() ||
            prefs.githubRepository.getFreshValue() != repo || prefs.githubBranch.getFreshValue() != branch ||
            token.isBlank() || credential() != token
        ) throw TargetChanged()
    }

    /** Project only the picker fields. Large bodies and protected metadata stay in Room. */
    suspend fun notes(): List<Note> = withContext(Dispatchers.IO) {
        checkTarget()
        val sql = """
            SELECT uuid, CASE WHEN guarded THEN '' ELSE caption END, deleted, guarded, modified FROM (
              SELECT n.uuid, substr(CASE WHEN n.title = '' THEN n.body ELSE n.title END, 1, 160) AS caption,
                n.folder = 'DELETED' AS deleted, n.modifiedTimestamp AS modified,
                n.locked OR n.protection != 'NONE' OR n.payload IS NOT NULL OR coalesce(t.protectedContent, 0) AS guarded
              FROM BaseNote n LEFT JOIN NoteTombstone t ON n.uuid = t.uuid
              UNION ALL
              SELECT uuid, '', 1, deletedAt, protectedContent FROM NoteTombstone t
              WHERE NOT EXISTS (SELECT 1 FROM BaseNote n WHERE n.uuid = t.uuid)
            ) ORDER BY modified DESC
        """.trimIndent()
        db.openHelper.readableDatabase.query(sql).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val uuid = rows.getString(0)
                    if (isNoteUuid(uuid)) add(Note(uuid, rows.getString(1), rows.getInt(2) != 0, rows.getInt(3) != 0, rows.getLong(4)))
                }
                checkTarget()
            }
        }
    }

    private fun BaseNote.guarded() = locked || protection != NoteProtection.NONE || payload != null

    // An older plaintext revision of a note locked today must not bypass the lock.
    private suspend fun checkSource(uuid: String) {
        currentCoroutineContext().ensureActive()
        checkTarget()
        val local = db.getBaseNoteDao().getByUuid(uuid)
        val removed = db.getTombstoneDao().get(uuid)
        if (local == null && removed == null) throw IOException("Note no longer available")
        if (local?.guarded() == true || removed?.protectedContent == true) throw Protected()
    }

    /** The initial emission also covers changes between reading the revision and showing it. */
    suspend fun observeSource(uuid: String) = withContext(Dispatchers.IO) {
        db.invalidationTrackerFlow("BaseNote", "NoteTombstone").collect { checkSource(uuid) }
    }

    suspend fun versions(uuid: String, page: Int): List<Version> = withContext(Dispatchers.IO) {
        checkSource(uuid)
        val revisions = github.history(uuid, page)
        checkTarget()
        revisions.map { revision -> Version(revision.sha, revision.date) { preview(uuid, revision) } }
    }

    private suspend fun preview(uuid: String, revision: GitHubClient.Revision): Preview? = withContext(Dispatchers.IO) {
        checkSource(uuid)
        val snapshot = revision.open()
        checkSource(uuid)
        if (snapshot == null) return@withContext null // This commit removed the note.
        // Reject even an incomplete envelope before attempting to decode private fields.
        val json = JSONObject(snapshot.bytes.decodeToString(throwOnInvalidSequence = true))
        if (json.optBoolean("locked") || json.optString("protection", "NONE") != "NONE" || !json.isNull("payload")) {
            throw Protected()
        }
        val note = V2NoteCodec.decode(snapshot.bytes, uuid)
        if (note.guarded()) throw Protected()
        val text = if (note.items.isEmpty()) note.body else buildString {
            append(note.body)
            for (item in note.items) {
                if (isNotEmpty()) append('\n')
                if (item.isChild) append("    ")
                append(if (item.checked) "[x] " else "[ ] ").append(item.body)
            }
        }
        val verify = snapshot.verify
        val attachment = snapshot.attachment
        Preview(note.title, text, note.contentFormat == ContentFormat.MARKDOWN,
            note.images.size + note.files.size + note.audios.size) {
            // Storage migration moves both the database and any files already downloaded.
            V2SyncService.withWriter {
                if (!db.isOpen) throw TargetChanged()
                checkSource(uuid)
                verify()
                restore(note, attachment)
            }
        }
    }

    private suspend fun restore(note: BaseNote, attachment: (String, String) -> ByteArray) {
        // New, exclusively created files keep live edits and shared attachment names untouched.
        val created = mutableListOf<File>()
        var committed = false
        suspend fun download(folder: String, name: String, directory: File): String {
            currentCoroutineContext().ensureActive()
            checkTarget()
            val bytes = attachment(folder, name)
            currentCoroutineContext().ensureActive()
            checkTarget()
            val extension = name.substringAfterLast('.', "").takeIf { ext ->
                ext.length in 1..16 && ext.all { it.isLetterOrDigit() }
            } ?: "bin"
            val file = File.createTempFile("history-", ".$extension", directory)
            created.add(file)
            file.writeBytes(bytes)
            return file.name
        }
        try {
            val images = note.images.map { it.copy(localName = download("images", it.localName, context.getCurrentImagesDirectory())) }
            val files = note.files.map { it.copy(localName = download("files", it.localName, context.getCurrentFilesDirectory())) }
            val audios = note.audios.map { it.copy(name = download("audios", it.name, context.getCurrentAudioDirectory())) }
            if (!db.isOpen) throw TargetChanged()
            checkSource(note.uuid)
            val now = System.currentTimeMillis()
            val copy = note.copy(
                id = 0, uuid = newNoteUuid(), version = 1, timestamp = now, modifiedTimestamp = now,
                title = context.getString(R.string.history_copy_title, note.title).trim(),
                folder = Folder.NOTES, folderId = "", pinned = false, isPinnedToStatus = false,
                reminders = emptyList(), images = images, files = files, audios = audios,
            )
            // Cancellation between a successful Room commit and cleanup must not orphan the row.
            withContext(NonCancellable) {
                db.withTransaction {
                    checkSource(note.uuid)
                    if (copy.labels.isNotEmpty()) {
                        val labels = db.getLabelDao()
                        val first = (labels.getMaxOrder() ?: -1) + 1
                        labels.insert(copy.labels.mapIndexed { index, label -> Label(label, first + index) })
                    }
                    db.getBaseNoteDao().insert(copy)
                    checkTarget()
                }
                committed = true
            }
        } finally {
            if (!committed) created.forEach { it.delete() }
        }
        if (prefs.githubAutoSync.getFreshValue() && SyncRouter.autoSyncProvider(prefs) == PROVIDER_GITHUB) {
            try {
                checkTarget()
                SyncRouter.syncNow(context)
            } catch (_: TargetChanged) {
                // The copy is already local. Do not enqueue another provider.
            } catch (_: IllegalStateException) {
                // WorkManager is unavailable during startup. The next sync includes the copy.
            }
        }
    }
}
