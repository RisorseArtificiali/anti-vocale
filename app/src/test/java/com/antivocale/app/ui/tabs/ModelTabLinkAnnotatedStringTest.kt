package com.antivocale.app.ui.tabs

import android.text.Annotation
import android.text.SpannableString
import android.text.Spanned
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import com.antivocale.app.ui.components.toLinkAnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * TASK-1411 AC3: the Spanned-to-AnnotatedString converter behind the
 * TinyASR attribution link. The locale strings carry <annotation
 * link="yodas"> tags; Resources.getText hands them over as android.text
 * .Annotation spans, and toLinkAnnotatedString is the one place that turns
 * a span into a clickable LinkAnnotation. Pinned here on a hand-built
 * SpannableString so the conversion is tested without the resource
 * pipeline (the XML side, tag presence per locale, is pinned by
 * TinyasrAttributionStringsTest).
 */
@RunWith(RobolectricTestRunner::class)
class ModelTabLinkAnnotatedStringTest {

    private val style = TextLinkStyles(style = SpanStyle())

    private fun spannedWith(vararg spans: Triple<String, String, IntRange>): Spanned =
        SpannableString("link YODAS v3 tail").apply {
            spans.forEach { (key, value, range) ->
                setSpan(Annotation(key, value), range.first, range.last + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

    @Test
    fun `a link annotation span becomes one clickable link over the same range`() {
        val opened = mutableListOf<String>()
        val line = spannedWith(Triple("link", "yodas", 5..12))
            .toLinkAnnotatedString(
                urls = mapOf("yodas" to "https://example.test/yodas3"),
                linkStyle = style,
                onLinkClick = { opened.add(it) })
        assertEquals("link YODAS v3 tail", line.text)
        val links = line.getLinkAnnotations(0, line.length)
        assertEquals(1, links.size)
        val range = links.first()
        assertEquals(5, range.start)
        assertEquals(13, range.end)
        val link = range.item as androidx.compose.ui.text.LinkAnnotation.Clickable
        assertEquals("https://example.test/yodas3", link.tag)
        // The listener the card passes fires with the URL the tag resolves to.
        link.linkInteractionListener!!.onClick(link)
        assertEquals(listOf("https://example.test/yodas3"), opened)
    }

    @Test
    fun `unknown tag values and non-link keys render as plain text`() {
        val line = spannedWith(
            Triple("link", "no-such-destination", 5..12),
            Triple("other", "yodas", 0..3))
            .toLinkAnnotatedString(
                urls = mapOf("yodas" to "https://example.test/yodas3"),
                linkStyle = style,
                onLinkClick = {})
        assertEquals("link YODAS v3 tail", line.text)
        assertTrue(line.getLinkAnnotations(0, line.length).isEmpty())
    }

    @Test
    fun `two link spans both become links`() {
        val source = SpannableString("a b").apply {
            setSpan(Annotation("link", "one"), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(Annotation("link", "two"), 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val line = source.toLinkAnnotatedString(
            urls = mapOf("one" to "https://one.test", "two" to "https://two.test"),
            linkStyle = style,
            onLinkClick = {})
        assertEquals(2, line.getLinkAnnotations(0, line.length).size)
    }

    /**
     * Review round 1, finding 3: the degradation path a tagless locale
     * rides (Resources.getText then yields a plain CharSequence) must
     * render the full text linkless, not vanish.
     */
    @Test
    fun `a plain CharSequence renders its full text with no links`() {
        val line = "Engine and packs: Apache License 2.0.".toLinkAnnotatedString(
            urls = mapOf("yodas" to "https://example.test/yodas3"),
            linkStyle = style,
            onLinkClick = {})
        assertEquals("Engine and packs: Apache License 2.0.", line.text)
        assertTrue(line.getLinkAnnotations(0, line.length).isEmpty())
    }
}
