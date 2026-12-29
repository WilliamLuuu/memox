package cool.hin.memox.utils.changehistory

import android.graphics.Typeface
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.style.CharacterStyle
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import androidx.core.text.getSpans
import cool.hin.memox.data.model.SpanRepresentation
import cool.hin.memox.presentation.InlineImageReference
import cool.hin.memox.presentation.applySpans
import cool.hin.memox.presentation.clone
import cool.hin.memox.presentation.inlineImageReferences
import cool.hin.memox.presentation.placeInlineImage
import cool.hin.memox.presentation.view.misc.StylableEditTextWithHistory
import cool.hin.memox.presentation.view.misc.highlightableview.HighlightSpan
import cool.hin.memox.utils.CompressUtility

class EditTextWithHistoryChange(
    private val editText: StylableEditTextWithHistory,
    before: EditTextState,
    after: EditTextState,
    private val updateModel: (newValue: Editable) -> Unit,
) : ValueChange<EditTextState>(before, after) {

    override fun update(value: EditTextState, isUndo: Boolean) {
        editText.applyWithoutTextWatcher {
            val text = value.getEditableText().withoutSpans<HighlightSpan>()
            // A bitmap may have arrived since this history entry was recorded.
            for (reference in text.inlineImageReferences()) {
                val image = reference.image ?: continue
                if (text.getSpanStart(image) < 0) text.placeInlineImage(text.getSpanStart(reference), reference)
            }
            setText(text)
            editText.refreshLinkCards()
            updateModel.invoke(text)
            requestFocus()
            setSelection(value.cursorPos)
        }
    }
}

/**
 * Represents the state of an EditText, storing either the full text or a compressed version for
 * large text to reduce memory usage.
 */
class EditTextState(text: Editable, val cursorPos: Int) {
    companion object {}

    // Either Editable (for small text) or ByteArray (compressed, for large text and spans)
    private val textContent: Any
    // Text compression keeps formatting only. Retain each image's identity at its original offset.
    private val images: List<Pair<Int, InlineImageReference>>

    init {
        // Extract spans from the Editable
        // Compress text and spans together
        this.textContent =
            if (text.length > CompressUtility.COMPRESSION_THRESHOLD) {
                // Extract spans from the Editable
                val spans = extractSpansFromEditable(text)
                images = text.inlineImageReferences().map { text.getSpanStart(it) to it }
                // Compress text and spans together
                CompressUtility.compressTextAndSpans(
                    text.toString(),
                    spans as List<SpanRepresentation>,
                )
            } else {
                images = emptyList()
                text
            }
    }

    /** Extracts spans from an Editable and converts them to SpanRepresentation objects. */
    private fun extractSpansFromEditable(text: Editable): List<SpanRepresentation> {
        val representations = mutableListOf<SpanRepresentation>()

        text.getSpans(0, text.length, CharacterStyle::class.java).forEach { span ->
            val end = text.getSpanEnd(span)
            val start = text.getSpanStart(span)

            // Skip invalid spans
            if (start < 0 || end < 0 || start >= text.length || end > text.length) {
                return@forEach
            }

            val representation =
                SpanRepresentation(
                    start = start,
                    end = end,
                    bold = false,
                    link = false,
                    linkData = null,
                    italic = false,
                    monospace = false,
                    strikethrough = false,
                    checkbox = false,
                    checkboxChecked = false,
                )

            when (span) {
                is StyleSpan ->
                    when (span.style) {
                        Typeface.BOLD -> representation.bold = true
                        Typeface.ITALIC -> representation.italic = true
                        Typeface.BOLD_ITALIC -> {
                            representation.bold = true
                            representation.italic = true
                        }
                    }

                is URLSpan -> {
                    representation.link = true
                    representation.linkData = span.url
                }
                is TypefaceSpan -> {
                    if (span.family == "monospace") {
                        representation.monospace = true
                    }
                }
                is StrikethroughSpan -> {
                    representation.strikethrough = true
                }
            }

            if (representation.isNotUseless()) {
                representations.add(representation)
            }
        }

        return representations
    }

    /** Returns the Editable text, decompressing it if necessary and applying spans. */
    fun getEditableText(): Editable {
        return when (textContent) {
            is Editable -> textContent
            is ByteArray -> {
                val (text, spans) = CompressUtility.decompressTextAndSpans(textContent)
                text.applySpans(spans).apply {
                    for ((position, reference) in images) placeInlineImage(position, reference)
                }
            }
            else -> SpannableStringBuilder()
        }
    }
}

inline fun <reified T : Any> Editable.withoutSpans(): Editable =
    clone().apply { this.getSpans<T>().forEach { removeSpan(it) } }
