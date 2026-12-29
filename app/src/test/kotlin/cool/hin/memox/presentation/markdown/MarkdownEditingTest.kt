package cool.hin.memox.presentation.markdown

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.URLSpan
import android.view.ActionMode
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
import android.view.textclassifier.TextClassifier
import android.widget.EditText
import android.widget.ListView
import androidx.core.view.allViews
import cool.hin.memox.R
import cool.hin.memox.databinding.ActivityEditBinding
import cool.hin.memox.data.model.FileAttachment
import cool.hin.memox.presentation.InlineImageSpan
import cool.hin.memox.presentation.IMAGE_PLACEHOLDER
import cool.hin.memox.presentation.attachDownloadedImages
import cool.hin.memox.presentation.bindInlineImages
import cool.hin.memox.presentation.inlineImageAttachments
import cool.hin.memox.presentation.activity.main.fragment.settings.showPairingDialog
import cool.hin.memox.presentation.activity.note.configureSourceActions
import cool.hin.memox.presentation.activity.note.setupBodySpace
import cool.hin.memox.presentation.activity.note.showNoteLabelDialog
import cool.hin.memox.presentation.view.note.LinkCardSpan
import cool.hin.memox.utils.LinkMovementMethod
import cool.hin.memox.utils.changehistory.ChangeHistory
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownEditingTest {
    class Host : Activity() {
        var mode: ActionMode? = null
        override fun onActionModeStarted(mode: ActionMode) {
            super.onActionModeStarted(mode)
            this.mode = mode
        }

        override fun onActionModeFinished(mode: ActionMode) {
            super.onActionModeFinished(mode)
            if (this.mode === mode) this.mode = null
        }
    }

    private val activity =
        Robolectric.buildActivity(Host::class.java).setup().windowFocusChanged(true).get().apply {
            setTheme(R.style.AppTheme)
        }
    private val main = shadowOf(Looper.getMainLooper())
    private val clipboard = activity.getSystemService(ClipboardManager::class.java)
    private val binding = ActivityEditBinding.inflate(activity.layoutInflater)
    private var openedLink: String? = null
    private val body = binding.EnterBody.apply {
        movementMethod = LinkMovementMethod(onClick = { openedLink = it.url })
        configureSourceActions(activity, isMarkdown = false)
        setTextClassifier(TextClassifier.NO_OP)
    }

    private fun showBody(text: String) {
        binding.ImageLayout.visibility = View.GONE
        binding.MainListView.visibility = View.GONE
        binding.AddItem.visibility = View.GONE
        binding.AudioRecyclerView.visibility = View.GONE
        binding.ScrollView.visibility = View.VISIBLE
        binding.setupBodySpace()
        activity.setContentView(binding.root)
        body.requestFocus()
        body.setText(text)
        body.setSelection(text.length)
        main.idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun press(field: EditText, offset: Int, long: Boolean = true) {
        val layout = field.layout
        val location = IntArray(2).also(field::getLocationInWindow)
        val x = location[0] +
            if (field.length() == 0) field.width / 2f
            else field.totalPaddingLeft + layout.getPrimaryHorizontal(offset)
        val y = location[1] + field.totalPaddingTop + layout.getLineBottom(0) / 2f
        pressWindow(x, y, long)
    }

    private fun pressBelowBody(long: Boolean = true, drag: Boolean = false) {
        val location = IntArray(2).also(body::getLocationInWindow)
        val bottom = location[1] + body.height
        val toolbar = IntArray(2).also(binding.BottomAppBarLayout::getLocationInWindow)
        assertTrue("Expected visible space below the body", bottom < toolbar[1])
        pressWindow(location[0] + body.width / 2f, (bottom + toolbar[1]) / 2f, long, drag)
    }

    private fun pressWindow(x: Float, y: Float, long: Boolean, drag: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        var touchY = y
        fun send(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, touchY, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.dispatchTouchEvent(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN)
        if (drag) {
            repeat(2) {
                main.idleFor(20, TimeUnit.MILLISECONDS)
                touchY += ViewConfiguration.get(activity).scaledTouchSlop * 3
                send(MotionEvent.ACTION_MOVE)
            }
        }
        if (long) main.idleFor(ViewConfiguration.getLongPressTimeout() + 150L, TimeUnit.MILLISECONDS)
        send(MotionEvent.ACTION_UP)
        main.idleFor(500, TimeUnit.MILLISECONDS)
    }

    private fun pasteMenu() =
        WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.allViews }
            .filterIsInstance<ListView>()
            .firstOrNull { (it.getItemAtPosition(0) as? MenuItem)?.itemId == android.R.id.paste }

    private fun choosePaste() {
        val menu = requireNotNull(pasteMenu()) { "No paste option in the open windows" }
        assertTrue(menu.performItemClick(menu.getChildAt(0), 0, menu.getItemIdAtPosition(0)))
        main.idle()
    }

    @Test
    fun longPressBelowEmptyBodyOffersPasteWhileTitleHasFocus() {
        showBody("")
        binding.EnterTitle.setText("标题")
        binding.EnterTitle.requestFocus()
        clipboard.setPrimaryClip(ClipData.newPlainText("", "正文"))
        pressBelowBody()
        assertEquals("", body.editableText.toString())
        choosePaste()
        assertTrue(body.hasFocus())
        assertEquals("正文", body.editableText.toString())
        assertEquals("标题", binding.EnterTitle.editableText.toString())
    }

    @Test
    fun pasteBelowMarkdownAppendsPlainTextWithoutOverwritingSelectionAndCanUndo() {
        showBody("alpha beta")
        body.configureSourceActions(activity, isMarkdown = true)
        val history = ChangeHistory()
        body.initHistory(history) {}
        body.setSelection(0, 5)
        val clip = SpannableString("链接").apply {
            setSpan(URLSpan("https://example.invalid"), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("", clip))
        pressBelowBody()
        assertEquals("alpha beta", body.editableText.toString())
        choosePaste()
        assertEquals("alpha beta链接", body.editableText.toString())
        assertTrue(body.editableText.getSpans(10, 12, URLSpan::class.java).isEmpty())
        history.undo()
        assertEquals("alpha beta", body.editableText.toString())
    }

    @Test
    fun tapBelowBodyMovesCaretToEndWithoutPasting() {
        showBody("alpha beta")
        clipboard.setPrimaryClip(ClipData.newPlainText("", "clip"))
        binding.EnterTitle.requestFocus()
        body.setSelection(1)
        pressBelowBody(long = false)
        assertTrue(body.hasFocus())
        assertEquals(10, body.selectionStart)
        assertEquals("alpha beta", body.editableText.toString())
        assertEquals(null, pasteMenu())
    }

    @Test
    fun scrollingFromBelowBodyCancelsLongPress() {
        showBody("alpha beta")
        clipboard.setPrimaryClip(ClipData.newPlainText("", "clip"))
        binding.ScrollView.setPadding(0, 0, 0, binding.BottomAppBarLayout.height)
        binding.EnterTitle.minHeight = binding.ScrollView.height
        main.idleFor(100, TimeUnit.MILLISECONDS)
        binding.ScrollView.scrollTo(0, binding.ContentLayout.height)
        val before = binding.ScrollView.scrollY
        pressBelowBody(drag = true)
        assertTrue(binding.ScrollView.scrollY < before)
        assertEquals(null, pasteMenu())
        assertEquals("alpha beta", body.editableText.toString())
    }

    @Test fun downloadedImageUsesTheLivePlaceholderAndPreservesNewEditsAndSelection() {
        showBody("abc$IMAGE_PLACEHOLDER")
        val text = body.editableText
        val image = FileAttachment("one.png", "photo.png", "image/png")
        val reference = text.bindInlineImages(listOf(image)).single()
        text.insert(0, "new ")
        body.setSelection(6, 4)
        val drawable = android.graphics.drawable.ColorDrawable().apply { setBounds(0, 0, 2, 2) }
        val imageSpan = InlineImageSpan(drawable, image)
        text.attachDownloadedImages(listOf(reference to imageSpan))
        assertEquals("new abc$IMAGE_PLACEHOLDER", text.toString())
        assertEquals(7, text.getSpanStart(imageSpan))
        assertEquals(6, body.selectionStart)
        assertEquals(4, body.selectionEnd)
        text.delete(7, 8)
        text.attachDownloadedImages(listOf(reference to imageSpan))
        assertEquals("new abc", text.toString())
        assertEquals(-1, text.getSpanStart(imageSpan))
    }

    @Test fun downloadAfterOfflineDeleteOnlyRendersTheSurvivingImage() {
        showBody("$IMAGE_PLACEHOLDER text $IMAGE_PLACEHOLDER")
        val text = body.editableText
        val first = FileAttachment("a.png", "photo.png", "image/png")
        val second = FileAttachment("b.png", "photo.png", "image/png")
        val (a, b) = text.bindInlineImages(listOf(first, second))
        text.delete(0, 1)
        text.insert(0, "new ")
        body.setSelection(4, 1)
        assertEquals(listOf(second), text.inlineImageAttachments())

        val drawable = android.graphics.drawable.ColorDrawable().apply { setBounds(0, 0, 2, 2) }
        val stale = InlineImageSpan(drawable, first)
        val live = InlineImageSpan(drawable, second)
        text.attachDownloadedImages(listOf(a to stale, b to live))
        assertEquals(-1, text.getSpanStart(stale))
        assertEquals(text.lastIndex, text.getSpanStart(live))
        assertEquals("new  text $IMAGE_PLACEHOLDER", text.toString())
        assertEquals(4, body.selectionStart)
        assertEquals(1, body.selectionEnd)
    }

    @Test fun lateDownloadFollowsMovedImageAndSkipsReplacedPlaceholder() {
        showBody("$IMAGE_PLACEHOLDER-$IMAGE_PLACEHOLDER")
        val text = body.editableText
        val first = FileAttachment("a.png", "photo.png", "image/png")
        val second = FileAttachment("b.png", "photo.png", "image/png")
        val (a, b) = text.bindInlineImages(listOf(first, second))
        val moved = text.subSequence(2, 3)
        text.delete(2, 3)
        text.insert(0, moved)
        assertEquals(listOf(second, first), text.inlineImageAttachments())
        text.replace(1, 2, "replacement")
        val drawable = android.graphics.drawable.ColorDrawable().apply { setBounds(0, 0, 2, 2) }
        val stale = InlineImageSpan(drawable, first)
        val live = InlineImageSpan(drawable, second)
        text.attachDownloadedImages(listOf(a to stale, b to live))
        assertEquals(0, text.getSpanStart(live))
        assertEquals(-1, text.getSpanStart(stale))
        assertEquals(listOf(second), text.inlineImageAttachments())
    }

    @Test
    fun longPressSelectsAndCopiesOneWord() {
        showBody("alpha beta")
        press(body, 2)
        assertTrue("selection: ${body.selectionStart}..${body.selectionEnd}", body.hasSelection())
        assertTrue(body.onTextContextMenuItem(android.R.id.copy))
        assertEquals("alpha", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun longPressEmptyBodyOffersPaste() {
        clipboard.setPrimaryClip(ClipData.newPlainText("", "粘贴"))
        showBody("")
        press(body, 0)
        assertTrue(activity.mode?.menu?.findItem(android.R.id.paste) != null)
        assertTrue(body.onTextContextMenuItem(android.R.id.paste))
        assertEquals("粘贴", body.editableText.toString())
        body.selectAll()
        assertTrue(body.onTextContextMenuItem(android.R.id.cut))
        assertEquals("", body.editableText.toString())
        assertEquals("粘贴", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun markdownLongPressCopiesOneStyledWord() {
        showBody("**alpha beta**\nnext")
        body.configureSourceActions(activity, isMarkdown = true)
        val styler = MarkdownLiveStyler(body, 0, 0, 0)
        body.addOnSelectionChangeListener { _, _ -> styler.schedule() }
        styler.setEnabled(true)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        press(body, 4)
        assertTrue(body.onTextContextMenuItem(android.R.id.copy))
        assertEquals("alpha", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun markdownDoesNotOpenExistingRichTextLinksOnTouch() {
        showBody("alpha beta")
        val url = "https://example.invalid"
        body.editableText.setSpan(URLSpan(url), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        body.configureSourceActions(activity, isMarkdown = true)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        press(body, 2, long = false)
        assertEquals(null, openedLink)
        press(body, 2)
        assertTrue(body.onTextContextMenuItem(android.R.id.copy))
        assertEquals("alpha", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun switchingFormatEndsTheRichTextMenuBeforeSelectingMarkdown() {
        showBody("alpha beta")
        press(body, 2)
        val richMenu = requireNotNull(activity.mode).menu
        assertTrue((0 until richMenu.size()).any { richMenu.getItem(it).title == activity.getString(R.string.bold) })
        body.configureSourceActions(activity, isMarkdown = true)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(null, activity.mode)
        press(body, 8)
        val sourceMenu = requireNotNull(activity.mode).menu
        assertTrue((0 until sourceMenu.size()).none { sourceMenu.getItem(it).title == activity.getString(R.string.bold) })
        assertTrue(body.onTextContextMenuItem(android.R.id.copy))
        assertEquals("beta", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun historyRestoresLinkCardsOnlyInRichText() {
        val url = "https://example.invalid/history"
        // Seed the app's preview cache so restoring a card never needs a network request.
        val key = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val cache = activity.cacheDir.resolve("link_previews").apply { mkdirs() }
        cache.resolve("$key.json").writeText("""{"title":"Example"}""")
        showBody("alpha beta")
        body.editableText.setSpan(URLSpan(url), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val history = ChangeHistory()
        body.initHistory(history) {}
        body.configureSourceActions(activity, isMarkdown = true)
        body.editableText.append("!")
        body.configureSourceActions(activity, isMarkdown = false)
        history.undo()
        assertEquals("alpha beta", body.editableText.toString())
        assertEquals(url, body.editableText.getSpans(0, 5, LinkCardSpan::class.java).single().linkUrl)
        body.configureSourceActions(activity, isMarkdown = true)
        history.redo()
        assertEquals("alpha beta!", body.editableText.toString())
        assertEquals(1, TextUtils.getOffsetAfter(body.editableText, 0))
    }

    @Test
    fun pastingOverSelectedMarkdownReplacesOnlyTheSelection() {
        showBody("alpha beta")
        body.configureSourceActions(activity, isMarkdown = true)
        clipboard.setPrimaryClip(ClipData.newPlainText("", "粘贴"))
        press(body, 2)
        assertTrue(body.onTextContextMenuItem(android.R.id.paste))
        assertEquals("粘贴 beta", body.editableText.toString())
    }

    @Test
    fun markdownPasteKeepsUrlEditableAndUndoable() {
        showBody("")
        body.configureSourceActions(activity, isMarkdown = true)
        val history = ChangeHistory()
        var savedText = ""
        body.initHistory(history) { savedText = it.toString() }
        val url = "https://example.invalid/path"
        val styled = SpannableString(url)
        styled.setSpan(URLSpan(url), 0, url.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        clipboard.setPrimaryClip(ClipData.newPlainText("", styled))
        press(body, 0)
        assertTrue(activity.mode?.menu?.findItem(android.R.id.paste) != null)
        assertTrue(body.onTextContextMenuItem(android.R.id.paste))
        assertEquals(url, savedText)
        assertEquals(3, TextUtils.getOffsetAfter(body.editableText, 2))
        assertTrue(body.editableText.getSpans(0, url.length, URLSpan::class.java).isEmpty())
        history.undo()
        assertEquals("", savedText)
        history.redo()
        assertEquals(url, savedText)
    }

    @Test
    fun styledWordsRemainIndividuallySelectable() {
        showBody("**alpha beta**\nnext")
        MarkdownLiveStyler(body, 0, 0, 0).setEnabled(true)
        main.idleFor(50, TimeUnit.MILLISECONDS)
        val text = body.editableText
        assertEquals(3, TextUtils.getOffsetAfter(text, 2))
        Selection.setSelection(text, 12, 2)
        assertTrue(body.onTextContextMenuItem(android.R.id.copy))
        assertEquals("alpha beta", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun reversedSelectionRevealsSourceAcrossLinesAndFormatsTheSelectedText() {
        showBody("**first**\nsecond")
        val styler = MarkdownLiveStyler(body, 0, 0, 0)
        styler.setEnabled(true)
        body.setSelection(body.length(), 2)
        main.idleFor(50, TimeUnit.MILLISECONDS)
        assertEquals(1, TextUtils.getOffsetAfter(body.editableText, 0))
        body.setSelection(body.length(), 10)
        body.surroundMarkdown("**", "**", "placeholder")
        assertEquals("**first**\n**second**", body.editableText.toString())
        assertEquals(18, body.selectionStart)
    }

    @Test fun wrappingSelectionKeepsRenderedAndOfflineImagesThroughOneUndoAndRedo() {
        val original = "a${IMAGE_PLACEHOLDER}b$IMAGE_PLACEHOLDER"
        showBody(original)
        body.configureSourceActions(activity, isMarkdown = true)
        val images = listOf(FileAttachment("a.png", "a", "image/png"), FileAttachment("b.png", "b", "image/png"))
        val (first, second) = body.editableText.bindInlineImages(images)
        val drawable = android.graphics.drawable.ColorDrawable().apply { setBounds(0, 0, 2, 2) }
        val rendered = InlineImageSpan(drawable, images.first())
        body.editableText.attachDownloadedImages(listOf(first to rendered))
        val history = ChangeHistory()
        val saved = mutableListOf<List<FileAttachment>>()
        body.initHistory(history) { saved.add(it.inlineImageAttachments()) }
        body.setSelection(original.length, 0)
        body.surroundMarkdown("**", "**", "")
        assertEquals(listOf(images), saved)
        assertEquals("**$original**", body.editableText.toString())
        assertEquals(3, body.editableText.getSpanStart(rendered))
        assertEquals(5, body.editableText.getSpanStart(second))
        history.undo()
        assertEquals(original, body.editableText.toString())
        assertEquals(1, body.editableText.getSpanStart(rendered))
        history.redo()
        assertEquals("**$original**", body.editableText.toString())
        assertEquals(listOf(images, images, images), saved)
        val downloaded = InlineImageSpan(drawable, images.last())
        body.editableText.attachDownloadedImages(listOf(second to downloaded))
        assertEquals(5, body.editableText.getSpanStart(downloaded))
        assertEquals(6, body.selectionStart)
    }

    @Test
    fun overflowDoesNotReplaceSelectedTextOrPartiallyInsertPrefixes() {
        showBody("123456")
        body.filters = arrayOf(InputFilter.LengthFilter(7))
        body.setSelection(3, 6)
        body.surroundMarkdown("**", "**", "")
        assertEquals("123456", body.editableText.toString())
        assertEquals(3, body.selectionStart)
        assertEquals(6, body.selectionEnd)
        body.setSelection(6)
        body.insertMarkdownPrefix("- ")
        assertEquals("123456", body.editableText.toString())
        body.setText("- abc\n")
        body.setSelection(6)
        body.continueMarkdownList()
        assertEquals("- abc\n", body.editableText.toString())
        assertEquals(6, body.selectionEnd)
    }

    @Test
    fun prefixAtDocumentStartPrecedesEmptyFirstLineAndFitsExactly() {
        showBody("\nabc")
        body.filters = arrayOf(InputFilter.LengthFilter(6))
        body.setSelection(0)
        body.insertMarkdownPrefix("# ")
        assertEquals("# \nabc", body.editableText.toString())
        assertEquals(2, body.selectionStart)
    }

    @Test
    fun pastedLabelSubmitsOnceForImeAndPhysicalEnter() {
        val labels = mutableListOf<String>()
        for (ime in listOf(true, false)) {
            val dialog = activity.showNoteLabelDialog { labels.add(it) }
            val input = dialog.findViewById<EditText>(R.id.EditText)!!
            clipboard.setPrimaryClip(ClipData.newPlainText("", " 项目 "))
            input.onTextContextMenuItem(android.R.id.paste)
            if (ime) input.onEditorAction(EditorInfo.IME_ACTION_DONE)
            else {
                input.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                input.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            main.idle()
            assertTrue(!dialog.isShowing)
        }
        assertEquals(listOf("项目", "项目"), labels)
    }

    @Test
    fun rapidDoneEventsSaveTheFirstNonblankLabelOnlyOnce() {
        val labels = mutableListOf<String>()
        val dialog = activity.showNoteLabelDialog { labels.add(it) }
        val input = dialog.findViewById<EditText>(R.id.EditText)!!
        input.setText("  ")
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertTrue(dialog.isShowing)
        input.setText("  项目  ")
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        input.setText("其他")
        main.idle()
        assertEquals(listOf("项目"), labels)
        assertTrue(!dialog.isShowing)
    }

    @Test
    fun pairingOnlyCopiesTokenOnRequestAndMarksItSensitive() {
        clipboard.setPrimaryClip(ClipData.newPlainText("", "original"))
        val dialog = activity.showPairingDialog("YOUR_TOKEN_HERE", "127.0.0.1")
        assertEquals("original", clipboard.primaryClip!!.getItemAt(0).text.toString())
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick()
        main.idle()
        val clip = clipboard.primaryClip!!
        assertEquals("YOUR_TOKEN_HERE", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras?.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE) == true)
    }

    @Test
    fun previewIncludesTableHeadingsAndValuesForCopying() {
        val source = "| 名称 | 数量 |\n| --- | --- |\n| **苹果** | 3 |"
        MarkdownRenderer.renderInto(binding.MarkdownPreview, source)
        val preview = binding.MarkdownPreview.text.toString()
        assertTrue(preview, preview.contains("名称 │ 数量"))
        assertTrue(preview, preview.contains("苹果 │ 3"))
        val start = preview.indexOf("苹果")
        Selection.setSelection(binding.MarkdownPreview.text as Spannable, start, start + 2)
        assertTrue(binding.MarkdownPreview.onTextContextMenuItem(android.R.id.copy))
        assertEquals("苹果", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }
}
