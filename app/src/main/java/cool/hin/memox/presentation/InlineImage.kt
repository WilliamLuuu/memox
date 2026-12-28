package cool.hin.memox.presentation

import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.Spanned
import android.text.style.ImageSpan
import cool.hin.memox.data.model.FileAttachment

/**
 * The Unicode OBJECT REPLACEMENT CHARACTER used as an inline placeholder for images inside the note
 * body text. The persisted body string keeps these characters so that each image's position is
 * implicitly encoded by the character itself (the N-th placeholder corresponds to the N-th image in
 * the note's `images` list). An [InlineImageSpan] is attached to each placeholder at runtime to
 * actually render the image.
 */
const val IMAGE_PLACEHOLDER = '\uFFFC'

/**
 * [ImageSpan] that additionally carries the [FileAttachment] it represents, so the image list can
 * be re-derived from the body's spans (in text order) whenever the body changes.
 */
class InlineImageSpan(drawable: Drawable, val attachment: FileAttachment) : ImageSpan(drawable)

/** A non-formatting span that travels with the character even when its bitmap is unavailable. */
internal class InlineImageReference(val attachment: FileAttachment, var image: InlineImageSpan? = null)

internal fun Editable.placeInlineImage(position: Int, reference: InlineImageReference) {
    if (this[position] != IMAGE_PLACEHOLDER) return
    setSpan(reference, position, position + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    reference.image?.let { setSpan(it, position, position + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

/** Only a freshly loaded body uses the persisted order. Older gallery notes lack placeholders. */
internal fun Editable.bindInlineImages(images: List<FileAttachment>): List<InlineImageReference> {
    var next = 0
    return images.map { attachment ->
        while (next < length && this[next] != IMAGE_PLACEHOLDER) next++
        if (next == length) append(IMAGE_PLACEHOLDER)
        InlineImageReference(attachment).also { placeInlineImage(next++, it) }
    }
}

internal fun Spanned.inlineImageReferences(): Array<InlineImageReference> =
    getSpans(0, length, InlineImageReference::class.java)

private fun Spanned.isInlinePlaceholder(reference: InlineImageReference, position: Int): Boolean =
    position >= 0 && getSpanEnd(reference) == position + 1 && this[position] == IMAGE_PLACEHOLDER

internal fun Spanned.inlineImageAttachments(): List<FileAttachment> {
    val references = inlineImageReferences()
    if (references.isEmpty()) return emptyList()
    // Android returns spans in insertion order, which can differ from the edited text order.
    references.sortBy { getSpanStart(it) }
    return references.mapNotNull { reference ->
        reference.attachment.takeIf { isInlinePlaceholder(reference, getSpanStart(reference)) }
    }
}

internal fun Editable.attachDownloadedImages(images: List<Pair<InlineImageReference, InlineImageSpan>>) {
    for ((reference, image) in images) {
        val position = getSpanStart(reference)
        if (!isInlinePlaceholder(reference, position) || image.attachment != reference.attachment) continue
        reference.image = image
        setSpan(image, position, position + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

/** Returns a copy of this string with all inline image placeholders removed. */
fun String.withoutImagePlaceholders(): String = replace(IMAGE_PLACEHOLDER.toString(), "")

/**
 * Removes all inline image placeholders from this [Editable] in place. SpannableStringBuilder
 * automatically adjusts the bounds of remaining spans when characters are deleted, so style spans
 * (bold/italic/links) keep pointing at the correct text. Only meant for read-only display contexts
 * (overview, widget, export) ? never call this on the editor's live body.
 */
fun Editable.withoutImagePlaceholders(): Editable {
    var i = 0
    while (i < length) {
        if (this[i] == IMAGE_PLACEHOLDER) {
            delete(i, i + 1)
        } else {
            i++
        }
    }
    return this
}
