package com.antivocale.app.transcription

import com.antivocale.app.entities.EntityType
import com.antivocale.app.entities.ExtractedEntity
import com.antivocale.app.entities.ResolvedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 4: the address engine core, driven end to end through the
 * model seam with a fake. Every pin is behavioral: what the model receives,
 * what surfaces as entities, and which typed outcome a degraded pass
 * answers with. Transcripts and responses are invented test data.
 */
class AddressExtractionEngineTest {

    private class FakeModel(
        var behavior: suspend (String) -> Result<String> = { Result.success("") },
    ) : AddressModel {
        val prompts = mutableListOf<String>()
        override suspend fun generateText(prompt: String): Result<String> =
            try {
                behavior(prompt)
            } finally {
                prompts.add(prompt)
            }
    }

    /** The engine under test in the standard shape; the two budget-exception tests build their own. */
    private fun engine(model: FakeModel) = AddressExtractionEngine(model, budgetMs = 60_000)

    private fun dateEntity(transcript: String, covered: String): ExtractedEntity =
        ExtractedEntity.create(
            transcript,
            transcript.indexOf(covered),
            transcript.indexOf(covered) + covered.length,
            EntityType.DATE_TIME,
            dateTime = ResolvedDateTime(1_700_000_000_000L, null, hasExplicitTime = true),
        ) ?: error("fixture span not in transcript: $covered")

    private fun phoneEntity(transcript: String, covered: String): ExtractedEntity =
        ExtractedEntity.create(
            transcript,
            transcript.indexOf(covered),
            transcript.indexOf(covered) + covered.length,
            EntityType.PHONE,
            normalizedValue = covered,
        ) ?: error("fixture span not in transcript: $covered")

    @Test
    fun `a verbatim address becomes one ADDRESS entity over the transcript span`() = runTest {
        val transcript = "passo a prenderti in via bolognese 12 alle cinque"
        val model = FakeModel { Result.success("via bolognese 12") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(AddressPassOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.entities.size)
        val entity = result.entities.single()
        assertEquals(EntityType.ADDRESS, entity.type)
        assertEquals("via bolognese 12", entity.coveredText)
        assertEquals(transcript.indexOf("via bolognese 12"), entity.start)
    }

    @Test
    fun `a case-different candidate is admitted with the transcript's own text`() = runTest {
        val transcript = "lo studio e in via Verdi 8, citofonare"
        val model = FakeModel { Result.success("via verdi 8") }
        val result = engine(model).extract(transcript, emptyList())
        val entity = result.entities.single()
        // The covered text is the TRANSCRIPT's casing, never the model's.
        assertEquals("via Verdi 8", entity.coveredText)
        assertEquals(EntityType.ADDRESS, entity.type)
    }

    @Test
    fun `an accented-case candidate is admitted with the transcript's own text`() = runTest {
        // The tranche 5b pin: case tolerance is spelled into the pattern
        // (a lowercase/uppercase pair per accented letter, no fold flag,
        // which Android's ICU engine rejects on the U form), so a candidate
        // that capitalizes the accent still matches, and the covered text
        // stays the transcript's own.
        val transcript = "ci vediamo in via Niccolò Tartaglia 7 al massimo"
        val model = FakeModel { Result.success("VIA NICCOLÒ TARTAGLIA 7") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(AddressPassOutcome.COMPLETED, result.outcome)
        assertEquals("via Niccolò Tartaglia 7", result.entities.single().coveredText)
    }

    @Test
    fun `a whitespace-run difference keeps the transcript's span`() = runTest {
        val transcript = "arrivo in via   verdi 8 verso le sette"
        val model = FakeModel { Result.success("via verdi 8") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals("via   verdi 8", result.entities.single().coveredText)
    }

    @Test
    fun `a candidate that is not in the transcript is dropped as a hallucination`() = runTest {
        val transcript = "nessun posto nuovo, resto a casa a cucinare"
        val model = FakeModel { Result.success("piazza duomo 1") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(AddressPassOutcome.COMPLETED, result.outcome)
        assertTrue(result.entities.isEmpty())
    }

    @Test
    fun `a mid-word partial match is not admitted`() = runTest {
        val transcript = "il travia verde 8 non esiste, cambia strada"
        val model = FakeModel { Result.success("via verde 8") }
        val result = engine(model).extract(transcript, emptyList())
        assertTrue(result.entities.isEmpty())
    }

    @Test
    fun `empty or malformed answers give no addresses and never throw`() = runTest {
        for (answer in listOf("", "   \n  \n", "NESSUN INDIRIZZO PRESENTE", "{ \"addresses\": [] }", "###")) {
            val model = FakeModel { Result.success(answer) }
            val result = engine(model)
                .extract("ci vediamo in via verdi 8", emptyList())
            assertEquals("answer <$answer> must parse to silence", AddressPassOutcome.COMPLETED, result.outcome)
            assertTrue("answer <$answer> must surface nothing", result.entities.isEmpty())
        }
    }

    @Test
    fun `list markers are stripped before the substring gate`() = runTest {
        val transcript = "prima in via verdi 8, poi in corso italia 45 a torino"
        val model = FakeModel { Result.success("- via verdi 8\n2. corso italia 45") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(listOf("via verdi 8", "corso italia 45"), result.entities.map { it.coveredText })
    }

    @Test
    fun `duplicate candidate lines produce one entity`() = runTest {
        val transcript = "ci vediamo in via verdi 8 davanti al portone"
        val model = FakeModel { Result.success("via verdi 8\nvia verdi 8") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(1, result.entities.size)
    }

    @Test
    fun `an address occurring twice in the transcript surfaces once, at the first occurrence`() = runTest {
        val transcript = "prima in via verdi 8 e dopo di nuovo in via verdi 8 si cambia"
        val model = FakeModel { Result.success("via verdi 8") }
        val result = engine(model).extract(transcript, emptyList())
        val entity = result.entities.single()
        assertEquals(transcript.indexOf("via verdi 8"), entity.start)
    }

    @Test
    fun `nested candidates keep the longer span through the shared arbiter`() = runTest {
        val transcript = "ci vediamo in via verdi 8 davanti al portone"
        val model = FakeModel { Result.success("via verdi\nvia verdi 8") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(listOf("via verdi 8"), result.entities.map { it.coveredText })
    }

    @Test
    fun `an address overlapping a grammar entity follows the shared leftmost-longest rule`() = runTest {
        val transcript = "raggiungimi in corso italia 45 domani"
        val date = dateEntity(transcript, "domani")
        // The model candidate starts EARLIER than the date and swallows it:
        // the arbiter has no source preference, so the earlier-start,
        // longer span wins and the date is dropped.
        val model = FakeModel { Result.success("corso italia 45 domani") }
        val result = engine(model).extract(transcript, listOf(date))
        assertEquals(AddressPassOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(EntityType.ADDRESS), result.entities.map { it.type })
        assertEquals("corso italia 45 domani", result.entities.single().coveredText)
    }

    @Test
    fun `a non-overlapping address and grammar entity are both kept, position sorted`() = runTest {
        val transcript = "domani ci vediamo in corso italia 45"
        val date = dateEntity(transcript, "domani")
        val model = FakeModel { Result.success("corso italia 45") }
        val result = engine(model).extract(transcript, listOf(date))
        assertEquals(listOf(EntityType.DATE_TIME, EntityType.ADDRESS), result.entities.map { it.type })
    }

    @Test
    fun `at an identical span the grammar entity wins`() = runTest {
        val transcript = "salvami il numero 340 000 0000 per stasera"
        val phone = phoneEntity(transcript, "340 000 0000")
        // A model guess over EXACTLY the phone's span: the engine feeds the
        // grammar list first and the arbiter's sort is stable, so the
        // deterministic entity is never displaced by the guess.
        val model = FakeModel { Result.success("340 000 0000") }
        val result = engine(model).extract(transcript, listOf(phone))
        assertEquals(listOf(EntityType.PHONE), result.entities.map { it.type })
    }

    @Test
    fun `a model that hangs past the budget answers the declared timeout fallback`() = runTest {
        val transcript = "domani ci vediamo in via verdi 8"
        val model = FakeModel { awaitCancellation(); Result.success("unreachable") }
        val engine = AddressExtractionEngine(model, budgetMs = 1_000)
        val grammar = listOf(dateEntity(transcript, "domani"))
        val result = engine.extract(transcript, grammar)
        assertEquals(AddressPassOutcome.MODEL_TIMED_OUT, result.outcome)
        // The declared fallback: no address, every grammar entity intact.
        assertEquals(grammar, result.entities)
    }

    @Test
    fun `a failing model answers the declared failure fallback`() = runTest {
        val transcript = "domani ci vediamo in via verdi 8"
        val model = FakeModel { Result.failure(IllegalStateException("engine said no")) }
        val grammar = listOf(dateEntity(transcript, "domani"))
        val result = engine(model).extract(transcript, grammar)
        assertEquals(AddressPassOutcome.MODEL_FAILED, result.outcome)
        assertEquals(grammar, result.entities)
    }

    @Test
    fun `a throwing model is contained as a failure, never an exception`() = runTest {
        val model = FakeModel { throw IllegalStateException("boom") }
        val result = engine(model).extract("in via verdi 8", emptyList())
        assertEquals(AddressPassOutcome.MODEL_FAILED, result.outcome)
        assertTrue(result.entities.isEmpty())
    }

    @Test
    fun `the default budget is the LlmBudget owner's address budget`() = runTest {
        // A hanging model under the DEFAULT budget still terminates typed on
        // the virtual clock, which proves the default is finite and rides
        // the shared wall rather than no wall at all.
        val model = FakeModel { awaitCancellation(); Result.success("unreachable") }
        val result = AddressExtractionEngine(model).extract("in via verdi 8", emptyList())
        assertEquals(AddressPassOutcome.MODEL_TIMED_OUT, result.outcome)
        // The 30s value itself is pinned in LlmBudgetTest, the constant's owner.
    }

@Test
    fun `the caller's own cancellation propagates, never a fake fallback`() = runTest {
        val model = FakeModel { awaitCancellation(); Result.success("unreachable") }
        val job = async { engine(model).extract("in via verdi 8", emptyList()) }
        job.cancel()
        val outcome = runCatching { job.await() }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `a punctuation-only line never reaches the substring gate`() = runTest {
        // A degenerate bullet line (the address missing) must not match a
        // lone hyphen in the transcript and surface as an address.
        val transcript = "ci vediamo -  in via verdi 8, porta mia"
        val model = FakeModel { Result.success("-\nvia verdi 8") }
        val result = engine(model).extract(transcript, emptyList())
        assertEquals(listOf("via verdi 8"), result.entities.map { it.coveredText })
    }

    @Test
    fun `a cancellation returned inside the Result propagates, never a fallback`() = runTest {
        val model = FakeModel { Result.failure(CancellationException("cancelled seam")) }
        val outcome = runCatching { engine(model).extract("in via verdi 8", emptyList()) }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `a blank transcript answers completed without entering the model`() = runTest {
        val model = FakeModel { Result.success("via verdi 8") }
        val grammar = listOf(dateEntity("domani", "domani"))
        val result = engine(model).extract("   ", grammar)
        assertEquals(AddressPassOutcome.COMPLETED, result.outcome)
        assertEquals(grammar, result.entities)
        assertTrue("the model must not be entered", model.prompts.isEmpty())
    }
    @Test
    fun `the prompt is the fixed instruction over the transcript, not a localized string`() = runTest {
        val transcript = "ci vediamo in via verdi 8"
        val model = FakeModel { Result.success("") }
        engine(model).extract(transcript, emptyList())
        assertEquals(
            "List every postal address present in the transcript below. " +
                "Copy each address exactly as it appears in the transcript, character for character. " +
                "Output one address per line, no numbering, no bullets, no other text. " +
                "If the transcript contains no address, output nothing." +
                "\n\nTranscript:\n$transcript",
            model.prompts.single(),
        )
    }
}
