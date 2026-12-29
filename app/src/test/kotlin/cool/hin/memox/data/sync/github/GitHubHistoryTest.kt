package cool.hin.memox.data.sync.github

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cool.hin.memox.R
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.ContentFormat
import cool.hin.memox.data.model.Folder
import cool.hin.memox.data.model.NoteTombstone
import cool.hin.memox.data.sync.V2NoteCodec
import cool.hin.memox.presentation.activity.main.fragment.settings.GitHubHistoryDialog
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.utils.getCurrentAudioDirectory
import cool.hin.memox.utils.getCurrentFilesDirectory
import cool.hin.memox.utils.getCurrentImagesDirectory
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class GitHubHistoryTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, MemoXDatabase::class.java).allowMainThreadQueries().build()
    private val notes = db.getBaseNoteDao()
    private var activeDb = db
    private val prefs = MemoXPreferences.getInstance(app)
    private val uuid = "ebe80286-45a8-48bb-988c-12089674ed55"
    private val tip = "a".repeat(40)
    private val old = "b".repeat(40)
    private val tree = "c".repeat(40)
    private val notePath = "memoX/v2/notes/$uuid.json"
    private val data = JSONObject(
        """{"schema":2,"uuid":"$uuid","type":"NOTE","folder":"DELETED","title":"Journal","timestamp":1,
        "version":77,"body":"# Original","contentFormat":"MARKDOWN","pinned":true,"isPinnedToStatus":true,
        "images":[{"localName":"photo.jpg","mimeType":"image/jpeg"}],
        "files":[{"localName":"before.pdf","originalName":"资料.pdf","mimeType":"application/pdf"}],
        "audios":[{"name":"voice.m4a","timestamp":4}]}"""
    )
    private val calls = mutableListOf<HttpUrl>()
    private var credential = "history-fixture"
    private var privateRepo = true
    private var deleted = false
    private var corrupt = false
    private var commit = old
    private var code = 200
    private var onFile: () -> Unit = {}
    private var starts = 0
    private val events = object : EventListener() {
        override fun callStart(call: Call) { starts++ }
    }

    private fun hash(value: String) = "blob ${value.toByteArray().size}\u0000$value".encodeUtf8().sha1().hex()
    private fun entry(path: String, value: String) =
        """{"path":"$path","type":"blob","mode":"100644","sha":"${hash(value)}","size":${value.toByteArray().size}}"""

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val url = request.url
        calls.add(url)
        assertEquals("GET", request.method)
        assertEquals("https", url.scheme)
        assertEquals("api.github.com", url.host)
        val json = data.toString()
        val body = when (val path = url.encodedPath.removePrefix("/repos/me/notes")) {
            "" -> """{"id":41,"full_name":"me/notes","private":$privateRepo}"""
            "/branches/work%2Fnotes" -> """{"name":"work/notes","commit":{"sha":"$tip","commit":{"tree":{"sha":"$tip"}}}}"""
            "/commits" -> {
                assertEquals(tip, url.queryParameter("sha"))
                assertEquals(notePath, url.queryParameter("path"))
                """[{"sha":"$commit","commit":{"tree":{"sha":"$tree"},"committer":{"date":"2026-03-04T12:00:00Z"}},
                "url":"https://untrusted.invalid/"}]"""
            }
            "/git/trees/$tree" -> {
                val entries = if (deleted) "" else listOf(
                    entry(notePath, json), entry("memoX/v2/attachments/files/before.pdf", "pdf"),
                    entry("memoX/v2/attachments/files/plain.enc", "pdf"),
                    entry("memoX/v2/attachments/images/photo.jpg", "photo"),
                    entry("memoX/v2/attachments/audios/voice.m4a", "audio"),
                ).joinToString(",")
                """{"sha":"$tree","truncated":false,"tree":[$entries]}"""
            }
            "/git/blobs/${hash(json)}" -> json
            "/git/blobs/${hash("photo")}" -> "photo"
            "/git/blobs/${hash("pdf")}" -> { onFile(); if (corrupt) "bad" else "pdf" }
            "/git/blobs/${hash("audio")}" -> "audio"
            else -> error("Unexpected fixture route $path")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
            .header("Location", "https://untrusted.invalid/")
            .body((if (code == 200) body else "private error text").toResponseBody()).build()
    }.build()

    private fun client() = GitHubClient("me/notes", "work/notes", credential, http, events)
    private fun history() = GitHubHistory(app, { activeDb }, { credential }) { _, _, _ -> client() }
    private fun current() = V2NoteCodec.decode(data.toString().toByteArray(), uuid).copy(
        folder = Folder.NOTES, title = "Today", body = "Unsynced", version = 78,
    )

    @Before fun configure() {
        prefs.githubRepository.save("me/notes")
        prefs.githubBranch.save("work/notes")
        prefs.configureSync(MemoXPreferences.PROVIDER_GITHUB, enabled = true, autoSync = false)
    }

    @After fun close() {
        db.close()
        prefs.configureSync(MemoXPreferences.PROVIDER_GITHUB, enabled = false, autoSync = false)
        prefs.githubRepository.save("")
        prefs.githubBranch.save("main")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun historyIsPrivatePinnedAndRejectsUnsafeIdsAndShas() {
        val github = client()
        assertThrows(IllegalArgumentException::class.java) { github.history("../other", 1) }
        assertTrue(calls.isEmpty())
        privateRepo = false
        assertThrows(IOException::class.java) { github.history(uuid, 1) }
        assertEquals(1, calls.size)
        privateRepo = true
        commit = "../../other"
        assertThrows(IOException::class.java) { github.history(uuid, 1) }
        commit = old
        val version = github.history(uuid, 2).single()
        assertEquals("2", calls.last().queryParameter("page"))
        assertEquals(old, version.sha)
        privateRepo = false
        assertThrows(IOException::class.java) { version.open() }
        assertFalse(calls.any { "/git/trees/" in it.encodedPath })
        client().apply { privateRepo = true }.testConnection()
        assertEquals(calls.size, starts)
    }

    @Test fun redirectAndApiErrorCannotLeakResponseData() {
        for (status in listOf(302, 403, 404)) {
            code = status
            val failure = assertThrows(IOException::class.java) { client().history(uuid, 1) }
            assertFalse(failure.message.orEmpty().contains("private error"))
        }
        assertEquals(3, calls.size)
    }

    @Test fun restoresSeparateMarkdownAndHistoricalFilesWithoutChangingLiveEdit() = runBlocking {
        val id = notes.insert(current())
        val original = File(app.getCurrentFilesDirectory(), "before.pdf").apply { writeText("new") }
        val preview = history().versions(uuid, 1).single().preview()!!
        assertEquals("# Original", preview.body)
        assertEquals(1, calls.count { "/git/blobs/" in it.encodedPath })
        preview.restore()
        val copy = notes.getAllForSync().single { it.id != id }
        assertNotEquals(uuid, copy.uuid)
        assertEquals(1L, copy.version)
        assertEquals(Folder.NOTES, copy.folder)
        assertFalse(copy.pinned || copy.isPinnedToStatus)
        assertEquals(ContentFormat.MARKDOWN, copy.contentFormat)
        assertEquals("# Original", copy.body)
        assertEquals("Unsynced", notes.getByUuid(uuid)!!.body)
        assertEquals("new", original.readText())
        assertEquals("资料.pdf", copy.files.single().originalName)
        assertEquals("pdf", File(app.getCurrentFilesDirectory(), copy.files.single().localName).readText())
        assertEquals("photo", File(app.getCurrentImagesDirectory(), copy.images.single().localName).readText())
        assertEquals("audio", File(app.getCurrentAudioDirectory(), copy.audios.single().name).readText())
    }

    @Test fun plainEncAttachmentRestoresButTraversalIsRejected() = runBlocking {
        notes.insert(current())
        val file = data.getJSONArray("files").getJSONObject(0)
        file.put("localName", "plain.enc")
        history().versions(uuid, 1).single().preview()!!.restore()
        val copy = notes.getAllForSync().single { it.uuid != uuid }
        val restored = File(app.getCurrentFilesDirectory(), copy.files.single().localName)
        assertEquals("enc", restored.extension)
        assertEquals("pdf", restored.readText())
        val snapshot = client().history(uuid, 1).single().open()!!
        assertThrows(IOException::class.java) { snapshot.attachment("files", "../plain.enc") }
        assertThrows(IOException::class.java) { snapshot.attachment("../notes", "plain.enc") }
        assertEquals(2, notes.getAllForSync().size)
    }

    @Test fun storageSwitchInvalidatesPreviewBeforeDownload() = runBlocking {
        notes.insert(current())
        val preview = history().versions(uuid, 1).single().preview()!!
        val initial = prefs.dataInPublicFolder.value
        try {
            prefs.dataInPublicFolder.save(!initial)
            assertTrue(runCatching { preview.restore() }.exceptionOrNull() is GitHubHistory.TargetChanged)
            assertFalse(calls.any { it.encodedPath.endsWith(hash("photo")) })
            assertEquals("Unsynced", notes.getAllForSync().single().body)
        } finally {
            prefs.dataInPublicFolder.save(initial)
        }
    }

    @Test fun databaseSwapDuringDownloadDiscardsPartialFilesAndCopy() = runBlocking {
        notes.insert(current())
        val preview = history().versions(uuid, 1).single().preview()!!
        val images = app.getCurrentImagesDirectory()
        val before = images.listFiles().orEmpty().toSet()
        val replacement = Room.inMemoryDatabaseBuilder(app, MemoXDatabase::class.java).build()
        try {
            onFile = { activeDb = replacement }
            assertTrue(runCatching { preview.restore() }.exceptionOrNull() is GitHubHistory.TargetChanged)
            assertEquals(before, images.listFiles().orEmpty().toSet())
            assertEquals("Unsynced", notes.getAllForSync().single().body)
            assertTrue(replacement.getBaseNoteDao().getAllForSync().isEmpty())
        } finally {
            replacement.close()
        }
    }

    @Test fun deletedVersionHasNoPreviewAndEarlierChecklistRestoresWithoutRemovingTombstone() = runBlocking {
        val tombstone = NoteTombstone(uuid, 123, 78)
        db.getTombstoneDao().upsert(tombstone)
        val session = history()
        assertTrue(session.notes().single().deleted)
        deleted = true
        assertNull(session.versions(uuid, 1).single().preview())
        deleted = false
        data.put("items", """[{"body":"Tea","checked":true}]""").put("contentFormat", "RICH_TEXT")
        val preview = session.versions(uuid, 2).single().preview()!!
        assertTrue(preview.body.contains("Tea"))
        preview.restore()
        assertTrue(notes.getAllForSync().single().items.single().checked)
        assertEquals(tombstone, db.getTombstoneDao().get(uuid))
    }

    @Test fun corruptionAndTargetSwitchDuringDownloadDiscardPartialCopies() = runBlocking {
        notes.insert(current())
        val dirs = listOf(app.getCurrentImagesDirectory(), app.getCurrentFilesDirectory(), app.getCurrentAudioDirectory())
        fun files() = dirs.flatMap { it.listFiles().orEmpty().toList() }.toSet()
        val before = files()
        val preview = history().versions(uuid, 1).single().preview()!!
        corrupt = true
        assertTrue(runCatching { preview.restore() }.exceptionOrNull() is IOException)
        corrupt = false
        onFile = { credential = "replacement" }
        assertTrue(runCatching { preview.restore() }.exceptionOrNull() is GitHubHistory.TargetChanged)
        assertEquals(before, files())
        assertEquals("Unsynced", notes.getAllForSync().single().body)
    }

    @Test fun lockedLocalAndProtectedHistoricalNotesCannotRevealOrCopyContent() = runBlocking {
        val row = current()
        notes.insert(row)
        val session = history()
        val version = session.versions(uuid, 1).single()
        val preview = version.preview()!!
        notes.insert(row.copy(locked = true))
        assertTrue(session.notes().single().title.isEmpty())
        assertTrue(runCatching { preview.restore() }.exceptionOrNull() is GitHubHistory.Protected)
        notes.insert(row)
        data.put("protection", "ENCRYPTED").put("locked", true).put("body", "").put("payload", JSONObject())
        assertTrue(runCatching { version.preview() }.exceptionOrNull() is GitHubHistory.Protected)
        assertEquals(1, notes.getAllForSync().size)
        assertFalse(calls.any { it.encodedPath.endsWith(hash("photo")) })
    }

    private fun awaitUi(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue(condition())
    }

    private fun openPreview(): GitHubHistoryDialog {
        runBlocking {
            notes.insert(current())
            notes.insert(current().copy(uuid = "7234b399-0f64-4d59-a120-ae5d03b8333b", title = "Other"))
        }
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get().apply { setTheme(R.style.AppTheme) }
        val fragment = GitHubHistoryDialog(history())
        fragment.showNow(host.supportFragmentManager, "history")
        val dialog = fragment.requireDialog()
        val list = dialog.findViewById<ListView>(R.id.historyList)
        val search = dialog.findViewById<EditText>(R.id.historySearch)
        val action = dialog.findViewById<TextView>(R.id.historyAction)
        awaitUi { list.count == 2 }
        search.setText("tod")
        awaitUi { list.count == 1 }
        list.performItemClick(null, 0, 0)
        awaitUi { list.isEnabled && list.count == 1 && search.visibility != View.VISIBLE }
        list.performItemClick(null, 0, 0)
        awaitUi { action.isShown && action.isEnabled }
        assertTrue(dialog.findViewById<TextView>(R.id.historyPreview).text.contains("# Original"))
        return fragment
    }

    @Test fun backgroundLockClearsPreviewAndConfirmation() {
        val fragment = openPreview()
        val dialog = fragment.requireDialog()
        val action = dialog.findViewById<TextView>(R.id.historyAction)
        action.performClick()
        runBlocking { notes.updateLocked(notes.getByUuid(uuid)!!.id, true) }
        awaitUi { dialog.findViewById<TextView>(R.id.historyPreview).text.isEmpty() }
        assertFalse(action.isShown)
        assertFalse(action.hasOnClickListeners())
        assertEquals(app.getString(R.string.history_protected), dialog.findViewById<TextView>(R.id.historyStatus).text)
        fragment.dismiss()
        fragment.parentFragmentManager.executePendingTransactions()
    }

    @Test fun protectedDeletionHidesOpenPreview() {
        val fragment = openPreview()
        val dialog = fragment.requireDialog()
        runBlocking { db.getTombstoneDao().upsert(NoteTombstone(uuid, 123, 79, protectedContent = true)) }
        awaitUi { dialog.findViewById<TextView>(R.id.historyPreview).text.isEmpty() }
        assertFalse(dialog.findViewById<View>(R.id.historyAction).isShown)
        fragment.dismiss()
        fragment.parentFragmentManager.executePendingTransactions()
    }

    @Test fun dialogFiltersAndRequiresConfirmationBeforeCopying() {
        val fragment = openPreview()
        val dialog = fragment.requireDialog()
        val action = dialog.findViewById<TextView>(R.id.historyAction)
        action.performClick()
        assertEquals(2, notes.getAll().size)
        assertEquals(app.getString(R.string.history_confirm_copy), action.text.toString())
        action.performClick()
        awaitUi { !dialog.isShowing }
        assertEquals(3, notes.getAll().size)
    }
}
