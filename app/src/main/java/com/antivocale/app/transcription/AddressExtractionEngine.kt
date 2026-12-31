package com.antivocale.app.transcription

import com.antivocale.app.entities.CrossEngineRegex
import com.antivocale.app.entities.ExtractedEntity
import com.antivocale.app.entities.EntityType
import com.antivocale.app.entities.TranscriptEntityExtractor
import com.antivocale.app.util.onFailureRethrowingCancel
import kotlinx.coroutines.CancellationException

/**
 * TASK-1125 slice 4: the model seam for the address engine. In production
 * this is the Gemma backend's text generation (wired by a later slice; no
 * LiteRT reference lives here); in tests it is a fake. The signature mirrors
 * [TranscriptionBackend.generateText] exactly so the production seam is a
 * method reference and the engine can ride the ONE budget wall.
 */
fun interface AddressModel {
    suspend fun generateText(prompt: String): Result<String>
}

/**
 * The typed outcome of one address pass. The declared fallbacks exist so a
 * degraded pass is never indistinguishable from an honest empty answer:
 * [MODEL_TIMED_OUT] means the pass wall ([LlmBudget]) fired, [MODEL_FAILED]
 * means the model errored or threw; both answer with the grammar entities
 * untouched and no address. [COMPLETED] alone means the response was parsed.
 */
enum class AddressPassOutcome { COMPLETED, MODEL_TIMED_OUT, MODEL_FAILED }

/** The merged entity list plus the outcome of the pass that produced it. */
data class AddressExtractionResult(
    val entities: List<ExtractedEntity>,
    val outcome: AddressPassOutcome,
)

/**
 * TASK-1125 slice 4: the JVM core of the addresses engine (criterion 4
 * around the model). One call sends the fixed prompt plus the transcript to
 * the model under the [LlmBudget] wall, then admits a candidate ONLY through
 * [ExtractedEntity.create] on an interval found in the transcript, so the
 * substring law holds by construction: a candidate the transcript does not
 * contain (a hallucination, or any wording difference beyond case and
 * whitespace runs) is dropped, never surfaced.
 *
 * DECLARED MATCH RULES (pinned by AddressExtractionEngineTest): candidate
 * lines are matched tolerantly to case (Unicode-folded, accented Italian
 * included) and to whitespace-run differences (an ASR transcript writes
 * "via   Roma 12" as often as "via Roma 12"), and the admitted interval and
 * covered text are ALWAYS the transcript's own, never the model's wording.
 * The FIRST occurrence of an address that appears twice in the transcript
 * is the one surfaced, once. Duplicate candidate lines collapse to one. A
 * leading bullet or numbering on a line is the model's formatting and is
 * stripped before the substring gate.
 *
 * DECLARED OVERLAP RULE: model addresses compete with the grammar entities
 * through [TranscriptEntityExtractor.arbitrate], the extractor's own
 * leftmost-longest rule with no source preference; at an identical span the
 * grammar entity (fed first) wins.
 *
 * DECLARED BUDGET FALLBACK: on a pass timeout or a model failure the answer
 * is the grammar entities unchanged and the typed outcome says which one
 * happened; no address is invented and no exception escapes (the caller's
 * own cancellation still propagates, thrown or returned inside the Result).
 * A blank transcript is answered as COMPLETED without ever entering the
 * model (the extractor's own blank rule).
 */
class AddressExtractionEngine(
    private val model: AddressModel,
    private val budgetMs: Long = LlmBudget.ADDRESS_EXTRACTION_BUDGET_MS,
) {

    suspend fun extract(
        transcript: String,
        grammarEntities: List<ExtractedEntity>,
    ): AddressExtractionResult {
        // A blank transcript has nothing to ask the model: answered without
        // a generation (the extractor's own blank rule; a future wiring must
        // not spend the pass budget on empty rows).
        if (transcript.isBlank()) return AddressExtractionResult(grammarEntities, AddressPassOutcome.COMPLETED)
        val generated = runCatching {
            LlmBudget.generateWithBudget(prompt(transcript), budgetMs, PASS) { model.generateText(it) }
        }.onFailureRethrowingCancel()
            .getOrElse { Result.failure(it) }
        val response = generated.getOrNull()
            ?: run {
                // A seam that RETURNS its own cancellation instead of
                // throwing it (the failure mode the thrown-path guard cannot
                // see) must still propagate, never degrade to the fallback.
                generated.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                return AddressExtractionResult(
                    entities = grammarEntities,
                    outcome = if (generated.exceptionOrNull() is LlmBudget.PassTimeoutException) {
                        AddressPassOutcome.MODEL_TIMED_OUT
                    } else {
                        AddressPassOutcome.MODEL_FAILED
                    },
                )
            }
        val admitted = candidateLines(response).mapNotNull { candidate ->
            transcriptSpanOf(transcript, candidate)
                ?.let { span -> ExtractedEntity.create(transcript, span.first, span.second, EntityType.ADDRESS) }
        }
        return AddressExtractionResult(
            entities = TranscriptEntityExtractor.arbitrate(grammarEntities + admitted),
            outcome = AddressPassOutcome.COMPLETED,
        )
    }

    private companion object {
        private const val PASS = "Addresses"

        /**
         * The prompt is MODEL-facing text, a code constant by decision
         * (TASK-1125 slice 4): it is not a localized string and never
         * reaches the user. Line format chosen over JSON: a malformed
         * answer degrades naturally (unmatched lines are dropped by the
         * substring gate) with no JSON parser or error arm of its own.
         * Wording to be confirmed by the maintainer with the real model.
         */
        private const val INSTRUCTION =
            "List every postal address present in the transcript below. " +
                "Copy each address exactly as it appears in the transcript, character for character. " +
                "Output one address per line, no numbering, no bullets, no other text. " +
                "If the transcript contains no address, output nothing."

        private fun prompt(transcript: String): String = ChunkPromptPolicy.finalPrompt(INSTRUCTION, transcript)

        /** A leading bullet or "N." / "N)" numbering plus whitespace: the model's list formatting, not address text.
         *  The digits are pinned to [0-9] and the whitespace to CrossEngineRegex.WS so the class is the
         *  same on the JVM and on Android's ICU engine. */
        private val LIST_MARKER = Regex("""^(?:[-*\u2022]|${CrossEngineRegex.ASCII_DIGIT}{1,3}[.)])${CrossEngineRegex.WS}+""")

        private val TOKEN_SPLIT = Regex("""${CrossEngineRegex.WS}+""")

        /** The trimmed, marker-stripped, deduplicated candidate lines of a model response, in order.
         *  A line without any letter or digit (a bullet whose address is missing, a stray dash) is
         *  model noise and never reaches the substring gate, where it could otherwise match a lone
         *  punctuation character in the transcript and surface as an address. */
        private fun candidateLines(response: String): List<String> =
            response.lineSequence()
                .map { LIST_MARKER.replaceFirst(it.trim(), "") }
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.any(Char::isLetterOrDigit) }
                .distinct()
                .toList()

        /**
         * The transcript interval of the FIRST occurrence of [candidate],
         * tolerating case and whitespace-run differences, or null when the
         * candidate is not in the transcript. Each token goes through
         * [CrossEngineRegex.ci] (metacharacters escaped, every accented
         * letter spelled as its lowercase/uppercase pair) and the tokens are
         * joined with the pinned whitespace class, under the ONE inline
         * flag (?i). No flag carries Unicode behavior: Android's ICU engine
         * throws on the U inline flag, and its lowercase u is a no-op there,
         * so a flag-carried fold would either crash the device or diverge
         * from the JVM battery (the tranche 5b lesson). The match lands
         * directly on the ORIGINAL transcript and the interval is
         * transcript-native with no index mapping. A hit that starts or ends
         * inside a word (a "via Roma" inside "travia Roma") is rejected by
         * the letter-or-digit boundary check.
         */
        private fun transcriptSpanOf(transcript: String, candidate: String): Pair<Int, Int>? {
            val tokens = TOKEN_SPLIT.split(candidate.trim()).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            val pattern = Regex("(?i)" + tokens.joinToString("${CrossEngineRegex.WS}+") { CrossEngineRegex.ci(it) })
            var at = 0
            while (true) {
                val match = pattern.find(transcript, at) ?: return null
                val start = match.range.first
                val end = match.range.last + 1
                val startOk = start == 0 || !transcript[start - 1].isLetterOrDigit()
                val endOk = end == transcript.length || !transcript[end].isLetterOrDigit()
                if (startOk && endOk) return start to end
                at = start + 1
            }
        }
    }
}
