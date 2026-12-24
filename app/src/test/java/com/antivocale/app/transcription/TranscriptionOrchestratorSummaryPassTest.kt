package com.antivocale.app.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.R
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.manager.EngineWedgeTimeoutException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TASK-121.4: the summary pass at the transcribeAudio funnel, chained after
 * the punctuation pass. The gate matrix itself is pinned by SummaryPolicyTest;
 * these tests pin the wiring: the opt-in toggle fires the pass for a long
 * transcript, swaps to the LLM backend, attaches the summary as metadata
 * (the delivered text stays the transcript), and every skip/degrade path
 * (toggle off, short transcript, no Gemma configured, generation failure,
 * collapse guard) delivers the transcript with no summary. Robolectric (plain
 * Application) because the TASK-538 partial-note assertions must resolve the
 * REAL localized resource: the relaxed mock Context answers "".
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class TranscriptionOrchestratorSummaryPassTest : TranscriptionOrchestratorTestBase() {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var whisperBackend: TranscriptionBackend
    private lateinit var llmBackend: TranscriptionBackend

    /** Comfortably over SummaryPolicy.MIN_TRANSCRIPT_CHARS so the pass fires. */
    private val longTranscript = buildString {
        while (length <= SummaryPolicy.MIN_TRANSCRIPT_CHARS) {
            append("la riunione di oggi ha coperto il budget, le scadenze e i nomi dei responsabili, ")
        }
    }.trim()

    private val summary = "Riunione su budget, scadenze e responsabili del progetto vocale."

    @Before
    fun setUpWhisper() {
        // Punctuating catalog model with no chunk cap: VAD-off still decodes
        // whole-file, so the simple prepareAudioForMediaPipe stub drives the
        // request, and the punctuation pass (OFF here) never interferes.
        whisperBackend = mockk(relaxed = true) {
            every { id } returns "whisper"
            every { isReady() } returns true
            every { isAudioSupported() } returns true
            every { supportsAudio } returns true
            every { maxChunkDurationSeconds } returns null
            every { displayName } returns "Whisper"
        }
        llmBackend = mockk(relaxed = true) {
            every { id } returns LlmTranscriptionBackend.BACKEND_ID
            every { isReady() } returns true
        }
        stubDefaultWhisperPreferences()
        every { backendManager.hasActiveBackend() } returns true
        every { backendManager.getActiveBackend() } returns whisperBackend
        // logSuccess needs an existing row to update (the base stubs null).
        coEvery { logDao.getByTaskId(any()) } returns LogEntity(
            id = "summ-0", timestamp = 1, taskId = "summ-0",
            type = "AUDIO", status = "PROCESSING", prompt = "", result = "")
    }

    private fun stubWholeFileRequest() {
        stubPreprocessing(listOf(FloatArray(3) { it.toFloat() }), totalDurationSeconds = 5.0)
        // The single-chunk whole-file path calls transcribeAudioStreaming (the
        // interface default forwards to transcribeAudio, but on a mock the
        // relaxed stub would fabricate Result<Object>: stub BOTH).
        coEvery { whisperBackend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = longTranscript))
        coEvery { whisperBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = longTranscript))
    }

    /** The backend swap flips which backend getActiveBackend answers with. */
    private fun stubSwapToLlm() {
        val swapped = AtomicBoolean(false)
        every { backendManager.getActiveBackend() } answers {
            if (swapped.get()) llmBackend else whisperBackend
        }
        coEvery {
            backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any())
        } coAnswers {
            swapped.set(true)
            Result.success(Unit)
        }
    }

    /** Drives one whole-file audio request inside the caller's runTest scope.
     *  The context defaults to the REAL Robolectric application (the relaxed
     *  mock answers "" from getString, so prompts would build with no
     *  instruction: a shape production never sends). */
    private suspend fun CoroutineScope.runAudioRequest(taskId: String, context: Context = ApplicationProvider.getApplicationContext()) =
        orchestrator.processRequest(
            taskId = taskId, requestType = "audio",
            filePath = temporaryFolder.newFile("audio.ogg").absolutePath,
            overrides = RequestOverrides(source = null, sourcePackage = null),
            queuePosition = 1, queueTotal = 1,
            context = context, cacheDir = temporaryFolder.root,
            listener = listener, coroutineScope = this)

    @Test
    fun `enabled toggle summarizes a long transcript and keeps the delivered text`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                stubSwapToLlm()
        coEvery { llmBackend.generateText(any()) } returns Result.success(summary)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-1")

        assertTrue("request failed: ${result.exceptionOrNull()}", result.isSuccess)
        // Content preservation: the delivered value is the transcript, NOT the summary.
        assertEquals(longTranscript, result.getOrNull())
        coVerify(exactly = 1) { backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any()) }
        coVerify(exactly = 1) { llmBackend.generateText(any()) }
        // the pass fed the curated default prompt + the transcript
        coVerify {
            llmBackend.generateText(match { it.contains(longTranscript) && it.isNotBlank() })
        }
        // the summary lands on the log row as metadata next to the unchanged result
        coVerify {
            logDao.updateRunTerminal(any(), match {
                it.result == longTranscript && it.summary == summary && it.rawTranscript == null
            })
        }
        // the notification/reply value is the transcript (onSuccess carries text, not summary).
        // TASK-583 (GH #110): the repeated-sentence transcript trips the loop
        // detector on this single-model path, so the warning flag is asserted,
        // not just tolerated.
        coVerify { listener.onSuccess(eq("summ-1"), eq(longTranscript), any(), any(), any(),
            repetitionSuspected = true) }
    }

    @Test
    fun `disabled toggle never touches the llm backend`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(false)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-2")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify(exactly = 0) {
            backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any())
        }
        coVerify(exactly = 0) { llmBackend.generateText(any()) }
    }

    @Test
    fun `a short transcript is never summarized`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                stubSwapToLlm()
        val short = "ciao, ti chiamo dopo due minuti"
        stubPreprocessing(listOf(FloatArray(3) { it.toFloat() }), totalDurationSeconds = 5.0)
        coEvery { whisperBackend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = short))
        coEvery { whisperBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = short))

        val result = runAudioRequest("summ-3")

        assertTrue(result.isSuccess)
        assertEquals(short, result.getOrNull())
        coVerify(exactly = 0) { llmBackend.generateText(any()) }
    }

    @Test
    fun `no gemma model configured skips silently`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                // Override the base's "/models/gemma": no Gemma path configured.
        every { preferencesManager.modelPath } returns flowOf(null)
        stubSwapToLlm()
        stubWholeFileRequest()

        val result = runAudioRequest("summ-4")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify(exactly = 0) {
            backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any())
        }
        coVerify(exactly = 0) { llmBackend.generateText(any()) }
    }

    @Test
    fun `generation failure degrades to no summary`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                stubSwapToLlm()
        coEvery { llmBackend.generateText(any()) } returns
            Result.failure(IllegalStateException("liteRT exploded"))
        stubWholeFileRequest()

        val result = runAudioRequest("summ-5")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify {
            logDao.updateRunTerminal(any(), match {
                it.result == longTranscript && it.summary == null &&
                    // An exception is a failed attempt, not a guard verdict.
                    it.summarySkipReason == SummaryPolicy.SKIP_REASON_FAILED
            })
        }
    }

    @Test
    fun `a summary that outgrew the transcript is dropped with the guard reason`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                stubSwapToLlm()
        // Longer than transcript * 1.2: a rewrite, not a summary.
        val rewrite = "x".repeat(longTranscript.length * 2)
        coEvery { llmBackend.generateText(any()) } returns Result.success(rewrite)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-6")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        // TASK-494: the entry must NAME the cause, not swallow it.
        coVerify {
            logDao.updateRunTerminal(any(), match {
                it.result == longTranscript && it.summary == null &&
                    it.summarySkipReason == SummaryPolicy.SKIP_REASON_GUARDS
            })
        }
    }

    @Test
    fun `a stutter-short summary is dropped with the guard reason`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                stubSwapToLlm()
        // Under the 20-char floor: the classic one-word-title prompt output.
        coEvery { llmBackend.generateText(any()) } returns Result.success("Riassunto.")
        stubWholeFileRequest()

        val result = runAudioRequest("summ-7")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify {
            logDao.updateRunTerminal(any(), match {
                it.result == longTranscript && it.summary == null &&
                    it.summarySkipReason == SummaryPolicy.SKIP_REASON_GUARDS
            })
        }
    }

    @Test
    fun `saved override replaces the built-in instruction`() = runTest {
        // TASK-483: the user's prompt must reach generateText; the built-in
        // 2-3 sentence default only when the override is blank.
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("Give a one-line TL;DR in Italian.")
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                stubSwapToLlm()
        coEvery { llmBackend.generateText(any()) } returns Result.success(summary)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-custom")

        assertTrue(result.isSuccess)
        // TASK-483: the override is the instruction the model sees, not the built-in.
        coVerify {
            llmBackend.generateText(match { it.contains("TL;DR") && it.contains(longTranscript) })
        }
    }

    // TASK-498: a custom-prompt attempt that fails retries ONCE with the
    // built-in instruction on the same loaded backend (no second swap).

    @Test
    fun `custom prompt rejected by guards retries with built-in and delivers`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("Reply with the single word: done.")
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                stubSwapToLlm()
        // First call (custom prompt) stutters; retry (built-in) delivers.
        coEvery { llmBackend.generateText(any()) } returnsMany listOf(
            Result.success("done"),
            Result.success(summary),
        )
        stubWholeFileRequest()

        val result = runAudioRequest("summ-retry-1")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify(exactly = 2) { llmBackend.generateText(any()) }
        // The retry stays inside the SAME backend bracket: one swap, not two.
        coVerify(exactly = 1) { backendManager.setActiveBackend(eq(LlmTranscriptionBackend.BACKEND_ID), any(), any()) }
        coVerify {
            logDao.updateRunTerminal(any(), match { it.summary == summary && it.summarySkipReason == null })
        }
    }

    @Test
    fun `custom prompt generation failure also earns the built-in retry`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("Summarize as a haiku.")
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                stubSwapToLlm()
        coEvery { llmBackend.generateText(any()) } returnsMany listOf(
            Result.failure(IllegalStateException("first attempt exploded")),
            Result.success(summary),
        )
        stubWholeFileRequest()

        val result = runAudioRequest("summ-retry-2")

        assertTrue(result.isSuccess)
        coVerify(exactly = 2) { llmBackend.generateText(any()) }
        coVerify {
            logDao.updateRunTerminal(any(), match { it.summary == summary && it.summarySkipReason == null })
        }
    }

    @Test
    fun `both attempts rejected by guards records the guards reason`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("Rewrite everything verbatim.")
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                stubSwapToLlm()
        val rewrite = "x".repeat(longTranscript.length * 2)
        coEvery { llmBackend.generateText(any()) } returns Result.success(rewrite)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-retry-3")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify(exactly = 2) { llmBackend.generateText(any()) }
        coVerify {
            logDao.updateRunTerminal(any(), match {
                it.summary == null && it.summarySkipReason == SummaryPolicy.SKIP_REASON_GUARDS
            })
        }
    }

    @Test
    fun `a whitespace-only custom prompt runs a single attempt`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("   ")
        // KEY TRUTH: custom + blank IS the custom path through the
        // orchestrator's own ladder (review F7); the built-in is its
        // first attempt by the CUSTOM arm's blank fallback.
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                stubSwapToLlm()
        val rewrite = "x".repeat(longTranscript.length * 2)
        coEvery { llmBackend.generateText(any()) } returns Result.success(rewrite)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-retry-5")

        assertTrue(result.isSuccess)
        // Trims to blank: the built-in IS the first attempt and there is
        // nothing to retry with (single generation).
        coVerify(exactly = 1) { llmBackend.generateText(any()) }
        coVerify {
            logDao.updateRunTerminal(any(), match { it.summarySkipReason == SummaryPolicy.SKIP_REASON_GUARDS })
        }
    }

    @Test
    fun `a saved prompt identical to the built-in text runs a single attempt`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        // The dedup compares against the localized built-in, so the context
        // must answer a real string (the relaxed default is "").
        val builtIn = "Summarize the transcript in three sentences."
        every { preferencesManager.summaryPrompt } returns flowOf(builtIn)
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                val promptContext = mockk<Context>(relaxed = true) {
            every { getString(R.string.summary_default_prompt) } returns builtIn
        }
        stubSwapToLlm()
        val rewrite = "x".repeat(longTranscript.length * 2)
        coEvery { llmBackend.generateText(any()) } returns Result.success(rewrite)
        stubWholeFileRequest()

        val result = runAudioRequest("summ-retry-6", context = promptContext)

        assertTrue(result.isSuccess)
        // Identical instructions must not run the same generation twice.
        coVerify(exactly = 1) { llmBackend.generateText(any()) }
        coVerify {
            logDao.updateRunTerminal(any(), match { it.summarySkipReason == SummaryPolicy.SKIP_REASON_GUARDS })
        }
    }

    @Test
    fun `retry generation failure after a rejected custom attempt degrades with failed reason`() = runTest {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("One word: summary.")
        every { preferencesManager.summaryPreset } returns flowOf("custom")
                stubSwapToLlm()
        // First attempt stutters (rejected), the built-in retry THROWS: the
        // last attempt's nature decides the reason (generation = failed).
        coEvery { llmBackend.generateText(any()) } returnsMany listOf(
            Result.success("done"),
            Result.failure(IllegalStateException("retry exploded")),
        )
        stubWholeFileRequest()

        val result = runAudioRequest("summ-retry-4")

        assertTrue(result.isSuccess)
        assertEquals(longTranscript, result.getOrNull())
        coVerify {
            logDao.updateRunTerminal(any(), match {
                it.summary == null && it.summarySkipReason == SummaryPolicy.SKIP_REASON_FAILED
            })
        }
    }

    // ---- TASK-520: map-reduce past the context guard ----

    /** Comfortably past the 12k guard: a 78-minute call is 60-80k chars. */
    private val hugeTranscript = buildString {
        while (length < 30_000) {
            append("la riunione di oggi ha coperto il budget, le scadenze e i nomi dei responsabili. ")
        }
    }.trim()

    private fun stubHugeTranscriptRequest() {
        stubPreprocessing(listOf(FloatArray(3) { it.toFloat() }), totalDurationSeconds = 5.0)
        coEvery { whisperBackend.transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = hugeTranscript))
        coEvery { whisperBackend.transcribeAudioStreaming(any(), any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = hugeTranscript))
    }

    /** The shared arrange of every map-reduce test: pass on, no custom
     *  prompt, the swap, the huge request, and the chunk count the 12k
     *  budget yields for the fixture. */
    private fun stubMapReducePass(): Int {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("summary")
                stubSwapToLlm()
        stubHugeTranscriptRequest()
        return ContextChunker.split(hugeTranscript).size
    }

    /** The expected delivered summary when the TASK-538 partial note rides
     *  it: the note is a real localized resource, resolved from the real
     *  Robolectric context (the relaxed mock answers ""). */
    private fun withPartialNote(summary: String): String =
        summary + "\n\n" + ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.summary_partial_note)

    @Test
    fun `map-reduce summarizes a transcript past the context guard`() = runTest {
        val expectedChunks = stubMapReducePass()
        // Load-bearing pin (not self-referential): the fixture is 371
        // repeats of an 81-char sentence (~30k chars), so the 12k budget
        // must yield exactly 3 chunks (148 sentences, 148, remainder).
        assertEquals(3, expectedChunks)
        // Queue: one acceptable partial per chunk, then the reduce output.
        val responses = ArrayDeque<Result<String>>()
        repeat(expectedChunks) { responses.addLast(Result.success("Parte ${it + 1}: budget e scadenze discussi.")) }
        responses.addLast(Result.success("Riunione su budget e scadenze del progetto vocale."))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map")

        assertEquals(hugeTranscript, delivered.getOrNull())
        val row = logDao.getByTaskId("summ-map")!!
        // logSuccess persists via the captured entity: assert through the
        // update captures instead (the base stub returns a fixed entity).
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary == "Riunione su budget e scadenze del progetto vocale." &&
                e.summarySkipReason == null
        }) }
        coVerify(exactly = expectedChunks + 1) { llmBackend.generateText(any()) }
        // Every map prompt carries a context-sized piece, never the whole.
        coVerify(atLeast = expectedChunks) { llmBackend.generateText(match { p ->
            p.length < hugeTranscript.length
        }) }
    }

    @Test
    fun `map-reduce degrades gracefully when one chunk fails`() = runTest {
        val expectedChunks = stubMapReducePass()
        val responses = ArrayDeque<Result<String>>()
        responses.addLast(Result.failure(IllegalStateException("generation died")))
        repeat(expectedChunks - 1) { responses.addLast(Result.success("Parte ${it + 2}: nomi dei responsabili.")) }
        responses.addLast(Result.success("Riassunto dalle parti disponibili della riunione."))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map-partial")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // TASK-538: the gap disclosure rides the delivered summary itself, so
        // every surface that renders the summary shows it covers less than
        // the whole call. The trim-pin guards the value: a blanked resource
        // would deliver a dangling blank line and these expectations would
        // follow it down green.
        assertTrue(withPartialNote("").trim().isNotEmpty())
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary == withPartialNote("Riassunto dalle parti disponibili della riunione.")
        }) }
    }

    @Test
    fun `map-reduce with no chunk failures delivers the reduce output without the note`() = runTest {
        val expectedChunks = stubMapReducePass()
        val reduce = "Riunione su budget, scadenze e responsabili del progetto vocale."
        val responses = ArrayDeque<Result<String>>()
        repeat(expectedChunks) { responses.addLast(Result.success("Parte ${it + 1}: budget e scadenze discussi.")) }
        responses.addLast(Result.success(reduce))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map-clean")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // TASK-538: nothing was dropped, so the exact reduce output ships with
        // no disclosure appended.
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e -> e.summary == reduce }) }
    }

    @Test
    fun `map-reduce lone partial passing the coverage floor delivers with the note`() = runTest {
        val expectedChunks = stubMapReducePass()

        // The lone partial must clear the TASK-607 F6 coverage floor (25% of
        // the transcript) while staying inside the per-chunk 1.2x guard: 8k
        // chars does both against the ~12k first chunk.
        val lone = buildString {
            while (length < 8_000) append("seconda parte della riunione con i nomi dei responsabili. ")
        }.trim()
        val responses = ArrayDeque<Result<String>>()
        responses.addLast(Result.success(lone))
        repeat(expectedChunks - 1) { responses.addLast(Result.failure(IllegalStateException("generation died"))) }
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map-lone")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // TASK-538: the lone partial delivers as the summary AND carries the
        // chunks.size - 1 drops as the appended note.
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary == withPartialNote(lone)
        }) }
        // A lone partial is never reduced over itself: no extra generation.
        coVerify(exactly = expectedChunks) { llmBackend.generateText(any()) }
    }

    @Test
    fun `map-reduce records failed when the reduce generation crashes`() = runTest {
        val expectedChunks = stubMapReducePass()
        val responses = ArrayDeque<Result<String>>()
        repeat(expectedChunks) { responses.addLast(Result.success("Parte ${it + 1}: budget e scadenze.")) }
        responses.addLast(Result.failure(IllegalStateException("reduce died")))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map-reduce-fail")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // The crash must surface as FAILED, not misfiled as a guards
        // rejection (the review finding this test pins).
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match {
            it.summary == null && it.summarySkipReason == SummaryPolicy.SKIP_REASON_FAILED
        }) }
    }

    @Test
    fun `map-reduce records failed when every chunk generation crashes`() = runTest {
        stubMapReducePass()

        coEvery { llmBackend.generateText(any()) } returns
            Result.failure(IllegalStateException("map died"))

        val delivered = runAudioRequest("summ-map-all-fail")

        assertEquals(hugeTranscript, delivered.getOrNull())
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match {
            it.summary == null && it.summarySkipReason == SummaryPolicy.SKIP_REASON_FAILED
        }) }
    }

    // ---- TASK-659: prefill-overflow re-split in the map stage ----

    /** The engine's state-entry overflow as the orchestrator receives it:
     *  the typed verdict LlmManager's boundary raises over the JNI failure
     *  (the shape production delivers across the backend seam). */
    private fun prefillOverflow(): Throwable = TranscriptionException.PrefillOverflow(
        RuntimeException(
            "Prefill input length exceeds available state entries (remaining capacity: 1398)"))

    /** The pieces TASK-659's one re-split level yields for [chunk]. */
    private fun resplitPieces(chunk: String): List<String> =
        SummaryPolicy.reSplitPieces(chunk, chunk.length / 2)

    /** Length-driven responder, deterministic regardless of the halving
     *  tree's shape: prompts longer than [overflowAbove] fail with the
     *  overflow signal (units that can, halve); prompts at or below
     *  [reduceCeiling] are the reduce's joined partials and succeed; units
     *  in between (the floor-size pieces) succeed while [floorSuccessBudget]
     *  lasts, then overflow and DROP (floor units cannot halve). */
    private fun stubLengthDrivenOverflow(
        overflowAbove: Int,
        reduceCeiling: Int = 1200,
        floorSuccessBudget: Int = Int.MAX_VALUE,
    ) {
        var budget = floorSuccessBudget
        coEvery { llmBackend.generateText(any()) } coAnswers {
            val prompt = firstArg<String>()
            when {
                prompt.length > overflowAbove -> Result.failure(prefillOverflow())
                prompt.length <= reduceCeiling -> Result.success("Riassunto: budget, scadenze, responsabili.")
                budget > 0 -> { budget--; Result.success("Pezzo: budget e scadenze.") }
                else -> Result.failure(prefillOverflow())
            }
        }
    }

    @Test
    fun `persistent overflow halves units down under the limit and delivers clean`() = runTest {
        stubMapReducePass()
        // Every unit above 2000 prompt chars overflows and halves until its
        // pieces fit; nothing drops, the reduce succeeds: no partial note.
        stubLengthDrivenOverflow(overflowAbove = 2000)

        val delivered = runAudioRequest("summ-map-halving-clean")

        assertEquals(hugeTranscript, delivered.getOrNull())
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary != null && e.summarySkipReason == null
        }) }
    }

    @Test
    fun `floor-size units that still overflow drop and the note discloses the gap`() = runTest {
        stubMapReducePass()
        // Same halving, but only the FIRST six floor pieces fit; the later
        // floor units overflow and, unable to halve again, DROP: the TASK-538
        // partial note rides the delivered summary.
        stubLengthDrivenOverflow(overflowAbove = 2000, floorSuccessBudget = 6)

        val delivered = runAudioRequest("summ-map-halving-drop")

        assertEquals(hugeTranscript, delivered.getOrNull())
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary != null && e.summary!!.endsWith(
                androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>().getString(R.string.summary_partial_note).trim())
        }) }
    }

    @Test
    fun `a non-overflow chunk failure drops without a re-split`() = runTest {
        val expectedChunks = stubMapReducePass()
        val responses = ArrayDeque<Result<String>>()
        responses.addLast(Result.failure(IllegalStateException("generation died")))
        repeat(expectedChunks - 1) { responses.addLast(Result.success("Parte ${it + 2}: nomi dei responsabili.")) }
        responses.addLast(Result.success("Riassunto dalle parti disponibili della riunione."))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map-no-resplit")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // No overflow signal: the chunk drops once, nothing regenerates at a
        // smaller budget (exactly chunks + reduce generations).
        coVerify(exactly = expectedChunks + 1) { llmBackend.generateText(any()) }
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary == withPartialNote("Riassunto dalle parti disponibili della riunione.")
        }) }
    }

    @Test
    fun `a wedge timeout during a re-split piece aborts the attempt`() = runTest {
        stubMapReducePass()
        // Chunk 1 overflows, its first piece wedges: the TASK-594 breaker
        // must hold inside the re-split too (no grinding the remaining
        // pieces and chunks at one ceiling each).
        val responses = ArrayDeque<Result<String>>()
        responses.addLast(Result.failure(prefillOverflow()))
        responses.addLast(Result.failure(
            EngineWedgeTimeoutException("LiteRT text generation timed out after 300s")))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-map-overflow-wedge")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // The abort fires on the wedge, exactly two generations in.
        coVerify(exactly = 2) { llmBackend.generateText(any()) }
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match {
            it.summary == null && it.summarySkipReason == SummaryPolicy.SKIP_REASON_FAILED
        }) }
    }

    // ---- TASK-1165: the CLEAN_TEXT map-reduce contract ----

    /** The clean preset over the huge fixture: partials must clear the
     *  0.5x per-chunk coverage floor (a cleanup is a near-copy). */
    private fun stubCleanTextPass(): Int {
        every { preferencesManager.summarizeEnabled } returns flowOf(true)
        every { preferencesManager.summaryPrompt } returns flowOf("")
        every { preferencesManager.summaryPreset } returns flowOf("clean_text")
        stubSwapToLlm()
        stubHugeTranscriptRequest()
        return ContextChunker.split(hugeTranscript).size
    }

    /** A cleaned partial of one chunk: ~0.7x the chunk's length, trimmed
     *  the way production trims every generation (the map loop's .map {
     *  it.trim() }), so the joined expectation matches exactly. */
    private fun cleanedPartial(index: Int, chunkChars: Int): String =
        ("Pulito ${index + 1}: " + "contenuto della riunione ripulito ".repeat(
            (chunkChars * 0.7 / 34).toInt())).trim()

    @Test
    fun `clean text map-reduce concatenates partials with no reduce generation`() = runTest {
        val expectedChunks = stubCleanTextPass()
        assertEquals(3, expectedChunks)
        val chunkBudget = PunctuationPolicy.MAX_TRANSCRIPT_CHARS
        val partials = (0 until expectedChunks).map { cleanedPartial(it, chunkBudget) }
        val responses = ArrayDeque<Result<String>>()
        partials.forEach { responses.addLast(Result.success(it)) }
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-clean")

        assertEquals(hugeTranscript, delivered.getOrNull())
        // The cleaned partials ARE the deliverable: joined directly, the
        // exact count of generations (no reduce attempt, no recap retry).
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary == partials.joinToString("\n\n") && e.summarySkipReason == null
        }) }
        coVerify(exactly = expectedChunks) { llmBackend.generateText(any()) }
    }

    @Test
    fun `clean text rejects paraphrase partials and degrades to the recap ladder`() = runTest {
        val expectedChunks = stubCleanTextPass()
        // Every clean-text attempt answers a recap-length paraphrase (far
        // under the 0.5x floor): the map stage refuses them all, the
        // TASK-498 ladder retries with the built-in recap prompt, whose
        // own map-reduce then needs chunks + reduce again.
        val responses = ArrayDeque<Result<String>>()
        // The rejected clean-text map stage.
        repeat(expectedChunks) { responses.addLast(Result.success("Parte ${it + 1}: budget e scadenze.")) }
        // The recap ladder's map chunks and its reduce.
        repeat(expectedChunks) { responses.addLast(Result.success("Parte ${it + 1}: budget e scadenze.")) }
        responses.addLast(Result.success("Riunione su budget e scadenze del progetto vocale."))
        coEvery { llmBackend.generateText(any()) } coAnswers { responses.removeFirst() }

        val delivered = runAudioRequest("summ-clean-paraphrase")

        assertEquals(hugeTranscript, delivered.getOrNull())
        coVerify(atLeast = 1) { logDao.updateRunTerminal(any(), match { e ->
            e.summary == "Riunione su budget e scadenze del progetto vocale." &&
                e.summarySkipReason == null
        }) }
        // The clean attempts (rejected by the floor) plus the recap
        // map-reduce (chunks + reduce) all ran on the same engine.
        coVerify(exactly = expectedChunks * 2 + 1) { llmBackend.generateText(any()) }
    }
}
