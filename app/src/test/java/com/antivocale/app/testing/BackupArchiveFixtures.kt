package com.antivocale.app.testing

import com.antivocale.app.data.BackupArchiveCodec
import com.antivocale.app.data.BackupHistoryCodec
import com.antivocale.app.data.local.LogEntity
import java.io.ByteArrayOutputStream

/**
 * TASK-1174 AC#4: the ONE crafted-archive builder for the settings backup
 * suites (the RepoFiles.kt one-object precedent). It replaces the private
 * archive() copy SettingsViewModelBackupTest grew (whose KDoc existed
 * precisely to keep the shape one edit) and the inline zip block
 * TestSpiBackupOpsTest shipped with TASK-1173, so a future archive-shape
 * change is one edit here, not N divergent zip blocks. Invent data only:
 * every row and setting is a synthetic phrase, never a real transcript.
 */
object BackupArchiveFixtures {

    /** A SUCCESS AUDIO row; taskId defaults to task-$id (distinct per id
     *  unless the caller passes a shared one to craft a duplicate). */
    fun row(id: String, timestamp: Long, taskId: String = "task-$id") = LogEntity(
        id = id, timestamp = timestamp, taskId = taskId,
        type = "AUDIO", status = "SUCCESS", result = "text $id")

    /** The archive line for [row] (the codec's own JSON form). */
    fun lineOf(row: LogEntity): String =
        BackupHistoryCodec.rowToJson(row, row.result, row.segments).toString()

    /**
     * One crafted archive: the settings map plus raw history lines (build
     * the lines with [lineOf], interleave foreign strings for malformed
     * drops). The manifest carries a fixed version/stamp so the bytes are
     * reproducible; production stamps them live.
     */
    fun archive(settings: Map<String, Any>, historyLines: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            BackupArchiveCodec.writeSettingsEntries(zip, settings, "test", 1L)
            zip.putNextEntry(java.util.zip.ZipEntry(BackupHistoryCodec.HISTORY_ENTRY))
            zip.write(historyLines.joinToString("\n").toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    /**
     * Reads the archive's history back through the real codecs: the row
     * ids in written order plus the malformed-line drop count, the pair
     * every suite asserting on an exported archive needs (the reader twin
     * of [archive], so a codec read-shape change is also one edit).
     */
    suspend fun readHistoryIds(bytes: ByteArray): Pair<List<String>, Int> =
        BackupArchiveCodec.openHistoryReader(bytes.inputStream())!!.let { reader ->
            val ids = mutableListOf<String>()
            val dropped = BackupHistoryCodec.readHistoryEntryChunked(reader) { chunk ->
                ids.addAll(chunk.map { it.id })
            }
            ids to dropped
        }
}
