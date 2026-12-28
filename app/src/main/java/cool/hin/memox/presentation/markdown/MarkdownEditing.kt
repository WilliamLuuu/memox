package cool.hin.memox.presentation.markdown

import android.text.InputFilter
import android.widget.EditText
import cool.hin.memox.R
import cool.hin.memox.presentation.showToast
import cool.hin.memox.presentation.view.misc.StylableEditTextWithHistory

// LengthFilter truncates even replacements. Reject the entire command before it can drop
// selected text or leave a partial marker and an out-of-bounds caret.
private fun EditText.canInsert(extra: Int): Boolean {
    for (filter in filters) {
        if (filter is InputFilter.LengthFilter && extra > filter.max - length()) {
            context.showToast(context.getString(R.string.markdown_length_limit, filter.max))
            return false
        }
    }
    return true
}

internal fun StylableEditTextWithHistory.surroundMarkdown(before: String, after: String, placeholder: String) {
    val start = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
    val end = maxOf(selectionStart, selectionEnd).coerceAtLeast(0)
    val insert = if (start == end) placeholder else ""
    if (!canInsert(before.length + insert.length + after.length)) return
    // Keep image references on the original characters and publish just one undoable edit.
    changeTextWithHistory { text ->
        if (start == end) {
            text.insert(start, before + insert + after)
        } else {
            text.insert(end, after)
            text.insert(start, before)
        }
        setSelection(end + before.length + insert.length)
    }
}

internal fun EditText.insertMarkdownPrefix(prefix: String) {
    if (!canInsert(prefix.length)) return
    val cursor = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
    val lineStart = editableText.lastIndexOf('\n', cursor - 1) + 1
    editableText.insert(lineStart, prefix)
    setSelection(cursor + prefix.length)
}

internal fun EditText.continueMarkdownList() {
    val cursor = selectionStart
    val text = editableText
    if (cursor != selectionEnd || cursor < 2 || text[cursor - 1] != '\n') return
    val lineStart = text.lastIndexOf('\n', cursor - 2) + 1
    val prefix = nextMarkdownListPrefix(text.substring(lineStart, cursor - 1)) ?: return
    if (!canInsert(prefix.length)) return
    text.insert(cursor, prefix)
    setSelection(cursor + prefix.length)
}
