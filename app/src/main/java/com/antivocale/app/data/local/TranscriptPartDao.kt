package com.antivocale.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * TASK-1122 (GH #190): the spill slices of oversized transcripts. Writers
 * go through [TranscriptTextStore] (the parts-before-flag transaction is
 * the reader law's atomicity guarantee); these queries are its raw
 * building blocks plus the observed read the detail view rides.
 *
 * The payload queries are KIND-SCOPED (increment 2): a text spill and a
 * cues spill of the same row live side by side and must never see each
 * other's slices. The all-kinds shapes stay only where BOTH payloads go
 * together (the tests' storage assertions and the no-row rollback arm).
 */
@Dao
interface TranscriptPartDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(parts: List<TranscriptPartEntity>)

    @Query("SELECT * FROM transcript_parts WHERE taskId = :taskId AND kind = :kind ORDER BY partIndex ASC")
    suspend fun byTaskId(taskId: String, kind: String): List<TranscriptPartEntity>

    /**
     * The observed variant for the full-text flow, joined through the logs
     * row id (the detail view knows the row id, the parts table the taskId;
     * Room observes BOTH tables through the join, so a flag flip or a parts
     * write re-emits).
     */
    @Query("SELECT p.taskId, p.kind, p.partIndex, p.text FROM transcript_parts p " +
        "JOIN logs l ON l.taskId = p.taskId WHERE l.id = :rowId AND p.kind = :kind ORDER BY p.partIndex ASC")
    fun byRowIdFlow(rowId: String, kind: String): Flow<List<TranscriptPartEntity>>

    /** Deletes ONE payload's slices of the row (the spill's replace arm,
     *  the import, the orphan cleanup). */
    @Query("DELETE FROM transcript_parts WHERE taskId = :taskId AND kind = :kind")
    suspend fun deleteByTaskId(taskId: String, kind: String)

    /** Deletes BOTH payloads' slices (the row-gone rollback arm and the tests). */
    @Query("DELETE FROM transcript_parts WHERE taskId = :taskId")
    suspend fun deleteAllByTaskId(taskId: String)

    /** Both kinds' slice count of one row (the tests' no-parts assertions). */
    @Query("SELECT COUNT(*) FROM transcript_parts WHERE taskId = :taskId")
    suspend fun countByTaskId(taskId: String): Int

    /** One kind's slice count of one row (the orphan cleanup's guard). */
    @Query("SELECT COUNT(*) FROM transcript_parts WHERE taskId = :taskId AND kind = :kind")
    suspend fun countByTaskId(taskId: String, kind: String): Int
}
