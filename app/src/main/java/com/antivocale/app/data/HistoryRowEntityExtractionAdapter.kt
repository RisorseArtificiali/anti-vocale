package com.antivocale.app.data

import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.entities.HistoryRowExtraction

/**
 * TASK-1125 slice 3: the Android-side adapter the pure core names in its own
 * KDoc (HistoryRowEntityExtraction: "the adapter from the Room row lives
 * OUTSIDE this package"). Its whole job is carrying the row's columns across
 * to [HistoryRowExtraction]: every decision about those fields, the reference
 * instant, the day-only decode and the language choice, already lives in the
 * pure core, so a second copy here could only drift from it.
 *
 * THE TEXT IS A PARAMETER, never derived here. The row's shown text has ONE
 * existing derivation, LogsViewModel.fullTextOf (the collected
 * speaker-annotated derivation when the row carries labels, else the inline
 * result column, else the TASK-1122 parts seam's reassembly), and that path is
 * suspend and store-backed (TranscriptTextStore), exactly the case the slice
 * plan foresaw: the caller that already owns the derivation hands the string
 * in, the same parameter convention BackupHistoryCodec uses for its own
 * fullTextOf. The adapter reads no text column of its own, so entity
 * intervals always index the same string the History row renders.
 */
object HistoryRowEntityExtractionAdapter {

    /** The row's fields, verbatim, beside the caller-derived [rowText]. */
    fun fromRow(row: LogEntity, rowText: String): HistoryRowExtraction = HistoryRowExtraction(
        text = rowText,
        timestampMs = row.timestamp,
        originTimestampMs = row.originTimestampMs,
        originDayOnly = row.originDayOnly,
        languagePin = row.languagePin,
        detectedLanguage = row.detectedLanguage,
    )
}
