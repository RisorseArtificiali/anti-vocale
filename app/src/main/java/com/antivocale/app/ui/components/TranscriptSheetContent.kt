package com.antivocale.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.ui.isReadingTerminal
import com.antivocale.app.ui.viewmodel.LogEntry
import com.antivocale.app.ui.viewmodel.hasCompletedResult
import com.antivocale.app.ui.viewmodel.hasCopyableResult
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
 *
 * [status] (TASK-1207) keeps the partial state honest: while the run is
 * non-terminal the body shows the processing marker and Share stays off
 * (the History Share gate law, hasCompletedResult). Copy follows the
 * TASK-711 interim-copy law the History card already ships: it delivers
 * exactly the text on screen, partial included.
 */
@Composable
fun TranscriptSheetContent(
    transcript: String,
    summary: String?,
    audioDurationSeconds: Double,
    senderName: String?,
    signature: TranscriptSignature.Spec,
    status: LogEntry.Status,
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
        // TASK-1207: while the run is live the text on screen is partial;
        // say so with the History row's per-status vocabulary (QUEUED /
        // PROCESSING / PAUSED each keep their own label there).
        if (!isReadingTerminal(status)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Code review: the spinner says WORK IN PROGRESS, so a parked
                // run must not wear it (History pairs the same label with a
                // pause glyph, distinct from the in-flight hourglass).
                if (status != LogEntry.Status.PAUSED) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                }
                Text(
                    text = stringResource(
                        when (status) {
                            LogEntry.Status.QUEUED -> R.string.logs_status_queued
                            LogEntry.Status.PAUSED -> R.string.session_paused_label
                            LogEntry.Status.PROCESSING -> R.string.logs_status_processing
                            // Terminal states never reach this branch (the
                            // marker renders only while !isReadingTerminal);
                            // a future enum value is a compile error HERE so
                            // it must pick its label explicitly.
                            LogEntry.Status.SUCCESS, LogEntry.Status.ERROR ->
                                R.string.logs_status_processing
                        }
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // The reading region takes the height the host leaves and scrolls
        // inside it, so the action row stays reachable on any transcript
        // length (CappedTranscriptText's own panel adds the >30K-char
        // render-cap safety under this scroll). TASK-1207 contrast fix
        // (maintainer ColorOS trial: black text over the bleed-darkened
        // panel): the region carries its OWN full-opacity surface. OEM
        // skins can render the panel's translucency far stronger than the
        // alpha spec, so a backing that no skin can thin out is the only
        // device-independent guarantee; the sheet chrome around it stays
        // translucent.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(READING_SURFACE_CORNER_DP.dp))
                .background(
                    MaterialTheme.colorScheme.surface
                        .copy(alpha = READING_SURFACE_ALPHA)
                )
                .verticalScroll(rememberScrollState()),
        ) {
            CappedTranscriptText(
                text = transcript,
                searchQuery = "",
                // TASK-1207 (maintainer dark-mode trial, device-measured
                // ~1:1): CappedTranscriptText's default textColor is
                // Unspecified, which falls through to LocalContentColor, and
                // M3's ModalBottomSheet derives that from the containerColor
                // by exact equality: the sheet's 0.92-alpha surface does not match,
                // the resolution lands Unspecified, and the text paints
                // BLACK. In light mode that accident looked fine (black on
                // light); in dark mode it was black on dark, illegible. The
                // reading body owns its color explicitly, so neither the
                // sheet's translucent container nor any future host's
                // content-color derivation can decide it again.
                textColor = MaterialTheme.colorScheme.onSurface,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                // Code review: the exits sit on the sheet's translucent
                // chrome, which OEM skins thin past spec (the ColorOS
                // lesson behind the reading region's opaque backing); the
                // disabled labels are the one text class that cannot
                // afford the bleed, so the strip carries the same
                // full-opacity surface.
                .clip(RoundedCornerShape(READING_SURFACE_CORNER_DP.dp))
                .background(
                    MaterialTheme.colorScheme.surface.copy(alpha = READING_SURFACE_ALPHA)),
        ) {
            // The 2026-12-18 accessibility sweep: Share sits disabled for a
            // whole live run and Copy for empty/ERROR rows, so their labels
            // are read, not glanced; M3's 0.38 disabled alpha fails 4.5:1.
            TextButton(
                onClick = {
                    ClipboardWriter.copy(context, clipboardLabel, exitText())
                    ToastCompat.show(context, copiedToast)
                },
                // The TASK-711 copy law: interim PROCESSING copy is allowed,
                // ERROR salvage is not (the History gates' shared predicate).
                enabled = hasCopyableResult(status, transcript),
                colors = accessibleTextButtonColors(),
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = null,
                )
                Text(stringResource(R.string.copy))
            }
            TextButton(
                onClick = { ShareText.plainText(context, exitText()) },
                // The History Share gate law, the shared predicate: sharing
                // is a final-transcript exit, never a partial one.
                enabled = hasCompletedResult(status, transcript),
                colors = accessibleTextButtonColors(),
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

/** TASK-1207: the reading region's own backing is FULL surface (no skin
 *  can thin it out); the sheet chrome around it keeps its translucency. */
internal const val READING_SURFACE_ALPHA = 1.0f

/** Corner radius of the reading region's opaque backing. */
internal const val READING_SURFACE_CORNER_DP = 16
