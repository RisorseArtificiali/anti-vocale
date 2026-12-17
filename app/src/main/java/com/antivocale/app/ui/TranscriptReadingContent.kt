package com.antivocale.app.ui

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.data.local.parseLogStatus
import com.antivocale.app.ui.components.TranscriptSheetContent
import com.antivocale.app.ui.theme.AntiVocaleTheme
import com.antivocale.app.ui.theme.TextScale
import com.antivocale.app.ui.theme.ThemeMode
import com.antivocale.app.ui.theme.fromName
import com.antivocale.app.ui.viewmodel.LogEntry
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.util.TranscriptSignature
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * TASK-1201: everything an in-place reading host ([TranscriptSheetActivity],
 * [BubbleActivity]) renders for one row. The row is the source of truth
 * (the notification's baked text would drift from edits and the TASK-598
 * annotation needs the cues anyway). [status] is the row's live state
 * (TASK-1207): while non-terminal the hosts keep refreshing and the body
 * marks the text partial.
 */
data class TranscriptReadingContent(
    val transcript: String,
    val summary: String?,
    val audioDurationSeconds: Double,
    val senderName: String?,
    val signature: TranscriptSignature.Spec,
    val status: LogEntry.Status,
)

/**
 * TASK-1201: the ONE row-to-content load both reading hosts share. Before
 * the bubble the derivation lived inside the sheet; a second copy for the
 * bubble host would have duplicated the parts-seam reads and the TASK-598
 * surface derivation, the exact drift class the reading-surface law
 * exists to close.
 *
 * The full text and cues ride the parts seam's reader law
 * ([TranscriptTextStore.fullTextOfRow]), then the TASK-598 surface
 * derivation (annotatedOrStored) and the exit signature resolve off-main
 * like every other heavy read here.
 */
class TranscriptReadingLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesManager: PreferencesManager,
    private val transcriptTextStore: TranscriptTextStore,
    private val logDao: LogDao,
) {
    /** Null when no row carries [taskId]: the caller finishes. */
    suspend fun load(taskId: String): TranscriptReadingContent? =
        withContext(Dispatchers.Default) {
            val row = logDao.getByTaskId(taskId) ?: return@withContext null
            val text = transcriptTextStore.fullTextOfRow(row)
            val cues = transcriptTextStore.fullCuesOf(taskId)
            TranscriptReadingContent(
                transcript = SubtitleFormatter.annotatedOrStored(
                    text, TimedSegmentsConverter.fromJson(cues)),
                summary = row.summary,
                audioDurationSeconds = row.audioDurationSeconds,
                senderName = row.senderName,
                signature = TranscriptSignature.effectiveSpec(
                    preferencesManager, context.getString(R.string.signature_default_text)),
                status = parseLogStatus(row.status),
            )
        }

    /**
     * TASK-1207: the refresh loop's lean probe. A marathon row's text can
     * reach megabytes, so the live poll must not re-derive the whole
     * content every tick: the probe reads only the state columns (status +
     * result length) and the loop re-runs [load] only when one of them
     * moves. Null when no row carries [taskId].
     */
    suspend fun probeRefreshState(taskId: String): Pair<LogEntry.Status, Long>? =
        withContext(Dispatchers.Default) {
            logDao.probeRefreshStateByTaskId(taskId)?.let {
                parseLogStatus(it.status) to it.resultLength
            }
        }
}

/**
 * The reading hosts' terminal-state law: only SUCCESS/ERROR end the refresh.
 * A DIFFERENT law from LogDao's sweep IN-lists (those decide which rows the
 * cold-start sweep may promote, and they include PAUSED); this one decides
 * when a reading surface stops refreshing.
 */
internal fun isReadingTerminal(status: LogEntry.Status): Boolean =
    status == LogEntry.Status.SUCCESS || status == LogEntry.Status.ERROR

/** TASK-1207: live-refresh cadence while the run is active. */
internal const val READING_ACTIVE_POLL_MS = 2_000L

/** TASK-1207: a paused run can sit for hours; poll it slowly (lean probe). */
internal const val READING_PAUSED_POLL_MS = 10_000L

/** Code review: the bound on consecutive probe/load failures before the
 *  refresh gives up and routes to the visible exit (a corrupted row must
 *  not spin the loading state forever). */
internal const val READING_MAX_CONSECUTIVE_FAILURES = 5

internal fun readingRefreshIntervalMs(status: LogEntry.Status): Long =
    if (status == LogEntry.Status.PAUSED) READING_PAUSED_POLL_MS else READING_ACTIVE_POLL_MS

/**
 * TASK-1207: the ONE live-refresh law both reading hosts run. The stop
 * condition is the row's STATE, never text stagnation: chunks arrive
 * every 20-50 seconds, so "text unchanged for two polls" fires in every
 * normal run and froze the sheet after ~4 seconds. Refresh while the row
 * is QUEUED, PROCESSING or PAUSED; the poll that first sees a terminal
 * state renders the final text and stops. The wait between renders is the
 * LEAN probe ([probe]: status + result length only, no payload) on both
 * the active and the paused cadence, and [load] re-derives the content
 * only when one of the probed signals moves: a marathon row's text can
 * reach megabytes and a full re-derivation every 2s would contend with
 * the progressive saves for hours.
 *
 * A transient storage failure degrades to a retry (logged, at the ACTIVE
 * cadence even on a paused row: a failed probe has no status to key the
 * interval on), never a crash; cancellation still propagates. A PERSISTENT
 * failure (corrupted status string, storage gone) is bounded: after
 * READING_MAX_CONSECUTIVE_FAILURES consecutive failed probes/loads the
 * host is routed to onRowMissing (the visible exit), never left on the
 * loading spinner forever.
 *
 * [load] and [probe] are injected (not the loader class) so the JVM suite
 * can script a state sequence against the real loop under virtual time.
 */
internal suspend fun refreshReadingWhileActive(
    taskId: String,
    load: suspend (String) -> TranscriptReadingContent?,
    probe: suspend (String) -> Pair<LogEntry.Status, Long>?,
    onUpdate: (TranscriptReadingContent) -> Unit,
    onRowMissing: () -> Unit,
) {
    var consecutiveFailures = 0
    while (true) {
        // The wait compares PROBE TO PROBE (fable review of 51a7d633): the
        // probe's length(result) is the inline column's code-point count,
        // while the loaded content's length is the ANNOTATED, parts-
        // reassembled transcript; on cued or spilled rows the two disagree,
        // and a probe-vs-load baseline would break the wait on its first
        // tick and re-derive the full content every cycle, defeating the
        // probe. A row change between the baseline and the load itself
        // costs at most one extra re-derive, never a missed one.
        val baseline = try {
            probe(taskId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (++consecutiveFailures >= READING_MAX_CONSECUTIVE_FAILURES) {
                Log.e("TranscriptReading",
                    "refresh giving up after $consecutiveFailures consecutive probe failures for $taskId", e)
                onRowMissing()
                return
            }
            Log.w("TranscriptReading", "refresh probe failed, retrying", e)
            delay(READING_ACTIVE_POLL_MS)
            continue
        }
        // No reset here (code review round 2): a successful baseline probe
        // is not progress evidence; resetting on it let a persistent LOAD
        // failure restart its streak every cycle and retry forever.
        if (baseline == null) {
            Log.i("TranscriptReading", "refresh stopped: row missing for $taskId")
            onRowMissing()
            return
        }
        val loaded = try {
            load(taskId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (++consecutiveFailures >= READING_MAX_CONSECUTIVE_FAILURES) {
                Log.e("TranscriptReading",
                    "refresh giving up after $consecutiveFailures consecutive load failures for $taskId", e)
                onRowMissing()
                return
            }
            Log.w("TranscriptReading", "refresh load failed, retrying", e)
            delay(READING_ACTIVE_POLL_MS)
            continue
        }
        consecutiveFailures = 0
        if (loaded == null) {
            Log.i("TranscriptReading", "refresh stopped: row missing for $taskId")
            onRowMissing()
            return
        }
        onUpdate(loaded)
        if (isReadingTerminal(loaded.status)) {
            Log.i("TranscriptReading", "refresh stopped: terminal ${loaded.status}, " +
                "${loaded.transcript.length} chars for $taskId")
            return
        }
        while (true) {
            delay(readingRefreshIntervalMs(loaded.status))
            val state = try {
                probe(taskId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (++consecutiveFailures >= READING_MAX_CONSECUTIVE_FAILURES) {
                    Log.e("TranscriptReading",
                        "refresh giving up after $consecutiveFailures consecutive wait-probe failures for $taskId", e)
                    onRowMissing()
                    return
                }
                Log.w("TranscriptReading", "refresh probe failed, retrying", e)
                continue
            }
            consecutiveFailures = 0
            when (state) {
                null -> {
                    Log.i("TranscriptReading", "refresh stopped: row missing for $taskId")
                    onRowMissing()
                    return
                }
                baseline -> Unit
                else -> break
            }
        }
    }
}

/**
 * TASK-1201: the reading hosts' shared render glue, so the spinner, the
 * null-row placeholder, and the [TranscriptSheetContent] call exist once.
 * The host owns only the window chrome and passes its sizing [modifier].
 */
@Composable
fun TranscriptReadingBody(content: TranscriptReadingContent?, modifier: Modifier) {
    val loaded = content
    if (loaded == null) {
        Box(
            modifier = modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(40.dp))
        }
    } else {
        TranscriptSheetContent(
            transcript = loaded.transcript,
            summary = loaded.summary,
            audioDurationSeconds = loaded.audioDurationSeconds,
            senderName = loaded.senderName,
            signature = loaded.signature,
            status = loaded.status,
            modifier = modifier,
        )
    }
}

/**
 * The reading hosts' shared theme law: the SYSTEM dark/light (these hosts
 * read over other apps, where the app-internal mode pin would look
 * foreign); the text-size step stays the user's app-wide preference.
 */
@Composable
fun TranscriptReadingTheme(
    preferencesManager: PreferencesManager,
    content: @Composable () -> Unit,
) {
    val textScaleName by preferencesManager.textScalePreference.collectAsState(
        initial = PreferencesManager.DEFAULT_TEXT_SCALE)
    AntiVocaleTheme(mode = ThemeMode.SYSTEM,
        textScale = TextScale.fromName(textScaleName)) {
        content()
    }
}
