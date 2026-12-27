package com.antivocale.app.data

import com.antivocale.app.BuildConfig
import com.antivocale.app.data.local.TranscriptTextStore
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException

/**
 * TASK-1174: the shared core of the Settings backup archive transfer, so
 * the ViewModel (SAF orchestration and UI state) and the debug SPI
 * (files-dir lanes, JSON envelope) run the SAME logic and cannot drift,
 * after TASK-1173 shipped the SPI ops as a structural copy of the
 * ViewModel arms. ONE owner of the export wiring and of the import block,
 * next to the codecs that own the archive vocabulary (the
 * [ModelBundleTransfer] precedent). Callers own the stream and the
 * presentation of [ImportOutcome].
 *
 * Cancellation discipline (AC#3, the TASK-1173 review carry): this core
 * never folds a [CancellationException] into an outcome; it propagates,
 * so a cancelled caller scope cancels instead of reporting a user-facing
 * failure. The core CLOSES every stream it consumes ([export] closes
 * [out] with the zip; [import] closes each stream the factory hands it);
 * callers own only obtaining the streams and presenting the outcomes.
 */
object SettingsBackupTransfer {

    /**
     * The three outcome arms of an import, exactly the arms both callers
     * reported before the extraction: an unreadable archive applies
     * NOTHING, a history-write failure after the settings applied keeps
     * them and reports its OWN outcome, and the success carries the
     * counters both lanes count.
     */
    sealed interface ImportOutcome {
        /** The settings pass read no archive (not a zip, no manifest, a
         *  newer format version, or the source would not even open);
         *  NOTHING was applied. */
        data object UnreadableArchive : ImportOutcome

        /** The settings applied but the history merge failed; the cause
         *  rides along for the callers' failure channels. The retry is
         *  idempotent. */
        data class HistoryFailed(val cause: Exception) : ImportOutcome

        data class Success(
            val settingsKeys: Int,
            val imported: Int,
            val duplicatesDropped: Int,
            val malformedDropped: Int,
        ) : ImportOutcome {
            /** Every dropped line, both categories: the one drop figure
             *  both callers report (the ViewModel's Done args and the SPI
             *  envelope's dropped key). */
            val dropped: Int get() = duplicatesDropped + malformedDropped
        }
    }

    /** The counts both callers report for an export. */
    data class ExportCounts(val settingsKeys: Int, val historyRows: Int)

    /**
     * Writes the full archive to [out] (whitelisted settings plus the
     * whole history streamed page-by-page onto the output stream; the
     * history never buffers as one heap copy, the 256MB lesson) and
     * closes it. The rows are counted at the page seam because the codec
     * reports no spill counts of its own.
     */
    suspend fun export(
        out: OutputStream,
        preferences: PreferencesManager,
        store: TranscriptTextStore,
    ): ExportCounts {
        val values = preferences.exportPortableSettings()
        var rows = 0
        ZipOutputStream(out).use { zip ->
            BackupArchiveCodec.writeSettingsEntries(
                zip, values, BuildConfig.VERSION_NAME, System.currentTimeMillis())
            // TASK-1122 (GH #190): lean paged rows plus the parts seam's
            // assembled text (a full-row SELECT * page is the 2MB
            // CursorWindow wall on marathon rows), exactly as both callers
            // wired it before the extraction.
            BackupHistoryCodec.writeHistoryEntry(
                zip,
                pageFetcher = { before, limit ->
                    store.pageExportRows(before, limit).also { rows += it.size }
                },
                fullTextOf = { row -> store.fullTextOf(row.taskId) },
                fullCuesOf = { row -> store.fullCuesOf(row.taskId) })
        }
        return ExportCounts(settingsKeys = values.size, historyRows = rows)
    }

    /**
     * The import block: the settings apply in ONE DataStore transaction
     * (whitelist-gated), the history rows merge idempotently (REPLACE on
     * the row id, streamed chunk-by-chunk straight off the zip stream so
     * the heap never holds the archive or the history whole), and
     * malformed rows drop and count. Two passes over two FRESH streams
     * ([open] is called twice: validation first, then the merge) instead
     * of one full-buffer copy. An unreadable archive applies NOTHING.
     *
     * [open] may return null for the pass it serves: the Settings flow's
     * original safe-call chain treats a source that will not open as no
     * archive (the settings pass answers [ImportOutcome.UnreadableArchive];
     * a history pass that cannot reopen silently imports nothing, the
     * pre-extraction quirk, preserved on purpose).
     *
     * The store's own importRows bijection guard is NOT counted here by
     * design: it is defense in depth for non-VM callers, and this
     * run-scoped set is the counted layer.
     */
    suspend fun import(
        open: () -> InputStream?,
        preferences: PreferencesManager,
        store: TranscriptTextStore,
    ): ImportOutcome {
        val settings = open()?.use { BackupArchiveCodec.readSettings(it) }
            ?: return ImportOutcome.UnreadableArchive
        preferences.importPortableSettings(settings)
        return try {
            var imported = 0
            // TASK-1131 bijection guard: taskId is the parts namespace
            // key, so two archive lines sharing one taskId tear each other
            // at the store. This run-scoped set drops every line whose
            // taskId a previous chunk of THIS import already claimed (the
            // store's own importRows guard pins one batch; duplicates here
            // count as dropped, like malformed lines).
            val seenTaskIds = HashSet<String>()
            var duplicateDropped = 0
            var malformedDropped = 0
            open()?.use { stream ->
                BackupArchiveCodec.openHistoryReader(stream)?.let { reader ->
                    malformedDropped = BackupHistoryCodec.readHistoryEntryChunked(reader) { chunk ->
                        // A blank taskId (legacy/foreign lines missing the
                        // key) is a meaningless identifier: blank rows never
                        // claim the namespace (importRows mints each its
                        // own), so only real ids dedup here.
                        val fresh = chunk.filter { it.taskId.isBlank() || seenTaskIds.add(it.taskId) }
                        duplicateDropped += chunk.size - fresh.size
                        imported += fresh.size
                        // TASK-1122 (GH #190): the spill-aware merge (REPLACE
                        // on id stays idempotent; rows past the threshold
                        // land prefix + parts, never a big inline blob the
                        // reads could not open).
                        store.importRows(fresh)
                    }
                }
            }
            ImportOutcome.Success(
                settingsKeys = settings.size,
                imported = imported,
                duplicatesDropped = duplicateDropped,
                malformedDropped = malformedDropped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ImportOutcome.HistoryFailed(e)
        }
    }
}
