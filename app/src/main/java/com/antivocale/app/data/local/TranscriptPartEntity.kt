package com.antivocale.app.data.local

import androidx.room.Entity

/**
 * TASK-1122 (GH #190): one spill slice of a transcript whose assembled text
 * exceeded the inline threshold. The logs row keeps the inline PREFIX in
 * `result` plus the [LogEntity.resultInParts] flag; the full text is
 * prefix + parts by [partIndex] (see [TranscriptTextStore] for the reader
 * law). Parts hold the REMAINDER after the prefix, never a copy of it, so
 * a torn state can degrade to the prefix without ever doubling text.
 */
@Entity(tableName = "transcript_parts", primaryKeys = ["taskId", "partIndex"])
data class TranscriptPartEntity(
    val taskId: String,
    val partIndex: Int,
    val text: String,
)
