package cool.hin.memox.presentation.viewmodel

import android.app.Application
import android.text.SpannableStringBuilder
import androidx.test.core.app.ApplicationProvider
import cool.hin.memox.data.model.Audio
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.FileAttachment
import cool.hin.memox.data.model.Folder
import cool.hin.memox.data.model.Type
import cool.hin.memox.data.sync.DeferredAttachments
import cool.hin.memox.data.sync.missingFiles
import cool.hin.memox.presentation.IMAGE_PLACEHOLDER
import cool.hin.memox.presentation.bindInlineImages
import cool.hin.memox.presentation.inlineImageAttachments
import cool.hin.memox.utils.CompressUtility
import cool.hin.memox.utils.changehistory.EditTextState
import cool.hin.memox.utils.getCurrentFilesDirectory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class EditorAttachmentsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val first = FileAttachment("a.png", "photo.png", "image/png")
    private val second = FileAttachment("b.png", "photo.png", "image/png")

    @Test fun offlineImagesFollowMovesAndCompressedUndo() {
        val content = "x".repeat(CompressUtility.COMPRESSION_THRESHOLD)
        val text = SpannableStringBuilder("$IMAGE_PLACEHOLDER$content$IMAGE_PLACEHOLDER")
        text.bindInlineImages(listOf(first, second))
        val moved = text.subSequence(0, 1)
        text.delete(0, 1)
        text.append(moved)
        assertEquals(listOf(second, first), text.inlineImageAttachments())
        val before = EditTextState(text, 0)
        text.delete(text.lastIndex, text.length)
        assertEquals(listOf(second), text.inlineImageAttachments())
        assertEquals(listOf(second, first), before.getEditableText().inlineImageAttachments())
    }

    @Test fun lockChecksLiveAttachmentsWhenQueueOutlivesDeletedFiles() = runBlocking {
        val file = FileAttachment("missing.txt", "file.txt", "text/plain")
        val audio = Audio("recording.m4a", 10L, 50L)
        val original = BaseNote(
            id = 1, type = Type.NOTE, folder = Folder.NOTES, color = BaseNote.COLOR_DEFAULT,
            title = "", pinned = false, timestamp = 1, modifiedTimestamp = 1, labels = emptyList(),
            body = IMAGE_PLACEHOLDER.toString(), spans = emptyList(), items = emptyList(),
            images = listOf(first), files = listOf(file), audios = listOf(audio),
            reminders = emptyList(), isPinnedToStatus = false, uuid = "queued-note",
        )
        DeferredAttachments.commitWithNotes(app, "target", mapOf(original.uuid to original.missingFiles(app))) {
            assertTrue(DeferredAttachments.pending(app, original.uuid))
        }
        assertTrue(original.hasPendingAttachments(app, listOf(first), emptyList(), emptyList()))
        assertTrue(original.hasPendingAttachments(app, emptyList(), emptyList(), listOf(audio)))
        assertFalse(original.hasPendingAttachments(app, emptyList(), emptyList(), emptyList()))
        assertTrue(original.hasPendingAttachments(app, emptyList(), listOf(file), emptyList()))
        app.getCurrentFilesDirectory().resolve(file.localName).writeText("available")
        assertFalse(original.hasPendingAttachments(app, emptyList(), listOf(file), emptyList()))
    }
}
