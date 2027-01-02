package com.antivocale.app.testing

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.transcription.AddressModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1125 slice 5: op=address_probe against a FAKE model lane (the fake
 * of the slice-4 engine suite, lifted to the loader seam), so the JSON the
 * maintainer's phone leg polls is pinned here: the dispatched ack, the
 * one-slot refusal, the guards that fire before the slot (usage, entry,
 * cap, locales, the lane wired, Gemma configured, no transcription
 * running), and the final frame's fields (outcome, merged entities,
 * rawModelResponse with the dropped hallucination visible, loadMs and
 * generationMs SEPARATE). The REAL Gemma leg is the maintainer's device
 * trial; MODEL_TIMED_OUT is not JVM-pinned because the engine rides the
 * production 30s budget this slice must not change (the engine's own
 * slice-4 suite pins the timeout arm against a fake clock-free wall).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TestSpiAddressProbeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val fake = FakePreferencesManager()
    private val outcomes = mutableListOf<String>()

    /** The fake model: a scripted response, a call counter, an optional gate.
     *  The counters are volatile: IO-dispatched coroutines write them while
     *  the test thread polls and asserts them ([awaitProbeLoaded] would spin
     *  on a stale 0 without the happens-before edge). */
    private var modelResponse: Result<String> = Result.success("")
    @Volatile private var modelCalls = 0
    private var modelGate: CountDownLatch? = null
    private val model = AddressModel { _ ->
        modelCalls++
        modelGate?.let { gate ->
            // BOUNDED (the TASK-1175 busy-test lesson): a regressed build
            // fails the test after a stall instead of hanging it.
            check(gate.await(20, TimeUnit.SECONDS)) { "model gate not released" }
        }
        modelResponse
    }

    /** The fake loader: scripted result, a call counter. */
    private var loadResult: Result<AddressModel> = Result.success(model)
    @Volatile private var loadCalls = 0

    private fun ops(scope: CoroutineScope? = CoroutineScope(Dispatchers.IO)): TestSpiOps =
        TestSpiOps(
            fake, ExternalModelStore(fake), FailLoudExternalImporter,
            appContext = app,
            asyncImportScope = scope,
            asyncImportOutcome = { outcomes.add(it) },
            addressModelLoader = {
                loadCalls++
                loadResult
            })

    @Before
    fun setUp() {
        TestSpiOps.resetAddressProbeStateForTest()
        resetTranscribing()
        fake._modelPath.value = "/m/gemma.taskml"
        loadCalls = 0
        modelCalls = 0
        modelGate = null
        outcomes.clear()
    }

    @After
    fun tearDown() {
        resetTranscribing()
    }

    /** The service's companion flag is process-static: inbound hygiene for
     *  the JVM-shared state (the drain-hold suite's reset rule). */
    private fun resetTranscribing() = setTranscribing(false)

    private fun setTranscribing(value: Boolean) {
        val field = com.antivocale.app.service.InferenceService::class.java
            .getDeclaredField("_isTranscribing")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(null) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = value
    }

    /** The scripted consumer's own poll: op=address_probe_state until
     *  running flips false (the arms run on real IO dispatchers). */
    private fun awaitProbeDone(pollOps: TestSpiOps): JSONObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadline) {
            val state = JSONObject(
                runBlocking { pollOps.handle(TestSpiOps.OP_ADDRESS_PROBE_STATE) })
            if (!state.getBoolean("running")) return state
            Thread.sleep(20)
        }
        throw AssertionError("address_probe_state never left the running frame")
    }

    /** Bounded wait for the dispatched run to reach the model load. The
     *  dispatch ack fires before the IO body starts (the slot is taken
     *  synchronously, the LOAD happens inside the launched coroutine), and
     *  the body's scheduling delay is unbounded relative to the test's own
     *  quick handle calls, so a load-count read straight after the ack is a
     *  race (TASK-1427, the 2027-01-02 CI red). Same bounded idiom as
     *  [awaitProbeDone]: a regressed build fails after a stall, never
     *  hangs. */
    private fun awaitProbeLoaded() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (loadCalls < 1) {
            if (System.nanoTime() >= deadline) {
                throw AssertionError("address_probe never reached the model load")
            }
            Thread.sleep(20)
        }
    }

    private fun dispatch(text: String, entry: String? = null, locales: String? = null,
                         probeOps: TestSpiOps = ops()): JSONObject =
        runBlocking {
            JSONObject(probeOps.handle(TestSpiOps.OP_ADDRESS_PROBE, value = text,
                entry = entry, locales = locales))
        }

    /** A fixed reference: Wednesday 2026-12-30 10:00+01:00 (the AC1 corpus instant). */
    private val referenceMillis: Long =
        java.time.LocalDateTime.of(2026, 12, 30, 10, 0)
            .toInstant(java.time.ZoneOffset.ofHours(1)).toEpochMilli()

    // ------------------------------------------------------------------
    // The guards, all before the slot: a refused dispatch changes nothing.
    // ------------------------------------------------------------------

    @Test
    fun `missing value answers the usage error`() {
        val json = dispatch("")
        assertEquals("address_probe", json.getString("op"))
        assertTrue(json.getString("error").contains("usage: op=address_probe value=<text>"))
        assertEquals(0, loadCalls)
    }

    @Test
    fun `a non-numeric entry is refused naming the entry`() {
        val json = dispatch("ciao", entry = "not-a-number")
        assertTrue(json.getString("error").contains("entry must be reference-time epoch millis"))
        assertTrue(json.getString("error").contains("not-a-number"))
        assertEquals(0, loadCalls)
    }

    @Test
    fun `an oversized text is refused naming the cap`() {
        val json = dispatch("a".repeat(TestSpiOps.TEXT_LINKS_INPUT_CAP + 1))
        assertTrue(json.getString("error").contains("accepts at most ${TestSpiOps.TEXT_LINKS_INPUT_CAP}"))
        assertEquals(0, loadCalls)
    }

    @Test
    fun `an invalid locale tag is refused naming the tag`() {
        val json = dispatch("ciao", locales = "it_,en-US")
        assertTrue(json.getString("error").contains("invalid: 'it_'"))
        assertEquals(0, loadCalls)
    }

    @Test
    fun `the lane not wired answers the declared error`() {
        val unwired = TestSpiOps(
            fake, ExternalModelStore(fake), FailLoudExternalImporter, appContext = app)
        val json = JSONObject(
            runBlocking { unwired.handle(TestSpiOps.OP_ADDRESS_PROBE, value = "ciao") })
        assertTrue(json.getString("error").contains("address model lane not wired"))
    }

    @Test
    fun `no Gemma configured answers the declared error before dispatch`() {
        fake._modelPath.value = null
        val json = dispatch("ciao")
        assertTrue(json.getString("error").contains("no Gemma model configured"))
        assertEquals(0, loadCalls)
        // The state stays the untouched initial frame.
        val state = JSONObject(runBlocking { ops().handle(TestSpiOps.OP_ADDRESS_PROBE_STATE) })
        assertEquals(false, state.getBoolean("everRan"))
    }

    @Test
    fun `a running transcription is refused before the swap`() {
        setTranscribing(true)
        val json = dispatch("ciao")
        assertTrue(json.getString("error").contains("a transcription is running"))
        assertEquals(0, loadCalls)
    }

    @Test
    fun `a running benchmark is refused before the swap`() {
        // The benchmark decodes on the same shared backend singletons
        // without setting isTranscribing (code review's cross-op finding),
        // so the probe refuses while the coordinator reports Running.
        val coordinator = io.mockk.mockk<com.antivocale.app.benchmark.BenchmarkCoordinator>(relaxed = true)
        io.mockk.every { coordinator.state } returns kotlinx.coroutines.flow.MutableStateFlow(
            com.antivocale.app.benchmark.BenchmarkState.Running())
        val benchOps = TestSpiOps(
            fake, ExternalModelStore(fake), FailLoudExternalImporter,
            appContext = app, benchmarkCoordinator = coordinator,
            addressModelLoader = {
                loadCalls++
                loadResult
            })
        val json = JSONObject(
            runBlocking { benchOps.handle(TestSpiOps.OP_ADDRESS_PROBE, value = "ciao") })
        assertTrue(json.getString("error").contains("a benchmark is running"))
        assertEquals(0, loadCalls)
    }

    // ------------------------------------------------------------------
    // The async lane (the receiver's scope story).
    // ------------------------------------------------------------------

    @Test
    fun `dispatch acks immediately and the state carries the full result`() {
        modelResponse = Result.success("Via Garibaldi 12\nVia dei Mille 8")
        val text = "Ci vediamo domani alle cinque in via Garibaldi 12, portami il libro"

        val ack = dispatch(text, entry = referenceMillis.toString())

        assertEquals("address_probe", ack.getString("op"))
        assertTrue(ack.getBoolean("dispatched"))
        assertFalse("the ack carries no result fields", ack.has("outcome"))

        val state = awaitProbeDone(ops())
        assertEquals(false, state.getBoolean("running"))
        assertEquals(true, state.getBoolean("everRan"))
        assertEquals("COMPLETED", state.getString("outcome"))
        assertEquals("it", state.getString("language"))
        // The reference the grammar actually used: the passed instant, in
        // the zone the run read (strict offset form, the consumer's parse).
        assertEquals(referenceMillis,
            java.time.OffsetDateTime.parse(state.getString("referenceTime"))
                .toInstant().toEpochMilli())
        // The two phases are measured SEPARATELY (loading outside the pass
        // budget, the same split the existing passes live by).
        assertTrue(state.has("loadMs"))
        assertTrue(state.getLong("generationMs") >= 0)
        assertEquals(1, loadCalls)
        assertEquals(1, modelCalls)
        // The model's raw answer stays visible, hallucination included.
        val raw = state.getString("rawModelResponse")
        assertTrue(raw.contains("Via Garibaldi 12"))
        assertTrue(raw.contains("Via dei Mille 8"))
        assertFalse(state.getBoolean("rawTruncated"))
        // Grammar first: the day-plus-time combination entity is in the
        // merged list with the transcript's own span...
        val entities = state.getJSONArray("entities")
        assertEquals(2, state.getInt("entityCount"))
        val covered = (0 until entities.length()).map { entities.getJSONObject(it) }
        val dateTime = covered.single { it.getString("type") == "DATE_TIME" }
        assertEquals("domani alle cinque", dateTime.getString("coveredText"))
        // ...and the model's in-transcript address lands as ADDRESS with
        // the TRANSCRIPT's casing, while the hallucinated second line is
        // dropped by the substring gate (rawModelResponse keeps it).
        val address = covered.single { it.getString("type") == "ADDRESS" }
        assertEquals("via Garibaldi 12", address.getString("coveredText"))
        assertEquals(text.indexOf("via Garibaldi 12"), address.getInt("start"))
        // The outcome line is the reply itself (one line, same fields).
        assertEquals(1, outcomes.size)
        val line = JSONObject(outcomes.first())
        assertEquals("address_probe", line.getString("op"))
        assertEquals("COMPLETED", line.getString("outcome"))
        assertEquals(state.getString("rawModelResponse"), line.getString("rawModelResponse"))
    }

    @Test
    fun `a second dispatch while one runs is refused and the first completes`() {
        val gate = CountDownLatch(1)
        modelGate = gate
        val probeOps = ops()
        val ack = JSONObject(
            runBlocking {
                probeOps.handle(TestSpiOps.OP_ADDRESS_PROBE, value = "prima frase",
                    entry = referenceMillis.toString())
            })
        assertTrue(ack.getBoolean("dispatched"))
        // The refusal itself is race-free (the slot and the running frame
        // are set synchronously at dispatch), but the load count is not:
        // the loader runs inside the dispatched IO body, which the runner
        // may not have scheduled yet when the ack returns (TASK-1427, the
        // 2027-01-02 CI red). Waiting settles the count the assertion
        // reads, and the closed gate keeps the run from completing before
        // the assertions below.
        awaitProbeLoaded()
        // The slot reads running until the run completes...
        assertEquals(true, JSONObject(
            runBlocking { probeOps.handle(TestSpiOps.OP_ADDRESS_PROBE_STATE) })
            .getBoolean("running"))
        // ...and a second dispatch is refused naming the state op.
        val refused = dispatch("seconda frase", probeOps = probeOps)
        assertTrue(refused.getString("error").contains("address_probe_state"))
        assertTrue(refused.getString("error").contains("already running"))
        assertEquals(1, loadCalls)
        gate.countDown()
        val state = awaitProbeDone(probeOps)
        assertEquals("COMPLETED", state.getString("outcome"))
        // The refused dispatch did not disturb the running one.
        assertEquals(1, modelCalls)
    }

    @Test
    fun `a model failure answers the typed outcome with the grammar entities`() {
        modelResponse = Result.failure(IllegalStateException("engine exploded"))
        val state = awaitProbeDoneAfter(
            "Ci vediamo domani in via Roma", referenceMillis.toString())
        assertEquals("MODEL_FAILED", state.getString("outcome"))
        // The declared fallback: the grammar entities unchanged, no address.
        val entities = state.getJSONArray("entities")
        assertEquals(1, entities.length())
        assertEquals("DATE_TIME", entities.getJSONObject(0).getString("type"))
        // The raw response of a failed generation is empty, not fabricated.
        assertEquals("", state.getString("rawModelResponse"))
    }

    @Test
    fun `a model load failure answers an error with no outcome and releases the slot`() {
        loadResult = Result.failure(IllegalStateException("no model on disk"))
        val probeOps = ops()
        dispatch("ciao via Roma 1", probeOps = probeOps)
        val state = awaitProbeDone(probeOps)
        assertTrue(state.getString("error").contains("model load failed"))
        assertFalse("the engine never ran", state.has("outcome"))
        assertEquals(0, modelCalls)
        // The slot is free: a fresh dispatch with a working lane runs.
        loadResult = Result.success(model)
        modelResponse = Result.success("via Roma 1")
        dispatch("torna in via Roma 1", probeOps = probeOps)
        val second = awaitProbeDone(probeOps)
        assertEquals("COMPLETED", second.getString("outcome"))
    }

    @Test
    fun `a locales extra routes the grammar language and is reported`() {
        modelResponse = Result.success("")
        val state = awaitProbeDoneAfter(
            "Ci vediamo domani alle cinque", referenceMillis.toString(), locales = "en-US,it-IT")
        assertEquals("en-US", state.getString("language"))
        // No English grammar ships: the relative day surfaces no entity,
        // and the empty model answer admits no address.
        assertEquals(0, state.getInt("entityCount"))
    }

    @Test
    fun `the absent entry defaults to the run start and is reported`() {
        modelResponse = Result.success("")
        val before = System.currentTimeMillis()
        dispatch("ciao")
        val state = awaitProbeDone(ops())
        val used = java.time.OffsetDateTime.parse(state.getString("referenceTime"))
            .toInstant().toEpochMilli()
        val after = System.currentTimeMillis()
        assertTrue("the reference is the run-start moment",
            used in before..after)
    }

    @Test
    fun `a null scope runs synchronously and answers the reply directly`() {
        modelResponse = Result.success("via Roma 1")
        val syncOps = ops(scope = null)
        val json = JSONObject(
            runBlocking {
                syncOps.handle(TestSpiOps.OP_ADDRESS_PROBE, value = "torna in via Roma 1",
                    entry = referenceMillis.toString())
            })
        // The null-scope arm returns TODAY's reply body directly (the
        // import lane's both-arms-one-call rule), no dispatched ack.
        assertEquals("address_probe", json.getString("op"))
        assertEquals("COMPLETED", json.getString("outcome"))
        assertEquals(1, json.getInt("entityCount"))
        assertFalse(json.has("dispatched"))
    }

    @Test
    fun `the state op answers the initial frame before any run`() {
        val state = JSONObject(runBlocking { ops().handle(TestSpiOps.OP_ADDRESS_PROBE_STATE) })
        assertEquals("address_probe_state", state.getString("op"))
        assertEquals(false, state.getBoolean("running"))
        assertEquals(false, state.getBoolean("everRan"))
    }

    /** Dispatch helper returning the terminal state directly. */
    private fun awaitProbeDoneAfter(text: String, entry: String? = null,
                                    locales: String? = null): JSONObject {
        dispatch(text, entry = entry, locales = locales)
        return awaitProbeDone(ops())
    }
}
