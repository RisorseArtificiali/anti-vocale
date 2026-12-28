package com.antivocale.app.testing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.ui.onboarding.TourStep
import com.antivocale.app.ui.onboarding.TourStepState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1315: the `tour` op against the hoisted [TourStepState] and the
 * FakePreferencesManager's onboarding key. The JVM suite proves the
 * read/advance contract and the finishTour write semantics; the overlay's
 * own rendering rides the emulator leg the coordinator owns.
 */
@RunWith(AndroidJUnit4::class)
class TestSpiTourOpsTest {

    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps
    private lateinit var context: Context


    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fake = FakePreferencesManager()
        ops = TestSpiOps(fake, ExternalModelStore(fake), FailLoudExternalImporter)
    }

    @After
    fun tearDown() {
        TourStepState.resetForTest()
    }

    private suspend fun tour(value: String? = null): JSONObject =
        JSONObject(ops.handle(TestSpiOps.OP_TOUR, value = value))

    @Test
    fun `a read with no armed step answers finished`() = runBlocking {
        val json = tour()
        assertEquals("tour", json.getString("op"))
        assertTrue(json.getBoolean("finished"))
        assertFalse(json.getBoolean("armed"))
    }

    @Test
    fun `a read answers the armed step`() = runBlocking {
        TourStepState.step.value = TourStep.Welcome
        val json = tour()
        assertTrue(json.getBoolean("armed"))
        assertFalse(json.getBoolean("finished"))
        assertEquals("welcome", json.getString("step"))
    }

    @Test
    fun `next advances one step`() = runBlocking {
        TourStepState.step.value = TourStep.Welcome
        val json = tour("next")
        assertEquals("models_tab", json.getString("step"))
        assertEquals(TourStep.ModelsTab, TourStepState.step.value)
    }

    @Test
    fun `next on the last step finishes and writes onboarding completed`() = runBlocking {
        TourStepState.step.value = TourStep.ReadingMode
        val json = tour("next")
        assertTrue(json.getBoolean("finished"))
        assertEquals(null, TourStepState.step.value)
        // The finish semantics are finishTour's: the preference write is the
        // one the Done tap makes, so it is asserted, not assumed.
        assertTrue(fake.onboardingCompleted.value)
        // A later read says not armed.
        assertTrue(tour().getBoolean("finished"))
    }

    @Test
    fun `skip finishes and writes onboarding completed`() = runBlocking {
        TourStepState.step.value = TourStep.ModelsTab
        val json = tour("skip")
        assertTrue(json.getBoolean("finished"))
        assertEquals(null, TourStepState.step.value)
        assertTrue(fake.onboardingCompleted.value)
    }

    @Test
    fun `next with nothing armed answers the error envelope`() = runBlocking {
        val json = tour("next")
        assertTrue("advancing a finished tour must fail loudly", json.has("error"))
    }

    @Test
    fun `skip with nothing armed answers the error envelope`() = runBlocking {
        val json = tour("skip")
        assertTrue(json.has("error"))
    }

    @Test
    fun `an unknown value answers the error naming the valid tokens`() = runBlocking {
        TourStepState.step.value = TourStep.Welcome
        val json = tour("rewind")
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("next"))
        assertTrue(json.getString("error").contains("skip"))
    }

    @Test
    fun `the op is listed in help`() = runBlocking {
        val json = JSONObject(ops.handle(TestSpiOps.OP_HELP))
        val listed = json.getJSONArray("ops").let { array ->
            (0 until array.length()).any { array.getString(it) == TestSpiOps.OP_TOUR }
        }
        assertTrue("tour must be listed in the help ops array", listed)
    }
}
