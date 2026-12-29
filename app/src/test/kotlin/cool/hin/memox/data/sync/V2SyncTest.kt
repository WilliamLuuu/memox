package cool.hin.memox.data.sync

import android.app.Application
import android.app.NotificationManager
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Looper
import java.io.File
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.FileLoader
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.Audio
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.FileAttachment
import cool.hin.memox.data.model.Folder
import cool.hin.memox.data.model.Label
import cool.hin.memox.data.model.NoteTombstone
import cool.hin.memox.data.model.NoteProtection
import cool.hin.memox.data.model.ProtectedPayload
import cool.hin.memox.data.model.EncryptedAttachment
import cool.hin.memox.data.note.EditorImages
import cool.hin.memox.data.note.NoteDraftStore
import cool.hin.memox.data.note.purgeTrash
import cool.hin.memox.data.security.SecuritySession
import cool.hin.memox.data.sync.webdav.WebDavClient
import cool.hin.memox.data.model.Type
import cool.hin.memox.presentation.IMAGE_PLACEHOLDER
import cool.hin.memox.presentation.view.misc.NotNullLiveData
import cool.hin.memox.presentation.viewmodel.BaseNoteModel
import cool.hin.memox.presentation.viewmodel.MemoXModel
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.utils.getCurrentAudioDirectory
import cool.hin.memox.utils.removeOldDeletedNotes
import cool.hin.memox.utils.getCurrentFilesDirectory
import cool.hin.memox.utils.getCurrentImagesDirectory
import cool.hin.memox.utils.compressNoteImages
import cool.hin.memox.utils.PinnedNotificationManager
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V2SyncTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, MemoXDatabase::class.java).allowMainThreadQueries().build()
    private val notes = db.getBaseNoteDao()
    private val tombstones = db.getTombstoneDao()
    private val store = MemoryStore()
    private val meta = "memoX/v2/sync_meta.json"
    private val labels = "memoX/v2/labels.json"
    private val folder = "memoX/v2/notes"
    private fun uuid(i: Int) = "5ed26466-c872-4926-8494-${i.toString().padStart(12, '0')}"
    private fun path(i: Int) = "$folder/${uuid(i)}.json"
    private fun remote(i: Int, version: Long = 1, body: String = "abc") =
        """{"schema":2,"uuid":"${uuid(i)}","type":"NOTE","folder":"NOTES","version":$version,"timestamp":10,"modifiedTimestamp":20,"body":"$body"}"""
    private fun local(i: Int) = BaseNote(
        id = 0, type = Type.NOTE, folder = Folder.NOTES, color = BaseNote.COLOR_DEFAULT,
        title = "", pinned = false, timestamp = 10, modifiedTimestamp = 20, labels = emptyList(),
        body = "abc", spans = emptyList(), items = emptyList(), images = emptyList(),
        files = emptyList(), audios = emptyList(), reminders = emptyList(), isPinnedToStatus = false,
        uuid = uuid(i), version = 1,
    )

    @After fun close() {
        db.close()
        // Robolectric can reuse the application's preference singleton across test methods.
        MemoXPreferences.getInstance(app).labelsHidden.update { emptySet() }
    }

    private suspend fun sync(mode: SyncMode = SyncMode.BOTH, target: String = "server-a") {
        V2Sync(app, db, store, target).run(mode)
    }

    @Test fun coldWarmAndOneRemoteEdit() = runBlocking {
        repeat(20) { store.seed(path(it), remote(it, body = "x".repeat(1024))) }
        sync()
        assertEquals(20, notes.count())
        assertEquals(20, store.gets.size)
        val cold = store.bytes
        store.resetCounts()
        sync()
        assertEquals(listOf("memoX/v2", folder), store.lists.sorted())
        assertEquals(emptyList<String>(), store.gets)
        assertEquals(emptyList<String>(), store.puts)
        assertEquals(0, store.bytes)
        store.seed(path(7), remote(7, 2, "z".repeat(1024)))
        store.resetCounts()
        sync()
        assertEquals(listOf(path(7)), store.gets)
        assertEquals("z".repeat(1024), notes.getByUuid(uuid(7))!!.body)
        assertEquals(cold / 20, store.bytes)
        println("20-note response bodies: cold=$cold B, warm=0 B, edited=${store.bytes} B")
    }

    @Test fun restoreMissingRowAndInvalidateMissingTagsChangedSizeAndTarget() = runBlocking {
        store.seed(path(1), remote(1))
        sync()
        notes.deleteByUuid(uuid(1))
        store.resetCounts()
        sync()
        assertEquals("abc", notes.getByUuid(uuid(1))!!.body)
        val tag = store.files.getValue(path(1)).etag
        store.seed(path(1), remote(1, 2, "longer"), tag)
        sync()
        assertEquals("longer", notes.getByUuid(uuid(1))!!.body)
        store.seed(path(1), remote(1, 3, "second"), tag)
        sync(target = "server-b")
        assertEquals("second", notes.getByUuid(uuid(1))!!.body)
        store.seed(path(1), remote(1, 4, "fourth"), null)
        sync()
        store.seed(path(1), remote(1, 5, "latest"), null)
        sync()
        assertEquals("latest", notes.getByUuid(uuid(1))!!.body)
    }

    @Test fun localEditWritesOnlyChangedJsonAndReusesKnownAttachment() = runBlocking {
        val file = app.getCurrentFilesDirectory().resolve("test.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val note = local(3).copy(files = listOf(FileAttachment(file.name, file.name, "application/octet-stream")))
        val id = notes.insert(note)
        db.getLabelDao().insert(Label("label", 1))
        sync()
        val attachment = "memoX/v2/attachments/files/test.bin"
        assertArrayEquals(file.readBytes(), store.files.getValue(attachment).bytes)
        val tag = store.files.getValue(path(3)).etag
        store.resetCounts()
        notes.insert(note.copy(id = id, version = 2, body = "updated"))
        sync()
        assertEquals(listOf(path(3)), store.puts)
        assertEquals(tag, store.lastIfMatch)
        assertEquals("updated", JSONObject(store.files.getValue(path(3)).bytes.decodeToString()).getString("body"))
        store.resetCounts()
        sync()
        assertEquals("Unexpected GET requests", emptyList<String>(), store.gets)
        assertEquals("Unexpected PUT requests", emptyList<String>(), store.puts)
        file.delete()
        sync(SyncMode.DOWNLOAD)
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
    }

    @Test fun unknownAttachmentSizeChecksBytesWithoutOverwritingTheServer() = runBlocking {
        val name = "unknown.bin"
        val attachment = "memoX/v2/attachments/files/$name"
        val note = local(1).copy(files = listOf(FileAttachment(name, name, "application/octet-stream")))
        app.getCurrentFilesDirectory().resolve(name).writeText("same")
        val id = notes.insert(note)
        store.seed(attachment, "same")
        store.unknownSize = attachment
        sync()
        assertEquals(listOf(attachment), store.gets)
        assertEquals(listOf(path(1)), store.puts)

        store.resetCounts()
        store.seed(attachment, "diff")
        notes.insert(note.copy(id = id, version = 2, body = "changed"))
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertTrue(attachment in store.gets)
        assertTrue(store.puts.isEmpty())
        assertEquals("diff", store.files.getValue(attachment).bytes.decodeToString())
        store.resetCounts()
        store.unknownSize = null
        store.seed(attachment, "larger")
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertFalse(attachment in store.gets)
        assertTrue(store.puts.isEmpty())
    }

    private fun largePhoto(): File {
        val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(42)
        val pixels = IntArray(192 * 192) { random.nextInt() or 0xff000000.toInt() }
        bitmap.setPixels(pixels, 0, 192, 0, 0, 192, 192)
        return app.getCurrentImagesDirectory().resolve("photo.jpg").apply {
            outputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream))
                stream.write(ByteArray(1024 * 1024))
            }
            bitmap.recycle()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sameFormatCompressionPublishesANewSharedImageBeforeRetiringTheOldOne() = runBlocking {
        val photo = largePhoto()
        val image = FileAttachment(photo.name, "original.jpg", "image/jpeg")
        notes.insert(local(1).copy(images = listOf(image, image)))
        notes.insert(local(2).copy(folder = Folder.DELETED, images = listOf(image.copy(originalName = "other.jpg"))))
        sync()
        store.resetCounts()
        assertEquals(1, db.compressNoteImages(app))
        val row = notes.getByUuid(uuid(1))!!
        val compressed = row.images.first()
        assertNotEquals(photo.name, compressed.localName)
        assertEquals("image/jpeg", compressed.mimeType)
        assertEquals(listOf(compressed, compressed), row.images)
        assertEquals(listOf(compressed.copy(originalName = "other.jpg")), notes.getByUuid(uuid(2))!!.images)
        assertEquals(2L, row.version)
        val uploaded = "memoX/v2/attachments/images/${compressed.localName}"
        val bytes = photo.resolveSibling(compressed.localName).readBytes()
        assertFalse("Original JPEG is still present after commit", photo.exists())
        sync()
        assertEquals(uploaded, store.puts.first())
        assertEquals(1, store.puts.count { it == uploaded })
        assertArrayEquals(bytes, store.files.getValue(uploaded).bytes)
        assertFalse("memoX/v2/attachments/images/photo.jpg" in store.files)
        for (i in 1..2) {
            val published = V2NoteCodec.decode(store.files.getValue(path(i)).bytes, uuid(i))
            assertEquals(notes.getByUuid(uuid(i))!!.images, published.images)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cancelledCompressionKeepsOriginalAndDoesNotRewriteProtectedNotes() = runBlocking {
        val photo = largePhoto()
        val bytes = photo.readBytes()
        val image = FileAttachment(photo.name, "original.jpg", "image/jpeg")
        notes.insert(local(1).copy(protection = NoteProtection.ENCRYPTED, locked = true, images = listOf(image)))
        assertEquals(0, db.compressNoteImages(app))
        notes.insert(local(2).copy(images = listOf(image)))
        val error = runCatching {
            db.compressNoteImages(app) { done, _ -> if (done == 1) throw IOException("interrupted") }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertArrayEquals(bytes, photo.readBytes())
        assertEquals(listOf(photo.name), photo.parentFile!!.list()!!.toList())
        assertEquals(listOf(image), notes.getByUuid(uuid(2))!!.images)
        assertEquals(1, db.compressNoteImages(app))
        assertEquals(listOf(image), notes.getByUuid(uuid(1))!!.images)
        assertArrayEquals(bytes, photo.readBytes())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun editorOpeningDuringCompressionCanUndoAndSaveBeforeAnotherPass() = runBlocking {
        val photo = largePhoto()
        val image = FileAttachment(photo.name, "original.jpg", "image/jpeg")
        val note = local(1).copy(body = "$IMAGE_PLACEHOLDER", images = listOf(image))
        val id = notes.insert(note)
        notes.insert(local(2).copy(images = listOf(image)))
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(db))
        val first = ViewModelStore()
        val second = ViewModelStore()
        fun editor(store: ViewModelStore) = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[MemoXModel::class.java]
        try {
            // Windows keeps Glide's default mapped JPEG locked until GC. Decode the same file
            // with Glide's stream loader so immediate deletion is observable as it is on Android.
            Glide.get(app).registry.prepend(File::class.java, InputStream::class.java, FileLoader.StreamFactory())
            val model = editor(first)
            val other = editor(second)
            val count = db.compressNoteImages(app) { done, _ ->
                if (done == 1) runBlocking {
                    model.setState(id)
                    other.setState(id)
                    second.clear()
                }
            }
            assertEquals(0, count)
            assertEquals(listOf(image), model.images.value)
            assertEquals(listOf(photo.name), photo.parentFile!!.list()!!.toList())
            val undo = model.body.subSequence(0, 1)
            model.body.clear()
            model.images.value = emptyList()
            model.title = "edited"
            model.saveNote()
            assertEquals(0, db.compressNoteImages(app))
            model.body.append(undo).append("saved after undo")
            model.syncImagesFromBody()
            // The incremental image save resumes on Android's main looper after the Room write.
            awaitWrites(model)
            assertEquals(listOf(image), notes.get(id)!!.images)
            model.saveNote()
            assertEquals(listOf(image), notes.get(id)!!.images)
            assertTrue(photo.isFile)
            first.clear()
            assertEquals(1, db.compressNoteImages(app))
            val stored = notes.get(id)!!
            assertEquals("${IMAGE_PLACEHOLDER}saved after undo", stored.body)
            assertEquals("edited", stored.title)
            assertEquals(notes.getByUuid(uuid(2))!!.images, stored.images)
            assertTrue(photo.resolveSibling(stored.images.single().localName).isFile)
            assertFalse(photo.exists())
        } finally {
            first.clear()
            second.clear()
            ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
            Glide.tearDown()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun closingEditorDoesNotReleaseAnImageBeforeTheLastWriteFinishes() = runBlocking {
        val photo = largePhoto()
        val images = listOf(FileAttachment(photo.name, "original.jpg", "image/jpeg"))
        val id = notes.insert(local(1).copy(images = images))
        val session = EditorImages()
        session.write(images) {
            session.close()
            assertEquals(0, db.compressNoteImages(app))
            notes.updateImages(id, images)
        }
        assertTrue(photo.isFile)
        assertEquals(1, db.compressNoteImages(app))
        assertTrue(photo.resolveSibling(notes.get(id)!!.images.single().localName).isFile)
    }

    @Test fun queuedImageChangesReadTheLatestUndoStateAfterThePreviousWrite() = runBlocking {
        val images = listOf(FileAttachment("restored.jpg", "original.jpg", "image/jpeg"))
        val id = notes.insert(local(1).copy(images = images))
        val session = EditorImages()
        val release = CompletableDeferred<Unit>()
        var current = emptyList<FileAttachment>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            session.write(current) {
                release.await()
                notes.updateImages(id, emptyList())
            }
        }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            session.write(current) { notes.updateImages(id, current) }
        }
        current = images
        session.remember(images)
        session.close()
        release.complete(Unit)
        first.join()
        queued.join()
        assertEquals(images, notes.get(id)!!.images)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun selectionAndUndoKeepSharedImagesUntilRestorationCommits() = runBlocking {
        val photo = largePhoto()
        val image = FileAttachment(photo.name, "original.jpg", "image/jpeg")
        val id = notes.insert(local(1).copy(folder = Folder.DELETED, images = listOf(image)))
        notes.insert(local(2).copy(images = listOf(image)))
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(db))
        val owner = ViewModelStore()
        val prefs = MemoXPreferences.getInstance(app)
        prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = true, autoSync = false)
        try {
            val model = ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(app))[BaseNoteModel::class.java]
            val selected = notes.get(id)!!
            assertEquals(0, db.compressNoteImages(app) { done, _ ->
                if (done == 1) model.actionMode.add(id, selected)
            })
            assertTrue(photo.isFile)
            val syncStarted = CompletableDeferred<Boolean>()
            model.deleteSelectedBaseNotes { count ->
                assertEquals(1, count)
                assertNull(notes.get(id))
                assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
                launch(start = CoroutineStart.UNDISPATCHED) {
                    V2SyncService.withStableDeletions { syncStarted.complete(tombstones.get(uuid(1)) == null) }
                }
                assertEquals(0, V2SyncService.withWriter { db.compressNoteImages(app) })
                assertFalse(syncStarted.isCompleted)
                true
            }
            assertTrue(syncStarted.await())
            assertEquals(listOf(image), notes.get(id)!!.images)
            assertTrue(photo.isFile)
            assertEquals(1, db.compressNoteImages(app))
            val compressed = notes.get(id)!!.images.single()
            assertNotEquals(image.localName, compressed.localName)
            // Simulate tapping a still-visible card before Room has delivered its replacement.
            model.actionMode.add(listOf(selected))
            model.deleteSelectedBaseNotes { true }
            assertEquals(compressed, notes.get(id)!!.images.single())
            model.actionMode.add(id, notes.get(id)!!)
            model.deleteSelectedBaseNotes { false }
            assertNull(notes.get(id))
            assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
            assertEquals(compressed, notes.getByUuid(uuid(2))!!.images.single())
            assertTrue(photo.resolveSibling(compressed.localName).isFile)
        } finally {
            prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = false, autoSync = false)
            owner.clear()
            ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
        }
    }

    @Test fun cancellationAtCommitStillRetiresTheFileAndPinnedNotification() = runBlocking {
        lateinit var deletion: Job
        var depth = 0
        var deleting = false
        val interrupted = Room.inMemoryDatabaseBuilder(app, MemoXDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback({ sql, _ ->
                when {
                    sql.startsWith("BEGIN ") -> depth++
                    sql.startsWith("DELETE FROM BaseNote ") -> deleting = true
                    sql == "END TRANSACTION" -> {
                        depth--
                        if (deleting && depth == 0) deletion.cancel()
                    }
                }
            }, { it.run() }).build()
        val prefs = MemoXPreferences.getInstance(app)
        val notifications = app.getSystemService(NotificationManager::class.java)!!
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(interrupted))
        try {
            prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = true, autoSync = false)
            val dao = interrupted.getBaseNoteDao()
            val file = app.getCurrentImagesDirectory().resolve("cancel.jpg").apply { writeText("bytes") }
            val id = dao.insert(local(1).copy(folder = Folder.ARCHIVED, isPinnedToStatus = true,
                images = listOf(FileAttachment(file.name, file.name, "image/jpeg"))))
            val row = dao.get(id)!!
            PinnedNotificationManager.notify(app, row)
            assertTrue(notifications.activeNotifications.any { it.id == id.toInt() })
            val model = BaseNoteModel(app)
            model.actionMode.add(id, row)
            deletion = launch(start = CoroutineStart.LAZY) {
                model.deleteSelectedBaseNotes { error("Destroyed activity cannot show undo") }
            }
            deletion.join()
            assertTrue(deletion.isCancelled)
            assertNull(dao.get(id))
            assertTrue(interrupted.getTombstoneDao().get(row.uuid)!!.pendingRemote)
            assertFalse(file.exists())
            assertFalse(notifications.activeNotifications.any { it.id == id.toInt() })
        } finally {
            prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = false, autoSync = false)
            ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
            interrupted.close()
        }
    }

    @Test fun failedTrashDeletionKeepsTheNoteFileAndPinAndRollsBackItsTombstone() = runBlocking {
        val prefs = MemoXPreferences.getInstance(app)
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(db))
        try {
            prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = true, autoSync = false)
            val file = app.getCurrentImagesDirectory().resolve("rollback.jpg").apply { writeText("keep") }
            val id = notes.insert(local(1).copy(folder = Folder.DELETED, isPinnedToStatus = true,
                images = listOf(FileAttachment(file.name, file.name, "image/jpeg"))))
            val row = notes.get(id)!!
            PinnedNotificationManager.notify(app, row)
            val model = BaseNoteModel(app)
            model.actionMode.add(id, row)
            db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_delete BEFORE DELETE ON BaseNote
                BEGIN SELECT RAISE(ABORT, 'rejected'); END""")
            val failure = runCatching { model.deleteSelectedBaseNotes { error("Unexpected undo") } }.exceptionOrNull()
            assertTrue(failure is android.database.sqlite.SQLiteException)
            assertEquals(row, notes.get(id))
            assertNull(tombstones.get(row.uuid))
            assertEquals("keep", file.readText())
            assertTrue(app.getSystemService(NotificationManager::class.java)!!.activeNotifications.any { it.id == id.toInt() })
        } finally {
            prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = false, autoSync = false)
            ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun savedDraftKeepsSharedOriginalAndItsNewerBodyUntilResolved() = runBlocking {
        val photo = largePhoto()
        val image = FileAttachment(photo.name, "original.jpg", "image/jpeg")
        notes.insert(local(1).copy(images = listOf(image)))
        notes.insert(local(2).copy(images = listOf(image)))
        try {
            val count = db.compressNoteImages(app) { done, _ ->
                if (done == 1) NoteDraftStore.save(app, uuid(1), "", "draft", emptyList(), listOf(image), emptyList(), emptyList())
            }
            assertEquals(0, count)
            val draft = NoteDraftStore.load(app, uuid(1))!!
            assertTrue(draft.modifiedAt > notes.getByUuid(uuid(1))!!.modifiedTimestamp)
            assertEquals("draft", draft.body)
            assertTrue(photo.resolveSibling(draft.images.single().localName).isFile)
            assertEquals(listOf(image), notes.getByUuid(uuid(2))!!.images)
        } finally {
            NoteDraftStore.clear(app, uuid(1))
        }
        assertEquals(1, db.compressNoteImages(app))
        assertFalse(photo.exists())
    }

    @Test fun deletionIsAcknowledgedOnlyAfterSuccessfulPublicationAndNotResent() = runBlocking {
        store.seed(path(1), remote(1))
        tombstones.upsert(NoteTombstone(uuid(1), 50, 1))
        store.failFinish = true
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
        store.failFinish = false
        sync()
        assertFalse(tombstones.get(uuid(1))!!.pendingRemote)
        assertFalse(store.files.containsKey(path(1)))
        assertEquals(uuid(1), JSONObject(store.files.getValue(meta).bytes.decodeToString()).getJSONArray("tombstones").getJSONObject(0).getString("uuid"))
        store.resetCounts()
        sync()
        assertTrue(store.puts.isEmpty() && store.deletes.isEmpty() && store.gets.isEmpty())
    }

    @Test fun incompleteSnapshotDoesNotDeleteOrPublish() = runBlocking {
        notes.insert(local(1))
        store.seed(meta, """{"schema":2,"tombstones":[{"uuid":"${uuid(1)}","deletedAt":40,"version":1}]}""")
        store.seed(path(2), "bad json")
        assertTrue(runCatching { sync() }.isFailure)
        assertEquals("abc", notes.getByUuid(uuid(1))!!.body)
        assertTrue(store.puts.isEmpty() && store.deletes.isEmpty())
        store.seed(path(2), remote(2))
        sync()
        assertNull(notes.getByUuid(uuid(1)))
        assertNotNull(notes.getByUuid(uuid(2)))
    }

    @Test fun labelMergePreservesRemoteChangesAndAvoidsNoOpWrites() = runBlocking {
        val prefs = MemoXPreferences.getInstance(app)
        store.seed(labels, """{"labels":["shared"],"hiddenLabels":["shared"]}""")
        sync()
        assertTrue(db.getLabelDao().exists("shared"))
        assertEquals(setOf("shared"), prefs.labelsHidden.value)
        assertTrue(store.puts.isEmpty())
        prefs.labelsHidden.save(emptySet())
        sync()
        assertEquals(0, JSONObject(store.files.getValue(labels).bytes.decodeToString()).getJSONArray("hiddenLabels").length())
        store.resetCounts()
        sync()
        assertEquals("Unexpected GET requests", emptyList<String>(), store.gets)
        assertEquals("Unexpected PUT requests", emptyList<String>(), store.puts)
    }

    @Test fun webDavWarmSyncUsesOnlyTwoListingsAndLocalEditSkipsBodyRead() = runBlocking {
        val requests = mutableListOf<String>()
        var wireBody = remote(1, body = "text".repeat(1024))
        var revision = 1
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val name = request.url.encodedPath.removePrefix("/dav/")
            val route = "${request.method} $name"
            requests.add(route)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            fun member(href: String, fields: String) = """<response><href>/dav/$href</href><propstat><prop>$fields</prop><status>HTTP/1.1 200 OK</status></propstat></response>"""
            val data = when (route) {
                "PROPFIND memoX/v2/", "PROPFIND $folder/" -> {
                    response.code(207)
                    val parent = member(name, "<resourcetype><collection/></resourcetype>")
                    val note = if (name == "$folder/") member(path(1),
                        "<resourcetype/><getetag>\"$revision\"</getetag><getcontentlength>${wireBody.toByteArray().size}</getcontentlength>") else ""
                    """<multistatus xmlns="DAV:">$parent$note</multistatus>"""
                }
                "GET ${path(1)}" -> {
                    response.code(200).header("ETag", "\"$revision\"")
                    wireBody
                }
                "PUT ${path(1)}" -> {
                    assertEquals("\"$revision\"", request.header("If-Match"))
                    wireBody = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    response.code(204).header("ETag", "\"${++revision}\"")
                    ""
                }
                else -> error("Unexpected $route")
            }
            response.body(data.toResponseBody()).build()
        }.build()
        suspend fun runDav() {
            val dav = WebDavClient("https://dav.invalid/dav/", "user", "test", http)
            V2Sync(app, db, dav, "dav-1").run(SyncMode.BOTH)
        }
        val lists = listOf("PROPFIND memoX/v2/", "PROPFIND $folder/")
        runDav()
        assertEquals(lists + "GET ${path(1)}", requests)
        requests.clear()
        runDav()
        assertEquals(lists, requests)
        requests.clear()
        notes.insert(notes.getByUuid(uuid(1))!!.copy(body = "revision", version = 2))
        runDav()
        assertEquals(lists + "PUT ${path(1)}", requests)
        assertEquals("revision", JSONObject(wireBody).getString("body"))
    }

    @Test fun sameClockColorAndFolderUpdatesPropagateInBothDirections() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.updateColor(longArrayOf(id), "#aabbcc")
        sync()
        val encoded = JSONObject(store.files.getValue(path(1)).bytes.decodeToString())
        assertEquals("#aabbcc", encoded.getString("color"))
        store.seed(path(1), encoded.put("folderId", "project").toString())
        sync()
        assertEquals("project", notes.getByUuid(uuid(1))!!.folderId)
        assertTrue(db.getFolderDao().exists("project"))
    }

    @Test fun concurrentOfflineEditsKeepBothCopiesWithoutRepeatedUploads() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.insert(local(1).copy(id = id, body = "local", version = 2))
        store.seed(path(1), remote(1, 2, "remote"))
        sync()
        assertEquals("remote", notes.getByUuid(uuid(1))!!.body)
        assertEquals(setOf("remote", "local"), notes.getAllForSync().map { it.body }.toSet())
        assertEquals(2, store.files.keys.count { it.startsWith("$folder/") })
        store.resetCounts()
        sync()
        assertEquals("Unexpected GET requests", emptyList<String>(), store.gets)
        assertEquals("Unexpected PUT requests", emptyList<String>(), store.puts)
        assertEquals(2, notes.count())
    }

    @Test fun publishedConflictIsReusedWhenLabelPublicationFails() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.insert(local(1).copy(id = id, body = "offline", version = 2))
        store.seed(path(1), remote(1, 3, "cloud"))
        db.getLabelDao().insert(Label("new", 1))
        store.failPath = labels
        assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
        val published = store.files.keys.single { it.startsWith("$folder/") && it != path(1) }
        assertEquals(1, notes.count())
        store.failPath = null
        store.resetCounts()
        sync()
        assertEquals(listOf("cloud", "offline"), notes.getAllForSync().map { it.body }.sorted())
        assertEquals(setOf(path(1), published), store.files.keys.filter { it.startsWith("$folder/") }.toSet())
        assertEquals(listOf(labels), store.puts)
    }

    @Test fun remoteLoserIsReusedWhenOriginalPublicationFails() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.insert(local(1).copy(id = id, body = "offline", version = 4))
        store.seed(path(1), remote(1, 3, "cloud"))
        store.failPath = path(1)
        assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
        store.failPath = null
        store.resetCounts()
        sync()
        assertEquals(listOf(path(1)), store.puts)
        assertEquals("offline", notes.getByUuid(uuid(1))!!.body)
        assertEquals(listOf("cloud", "offline"), notes.getAllForSync().map { it.body }.sorted())
    }

    @Test fun concurrentUnhideDoesNotTurnRemoteUnhideBackIntoHide() = runBlocking {
        val prefs = MemoXPreferences.getInstance(app)
        store.seed(labels, """{"labels":["A","B"],"hiddenLabels":["A","B"]}""")
        sync()
        store.seed(labels, """{"labels":["A","B"],"hiddenLabels":["B"]}""")
        store.beforeFinish = { prefs.labelsHidden.save(setOf("A")) }
        sync()
        assertTrue(prefs.labelsHidden.value.isEmpty())
        store.beforeFinish = null
        sync()
        assertTrue(prefs.labelsHidden.value.isEmpty())
        assertEquals(0, JSONObject(store.files.getValue(labels).bytes.decodeToString()).getJSONArray("hiddenLabels").length())
    }

    @Test fun unhideDuringFirstPublicationIsReplayedAlongsideRemoteHide() = runBlocking {
        val hidden = MemoXPreferences.getInstance(app).labelsHidden
        hidden.save(setOf("A"))
        store.seed(labels, """{"labels":["A","B","C"],"hiddenLabels":["B"]}""")
        store.beforeFinish = { hidden.save(emptySet()) }
        sync()
        assertEquals(setOf("B"), hidden.getFreshValue())
        store.beforeFinish = null
        sync()
        assertEquals(setOf("B"), SyncLabels.decode(JSONObject(store.files.getValue(labels).bytes.decodeToString())).hidden)
        store.seed(labels, """{"labels":["A","B","C"],"hiddenLabels":[]}""")
        store.beforeFinish = { hidden.save(setOf("B", "C")) }
        sync()
        assertEquals(setOf("C"), hidden.getFreshValue())
        store.beforeFinish = null
        sync()
        assertEquals(setOf("C"), SyncLabels.decode(JSONObject(store.files.getValue(labels).bytes.decodeToString())).hidden)
        store.resetCounts()
        sync()
        assertTrue(store.puts.isEmpty() && store.gets.isEmpty())
    }

    @Test fun failedConditionalWriteKeepsBothVersionsAndReportsConflict() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.insert(local(1).copy(id = id, body = "my edit", version = 2))
        store.beforePut = { store.seed(path(1), remote(1, 3, "other edit")) }
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertEquals("my edit", notes.getByUuid(uuid(1))!!.body)
        assertEquals("other edit", notes.getAllForSync().single { it.id != id }.body)
        assertEquals("other edit", JSONObject(store.files.getValue(path(1)).bytes.decodeToString()).getString("body"))
        store.beforePut = null
        sync()
        assertEquals("other edit", notes.getByUuid(uuid(1))!!.body)
        assertEquals(listOf("my edit", "other edit"), notes.getAllForSync().map { it.body }.sorted())
        assertEquals(2, store.files.keys.count { it.startsWith("$folder/") })
        store.resetCounts()
        sync()
        assertTrue(store.gets.isEmpty() && store.puts.isEmpty())
    }

    @Test fun retryAfterBothPreconditionFailureAndPartialPublicationPreservesWinningEdit() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.insert(local(1).copy(id = id, body = "offline", version = 2))
        store.beforePut = { store.seed(path(1), remote(1, 3, "winner")) }
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        store.beforePut = null
        db.getLabelDao().insert(Label("new", 1))
        store.failPath = labels
        assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
        store.failPath = null
        store.resetCounts()
        sync()
        assertEquals(listOf(labels), store.puts)
        assertEquals("winner", notes.getByUuid(uuid(1))!!.body)
        assertEquals(listOf("offline", "winner"), notes.getAllForSync().map { it.body }.sorted())
    }

    @Test fun conditionalCreateRaceKeepsLocalWinnerAndJustOneConflictOnRetry() = runBlocking {
        notes.insert(local(1).copy(body = "local winner", version = 4))
        store.beforePut = { store.seed(path(1), remote(1, 3, "cloud edit")) }
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        store.beforePut = null
        sync()
        assertEquals("local winner", notes.getByUuid(uuid(1))!!.body)
        assertEquals(listOf("cloud edit", "local winner"), notes.getAllForSync().map { it.body }.sorted())
        assertEquals(2, store.files.keys.count { it.startsWith("$folder/") })
    }

    @Test fun newerRemoteEditSupersedesAPendingDeletion() = runBlocking {
        tombstones.upsert(NoteTombstone(uuid(1), 15, 1))
        store.seed(path(1), remote(1, 2, "saved"))
        sync()
        assertNull(tombstones.get(uuid(1)))
        assertEquals("saved", notes.getByUuid(uuid(1))!!.body)
        assertTrue(store.deletes.isEmpty())
    }

    @Test fun protectedDeletionStaysPendingUntilUnlockedAndNoPlaintextIsUploaded() = runBlocking {
        val binary = app.getCurrentFilesDirectory().resolve("secure.bin")
        binary.writeText("secret")
        binary.resolveSibling("secure.bin.enc").writeBytes(byteArrayOf(9, 7, 6))
        val note = local(1).copy(
            locked = true, protection = NoteProtection.ENCRYPTED, body = "",
            files = listOf(FileAttachment("secure.bin", "test", "application/octet-stream")),
            payload = ProtectedPayload(keyId = uuid(1), wrappedLocal = "wrapped", bodyNonce = "nonce",
                bodyCiphertext = "sealed", metadataMac = "mac",
                attachments = mapOf("secure.bin" to EncryptedAttachment("nonce", 3))),
        )
        notes.insert(note)
        sync()
        val file = "memoX/v2/attachments/files/secure.bin"
        assertFalse(store.files.containsKey(file))
        val sealedPath = store.files.keys.single { it.startsWith("memoX/v2/attachments/files/") }
        assertTrue(sealedPath.endsWith(".enc"))
        assertArrayEquals(byteArrayOf(9, 7, 6), store.files.getValue(sealedPath).bytes)
        assertFalse(store.files.getValue(path(1)).bytes.decodeToString().contains("secret"))
        notes.deleteByUuid(uuid(1))
        tombstones.upsert(NoteTombstone(uuid(1), 30, 1, protectedContent = true))
        SecuritySession.lock()
        sync()
        assertTrue(store.files.containsKey(path(1)))
        assertFalse(store.files.containsKey(meta))
        assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
        try {
            SecuritySession.onAuthenticated()
            sync()
            assertFalse(store.files.containsKey(path(1)))
            assertFalse(store.files.containsKey(sealedPath))
            assertFalse(tombstones.get(uuid(1))!!.pendingRemote)
        } finally {
            SecuritySession.lock()
        }
    }

    @Test fun incompleteAttachmentAndChangedLocalStateAbortRestoration() = runBlocking {
        val id = notes.insert(local(1))
        val incoming = JSONObject(remote(1, 2, "server")).put("files",
            """[{"localName":"missing.bin","mimeType":"application/octet-stream"}]""")
        store.seed(path(1), incoming.toString())
        assertTrue(runCatching { sync() }.isFailure)
        assertEquals("abc", notes.getByUuid(uuid(1))!!.body)
        store.seed(path(1), remote(1, 2, "server"))
        store.beforeFinish = { runBlocking { notes.insert(local(1).copy(id = id, body = "unsent", version = 3)) } }
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertEquals("unsent", notes.getByUuid(uuid(1))!!.body)
    }

    @Test fun uploadCannotHideRemoteChangesFromNextMerge() = runBlocking {
        notes.insert(local(1))
        sync()
        store.seed(path(1), remote(1, 2, "from server"))
        sync(SyncMode.UPLOAD)
        assertEquals("abc", notes.getByUuid(uuid(1))!!.body)
        sync()
        assertEquals("from server", notes.getByUuid(uuid(1))!!.body)
        assertEquals(1, notes.count())
    }

    private fun awaitWrites(model: androidx.lifecycle.ViewModel) {
        val writes = model.viewModelScope.coroutineContext.job.children.toList()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        try {
            while (writes.any { !it.isCompleted } && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue(writes.all { it.isCompleted && !it.isCancelled })
        } finally {
            for (job in writes) if (!job.isCompleted) job.cancel()
        }
    }

    private suspend fun withSharedAttachments(check: suspend (BaseNote, File, File) -> Unit) {
        val file = app.getCurrentFilesDirectory().resolve("shared.bin").apply { writeText("document") }
        val audio = app.getCurrentAudioDirectory().resolve("shared.m4a").apply { writeText("voice") }
        val row = local(1).copy(
            files = listOf(FileAttachment(file.name, "document.bin", "application/octet-stream")),
            audios = listOf(Audio(audio.name, 100L, 10L)),
        )
        val id = notes.insert(row)
        ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", NotNullLiveData(db))
        try {
            check(notes.get(id)!!, file, audio)
        } finally {
            ReflectionHelpers.setStaticField(MemoXDatabase::class.java, "instance", null)
        }
    }

    @Test fun deletingAConflictKeepsTheWinnersFilesUntilItsLastReferenceIsRemoved() = runBlocking {
        withSharedAttachments { row, file, audio ->
            sync()
            val other = JSONObject(store.files.getValue(path(1)).bytes.decodeToString())
                .put("body", "remote").put("version", 2)
            notes.insert(row.copy(body = "local", version = 3))
            store.seed(path(1), other.toString())
            sync()
            val conflict = notes.getAllForSync().single { it.uuid != row.uuid }
            assertEquals(row.files, conflict.files)
            assertEquals(row.audios, conflict.audios)
            val model = BaseNoteModel(app)
            model.actionMode.add(conflict.id, conflict)
            model.deleteSelectedBaseNotes { false }
            assertNull(notes.get(conflict.id))
            assertEquals("local", notes.get(row.id)!!.body)
            assertEquals("document", file.readText())
            assertEquals("voice", audio.readText())
            model.actionMode.add(row.id, row)
            model.deleteSelectedBaseNotes { false }
            assertFalse(file.exists())
            assertFalse(audio.exists())
        }
    }

    @Test fun cleaningTrashDuringUndoCannotRetireTheRestoredRecording() = runBlocking {
        withSharedAttachments { row, file, audio ->
            val other = notes.insert(local(2).copy(folder = Folder.DELETED, files = row.files, audios = row.audios))
            val model = BaseNoteModel(app)
            model.actionMode.add(row.id, row)
            val start = CompletableDeferred<Unit>()
            val purge = async(start = CoroutineStart.UNDISPATCHED) {
                start.await()
                app.purgeTrash()
            }
            model.deleteSelectedBaseNotes {
                start.complete(Unit)
                kotlinx.coroutines.yield()
                assertFalse(purge.isCompleted)
                true
            }
            assertEquals(1, purge.await())
            assertNull(notes.get(other))
            assertEquals(row.files, notes.get(row.id)!!.files)
            assertEquals("document", file.readText())
            assertEquals("voice", audio.readText())
        }
    }

    @Test fun encryptedAndPlainAttachmentsWithTheSameLogicalNameUseSeparateFiles() = runBlocking {
        withSharedAttachments { row, file, audio ->
            val encrypted = file.resolveSibling("${file.name}.enc").apply { writeText("sealed") }
            val id = notes.insert(local(2).copy(folder = Folder.DELETED, protection = NoteProtection.ENCRYPTED,
                locked = true, files = row.files))
            val model = BaseNoteModel(app)
            model.actionMode.add(id, notes.get(id)!!)
            model.deleteSelectedBaseNotes { false }
            assertFalse(encrypted.exists())
            assertEquals("document", file.readText())
            assertEquals("voice", audio.readText())
        }
    }

    @Test fun editingOneNotePreservesAnotherNotesReferencesByDirectoryAndLocalName() = runBlocking {
        withSharedAttachments { row, file, audio ->
            notes.insert(local(2).copy(folder = Folder.ARCHIVED,
                files = listOf(row.files.single().copy(originalName = "renamed")),
                audios = listOf(row.audios.single().copy(duration = 200L))))
            val model = MemoXModel(app)
            model.setState(row.id)
            model.deleteFiles(ArrayList(row.files))
            model.deleteAudio(row.audios.single())
            awaitWrites(model)
            assertTrue(notes.get(row.id)!!.files.isEmpty())
            assertTrue(notes.get(row.id)!!.audios.isEmpty())
            assertEquals("document", file.readText())
            assertEquals("voice", audio.readText())
        }
    }

    @Test fun deletingFromEditorPreservesFilesInTrashUntilPurgeCommits() = runBlocking {
        withSharedAttachments { row, file, audio ->
            val id = notes.insert(local(2).copy(folder = Folder.DELETED, files = row.files, audios = row.audios))
            val prefs = MemoXPreferences.getInstance(app)
            val old = prefs.autoRemoveDeletedNotesAfterDays.value
            try {
                val editor = MemoXModel(app)
                editor.setState(row.id)
                editor.deleteBaseNote()
                assertNull(notes.get(row.id))
                assertEquals("document", file.readText())
                assertEquals("voice", audio.readText())
                prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = true, autoSync = false)
                prefs.autoRemoveDeletedNotesAfterDays.save(1)
                shadowOf(Looper.getMainLooper()).idle()
                db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_purge BEFORE DELETE ON BaseNote
                    BEGIN SELECT RAISE(ABORT, 'rejected'); END""")
                assertEquals(androidx.work.ListenableWorker.Result.failure(), app.removeOldDeletedNotes())
                assertNotNull(notes.get(id))
                assertNull(tombstones.get(uuid(2)))
                assertEquals("document", file.readText())
                assertEquals("voice", audio.readText())
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_purge")
                assertEquals(androidx.work.ListenableWorker.Result.success(), app.removeOldDeletedNotes())
                assertNull(notes.get(id))
                assertTrue(tombstones.get(uuid(2))!!.pendingRemote)
                assertFalse(file.exists())
                assertFalse(audio.exists())
            } finally {
                prefs.configureSync(MemoXPreferences.PROVIDER_WEBDAV, enabled = false, autoSync = false)
                prefs.autoRemoveDeletedNotesAfterDays.save(old)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test fun manualAndScheduledTrashCleanupPreserveSharedBytesAndRetireUniqueOnes() = runBlocking {
        withSharedAttachments { row, file, audio ->
            val prefs = MemoXPreferences.getInstance(app)
            val old = prefs.autoRemoveDeletedNotesAfterDays.value
            try {
                prefs.autoRemoveDeletedNotesAfterDays.save(1)
                shadowOf(Looper.getMainLooper()).idle()
                val image = app.getCurrentImagesDirectory().resolve(file.name).apply { writeText("photo") }
                val trash = local(2).copy(folder = Folder.DELETED, files = row.files, audios = row.audios,
                    images = listOf(FileAttachment(image.name, "photo.png", "image/png")))
                val id = notes.insert(trash)
                app.removeOldDeletedNotes()
                assertNull(notes.get(id))
                assertFalse(image.exists())
                assertEquals("document", file.readText())
                assertEquals("voice", audio.readText())
                val second = notes.insert(trash.copy(images = emptyList(), modifiedTimestamp = System.currentTimeMillis()))
                app.removeOldDeletedNotes()
                assertNotNull(notes.get(second))
                val model = BaseNoteModel(app)
                model.deleteAllTrashedBaseNotes()
                awaitWrites(model)
                assertNull(notes.get(second))
                assertEquals("document", file.readText())
                assertEquals("voice", audio.readText())
            } finally {
                prefs.autoRemoveDeletedNotesAfterDays.save(old)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test fun deletingOneReferenceKeepsSharedFilesOnBothSides() = runBlocking {
        val file = app.getCurrentFilesDirectory().resolve("shared.bin").apply { writeText("keep") }
        val files = listOf(FileAttachment(file.name, file.name, "application/octet-stream"))
        notes.insert(local(1).copy(files = files))
        notes.insert(local(2).copy(files = files))
        sync()
        store.seed(meta, """{"schema":2,"tombstones":[{"uuid":"${uuid(1)}","deletedAt":40,"version":1}]}""")
        sync()
        assertNull(notes.getByUuid(uuid(1)))
        assertEquals("keep", file.readText())
        assertEquals("keep", store.files.getValue("memoX/v2/attachments/files/shared.bin").bytes.decodeToString())
    }

    @Test fun higherLocalVersionKeepsOriginalIdentityAndRemoteConflictIsPublished() = runBlocking {
        val id = notes.insert(local(1))
        sync()
        notes.insert(local(1).copy(id = id, body = "edited", version = 3))
        store.seed(path(1), remote(1, 2, "cloud"))
        sync()
        assertEquals("edited", JSONObject(store.files.getValue(path(1)).bytes.decodeToString()).getString("body"))
        val copy = notes.getAllForSync().single { it.id != id }
        assertEquals("cloud", JSONObject(store.files.getValue("$folder/${copy.uuid}.json").bytes.decodeToString()).getString("body"))
    }

    @Test fun refusedDeleteRemainsPendingUntilRetry() = runBlocking {
        store.seed(path(1), remote(1))
        tombstones.upsert(NoteTombstone(uuid(1), 50, 1))
        store.failDelete = true
        assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
        assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
        assertTrue(store.files.containsKey(path(1)))
        store.failDelete = false
        sync()
        assertFalse(tombstones.get(uuid(1))!!.pendingRemote)
        assertFalse(store.files.containsKey(path(1)))
    }

    @Test fun corruptedIndexAndManualUploadCannotEraseRemoteOnlyNotes() = runBlocking {
        store.seed(path(1), remote(1))
        sync()
        app.cacheDir.resolve("v2-sync-index.json").writeText("broken")
        store.resetCounts()
        sync()
        assertEquals(listOf(path(1)), store.gets)
        notes.deleteByUuid(uuid(1))
        notes.insert(local(2))
        sync(SyncMode.UPLOAD)
        assertNull(notes.getByUuid(uuid(1)))
        assertTrue(store.files.containsKey(path(1)) && store.files.containsKey(path(2)))
        assertTrue(store.deletes.isEmpty())
    }

    @Test fun disconnectedDevicesMergeConcurrentChangesDeleteAndRecoverFromBackup() = runBlocking {
        val second = object : ContextWrapper(app) {
            override fun getCacheDir(): File = File(app.cacheDir, "device-b").apply { mkdirs() }
        }
        val other = Room.inMemoryDatabaseBuilder(second, MemoXDatabase::class.java).allowMainThreadQueries().build()
        try {
            val otherNotes = other.getBaseNoteDao()
            suspend fun syncOther() = V2Sync(second, other, store, "server-a").run(SyncMode.BOTH)
            val id = notes.insert(local(1))
            assertEquals(1, V2Sync(app, db, store, "server-a").run(SyncMode.BOTH).uploaded)
            assertEquals(1, syncOther().downloaded)
            store.offline = true
            otherNotes.insert(otherNotes.getByUuid(uuid(1))!!.copy(body = "B", version = 2))
            notes.insert(local(1).copy(id = id, body = "A", version = 3))
            assertTrue(runCatching { syncOther() }.exceptionOrNull() is IOException)
            assertEquals("B", otherNotes.getByUuid(uuid(1))!!.body)
            store.offline = false
            sync()
            syncOther()
            sync()
            assertEquals(setOf("A", "B"), notes.getAllForSync().map { it.body }.toSet())
            assertEquals(notes.getAllForSync().associate { it.uuid to it.body },
                otherNotes.getAllForSync().associate { it.uuid to it.body })
            val backup = otherNotes.getByUuid(uuid(1))!!
            notes.deleteByUuid(uuid(1))
            tombstones.upsert(NoteTombstone(uuid(1), 50, 3))
            store.offline = true
            assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
            assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
            store.offline = false
            sync()
            assertTrue(syncOther().changed)
            assertNull(otherNotes.getByUuid(uuid(1)))
            otherNotes.insert(backup.copy(id = 0, modifiedTimestamp = 60, version = 4))
            syncOther()
            sync()
            assertEquals("A", notes.getByUuid(uuid(1))!!.body)
            assertNull(tombstones.get(uuid(1)))
            store.resetCounts()
            assertFalse(syncOther().changed)
            assertFalse(V2Sync(app, db, store, "server-a").run(SyncMode.BOTH).changed)
            assertTrue(store.puts.isEmpty() && store.gets.isEmpty() && store.deletes.isEmpty())
        } finally {
            other.close()
        }
    }

    @Test fun lostWebDavDeletionReplyDoesNotResurrectNoteOrLoseOfflineEdits() = runBlocking {
        val peer = object : ContextWrapper(app) {
            override fun getCacheDir() = File(app.cacheDir, "http-peer").apply { mkdirs() }
            override fun getSharedPreferences(name: String?, mode: Int) = app.getSharedPreferences("peer-$name", mode)
        }
        val peerDb = Room.inMemoryDatabaseBuilder(peer, MemoXDatabase::class.java).allowMainThreadQueries().build()
        val peerNotes = peerDb.getBaseNoteDao()
        try {
            LoopbackDav().use { dav ->
                suspend fun pullPush(context: ContextWrapper, database: MemoXDatabase): SyncSummary {
                    val traffic = SyncTraffic()
                    val result = V2Sync(context, database, dav.client(context.cacheDir, traffic), dav.url).run(SyncMode.BOTH)
                    val report = traffic.report(result, null)
                    assertTrue(report.sentBytes > 0 && report.receivedBytes > 0)
                    return result
                }
                suspend fun a() = pullPush(app, db)
                suspend fun b() = pullPush(peer, peerDb)
                val initial = local(1)
                val id = notes.insert(initial)
                assertEquals(1, a().uploaded)
                assertEquals(1, b().downloaded)
                dav.disconnected = true
                notes.insert(initial.copy(id = id, body = "甲", version = 3))
                peerNotes.insert(peerNotes.getByUuid(uuid(1))!!.copy(body = "乙", version = 2))
                assertTrue(runCatching { b() }.exceptionOrNull() is IOException)
                assertEquals("乙", peerNotes.getByUuid(uuid(1))!!.body)
                dav.disconnected = false
                a()
                b()
                a()
                val agreed = notes.getAllForSync().associate { it.uuid to it.body }
                assertEquals(listOf("乙", "甲").sorted(), agreed.values.sorted())
                assertEquals(agreed, peerNotes.getAllForSync().associate { it.uuid to it.body })
                val backup = peerNotes.getByUuid(uuid(1))!!
                notes.deleteByUuid(uuid(1))
                tombstones.upsert(NoteTombstone(uuid(1), 50, 3))
                dav.dropMetadataReply = true
                assertTrue(runCatching { a() }.exceptionOrNull() is IOException)
                assertTrue(tombstones.get(uuid(1))!!.pendingRemote)
                // B has not seen the deletion yet. The accepted tombstone must beat the old HTTP resource.
                b()
                assertNull(peerNotes.getByUuid(uuid(1)))
                a()
                assertFalse(tombstones.get(uuid(1))!!.pendingRemote)
                assertNull(notes.getByUuid(uuid(1)))
                peerNotes.insert(backup.copy(id = 0, modifiedTimestamp = 60, version = 4))
                b()
                a()
                assertEquals(agreed, notes.getAllForSync().associate { it.uuid to it.body })
                assertNull(tombstones.get(uuid(1)))
                val last = dav.requests.size
                assertFalse(b().changed)
                assertFalse(a().changed)
                assertEquals(listOf("PROPFIND", "REPORT", "PROPFIND", "REPORT"), dav.requests.drop(last))
            }
        } finally {
            peerDb.close()
        }
    }

    private fun seedFile(i: Int, name: String): File {
        val note = local(i).copy(files = listOf(FileAttachment(name, name, "application/octet-stream")))
        store.seed(path(i), V2NoteCodec.encode(note).decodeToString())
        store.seed("memoX/v2/attachments/files/$name", "data-$i")
        return app.getCurrentFilesDirectory().resolve(name)
    }

    @Test fun racingEditCanRecoverOnlyOnlineAttachmentAfterRemoteDeletion() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val file = seedFile(1, "only-online.bin")
        sync()
        val edited = notes.getByUuid(uuid(1))!!.copy(body = "new", modifiedTimestamp = 60, version = 3)
        assertFalse(file.exists())
        store.seed(meta, """{"schema":2,"tombstones":[{"uuid":"${uuid(1)}","deletedAt":40,"version":1}]}""")
        store.beforeFinish = { runBlocking { notes.insert(edited) } }
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        store.beforeFinish = null
        sync()
        assertEquals("new", notes.getByUuid(uuid(1))!!.body)
        assertEquals("data-1", store.files.getValue("memoX/v2/attachments/files/only-online.bin").bytes.decodeToString())
        assertEquals("data-1", file.readText())
        assertFalse(DeferredAttachments.pending(app, uuid(1)))
    }

    @Test fun preparedQueueKeepsBothRevisionsUntilRoomCommits() = runBlocking {
        val a = "memoX/v2/attachments/files/a"
        val b = "memoX/v2/attachments/files/b"
        val key = uuid(1)
        DeferredAttachments.commitWithNotes(app, "target", mapOf(key to setOf(fingerprint(a)))) {
            notes.insert(local(1))
        }
        DeferredAttachments.commitWithNotes(app, "target", mapOf(key to setOf(fingerprint(b)))) {
            assertTrue(DeferredAttachments.isQueued(app, key, a))
            assertTrue(DeferredAttachments.isQueued(app, key, b))
        }
        assertFalse(DeferredAttachments.isQueued(app, key, a))
        assertTrue(DeferredAttachments.isQueued(app, key, b))
    }

    @Test fun failedLocalCommitKeepsPriorDownloadIntentAndDiscardsUncommittedIntents() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val first = seedFile(1, "keep.bin")
        sync()
        store.seed(path(1), remote(1, 2, "no file"))
        seedFile(2, "new.bin")
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_insert BEFORE INSERT ON BaseNote
            WHEN NEW.uuid = '${uuid(2)}' BEGIN SELECT RAISE(ABORT, 'rejected'); END""")
        assertTrue(runCatching { sync() }.isFailure)
        assertNull(notes.getByUuid(uuid(2)))
        assertFalse(DeferredAttachments.pending(app, uuid(2)))
        assertTrue(DeferredAttachments.fetch(app, db, store, "server-a", uuid(1)))
        assertEquals("data-1", first.readText())
    }

    @Test fun rejectedEncryptedRevisionCannotReplacePublishedCiphertext() = runBlocking {
        val name = "race.bin"
        val file = app.getCurrentFilesDirectory().resolve("$name.enc")
        fun sealed(nonce: String, version: Long): BaseNote {
            val data = JSONObject(remote(1, version, ""))
                .put("locked", true).put("protection", "ENCRYPTED")
                .put("files", """[{"localName":"$name","mimeType":"application/octet-stream"}]""")
                .put("payload", JSONObject("""{"v":1,"alg":"AES-256-GCM","keyId":"key","localKey":"wrapped",
                    "bodyNonce":"nonce","bodyCt":"sealed","metaMac":"mac","attachments":{"$name":{"nonce":"$nonce","size":3}}}"""))
            return V2NoteCodec.decode(data.toString().toByteArray(), uuid(1))
        }
        val id = notes.insert(sealed("old", 1))
        file.writeText("old")
        sync()
        notes.insert(sealed("ours", 2).copy(id = id))
        file.writeText("our")
        val winner = sealed("theirs", 3)
        store.beforeAttachmentList = {
            file.writeText("new")
            store.beforeAttachmentList = null
            SyncAttachments(app, store).use { it.upload(winner, sealed("old", 1)) }
            store.seed(path(1), V2NoteCodec.encode(winner).decodeToString())
            file.writeText("our")
        }
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertEquals("our", file.readText())
        sync(SyncMode.DOWNLOAD)
        assertEquals("new", file.readText())
        assertEquals("theirs", notes.getByUuid(uuid(1))!!.payload!!.attachments.getValue(name).nonce)
    }

    @Test fun openingOneNoteFetchesOnlyItsMissingFilesAndKeepsOfflineEdits() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val first = seedFile(1, "first.bin")
        val second = seedFile(2, "second.bin")
        sync()
        assertFalse(first.exists() || second.exists())
        assertTrue(DeferredAttachments.pending(app, uuid(1)))
        assertEquals(setOf(path(1), path(2)), store.gets.toSet())
        assertTrue(DeferredAttachments.hasPending(app, notes.getAllForSync()))
        val edited = notes.getByUuid(uuid(1))!!.copy(body = "kept", version = 2)
        notes.insert(edited)
        sync()
        store.resetCounts()
        store.offline = true
        assertTrue(runCatching { DeferredAttachments.fetch(app, db, store, "server-a", uuid(1)) }.isFailure)
        assertTrue(DeferredAttachments.pending(app, uuid(1)))
        assertFalse(first.exists())
        store.offline = false
        assertFalse(DeferredAttachments.fetch(app, db, store, "server-b", uuid(1)))
        assertTrue(store.gets.isEmpty())
        assertTrue(DeferredAttachments.fetch(app, db, store, "server-a", uuid(1)))
        assertEquals(listOf("memoX/v2/attachments/files/first.bin"), store.gets)
        assertEquals("data-1", first.readText())
        assertFalse(second.exists())
        assertEquals("kept", notes.getByUuid(uuid(1))!!.body)
        assertFalse(DeferredAttachments.pending(app, uuid(1)))
        store.resetCounts()
        SyncJournal.setLazyAttachments(app, false)
        sync()
        assertEquals(listOf("memoX/v2/attachments/files/second.bin"), store.gets)
        assertEquals("data-2", second.readText())
        assertFalse(DeferredAttachments.pending(app, uuid(2)))
        assertFalse(DeferredAttachments.hasPending(app, notes.getAllForSync()))
    }

    @Test fun newTargetCannotRebindOrRemoveAnOutstandingDownload() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val file = seedFile(1, "same.bin")
        sync()
        val original = notes.getByUuid(uuid(1))!!
        val other = MemoryStore().apply {
            seed(path(1), remote(1, 3, "another account"))
            seed("memoX/v2/attachments/files/same.bin", "not ours")
        }
        for (mode in SyncMode.entries) {
            val failure = runCatching { V2Sync(app, db, other, "server-b").run(mode) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(other.lists.isEmpty() && other.puts.isEmpty() && other.gets.isEmpty())
            assertTrue(DeferredAttachments.belongsTo(app, original.uuid, "server-a"))
            assertEquals(original, notes.getByUuid(original.uuid))
        }
        assertTrue(DeferredAttachments.fetch(app, db, store, "server-a", original.uuid))
        assertEquals("data-1", file.readText())
    }

    @Test fun localConflictCopyInheritsDeferredFilesWhenRemoteDropsThem() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val file = seedFile(1, "local-only.bin")
        sync()
        val row = notes.getByUuid(uuid(1))!!
        notes.insert(row.copy(body = "offline", version = 2))
        store.seed(path(1), remote(1, 3, "cloud"))
        sync()
        val copy = notes.getAllForSync().single { it.uuid != row.uuid }
        assertEquals("offline", copy.body)
        assertEquals("cloud", notes.getByUuid(row.uuid)!!.body)
        assertFalse(file.exists())
        assertFalse(DeferredAttachments.pending(app, row.uuid))
        assertTrue(DeferredAttachments.belongsTo(app, copy.uuid, "server-a"))
        assertTrue(DeferredAttachments.fetch(app, db, store, "server-a", copy.uuid))
        assertEquals("data-1", file.readText())
    }

    @Test fun replacingAnAttachmentDuringDownloadDoesNotInstallTheDiscardedFile() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val file = seedFile(1, "old.bin")
        sync()
        val note = notes.getByUuid(uuid(1))!!
        val failure = runCatching {
            DeferredAttachments.fetch(app, db, store, "server-a", uuid(1)) {
                throw SyncConflict()
            }
        }
        assertTrue(failure.exceptionOrNull() is SyncConflict)
        assertFalse(file.exists())
        assertTrue(DeferredAttachments.pending(app, uuid(1)))
        notes.insert(note.copy(files = emptyList(), version = 2))
        store.resetCounts()
        assertTrue(DeferredAttachments.fetch(app, db, store, "server-a", uuid(1)))
        assertTrue(store.gets.isEmpty())
        assertFalse(DeferredAttachments.pending(app, uuid(1)))
    }

    @Test fun explicitDownloadAlwaysRestoresFilesAndFailedPublicationNeverQueuesDownloads() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val file = seedFile(1, "backup.bin")
        store.failFinish = true
        assertTrue(runCatching { sync() }.exceptionOrNull() is SyncConflict)
        assertFalse(DeferredAttachments.pending(app, uuid(1)))
        assertNull(notes.getByUuid(uuid(1)))
        store.failFinish = false
        sync()
        assertFalse(file.exists())
        sync(SyncMode.DOWNLOAD)
        assertEquals("data-1", file.readText())
        assertFalse(DeferredAttachments.pending(app, uuid(1)))
    }

    @Test fun lazyModeNeverDefersEncryptedBytesOrAcceptsMissingReferences() = runBlocking {
        SyncJournal.setLazyAttachments(app, true)
        val name = "cipher.bin"
        val note = local(4).copy(
            locked = true, protection = NoteProtection.ENCRYPTED, body = "",
            files = listOf(FileAttachment(name, name, "application/octet-stream")),
            payload = ProtectedPayload(keyId = uuid(4), wrappedLocal = "wrapped", bodyNonce = "nonce",
                bodyCiphertext = "sealed", metadataMac = "mac", attachments = mapOf(name to EncryptedAttachment("nonce", 3))),
        )
        store.seed(path(4), V2NoteCodec.encode(note, versionedFiles = false).decodeToString())
        store.seed("memoX/v2/attachments/files/$name.enc", "xyz")
        sync()
        assertEquals("xyz", app.getCurrentFilesDirectory().resolve("$name.enc").readText())
        assertFalse(DeferredAttachments.pending(app, uuid(4)))
        seedFile(2, "gone.bin")
        store.files.remove("memoX/v2/attachments/files/gone.bin")
        assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
        assertNull(notes.getByUuid(uuid(2)))
    }

    private class MemoryStore : SyncStore {
        val files = mutableMapOf<String, RemoteData>()
        val lists = mutableListOf<String>()
        val gets = mutableListOf<String>()
        val puts = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        var bytes = 0
        var failFinish = false
        var offline = false
        var failDelete = false
        var beforeAttachmentList: (() -> Unit)? = null
        var unknownSize: String? = null
        var failPath: String? = null
        var beforePut: (() -> Unit)? = null
        var beforeFinish: (() -> Unit)? = null
        var lastIfMatch: String? = null
        private var revision = 0
        fun seed(path: String, json: String, tag: String? = "\"${++revision}\"") {
            files[path] = RemoteData(json.toByteArray(), tag)
        }
        fun resetCounts() {
            lists.clear()
            gets.clear()
            puts.clear()
            deletes.clear()
            bytes = 0
        }
        override fun testConnection() = error("unexpected probe")
        override fun list(path: String): List<RemoteFile> {
            if (offline) throw IOException("Disconnected")
            lists.add(path)
            if (path.startsWith("memoX/v2/attachments/")) beforeAttachmentList?.invoke()
            return files.filterKeys { it.substringBeforeLast('/') == path }.map { (key, data) ->
                RemoteFile(key.substringAfterLast('/'), if (key == unknownSize) -1L else data.bytes.size.toLong(), data.etag)
            }
        }
        override fun read(path: String): RemoteData? {
            gets.add(path)
            return files[path]?.also { bytes += it.bytes.size }
        }
        override fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): String {
            beforePut?.invoke()
            if (path == failPath) throw IOException("Interrupted publication")
            if ((createOnly && path in files) || (ifMatch != null && ifMatch != files[path]?.etag)) throw SyncConflict()
            if (path !in files && !createOnly) throw IOException("Missing create precondition")
            puts.add(path)
            lastIfMatch = ifMatch
            val tag = "\"${++revision}\""
            files[path] = RemoteData(bytes, tag)
            return tag
        }
        override fun delete(path: String, ifMatch: String?) {
            if (failDelete) throw IOException("DELETE failed")
            if (ifMatch != null && files[path]?.etag != ifMatch) throw SyncConflict()
            deletes.add(path)
            files.remove(path)
        }
        override fun finish() {
            beforeFinish?.invoke()
            if (failFinish) throw SyncConflict()
        }
    }
}
