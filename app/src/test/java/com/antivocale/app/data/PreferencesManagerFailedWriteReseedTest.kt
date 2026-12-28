package com.antivocale.app.data

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1322: the failed-write half of the write-time window fix. With the
 * cache refresh riding inside the edit's transform, a FAILED or CANCELLED
 * edit can leave the cache on the value the transform already applied
 * while the store keeps the last committed one: DataStore's write path is
 * straight-line (bytecode-verified on both cached core versions, 1.1.1
 * and 1.1.7: no IOException retry, the failure propagates to the caller
 * and the in-memory state never moves), so the read lane would serve the
 * in-flight value until the next write or process restart, where the
 * pre-1322 shape kept serving the persisted one. The reconcile under
 * test restores ONLY this id's entry from the store's in-memory snapshot
 * on the error path (a whole-cache reseed would double-apply other
 * writers' non-idempotent post-commit cache updates) and rethrows the
 * original failure untouched, restoring the pre-1322 failed-write
 * behavior.
 *
 * Four arms, each with its deterministic injection, no interleave needed:
 * the IOException save and clear over [FailingEditDataStore] (the
 * transform wrapper runs the production transform, dirtying the cache
 * exactly as a real edit would, then throws before the actor reaches its
 * write), the CANCELLATION arm over [HangingEditDataStore] (the edit
 * hangs after the transform; cancelling the caller must still reconcile
 * the lane), and the reconcile's OWN failure over
 * [FailingEditAndReadDataStore] (the store read fails once armed; the
 * ORIGINAL write failure must still surface, never the reconcile's). The
 * store's truth is read through a FRESH manager seeded after the failure
 * (an already-running manager's own cache would answer the pre-write seed
 * regardless), so the pin never touches the private keyed-key
 * constructor. Red on the unreconciled tree (the transform move alone):
 * the read lane serves the in-flight value. This class is NOT
 * byteman-gated; it runs in the plain battery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreferencesManagerFailedWriteReseedTest {

    private companion object {
        const val ID = BuiltInBackendIds.COHERE_TRANSCRIBE
        /** Opaque non-rooted tokens (the CI-logs content contract). */
        const val OLD_PATH = "cohere-nano-en-1322fw"
        const val NEW_PATH = "cohere-nano-it-1322fw"
    }

    @get:Rule
    val store = TempDataStoreRule("pm-1322-failed-write", primeManager = false)

    /** Delegates every read to the real store; every edit runs the real
     *  transform and then fails before the write, the exact state a disk
     *  failure after the transform leaves behind. */
    private class FailingEditDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> by delegate {
        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences = delegate.updateData { current ->
            transform(current)
            throw IOException("injected failed write (TASK-1322)")
        }
    }

    /** Every edit runs the real transform and then HANGS inside the store's
     *  actor (the cancellation door: the caller's job dies while the edit
     *  is in flight, after the transform dirtied the cache). Reads still
     *  delegate to the real store: reads do not ride the write actor. */
    private class HangingEditDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> by delegate {
        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences = delegate.updateData { current ->
            transform(current)
            awaitCancellation()
        }
    }

    /** The failing-edit wrapper plus reads that fail once armed with the
     *  injected read failure: the reconcile's own-failure doors (the
     *  manager's initialize() must still read, so the read failure is
     *  switched on only after it is built). [readFailure] chooses the
     *  door: an IOException for the best-effort miss arm, an
     *  OutOfMemoryError for the not-swallowed-Error arm (TASK-1328). */
    private class FailingEditAndReadDataStore(
        private val delegate: DataStore<Preferences>,
        private val readFailure: () -> Throwable = {
            IOException("injected reconcile read failure (TASK-1322)")
        },
    ) : DataStore<Preferences> {
        @Volatile
        private var failReads = false

        fun startFailingReads() {
            failReads = true
        }

        override val data: Flow<Preferences>
            get() = if (failReads) {
                flow { throw readFailure() }
            } else {
                delegate.data
            }

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences = delegate.updateData { current ->
            transform(current)
            throw IOException("injected failed write (TASK-1322)")
        }
    }

    /** Persists OLD through the healthy store: the shared seed of every
     *  arm. */
    private suspend fun seedPersistedOld() {
        PreferencesManagerImpl(store.context, store.dataStore).apply {
            initialize()
            saveSherpaModelPath(ID, OLD_PATH)
        }
    }

    /** Persists OLD, then returns a manager over the failing wrapper whose
     *  cache is seeded with the persisted value: the shared arrange of the
     *  two IOException arms. */
    private suspend fun failingManagerSeededWithOld(): PreferencesManagerImpl {
        seedPersistedOld()
        val failing = PreferencesManagerImpl(
            store.context, FailingEditDataStore(store.dataStore)).apply { initialize() }
        assertEquals("the failing manager's cache seeds the persisted value",
            OLD_PATH, failing.sherpaModelPath(ID).first())
        return failing
    }

    @Test
    fun `a failed keyed save leaves the read lane on the persisted path`() = runBlocking {
        val failing = failingManagerSeededWithOld()

        val thrown = runCatching { failing.saveSherpaModelPath(ID, NEW_PATH) }
            .exceptionOrNull()
        assertTrue("the injected failure must surface to the caller (got $thrown)",
            thrown is IOException)

        // The store truth read fresh (a manager seeded AFTER the failure);
        // the pre-failure healthy manager's own cache would answer OLD
        // regardless and prove nothing about the store.
        val fresh = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }
        assertEquals("the store keeps the persisted path",
            OLD_PATH, fresh.sherpaModelPath(ID).first())
        assertEquals("a failed save must leave the read lane on the persisted path, not the in-flight one",
            OLD_PATH, failing.sherpaModelPath(ID).first())
    }

    @Test
    fun `a failed keyed clear leaves the read lane on the persisted path`() = runBlocking {
        val failing = failingManagerSeededWithOld()

        val thrown = runCatching { failing.clearSherpaModelPath(ID) }
            .exceptionOrNull()
        assertTrue("the injected failure must surface to the caller (got $thrown)",
            thrown is IOException)

        val fresh = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }
        assertEquals("the store keeps the persisted path",
            OLD_PATH, fresh.sherpaModelPath(ID).first())
        assertEquals("a failed clear must leave the read lane on the persisted path, not the cleared in-flight one",
            OLD_PATH, failing.sherpaModelPath(ID).first())
    }

    @Test
    fun `a cancelled keyed save still reconciles the lane to the persisted path`() = runBlocking {
        seedPersistedOld()
        val hanging = PreferencesManagerImpl(
            store.context, HangingEditDataStore(store.dataStore)).apply { initialize() }
        val writer = CoroutineScope(Job()).launch { hanging.saveSherpaModelPath(ID, NEW_PATH) }
        // The transform dirties the cache before the edit hangs: the lane
        // shows the in-flight value, so the cancellation below has
        // something to roll back.
        withTimeout(5_000) {
            while (hanging.sherpaModelPath(ID).first() != NEW_PATH) delay(20)
        }

        writer.cancelAndJoin()

        assertEquals("a cancelled edit must still reconcile the lane to the persisted path",
            OLD_PATH, hanging.sherpaModelPath(ID).first())
    }

    @Test
    fun `a failing reconcile never masks the original write failure`() = runBlocking {
        seedPersistedOld()
        val wrapper = FailingEditAndReadDataStore(store.dataStore)
        val failing = PreferencesManagerImpl(store.context, wrapper).apply { initialize() }
        wrapper.startFailingReads()
        assertEquals(OLD_PATH, failing.sherpaModelPath(ID).first())

        val thrown = runCatching { failing.saveSherpaModelPath(ID, NEW_PATH) }
            .exceptionOrNull()
        assertTrue("the injected failure must surface to the caller (got $thrown)",
            thrown is IOException)
        assertEquals("the ORIGINAL write failure must surface, never the reconcile's own",
            "injected failed write (TASK-1322)", thrown?.message)
        // The documented best-effort miss: the lane keeps the in-flight
        // value when the reconcile itself cannot read the store.
        assertEquals(NEW_PATH, failing.sherpaModelPath(ID).first())
    }

    /** TASK-1328: the reconcile's own failure leaves exactly ONE trace
     *  line through the project's logger (android.util.Log, the data
     *  layer's convention), and the line carries no lane content: no path
     *  token, no '/' (a DataStore IO message embeds the store's file
     *  path). Red on the unreconciled tree: the catch is silent. */
    @Test
    fun `a failing reconcile leaves one log line without the lane's content`() = runBlocking {
        seedPersistedOld()
        val wrapper = FailingEditAndReadDataStore(store.dataStore)
        val failing = PreferencesManagerImpl(store.context, wrapper).apply { initialize() }
        wrapper.startFailingReads()

        val thrown = runCatching { failing.saveSherpaModelPath(ID, NEW_PATH) }
            .exceptionOrNull()
        assertTrue("the injected failure must surface to the caller (got $thrown)",
            thrown is IOException)

        val reseedLogs = org.robolectric.shadows.ShadowLog.getLogsForTag("KeyedPathReseed")
        assertEquals("exactly one trace line for the reconcile's own failure",
            1, reseedLogs.size)
        val line = reseedLogs.single().msg
        assertTrue("the trace names the failure's class (got: $line)",
            line.contains("IOException"))
        assertTrue("the trace must carry no lane content (got: $line)",
            !line.contains(OLD_PATH) && !line.contains(NEW_PATH))
        assertTrue("the trace must carry no path characters (got: $line)",
            !line.contains("/"))
    }

    /** TASK-1328: an Error (OOM) escaping the reconcile's own read is NOT
     *  swallowed: it surfaces to the caller, alongside the same one-line
     *  trace. Red on the unreconciled tree: the Throwable catch eats the
     *  Error and the caller sees the IOException instead. The original
     *  write failure is deliberately NOT asserted as a suppressed
     *  exception: the withTimeout machinery re-raises its own recovered
     *  instance of an Error on the way out, so suppression added on the
     *  caught copy never reaches the caller (TASK-1328 notes). */
    @Test
    fun `an Error from the reconcile's own read is not swallowed`() = runBlocking {
        seedPersistedOld()
        val wrapper = FailingEditAndReadDataStore(store.dataStore) {
            OutOfMemoryError("injected reconcile read error (TASK-1328)")
        }
        val failing = PreferencesManagerImpl(store.context, wrapper).apply { initialize() }
        wrapper.startFailingReads()

        val thrown = runCatching { failing.saveSherpaModelPath(ID, NEW_PATH) }
            .exceptionOrNull()
        assertTrue(
            "an Error from the reconcile's own read must surface to the caller, " +
                "never be swallowed (got $thrown)",
            thrown is OutOfMemoryError)
        assertEquals("exactly one trace line for the reconcile's own failure",
            1, org.robolectric.shadows.ShadowLog.getLogsForTag("KeyedPathReseed").size)
    }
}
