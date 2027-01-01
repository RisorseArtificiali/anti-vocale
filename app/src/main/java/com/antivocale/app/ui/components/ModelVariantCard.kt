package com.antivocale.app.ui.components

import com.antivocale.app.transcription.LanguageFlags
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.transcription.ModelVariant
import com.antivocale.app.util.formatFileSize

// ==================== Download Button State ====================

/**
 * Sealed interface representing the possible button states for a model variant card.
 * Callers compute this from their UiState before passing it to [ModelVariantCard].
 */
sealed interface DownloadButtonState {
    /** Show Download button. */
    data object Idle : DownloadButtonState

    /** Show Cancel button. */
    data object Downloading : DownloadButtonState

    /** Show Use + Delete buttons. */
    data object Downloaded : DownloadButtonState

    /** No button — PartialDownloadSection shown above handles resume/clear. */
    data object PartiallyDownloaded : DownloadButtonState

    /** Whisper-specific: show Extract button. */
    data object NeedsExtraction : DownloadButtonState

    /** Orphaned files: show the Clear button (whistle on stub builds reaches this too). */
    data object Orphaned : DownloadButtonState

    /** Downloaded but a newer artifact version exists: show Use + Update + Delete. */
    data object UpdateAvailable : DownloadButtonState
}

// ==================== Card State ====================

/**
 * Bundles all state needed to render a single model variant card.
 *
 * Derived properties:
 * - [isDownloaded] — `buttonState is DownloadButtonState.Downloaded`
 * - [isDownloading] — `buttonState is DownloadButtonState.Downloading`
 * - [isPartialDownload] — `partialDownload != null`
 */
data class ModelVariantCardState<V : ModelVariant>(
    val variant: V,
    val isActive: Boolean,
    val downloadProgress: Float,
    val downloadState: DownloadState,
    val errorMessage: String?,
    val partialDownload: DownloadState.PartiallyDownloaded?,
    val buttonState: DownloadButtonState,
    /** TASK-1409 B2-fix (rule 3): the pack the TinyASR set-aside store
     *  currently refuses. The card renders the banner and the retry
     *  affordance from this; a retried pack clears it on the next sweep. */
    val setAside: Boolean = false,
) {
    val isDownloaded: Boolean get() = buttonState is DownloadButtonState.Downloaded
    val isDownloading: Boolean get() = buttonState is DownloadButtonState.Downloading
    val isPartialDownload: Boolean get() = partialDownload != null
}

// ==================== Generic Card ====================

/**
 * Generic model variant card shared by Qwen3-ASR and Whisper download sections.
 *
 * @param state All variant-specific state bundled together.
 * @param downloadButtonTextResId String resource for the download button (varies per backend).
 * @param extraBadges Composables for the badges line UNDER the title (award chips, fit
 *   badges, the catalog variant badge); the line renders only when [badgesPresent] is true.
 * @param badgesPresent Round 7: whether the badges line will emit anything, computed by the
 *   CALLER from the same data that drives [extraBadges] (never lambda nullability: an empty
 *   lambda would otherwise leave the line's padding as a stray gap).
 * @param cancelTextExtractor Optional extractor for cancel button text (Whisper shows "Cancel extract" during extraction).
 * @param onDownloadClick Start download or extraction.
 * @param onCancelClick Cancel in-progress download.
 * @param onResumeClick Resume a partial download.
 * @param onClearPartialClick Clear a partial download.
 * @param onExtraActionClick Handle extra action (orphaned clear, etc.).
 * @param onUseClick Switch to this model.
 * @param onDeleteClick Delete this model.
 */
@Composable
fun ModelVariantCard(
    state: ModelVariantCardState<*>,
    downloadButtonTextResId: Int,
    modifier: Modifier = Modifier,
    extraBadges: @Composable (() -> Unit)? = null,
    badgesPresent: Boolean,
    cancelTextExtractor: (@Composable (DownloadState) -> String)? = null,
    onDownloadClick: () -> Unit = {},
    onCancelClick: () -> Unit = {},
    onResumeClick: () -> Unit = {},
    onClearPartialClick: () -> Unit = {},
    /** TASK-1222: false for a deprecated variant. The partial section
     *  keeps its Clear but never offers Resume (the download lane the
     *  retirement closed; startDownload refuses it as the enforcement). */
    partialResumeAvailable: Boolean = true,
    onExtraActionClick: () -> Unit = {},
    onUseClick: () -> Unit = {},
    onUpdateClick: () -> Unit = {},
    /** TASK-1226 slice 3: retry a FAILED revision update from its notice. */
    onRetryClick: () -> Unit = {},
    /** TASK-1226 slice 3: dismiss a FAILED notice keeping the current revision. */
    onKeepCurrentClick: () -> Unit = {},
    /** TASK-1226 slice 3: the update notice slot (FORM A), null = no notice. */
    revisionNotice: RevisionNoticeUi? = null,
    /** TASK-1409 B2-fix (rule 3): retry a set-aside pack from its card
     *  (the explicit re-selection the lift owner owns). */
    onRetrySetAsideClick: (() -> Unit)? = null,
    onDeleteClick: () -> Unit = {},
    onBenchmarkClick: (() -> Unit)? = null,
    /** TASK-742: share the model as an offline transfer bundle; null hides it. */
    onExportClick: (() -> Unit)? = null,
    onInfoClick: (() -> Unit)? = null,
    /** TASK-1179 round 3: the compact per-variant metric strip; null = no strip. */
    variantMetrics: (@Composable () -> Unit)? = null,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = when {
                // TASK-605 F9: the last secondaryContainer-at-50-percent chip
                // (the idiom the TASK-566 unification claimed removed):
                // surfaceVariant is the unified in-progress container.
                state.isDownloading -> MaterialTheme.colorScheme.surfaceVariant
                else -> MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(
            // Round 7: the 48dp title row below centers the ~20dp title, so
            // the title lands ~4dp lower than the old 12dp-padding top edge
            // (device-render approved); 2dp keeps the row's top anchored.
            modifier = Modifier.padding(
                start = 12.dp, end = 12.dp, top = 2.dp, bottom = 12.dp)
        ) {
            // Round 7 title row: the NAME owns the line (weight, ellipsis)
            // with only the state pill and the info button as right-anchored
            // siblings, so award chips can no longer starve the title (the
            // distil-IT trial verdict) and the info button sits ON the title
            // line at a fixed height instead of floating at the center of
            // the growing title+description+strip column. 48dp minimum EVEN
            // WITHOUT the button so names line up across cards (TASK-381
            // keeps the touch target at 48dp).
            // TASK-796 (maintainer, approved mockup): the decorative leading
            // icon is gone; the language signal is FLAG EMOJI in the title
            // for monolingual/few-language variants, and the download state
            // lives in the button and progress row below.
            // Cached per variant: the card recomposes on every
            // download-progress tick (the state is rebuilt inline).
            val titleArgs = remember(state.variant) { state.variant.titleFormatArgs }
            val descriptionArgs = remember(state.variant) { state.variant.descriptionFormatArgs }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val plainTitle = placeholderAwareStringResource(
                    state.variant.titleResId, titleArgs)
                Text(
                    text = LanguageFlags.titled(
                        plainTitle, state.variant.supportedLanguageCodes),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = plainTitle }
                )
                if (state.isActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = stringResource(R.string.active_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                if (onInfoClick != null) {
                    InfoIconButton(onClick = onInfoClick)
                }
            }
            // Round 7 badges line: extraBadges moved OFF the title row onto
            // its own wrapping line between title and description (reading
            // order: name, distinction, details, measured line). FlowRow so
            // several chips wrap instead of overflowing.
            if (badgesPresent) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
                ) {
                    extraBadges?.invoke()
                }
            }
            Text(
                // TASK-946: the size/count prefix is catalog data;
                // the locale string carries only the claim sentence.
                text = placeholderAwareStringResource(
                    state.variant.descriptionResId,
                    descriptionArgs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            variantMetrics?.invoke()

            // TASK-1226 slice 3 (FORM A): the revision-update notice slot,
            // between the description block and the progress section. The
            // offer and the in-progress line are informational
            // (primaryContainer); the failure is the error container with
            // the Riprova/Mantieni pair. No baked sizes: the megabyte figure
            // is a runtime probe value formatted through the string slot.
            revisionNotice?.let { notice ->
                Spacer(modifier = Modifier.height(8.dp))
                RevisionNoticeBox(
                    notice = notice,
                    onRetryClick = onRetryClick,
                    onKeepCurrentClick = onKeepCurrentClick)
            }

            // Download progress
            if (state.isDownloading) {
                Spacer(modifier = Modifier.height(12.dp))
                DownloadProgressView(state.downloadState, state.downloadProgress)
            }

            // Error message
            state.errorMessage?.let { error ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // Partial download
            if (state.isPartialDownload) {
                state.partialDownload?.let { partial ->
                    Spacer(modifier = Modifier.height(8.dp))
                    PartialDownloadSection(
                        partial = partial,
                        onResumeClick = onResumeClick,
                        onClearClick = onClearPartialClick,
                        resumeAvailable = partialResumeAvailable,
                    )
                }
            }

            // TASK-1409 B2-fix (rule 3): the set-aside banner. An
            // installed pack the engine closed the app on shows WHY it
            // will not decode and carries the retry affordance ON the
            // card (an installed and active pack has no Use/Download
            // button to hang it on).
            if (state.setAside) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.models_pack_set_aside),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    onRetrySetAsideClick?.let { retry ->
                        TextButton(onClick = retry) {
                            Text(stringResource(R.string.models_pack_retry))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
            }

            // Action buttons
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (state.isActive) Arrangement.End else Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (state.buttonState) {
                    is DownloadButtonState.Downloading -> {
                        OutlinedButton(
                            onClick = onCancelClick,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Close, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(cancelTextExtractor?.invoke(state.downloadState) ?: stringResource(R.string.cancel_download))
                        }
                    }
                    is DownloadButtonState.Downloaded -> {
                        // Maintainer direction evolution: 2026-10-06 kept Use
                        // and Benchmark primary with Share/Delete in the
                        // kebab; the 2026-10-07 road test moved Benchmark
                        // into the kebab too (with Use hidden on the active
                        // card, the weighted Benchmark swallowed the row).
                        if (!state.isActive) {
                            UseModelButton(onClick = onUseClick, modifier = Modifier.weight(1f))
                        }
                        VariantOverflowMenu(
                            onBenchmarkClick = onBenchmarkClick,
                            onExportClick = onExportClick,
                            onDeleteClick = onDeleteClick,
                        )
                    }
                    is DownloadButtonState.PartiallyDownloaded -> {
                        // PartialDownloadSection above already shows Resume/Clear buttons
                    }
                    is DownloadButtonState.NeedsExtraction -> {
                        Button(
                            onClick = onDownloadClick,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.FileDownload, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.extract_model))
                        }
                    }
                    is DownloadButtonState.Orphaned -> {
                        OutlinedButton(
                            onClick = onExtraActionClick,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.download_clear_partial))
                        }
                    }
                    is DownloadButtonState.UpdateAvailable -> {
                        if (!state.isActive) {
                            // weight(1f): the labelled Use shares this row
                            // with Update and Delete and must not push them
                            // off the card in long locales (it ellipsizes).
                            UseModelButton(onClick = onUseClick, modifier = Modifier.weight(1f))
                        }
                        OutlinedButton(
                            onClick = onUpdateClick,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Icon(Icons.Default.Update, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.model_update_button))
                        }
                        // TASK-381: 48dp minimum touch target for icon-only button
                        OutlinedButton(
                            onClick = onDeleteClick,
                            modifier = Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            )
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.delete))
                        }
                    }
                    is DownloadButtonState.Idle -> {
                        Button(
                            onClick = onDownloadClick,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(downloadButtonTextResId))
                        }
                    }
                }
            }
        }
    }
}

/**
 * TASK-1226 slice 3 (FORM A): the update notice container. The texts state
 * where the revision comes from (the model authors) without promising more
 * than the server-declared fingerprint, and the failure names the honest
 * outcome: the installed revision stays active and intact.
 */
@Composable
private fun RevisionNoticeBox(
    notice: RevisionNoticeUi,
    onRetryClick: () -> Unit,
    onKeepCurrentClick: () -> Unit,
) {
    val failed = notice is RevisionNoticeUi.Failed
    Surface(
        color = if (failed) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.primaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            when (notice) {
                is RevisionNoticeUi.Available -> {
                    Text(
                        text = notice.sizeBytes?.let {
                            stringResource(
                                R.string.model_update_available_with_size,
                                RevisionNoticeUi.megabytes(it))
                        } ?: stringResource(R.string.model_update_available_no_size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = stringResource(R.string.model_update_keep_old_line),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                is RevisionNoticeUi.InProgress -> {
                    Text(
                        text = stringResource(R.string.model_update_in_progress_line),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                is RevisionNoticeUi.Failed -> {
                    Text(
                        text = stringResource(R.string.model_update_verify_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    notice.message?.let { cause ->
                        Text(
                            text = cause,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    Text(
                        text = stringResource(R.string.model_update_verify_failed_detail),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = onRetryClick, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.retry),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onKeepCurrentClick,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.model_update_keep_current),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

// ==================== Shared Composables ====================

/**
 * Displays download progress, extraction progress, connecting, or retrying states.
 */
@Composable
internal fun DownloadProgressView(
    downloadState: DownloadState,
    downloadProgress: Float,
    showExtractingFileSize: Boolean = false
) {
    when (val state = downloadState) {
        is DownloadState.Downloading -> {
            // TASK-384: talkback reads the same percentage the sighted UI shows
            val percentText = "${(downloadProgress * 100).toInt()}%"
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Locale-safe: weight + ellipsis keeps the percentage anchored (TASK-345)
                    Text(
                        stringResource(R.string.download_status_downloading),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(percentText, style = MaterialTheme.typography.bodySmall)
                }
                LinearProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier.fillMaxWidth().semantics { stateDescription = percentText }
                )
                Text(
                    text = formatFileSize(state.bytesDownloaded) +
                        if (state.totalBytes > 0) " / ${formatFileSize(state.totalBytes)}" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                DownloadRateEta(state)
            }
        }
        is DownloadState.Extracting -> {
            // TASK-384: talkback reads the same status label the sighted UI shows
            val extractingLabel =
                state.fileName.takeIf { it.isNotEmpty() }
                    ?: stringResource(R.string.download_status_extracting_files)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LinearProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier.fillMaxWidth().semantics { stateDescription = extractingLabel }
                )
                if (showExtractingFileSize && state.currentFileSize > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Locale-safe: weight + ellipsis keeps the byte counter anchored (TASK-345)
                        Text(
                            stringResource(R.string.download_status_extracting, state.fileName.takeIf { it.isNotEmpty() } ?: stringResource(R.string.download_status_file_progress, state.fileIndex, state.totalFiles)),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "${formatFileSize(state.bytesExtracted)} / ${formatFileSize(state.currentFileSize)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        if (state.fileName.isNotEmpty()) {
                            stringResource(R.string.download_status_extracting, state.fileName)
                        } else {
                            extractingLabel
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
        is DownloadState.CheckingAccess,
        is DownloadState.Connecting -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.download_status_connecting), style = MaterialTheme.typography.bodySmall)
            }
        }
        is DownloadState.Retrying -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = stringResource(R.string.download_status_retrying, state.attempt, state.maxRetries),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        else -> {}
    }
}

/**
 * Formats ETA seconds into a human-readable string.
 */
@Composable
internal fun formatEta(etaSeconds: Long): String {
    if (etaSeconds < 0) return ""
    if (etaSeconds < 60) return stringResource(R.string.download_eta_less_than_minute)
    val minutes = etaSeconds / 60
    val seconds = etaSeconds % 60
    return if (seconds == 0L) {
        stringResource(R.string.download_eta, "${minutes}m")
    } else {
        stringResource(R.string.download_eta, "${minutes}m ${seconds}s")
    }
}

/**
 * Composable for download rate and ETA display.
 */
@Composable
internal fun DownloadRateEta(state: DownloadState.Downloading) {
    if (state.downloadRateBytesPerSec > 0f) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.download_rate, formatFileSize(state.downloadRateBytesPerSec.toLong())),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (state.etaSeconds >= 0) {
                Text(
                    text = formatEta(state.etaSeconds),  // TASK-386: separator dropped; the adjacent rate Text already ends the line cleanly
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Composable for partial download state with Resume/Clear buttons.
 */
@Composable
internal fun PartialDownloadSection(
    partial: DownloadState.PartiallyDownloaded,
    onResumeClick: () -> Unit,
    onClearClick: () -> Unit,
    /** TASK-1222: false hides Resume (deprecated variants: clear only). */
    resumeAvailable: Boolean = true,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = stringResource(R.string.download_partial_detected),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(
                    R.string.download_partial,
                    partial.progressPercent,
                    formatFileSize(partial.bytesDownloaded),
                    formatFileSize(partial.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (resumeAvailable) {
                    Button(
                        onClick = onResumeClick,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.download_resume),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                OutlinedButton(
                    onClick = onClearClick,
                    // TASK-1224 review: when Resume is hidden (deprecated
                    // variants), Clear is the only child and must still span
                    // the row like the two-button layout it replaces.
                    modifier = if (resumeAvailable) Modifier else Modifier.weight(1f)
                ) {
                    Text(stringResource(R.string.download_clear_partial),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
fun InfoIconButton(onClick: () -> Unit) {
    // TASK-381: no explicit size, IconButton defaults to 48dp touch target
    IconButton(onClick = onClick) {
        Icon(
            imageVector = Icons.Default.Info,
            contentDescription = stringResource(R.string.model_info_title),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

/** One icon + label row of an overflow menu. */
@Composable
private fun MenuEntry(
    labelRes: Int,
    icon: ImageVector,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(stringResource(labelRes)) },
        leadingIcon = { Icon(icon, contentDescription = null, tint = tint) },
        onClick = onClick,
    )
}

/**
 * The kebab overflow for model cards (maintainer direction 2026-10-06,
 * extended 2026-10-07/08): Benchmark (when provided), Edit languages
 * (external cards only), Share/Export, and Delete live here instead of
 * taking a button slot each on the action row. Keeps the row clean
 * (Use + kebab) at any width.
 */
@Composable
internal fun VariantOverflowMenu(
    onBenchmarkClick: (() -> Unit)? = null,
    onExportClick: (() -> Unit)? = null,
    onDeleteClick: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                Icons.Default.MoreVert,
                contentDescription = stringResource(R.string.variant_more_actions),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            onBenchmarkClick?.let { benchmark ->
                MenuEntry(R.string.benchmark_button, Icons.Default.Speed) {
                    expanded = false; benchmark()
                }
            }
            onExportClick?.let { export ->
                MenuEntry(R.string.export_model_bundle, Icons.Default.Share) {
                    expanded = false; export()
                }
            }
            MenuEntry(R.string.delete, Icons.Default.Delete, tint = MaterialTheme.colorScheme.error) {
                expanded = false; onDeleteClick()
            }
        }
    }
}
