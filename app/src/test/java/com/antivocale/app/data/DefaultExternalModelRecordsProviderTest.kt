package com.antivocale.app.data

import com.antivocale.app.testing.await
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * TASK-1236: [DefaultExternalModelRecordsProvider.resolvedRecords] is the
 * store-truth bridge backend resolution consumes at cold start, before the
 * provider's first emission. The snapshot seam ([records]) is untouched;
 * the pinned contract is resolution-only: store truth pre-emission, the
 * emitted snapshot after, no per-call store reads on the hot path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class DefaultExternalModelRecordsProviderTest {

    private val dirs = mutableListOf<File>()

    @After
    fun cleanUp() {
        dirs.forEach { it.deleteRecursively() }
    }

    private fun tempDir(tag: String): File =
        Files.createTempDirectory("provider-$tag").toFile().also { dirs.add(it) }

    private fun record(id: String, dir: String) = ExternalModelRecord(
        id = id, displayName = "model-$id", dir = dir,
        family = ModelFamily.CTC, modelType = "nemo_ctc", languages = emptyList(),
        source = ExternalModelSource.URL, sourceUrl = null,
        files = emptyMap(), sizeBytes = 1, importedAt = 0)

    @Test
    fun `before any emission resolvedRecords serves the store's valid records (cold-start bridge)`() = runTest {
        // A collector that never starts is the deterministic encoding of
        // "before any emission": the flag that flips after the first
        // assignment stays false, so resolution must bridge to the store.
        val scope = CoroutineScope(SupervisorJob())
        scope.cancel()
        val store = ExternalModelStore(FakePreferencesManager())
        val live = record("live", tempDir("bridge").absolutePath)
        val gone = record("gone", "/no-such-dir-provider-test")
        store.add(live)
        store.add(gone)
        val provider = DefaultExternalModelRecordsProvider(store, scope)

        // Self-check: no emission ever landed (the snapshot seam stays empty),
        // so a pass here proves the bridge, not a lucky snapshot.
        assertTrue(provider.records.value.isEmpty())

        val resolved = provider.resolvedRecords()
        assertEquals(listOf("live"), resolved.map { it.id })
    }

    @Test
    fun `after the first emission resolvedRecords serves the snapshot, not per-call store reads`() = runTest {
        val liveDir = tempDir("snap")
        val live = record("live", liveDir.absolutePath)
        val store = ExternalModelStore(FakePreferencesManager())
        store.add(live)
        val provider = DefaultExternalModelRecordsProvider(
            store, CoroutineScope(Dispatchers.Unconfined))
        // The collector rides the real Default pool: the shared await poll
        // (TASK-1166) keeps the wait on real time with the CI-hardened
        // budget, never virtual delay.
        await("the first emission lands") { provider.records.value.isNotEmpty() }

        // Store truth now disagrees with the emitted snapshot (the dir is
        // gone but no preference write happened, so nothing re-emits): the
        // hot path must keep serving the snapshot, never a per-call store
        // read.
        assertTrue(liveDir.delete())
        assertEquals(listOf("live"), provider.resolvedRecords().map { it.id })
        assertTrue(store.validRecords().isEmpty())

        // A later store mutation becomes visible only through the NEXT
        // emission, which also re-evaluates validity (the class contract: a
        // deleted dir keeps deriving a descriptor until the next preference
        // write), so the deleted-dir record drops out of that emission.
        val later = record("later", tempDir("snap-later").absolutePath)
        store.add(later)
        await("the next emission carries later") { provider.records.value.any { it.id == "later" } }
        assertEquals(listOf("later"), provider.resolvedRecords().map { it.id })
    }
}
