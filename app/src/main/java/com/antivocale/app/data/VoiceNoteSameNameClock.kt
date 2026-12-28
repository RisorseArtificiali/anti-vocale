package com.antivocale.app.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TASK-1316 slice 2: the same-named file lookup inside a client's granted
 * voice-notes tree, the maintainer's "day plus hour when the folder
 * permission exists". PRIVACY CONTRACT (AC#8): the walk reads the folder
 * LISTING only, display names and last-modified times, never a document
 * body, never a size; the caller's display name is matched in memory and
 * never stored or logged by this walk. The caller owns the client match
 * ([VoiceNoteSource.forShareAuthority]): a tree of the OTHER client is
 * never consulted. WhatsApp's PTT layout nests each note one numeric
 * counter folder below the tree root, so the walk lists the root's
 * counter names and walks the counter FOLDERS newest first (the higher
 * counter is the later batch; determinism when two counters could hold
 * the same PTT name), stopping at the first exact-name match; the
 * children's own order within a folder is provider-defined and never
 * relied on. Bounds: at most [MAX_COUNTER_FOLDERS] counter folders; an
 * unreadable folder (revoked mid-walk, provider refusal) is skipped, not
 * fatal, and every refusal degrades to null, which the caller renders as
 * the day alone.
 */
object VoiceNoteSameNameClock {

    /** The walk's folder bound: a real WhatsApp tree stays far below it. */
    internal const val MAX_COUNTER_FOLDERS = 512

    /**
     * The last-modified of the same-named file in [treeUriString]'s tree,
     * or null (no grant, unreadable tree, no match, walk over the bound).
     * Binder work: callers run it from their IO lane; the [withContext]
     * here is defensive so no future caller pays a main-thread query.
     */
    suspend fun lastModifiedOrNull(context: Context, treeUriString: String?, displayName: String): Long? =
        withContext(Dispatchers.IO) {
            if (treeUriString == null) return@withContext null
            val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull()
                ?: return@withContext null
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                ?: return@withContext null
            val counterNames = runCatching {
                context.contentResolver.query(
                    DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId),
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null, null, null,
                )?.use { c ->
                    buildList { while (c.moveToNext()) c.getString(0)?.let(::add) }
                }
            }.getOrNull() ?: return@withContext null
            // Numeric descending: the later batch first. What counts as a
            // counter folder is the detector's published definition
            // ([VoiceNoteFilter.isCounterFolderName], the same WhatsApp
            // layout); the int value here is only the sort key.
            val counters = counterNames
                .filter(VoiceNoteFilter::isCounterFolderName)
                .mapNotNull { name -> name.toIntOrNull()?.let { name to it } }
                .sortedByDescending { it.second }
            var walked = 0
            for ((counter, _) in counters) {
                if (++walked > MAX_COUNTER_FOLDERS) break
                val found = runCatching {
                    context.contentResolver.query(
                        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, "$rootDocId/$counter"),
                        arrayOf(
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                        null, null, null,
                    )?.use { c ->
                        var match: Long? = null
                        while (match == null && c.moveToNext()) {
                            if (!c.isNull(0) && c.getString(0) == displayName && !c.isNull(1)) {
                                match = c.getLong(1)
                            }
                        }
                        match
                    }
                }.getOrNull()
                if (found != null) return@withContext found
            }
            return@withContext null
        }
}
