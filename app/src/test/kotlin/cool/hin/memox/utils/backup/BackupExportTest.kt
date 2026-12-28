package cool.hin.memox.utils.backup

import android.app.Application
import android.net.Uri
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.FileAttachment
import cool.hin.memox.data.model.Folder
import cool.hin.memox.data.model.Type
import cool.hin.memox.data.sync.DeferredAttachments
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.presentation.view.misc.NotNullLiveData
import cool.hin.memox.presentation.view.misc.Progress
import cool.hin.memox.utils.getCurrentFilesDirectory
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BackupExportTest {
    @get:Rule val rule = InstantTaskExecutorRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.databaseBuilder(app, MemoXDatabase::class.java, MemoXDatabase.DATABASE_NAME)
        .allowMainThreadQueries().build()
    private val destination = app.cacheDir.resolve("previous.zip")
    private val uri = Uri.fromFile(destination)
    private val progress = MutableLiveData<Progress>()
    private val note = BaseNote(
        id = 1, uuid = "5ed26466-c872-4926-8494-000000000001", type = Type.NOTE,
        folder = Folder.ARCHIVED, color = BaseNote.COLOR_DEFAULT, title = "Archive", pinned = false,
        timestamp = 1, modifiedTimestamp = 1, labels = emptyList(), body = "file.bin",
        spans = emptyList(), items = emptyList(), images = emptyList(), audios = emptyList(),
        files = listOf(FileAttachment("file.bin", "file.bin", "application/octet-stream")),
        reminders = emptyList(), isPinnedToStatus = false,
    )

    @Before fun setUp() {
        // Use a real on-disk Room snapshot without loading the device-only SQLCipher library.
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(db))
        destination.writeText("previous backup")
    }

    @After fun tearDown() {
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
        db.close()
        app.deleteDatabase(MemoXDatabase.DATABASE_NAME)
    }

    @Test fun rejectedZipEndsProgressAndPreservesPreviousBackup() = runBlocking(Dispatchers.IO) {
        DeferredAttachments.commitWithNotes(app, "server", mapOf(note.uuid to setOf("file"))) {
            db.getBaseNoteDao().insert(note)
        }
        val error = runCatching { app.exportAsZip(uri, backupProgress = progress) }.exceptionOrNull()
        assertTrue(error is PendingAttachmentsException)
        assertFalse(requireNotNull(progress.value).inProgress)
        assertEquals("previous backup", destination.readText())
    }

    @Test fun zipAndJexWaitForPendingFilesCommittedBySync() = runBlocking(Dispatchers.IO) {
        val exports = V2SyncService.withWriter {
            val zip = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { app.exportAsZip(uri) }.exceptionOrNull()
            }
            val jex = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { app.exportAsJex(uri) }.exceptionOrNull()
            }
            DeferredAttachments.commitWithNotes(app, "server", mapOf(note.uuid to setOf("file"))) {
                db.getBaseNoteDao().insert(note)
            }
            listOf(zip, jex)
        }
        for (export in exports) assertTrue(export.await() is PendingAttachmentsException)
        assertEquals("previous backup", destination.readText())
    }

    @Test fun missingUnqueuedFileCannotProducePartialBackup() = runBlocking(Dispatchers.IO) {
        db.getBaseNoteDao().insert(note)
        app.cacheDir.resolve("note-protected-cache/another/Files/file.bin").apply {
            parentFile!!.mkdirs()
            writeText("decrypted session")
        }
        val error = runCatching { app.exportAsZip(uri, backupProgress = progress) }.exceptionOrNull()
        assertTrue(error is PendingAttachmentsException)
        assertFalse(requireNotNull(progress.value).inProgress)
        assertTrue(runCatching { app.exportAsJex(uri) }.exceptionOrNull() is PendingAttachmentsException)
        assertEquals("previous backup", destination.readText())
    }

    @Test fun zipContainsDatabaseAndReferencedFile() = runBlocking(Dispatchers.IO) {
        db.getBaseNoteDao().insert(note)
        app.getCurrentFilesDirectory().resolve("file.bin").writeText("payload")
        assertEquals(1 to 1, app.exportAsZip(uri, backupProgress = progress))
        assertFalse(requireNotNull(progress.value).inProgress)
        ZipFile(destination).use { zip ->
            assertNotNull(zip.getEntry(MemoXDatabase.DATABASE_NAME))
            assertEquals("payload", zip.getInputStream(zip.getEntry("Files/file.bin")).reader().readText())
        }
    }
}
