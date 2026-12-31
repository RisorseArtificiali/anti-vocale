package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 1 (contract updated in tranche 6b): the language seam.
 * The registry picks the grammar by primary subtag; a language with no
 * grammar of its own is a NORMAL condition (the AC1 spike's zero-links
 * lesson) and yields its WRITTEN contact forms alone, while a blank tag
 * yields nothing; nothing here may throw on any tag. Overlapping
 * candidates are resolved leftmost-longest so no surface renders two
 * entities over one span.
 */
class TranscriptEntityExtractorTest {

    private val zone = Ac1Reference.zone
    private val context = Ac1Reference.context()
    private val extractor = TranscriptEntityExtractor.withShippedGrammars()

    @Test
    fun italianIsReachedFromEveryItalianTagShape() {
        for (tag in listOf("it", "it-IT", "it_IT", "IT")) {
            val entities = extractor.extract("Ci vediamo domani.", context, tag)
            assertEquals("tag $tag", 1, entities.size)
            assertEquals("tag $tag", EntityType.DATE_TIME, entities.single().type)
        }
    }

    @Test
    fun aBlankTagAnswersEmptyAndNeverThrows() {
        for (tag in listOf("", "   ")) {
            assertTrue("tag <$tag>", extractor.extract("Ci vediamo domani alle cinque.", context, tag).isEmpty())
        }
    }

    @Test
    fun aKnownLanguageWithoutAGrammarAnswersItsWrittenContactsOnly() {
        // Tranche 6b: only the date grammar and the spoken forms are
        // Italian; written phones, emails and URLs are language-independent
        // surface shapes, so a known non-Italian tag keeps its contacts and
        // gains no dates (the emulator-leg defect: Whisper "en" rows had no
        // link at all). Nothing here may throw on any tag shape.
        for (tag in listOf("en", "en-US", "de", "zh-Hans-CN", "not-a-language")) {
            val entities = extractor.extract("Call me at 345 678 9012 or see www.example.org.", context, tag)
            assertEquals("tag <$tag>", listOf(EntityType.PHONE, EntityType.URL), entities.map { it.type })
        }
    }

    @Test
    fun blankTranscriptsAnswerEmpty() {
        assertTrue(extractor.extract("", context, "it").isEmpty())
        assertTrue(extractor.extract("   ", context, "it").isEmpty())
    }

    @Test
    fun overlappingCandidatesResolveToLeftmostLongest() {
        val fake = object : TranscriptGrammar {
            override fun extractEntities(transcript: String, context: ExtractionContext): List<ExtractedEntity> {
                val dt = ResolvedDateTime(1L, null, hasExplicitTime = false)
                val long = ExtractedEntity.create(transcript, 0, 10, EntityType.DATE_TIME, dateTime = dt)!!
                val inside = ExtractedEntity.create(transcript, 2, 8, EntityType.DATE_TIME, dateTime = dt)!!
                val after = ExtractedEntity.create(transcript, 11, 15, EntityType.DATE_TIME, dateTime = dt)!!
                val sameStartShort = ExtractedEntity.create(transcript, 0, 4, EntityType.DATE_TIME, dateTime = dt)!!
                return listOf(inside, sameStartShort, after, long)
            }
        }
        val extractor = TranscriptEntityExtractor.withGrammars("xx" to fake)
        val kept = extractor.extract("0123456789 1234", context, "xx")
        assertEquals(listOf(0 to 10, 11 to 15), kept.map { it.start to it.end })
    }

    @Test
    fun entitiesComeBackSortedByPosition() {
        val entities = extractor.extract("Chiama il 347 5550142 domani, grazie.", context, "it")
        assertEquals(listOf(EntityType.PHONE, EntityType.DATE_TIME), entities.map { it.type })
        assertTrue(entities[0].start < entities[1].start)
    }

    /** TASK-1125 slice 4 exposed slice 1's arbiter for the address engine; these two pins are the public contract. */

    @Test
    fun arbitrateKeepsDisjointSpansSortedByPosition() {
        val transcript = "aaaaaaaaaa bbbbbbbbbb"
        val dt = ResolvedDateTime(1L, null, hasExplicitTime = false)
        val address = ExtractedEntity.create(transcript, 11, 21, EntityType.ADDRESS)!!
        val earlier = ExtractedEntity.create(transcript, 0, 10, EntityType.DATE_TIME, dateTime = dt)!!
        val kept = TranscriptEntityExtractor.arbitrate(listOf(address, earlier))
        assertEquals(listOf(0 to 10, 11 to 21), kept.map { it.start to it.end })
    }

    @Test
    fun arbitratePrefersTheEarlierListEntryAtAnIdenticalSpan() {
        val transcript = "via verdi 8"
        val first = ExtractedEntity.create(transcript, 0, 10, EntityType.ADDRESS)!!
        val second = ExtractedEntity.create(transcript, 0, 10, EntityType.ADDRESS)!!
        val kept = TranscriptEntityExtractor.arbitrate(listOf(first, second))
        assertEquals(1, kept.size)
        // Reference identity, not equals: the two candidates are structurally
        // equal, so only === proves the EARLIER input entry survived.
        assertTrue(kept.single() === first)
    }
}
