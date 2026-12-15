package com.antivocale.app.data

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

/**
 * TASK-1187: the terminal record for notes the received-only gate
 * skipped. A skipped note gets NO History row, so the 842 duplicate
 * guard (which keys on completed rows) cannot see it: without this
 * ledger, a redelivered skip (a redownload, a re-fired folder event
 * after process death) would re-enter the gate, and a blind re-entry
 * (the RAM identity cache died with the process) would transcribe the
 * outgoing note the user asked to suppress. One bounded FIFO of task
 * ids, namespaced by construction ("voicenote_" vs "voicenote_w4b_"),
 * so both clients share one key with no cross-talk. The per-source skip
 * COUNTER rides the same record: one owner for a skip's whole durable
 * trace (the ledger entry and the count are one event).
 *
 * The catch-up WATERMARK needs no matching work: it already advances on
 * the detector's EMISSION (VoiceNoteDetector.advanceWatermark runs for
 * every emitted note, transcribed or not), so a skipped note is behind
 * the watermark and no cold-start sweep re-offers it. The ledger closes
 * the remaining redelivery lane.
 *
 * Storage: one JSON array string under the [PreferencesManager]'s
 * voiceNoteSkippedLedgerJson, read fresh per call (no in-memory mirror:
 * the parse is a bounded micro-cost next to the SAF copy every enqueue
 * already performs, and a mirror would go stale under a second ledger
 * instance or an external write). Bounded to [CAP] newest ids (FIFO):
 * a skipped note older than the cap ages out exactly when its PTT name
 * has left any realistic redelivery window, and an aged-out re-skip
 * costs one more gate evaluation.
 */
@Singleton
class VoiceNoteSkipLedger @Inject constructor(
    private val preferencesManager: PreferencesManager,
) {
    /** Only [record] writes; the mutex keeps read-parse-add-save atomic. */
    private val mutex = Mutex()

    /**
     * True when [taskId] was skipped by the gate (terminal). A store
     * failure answers FALSE (fail open: the note transcribes once more,
     * exactly what a broken store costs elsewhere) instead of throwing
     * into the enqueue path, where it would silently drop the note (the
     * watermark has already advanced past it).
     */
    suspend fun hasSkipped(taskId: String): Boolean =
        runCatching {
            parse(preferencesManager.voiceNoteSkippedLedgerJson.firstOrNull()).contains(taskId)
        }.getOrDefault(false)

    /**
     * Records [taskId] as terminally skipped (idempotent: a re-record
     * bumps nothing) and advances the source's skip counter, all under
     * one lock. A store failure logs and leaves the skip un-recorded
     * (a redelivery re-evaluates the gate; the same fail-open class as
     * [hasSkipped]), never throws into the enqueue path.
     */
    suspend fun record(taskId: String, source: VoiceNoteSource) = mutex.withLock {
        runCatching {
            val ids = parse(preferencesManager.voiceNoteSkippedLedgerJson.firstOrNull())
            if (ids.add(taskId)) {
                while (ids.size > CAP) ids.remove(ids.first())
                preferencesManager.saveVoiceNoteSkippedLedgerJson(JSONArray(ids.toList()).toString())
                preferencesManager.bumpVoiceNoteIncomingSkipCount(source)
            }
        }.onFailure { Log.w(TAG, "skip ledger write failed; the skip is not terminal", it) }
    }

    /** Unreadable storage must never brick detection: an empty ledger is
     *  the honest recovery (the worst case is one note re-gated). */
    private fun parse(json: String?): LinkedHashSet<String> {
        if (json.isNullOrBlank()) return LinkedHashSet()
        return try {
            JSONArray(json).optStringList().toCollection(LinkedHashSet())
        } catch (e: Exception) {
            Log.w(TAG, "skip ledger unreadable, starting empty", e)
            LinkedHashSet()
        }
    }

    private companion object {
        const val TAG = "VoiceNoteSkipLedger"

        /**
         * ~40 chars per task id: the cap bounds the stored JSON to a few
         * KB while covering every note of an unusually chatty day (the
         * WhatsApp sources emit at most a few dozen notes daily).
         */
        const val CAP = 500
    }
}
