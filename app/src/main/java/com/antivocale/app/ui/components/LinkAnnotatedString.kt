package com.antivocale.app.ui.components

import android.text.Annotation
import android.text.Spanned
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString

/**
 * TASK-1411 AC3 conversion: a string resource whose text carries
 * <annotation link="…"> tags, rebuilt as a Compose AnnotatedString with one
 * LinkAnnotation over every such tag. Resources.getText is the ONLY loader
 * that keeps the tags (the platform turns each into an android.text
 * .Annotation span; compose's stringResource drops markup), which is why an
 * inline-link line goes through here instead of plain stringResource.
 * A plain CharSequence (a locale whose translation dropped the tag) or a
 * tag whose value has no URL in [urls] renders as plain text, never
 * vanishing and never crashing the caller.
 *
 * Home note: the first inline-substring link of the app (the TinyASR
 * attribution line reads it from ModelTab); the Settings licences subpage
 * (TASK-1421) is the expected second caller. Callers keep their URL maps
 * and click handling beside their own composable.
 */
fun CharSequence.toLinkAnnotatedString(
    urls: Map<String, String>,
    linkStyle: TextLinkStyles,
    onLinkClick: (String) -> Unit,
): AnnotatedString {
    val spanned = this as? Spanned
        ?: return AnnotatedString(toString())
    val links = spanned.getSpans(0, spanned.length, Annotation::class.java)
        .filter { it.key == "link" }
        .mapNotNull { ann ->
            val url = urls[ann.value] ?: return@mapNotNull null
            val start = spanned.getSpanStart(ann)
            val end = spanned.getSpanEnd(ann)
            if (start >= 0 && end > start) Triple(url, start, end) else null
        }
    return buildAnnotatedString {
        append(spanned.toString())
        links.forEach { (url, start, end) ->
            addLink(
                LinkAnnotation.Clickable(
                    tag = url,
                    styles = linkStyle,
                    linkInteractionListener = { onLinkClick(url) }),
                start,
                end)
        }
    }
}
