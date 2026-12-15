package com.antivocale.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.util.AudioDurationFormat
import com.antivocale.app.util.ClipboardWriter
import com.antivocale.app.util.ShareText
import com.antivocale.app.util.ToastCompat
import com.antivocale.app.util.TranscriptSignature

/**
 * TASK-1200 (TASK-1123 in-place reading 1/2): the transcript reading body
 * shared by the translucent sheet ([com.antivocale.app.ui.TranscriptSheetActivity])
 * and, from TASK-1201, the bubble's expanded view. The host owns the window
 * chrome (translucent theme, scrim, back/swipe dismissal) and sizes this
 * content; this composable owns everything the reader sees and every exit
 * action, verbatim across both hosts.
 *
 * [transcript] is the ALREADY annotated form (SubtitleFormatter's
 * annotatedOrStored, the TASK-598 contract every transcript surface
 * renders); it renders through [CappedTranscriptText], the render-cap
 * wrapper no surface may bypass. [signature] rides the copy/share exits
 * (the TASK-647 exit-surface law); the host resolves it, the same
 * resolution the sheet performs, so no default exists to forget.
 */
@Composable
fun TranscriptSheetContent(
    transcript: String,
    summary: String?,
    audioDurationSeconds: Double,
    senderName: String?,
    signature: TranscriptSignature.Spec,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // One derivation point for both exits (the TASK-598 law, copy and
    // share never drift), deferred: the signed copy is built on the tap,
    // so a marathon transcript is not doubled in memory just by opening
    // the sheet (the parts seam exists because these reach MB scale).
    val exitText = remember(transcript, signature) {
        { TranscriptSignature.apply(transcript, signature.text, signature.position) }
    }
    val summaryLabel = stringResource(R.string.logs_summary_label)
    // Hoisted into composition: lint forbids resource queries on
    // LocalContext inside a composable (the handlers only use the values).
    val clipboardLabel = stringResource(R.string.clipboard_label_transcription)
    val copiedToast = stringResource(R.string.copied_to_clipboard)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!senderName.isNullOrBlank()) {
                Text(
                    text = senderName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = AudioDurationFormat.format(audioDurationSeconds),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!summary.isNullOrBlank()) {
            Text(
                text = summaryLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The reading region takes the height the host leaves and scrolls
        // inside it, so the action row stays reachable on any transcript
        // length (CappedTranscriptText's own panel adds the >30K-char
        // render-cap safety under this scroll).
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            CappedTranscriptText(
                text = transcript,
                searchQuery = "",
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            TextButton(
                onClick = {
                    ClipboardWriter.copy(context, clipboardLabel, exitText())
                    ToastCompat.show(context, copiedToast)
                },
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = null,
                )
                Text(stringResource(R.string.copy))
            }
            TextButton(
                onClick = { ShareText.plainText(context, exitText()) },
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = null,
                )
                Text(stringResource(R.string.share))
            }
        }
    }
}
