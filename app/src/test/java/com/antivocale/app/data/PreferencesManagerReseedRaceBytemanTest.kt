package com.antivocale.app.data

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * TASK-1328: the reseed-versus-concurrent-write race. On a failed keyed
 * write of id X the reconcile (PreferencesManagerImpl.
 * reseedKeyedCacheEntryAfterFailedWrite) reads the store snapshot and
 * rewrites X's cache entry. A concurrent SUCCESSFUL writer of the same id
 * commits its newer value AND applies it to the cache inside its edit
 * transform (TASK-1322's serialized shape); if that lands between the
 * reseed's snapshot read and its cache apply, the reseed overwrites the
 * fresher entry with the stale snapshot and the read lane serves the old
 * value while the store holds the new one, until the next write of X.
 *
 * The interleave is forced deterministically with two rules (rules.btm):
 * the park holds the reseed exactly at its cache apply (there is no
 * suspension point between the snapshot read and the apply, so test code
 * alone cannot interleave there; the park's CLASS spec is the exact binary
 * name of the nested suspend-lambda class that carries the updateAndGet
 * invoke, a bytecode fact, not a guess), and a release rule wakes it only
 * on a saveSherpaModelPath that returned NORMALLY (AT EXIT never fires on
 * the failing writer's own throw), i.e. strictly after the concurrent
 * writer's commit and cache apply. Both writers ride ONE
 * PreferencesManagerImpl over the RacingEditDataStore wrapper (the real
 * transform always runs; the write fails only while armed), because the
 * cache is per-manager and the production race needs the two writers of
 * the same id on the SHARED cache.
 *
 * Red on the unreconciled tree: the stale snapshot lands over the fresher
 * entry and the lane serves the old path. Green with the guard: the
 * reseed applies the snapshot only when the cache entry still equals the
 * value the failed transform applied, so the concurrent writer's fresher
 * entry survives.
 */
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class PreferencesManagerReseedRaceBytemanTest {

    private companion object {
        const val ARM_PROPERTY = "byteman.1328.reseed"
        const val HELD_PROPERTY = "byteman.1328.reseed.held"
        const val RELEASED_PROPERTY = "byteman.1328.reseed.released"
        const val ID = BuiltInBackendIds.COHERE_TRANSCRIBE
        /** Opaque non-rooted tokens (the CI-logs content contract). */
        const val OLD_PATH = "cohere-nano-en-1328"
        const val FAILED_PATH = "cohere-nano-it-1328"
        const val CONCURRENT_PATH = "cohere-nano-late-1328"
    }

    @get:Rule
    val store = TempDataStoreRule("pm-1328-reseed-race", primeManager = false)

    /** The racing writer's store: the real transform always runs (dirtying
     *  the cache exactly as a real edit would); the write itself fails
     *  only while [failWrites] is armed, so the ONE manager instance can
     *  host both the failed write and the concurrent successful one. That
     *  is the production race: the cache is PER-MANAGER, so two writers
     *  of the same id share it only inside one PreferencesManagerImpl
     *  (the production singleton). Kept test-private: the shared-fixture
     *  extraction of the 1322 review was declined and filed (TASK-1300),
     *  so each pin owns its wrapper. */
    private class RacingEditDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> by delegate {
        @Volatile
        var failWrites = false

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences = delegate.updateData { current ->
            val updated = transform(current)
            if (failWrites) throw IOException("injected failed write (TASK-1328)")
            updated
        }
    }

    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        clearRuleProperties()
    }

    @After
    fun disarmRules() = clearRuleProperties()

    private fun clearRuleProperties() {
        System.clearProperty(ARM_PROPERTY)
        System.clearProperty(HELD_PROPERTY)
        System.clearProperty(RELEASED_PROPERTY)
    }

    @Test
    fun `a reseed cannot overwrite a concurrent successful write of the same id`() = runBlocking {
        // The persisted pre-write state, through the healthy store.
        PreferencesManagerImpl(store.context, store.dataStore).apply {
            initialize()
        }.saveSherpaModelPath(ID, OLD_PATH)

        // ONE manager over the racing wrapper: it hosts BOTH writes, the
        // way the production singleton hosts every keyed writer.
        val wrapper = RacingEditDataStore(store.dataStore)
        val manager = PreferencesManagerImpl(store.context, wrapper).apply { initialize() }
        assertEquals("the manager's cache seeds the persisted value",
            OLD_PATH, manager.sherpaModelPath(ID).first())

        // W1: the write that fails after its transform dirtied the cache.
        wrapper.failWrites = true
        val outcome = CompletableDeferred<Throwable?>()
        System.setProperty(ARM_PROPERTY, "true")
        val failedWriter = CoroutineScope(Dispatchers.IO + Job()).launch {
            outcome.complete(
                runCatching { manager.saveSherpaModelPath(ID, FAILED_PATH) }.exceptionOrNull())
        }
        // Rule health: the park holds the reseed AFTER its snapshot read,
        // so the writer failed, the cache holds the in-flight value and the
        // reconcile is between the read and the apply.
        withTimeout(15_000) {
            while (System.getProperty(HELD_PROPERTY) == null) delay(20)
        }
        assertEquals("the failing writer left the lane on the in-flight value",
            FAILED_PATH, manager.sherpaModelPath(ID).first())

        // W2: the concurrent SUCCESSFUL writer of the same id, on the SAME
        // manager (same cache): its commit and its cache apply ride its
        // edit transform, and its normal return fires the release rule
        // strictly after both.
        wrapper.failWrites = false
        manager.saveSherpaModelPath(ID, CONCURRENT_PATH)
        assertEquals("the release rule must have fired on the concurrent writer's return",
            "1", System.getProperty(RELEASED_PROPERTY))

        failedWriter.join()
        val thrown = outcome.await()
        assertTrue("the injected failure must still surface to the caller (got $thrown)",
            thrown is IOException)

        // Store truth, read fresh: the concurrent value committed.
        val fresh = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }
        assertEquals("the concurrent writer's value is what the store holds",
            CONCURRENT_PATH, fresh.sherpaModelPath(ID).first())

        println("[byteman-branch] 1328-reseed-race park=engaged released=${System.getProperty(RELEASED_PROPERTY)}")
        assertEquals(
            "the reseed must not overwrite the concurrent writer's fresher cache entry: the " +
                "lane serves the stale snapshot again while the store holds the concurrent value",
            CONCURRENT_PATH, manager.sherpaModelPath(ID).first())
    }
}
