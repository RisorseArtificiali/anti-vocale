package com.antivocale.app.data

import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import java.io.IOException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * TASK-1329: the scrub's failed-write half, the 1322 rule scoped to the
 * pin's single cache field. With the cache refresh riding inside the
 * scrub's edit transform, a FAILED or CANCELLED clear can leave the cache
 * on the cleared value the transform already applied while the store
 * keeps the last committed pin: DataStore's write path is straight-line
 * (bytecode-verified in TASK-1322 on both cached core versions: no
 * IOException retry, the failure propagates and the in-memory state
 * never moves), so the read lane would serve the cleared pin until the
 * next write or process restart. The reconcile under test restores the
 * field from the store's in-memory snapshot on the error path and
 * rethrows the original failure untouched.
 *
 * Three arms, each with its deterministic injection, no interleave
 * needed: the IOException clear over [FailingEditDataStore] (the
 * transform wrapper runs the production transform, dirtying the cache
 * exactly as a real edit would, then throws before the actor reaches its
 * write), the CANCELLATION arm over [HangingEditDataStore] (the edit hangs
 * after the transform; cancelling the caller must still reconcile the
 * field), and the reconcile's OWN failure over
 * [FailingEditAndReadDataStore] (the store read fails once armed; the
 * ORIGINAL write failure must still surface, never the reconcile's). The
 * store's truth is read through a FRESH manager seeded after the failure
 * (an already-running manager's own cache would answer the pre-write seed
 * regardless). Red on the unreconciled tree (the transform move alone):
 * the read lane serves the in-flight cleared value. This class is NOT
 * byteman-gated; it runs in the plain battery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class PreferencesManagerRefinementPinFailedWriteTest {

    private companion object {
        const val ID = BuiltInBackendIds.WHISPER
    }

    @get:Rule
    val store = TempDataStoreRule("pm-1329-failed-write", primeManager = false)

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
            throw IOException("injected failed write (TASK-1329)")
        }
    }

    /** Every edit runs the real transform and then HANGS inside the
     *  store's actor (the cancellation door: the caller's job dies while
     *  the edit is in flight, after the transform dirtied the cache).
     *  Reads still delegate to the real store: reads do not ride the
     *  write actor. */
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

    /** The failing-edit wrapper plus reads that fail once armed: the
     *  reconcile's own-failure door (the manager's initialize() must
     *  still read, so the read failure is switched on only after it is
     *  built). */
    private class FailingEditAndReadDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        @Volatile
        private var failReads = false

        fun startFailingReads() {
            failReads = true
        }

        override val data: Flow<Preferences>
            get() = if (failReads) {
                flow { throw IOException("injected reconcile read failure (TASK-1329)") }
            } else {
                delegate.data
            }

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences = delegate.updateData { current ->
            transform(current)
            throw IOException("injected failed write (TASK-1329)")
        }
    }

    /** Persists the pin through the healthy store: the shared seed of
     *  every arm. */
    private suspend fun seedPersistedPin() {
        PreferencesManagerImpl(store.context, store.dataStore).apply {
            initialize()
            saveRefinementModelBackendId(ID)
        }
    }

    /** Persists the pin, then returns a manager over the failing wrapper
     *  whose cache is seeded with the persisted value. */
    private suspend fun failingManagerSeededWithPin(): PreferencesManagerImpl {
        seedPersistedPin()
        val failing = PreferencesManagerImpl(
            store.context, FailingEditDataStore(store.dataStore)).apply { initialize() }
        assertEquals("the failing manager's cache seeds the persisted pin",
            ID, failing.refinementModelBackendId.first())
        return failing
    }

    @Test
    fun `a failed scrub clear leaves the read lane on the persisted pin`() = runBlocking {
        val failing = failingManagerSeededWithPin()

        val thrown = runCatching { failing.clearRefinementPinIfNaming(ID) }
            .exceptionOrNull()
        assertTrue("the injected failure must surface to the caller (got $thrown)",
            thrown is IOException)

        // The store truth read fresh (a manager seeded AFTER the failure);
        // the pre-failure healthy manager's own cache would answer the
        // persisted pin regardless and prove nothing about the store.
        val fresh = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }
        assertEquals("the store keeps the persisted pin",
            ID, fresh.refinementModelBackendId.first())
        assertEquals("a failed clear must leave the read lane on the persisted pin, not the in-flight cleared one",
            ID, failing.refinementModelBackendId.first())
    }

    @Test
    fun `a cancelled scrub clear still reconciles the lane to the persisted pin`() = runBlocking {
        seedPersistedPin()
        val hanging = PreferencesManagerImpl(
            store.context, HangingEditDataStore(store.dataStore)).apply { initialize() }
        val writer = CoroutineScope(Job()).launch { hanging.clearRefinementPinIfNaming(ID) }
        // The transform dirties the cache before the edit hangs: the lane
        // shows the in-flight cleared value, so the cancellation below has
        // something to roll back.
        withTimeout(5_000) {
            while (hanging.refinementModelBackendId.first() != "") delay(20)
        }

        writer.cancelAndJoin()

        assertEquals("a cancelled edit must still reconcile the lane to the persisted pin",
            ID, hanging.refinementModelBackendId.first())
    }

    @Test
    fun `a failing reconcile never masks the original scrub failure`() = runBlocking {
        seedPersistedPin()
        val wrapper = FailingEditAndReadDataStore(store.dataStore)
        val failing = PreferencesManagerImpl(store.context, wrapper).apply { initialize() }
        wrapper.startFailingReads()
        assertEquals(ID, failing.refinementModelBackendId.first())

        val thrown = runCatching { failing.clearRefinementPinIfNaming(ID) }
            .exceptionOrNull()
        assertTrue("the injected failure must surface to the caller (got $thrown)",
            thrown is IOException)
        assertEquals("the ORIGINAL write failure must surface, never the reconcile's own",
            "injected failed write (TASK-1329)", thrown?.message)
        // The documented best-effort miss: the lane keeps the in-flight
        // value when the reconcile itself cannot read the store.
        assertEquals("", failing.refinementModelBackendId.first())
    }
}
