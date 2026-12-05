package com.antivocale.app.data.local

import androidx.room.Entity

/**
 * TASK-1122 (GH #190): one spill slice of a transcript whose assembled text
 * exceeded the inline threshold. The logs row keeps the inline PREFIX in
 * `result` plus the [LogEntity.resultInParts] flag; the full text is
 * prefix + parts by [partIndex] (see [TranscriptTextStore] for the reader
 * law). Parts hold the REMAINDER after the prefix, never a copy of it, so
 * a torn state can degrade to the prefix without ever doubling text.
 *
 * TASK-1122 increment 2: [kind] widens the spill to the row's OTHER
 * length-scaling payload, the cues JSON ([LogEntity.segments] +
 * [LogEntity.segmentsInParts]; the cues grow at the same rate as the text
 * in the same row, so spilling only the text leaves the wall standing for
 * diarized marathon runs). One table, one kind column, one cascade: every
 * taskId-keyed delete ([LogDao]'s row deletes, the orphan cleanup) covers
 * both payloads for free; a second table would need a parallel cascade
 * statement at each delete site. The PK widens to (taskId, kind, partIndex)
 * so a text spill and a cues spill of the same row share the table without
 * colliding on the indices.
 */
@Entity(tableName = "transcript_parts", primaryKeys = ["taskId", "kind", "partIndex"])
data class TranscriptPartEntity(
    val taskId: String,
    /** Which of the row's spilled payloads this slice carries; see the [Companion] constants. */
    val kind: String,
    val partIndex: Int,
    val text: String,
) {
    companion object {
        /** The spilled remainder of [LogEntity.result]. */
        const val KIND_TEXT = "text"

        /** The spilled remainder of [LogEntity.segments] (the cues JSON). */
        const val KIND_CUES = "cues"
    }
}
