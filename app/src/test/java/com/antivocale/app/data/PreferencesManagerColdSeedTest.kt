package com.antivocale.app.data

import android.app.Application
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1164 2g (defect A): the cold-start cache seed covers EVERY keyed id
 * the app can persist. The 27/12 device leg proved the pre-2g seed did not:
 * it iterated the LEGACY fallback-key map, so the keyed ids that postdate
 * the pre-consolidation set (whistle, cohere-transcribe) never entered the
 * cold cache, and sherpaModelPath's cache-served onStart emission answered
 * null to every .first() reader in a fresh process (the orchestrator's
 * keyed bundle paths and ShareTargetManager.hasModel read "no model"; the
 * ShareCohereTranscribe alias never armed). The suite could not see it
 * because every ViewModel test fakes the preferences; this class pins the
 * REAL implementation over a real DataStore, in the fresh-process shape a
 * second instance represents: its constructor seeds its own cache from
 * the store, and no in-process write ever warms it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreferencesManagerColdSeedTest {

    @get:Rule
    val store = TempDataStoreRule("cold-seed")

    @Test
    fun `a fresh process cold-reads every keyed id the app can persist`() = runBlocking {
        val writer = store.prefs
        // The keyed family spelled on the API that predates the fix, so
        // this pin compiles against the UNFIXED tree too and its red is
        // the seed regression itself, not a missing constant: production
        // derives the same family through BuiltInBackendIds
        // .KEYED_MODEL_PATH_IDS, and a future keyed id joins both here and
        // the seed through ALL.
        val keyedIds = BuiltInBackendIds.ALL.filterNot(BuiltInBackendIds::isLlm)
        keyedIds.forEach { id -> writer.saveSherpaModelPath(id, "/cold/$id") }

        // The new-process shape: a SECOND instance over the same store
        // seeds its own cache at initialize(); nothing it reads can come
        // from an in-process write. A future keyed id that joins
        // BuiltInBackendIds without joining the seed reds here.
        val fresh = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }

        keyedIds.forEach { id ->
            assertEquals("cold .first() must serve the persisted keyed path for $id",
                "/cold/$id", fresh.sherpaModelPath(id).first())
        }
    }

    @Test
    fun `a fresh process reads the cohere keyed lane without a warm write`() = runBlocking {
        val writer = store.prefs
        val keyedDir = "/store/cohere-transcribe/cohere-transcribe-nano-pt"
        writer.saveSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE, keyedDir)

        val fresh = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }

        // The exact 27/12 device symptom's precondition: the load arm and
        // the share gate take the FIRST emission, so a null here is "no
        // model" at every cold start and an alias that never arms.
        assertEquals(keyedDir,
            fresh.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).first())
    }
}
