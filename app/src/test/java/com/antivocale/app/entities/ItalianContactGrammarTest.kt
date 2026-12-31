package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 1: the contact forms. The pins mirror the AC1 spike
 * lessons: written phones, emails and URLs are the shapes the platform
 * classifier already reads, the spoken shapes (chiocciola, punto, digit
 * words) are the ones it never sees, and bare number pairs are the
 * false-positive class the digit-count guard exists to kill. Spans stay on
 * the original text; the normalized value rides beside it.
 */
class ItalianContactGrammarTest {

    private fun of(transcript: String): List<ExtractedEntity> = ItalianContactGrammar.extract(transcript)

    private fun single(transcript: String): ExtractedEntity {
        val entities = of(transcript)
        assertEquals("expected exactly one entity in <$transcript>", 1, entities.size)
        return entities.single()
    }

    // ------------------------------------------------------------ phones

    @Test
    fun writtenPhonesInEverySeparatorShape() {
        for ((text, normalized) in listOf(
            "Chiamami al 347 5550142 quando esci" to "3475550142",
            "Chiama lo 06 1234 5678 per favore" to "0612345678",
            "Prova il 051-5550177 grazie" to "0515550177",
            "Il numero 3475550142 e basta" to "3475550142",
        )) {
            val entity = single(text)
            assertEquals(text, EntityType.PHONE, entity.type)
            assertEquals(text, normalized, entity.normalizedValue)
            assertEquals(text, normalized, text.substring(entity.start, entity.end).replace(Regex("[\\s.\\-]"), ""))
        }
    }

    @Test
    fun writtenPhoneWithCountryPrefixKeepsItNormalized() {
        val entity = single("Chiamami al +39 347 5550142 grazie")
        assertEquals("+393475550142", entity.normalizedValue)
        val entityZeros = single("Chiamami allo 0039 347 5550142 grazie")
        assertEquals("+393475550142", entityZeros.normalizedValue)
    }

    @Test
    fun writtenPhoneWithPrefixTakesThirteenNationalDigits() {
        // The prefix branch must admit the same 9..13 range the gate checks
        // (code review finding: a 12-digit cap silently dropped the 13th).
        val entity = single("Il numero è +39 348 123 456 7890.")
        assertEquals("+393481234567890", entity.normalizedValue)
    }

    @Test
    fun spokenDigitRunsNormalizeToDigits() {
        val entity = single("Il numero dell'idraulico è zero cinque uno, cinque cinque cinque, zero uno nove otto.")
        assertEquals(EntityType.PHONE, entity.type)
        assertEquals("0515550198", entity.normalizedValue)
        assertEquals("zero cinque uno, cinque cinque cinque, zero uno nove otto", entity.coveredText)
    }

    @Test
    fun spokenPrefixBecomesPlusThirtyNine() {
        val entity = single("Il numero è più trentanove tre tre nove due due due due due due sette.")
        assertEquals("+393392222227", entity.normalizedValue)
    }

    @Test
    fun spokenPhonePrefixWithAccentedCapitalsNormalizes() {
        // The tranche 5b pin: the uppercase U is spelled into the prefix
        // class because a bare (?i) folds ASCII only on the JVM, so the
        // all-caps shout normalizes exactly like its lowercase form.
        val entity = single("Il numero è PIÙ TRENTANOVE TRE TRE NOVE DUE DUE DUE DUE DUE DUE SETTE.")
        assertEquals("+393392222227", entity.normalizedValue)
    }

    @Test
    fun numberPairsAndShortRunsNeverSurface() {
        for (text in listOf(
            "il codice del cancello è 12 34",
            "ho prenotato per 4 persone",
            "il volo AZ 1234 parte presto",
            "alle 20:30 ci vediamo",
            "il costo è di 80 euro",
            "in viale dei Mille 8",
        )) {
            assertTrue("no phone in <$text>", of(text).none { it.type == EntityType.PHONE })
        }
    }

    @Test
    fun digitsGluedToLettersNeverSurface() {
        assertTrue(of("il modello AV123456789 è pronto").none { it.type == EntityType.PHONE })
    }

    // ------------------------------------------------------------ emails

    @Test
    fun writtenEmailsSurfaceAsThemselves() {
        val entity = single("Scrivimi a luca.bianchi@posta-esempio.it che ti giro la fattura")
        assertEquals(EntityType.EMAIL, entity.type)
        assertEquals("luca.bianchi@posta-esempio.it", entity.normalizedValue)
        assertEquals("luca.bianchi@posta-esempio.it", entity.coveredText)
    }

    @Test
    fun spokenChiocciolaNormalizesToTheWrittenAddress() {
        val entity = single("Mandami il preventivo a info chiocciola officinarossi punto it entro lunedì")
        assertEquals(EntityType.EMAIL, entity.type)
        assertEquals("info@officinarossi.it", entity.normalizedValue)
        assertEquals("info chiocciola officinarossi punto it", entity.coveredText)
    }

    @Test
    fun spokenEmailWithDottedLocalPartAndDomainNormalizes() {
        val entity = single("Scrivi a luca punto bianchi chiocciola posta punto esempio punto it per favore")
        assertEquals("luca.bianchi@posta.esempio.it", entity.normalizedValue)
    }

    @Test
    fun aChiocciolaWithoutADottedDomainIsNotAnEmail() {
        assertTrue(of("la chiocciola nel giardino è lenta").none { it.type == EntityType.EMAIL })
        assertTrue(of("scrivi a info chiocciola esempio").none { it.type == EntityType.EMAIL })
    }

    // -------------------------------------------------------------- urls

    @Test
    fun writtenUrlsSurfaceWithoutTrailingSentencePunctuation() {
        val entity = single("Guarda il sito www.orariotreni-esempio.it per vedere se c'è lo sciopero.")
        assertEquals(EntityType.URL, entity.type)
        assertEquals("www.orariotreni-esempio.it", entity.normalizedValue)
        val https = single("apri https://esempio.it/orari, grazie")
        assertEquals("https://esempio.it/orari", https.coveredText)
    }

    @Test
    fun aBareWwwIsNotAUrl() {
        assertTrue(of("cerca sul www se puoi").none { it.type == EntityType.URL })
    }

    @Test
    fun aWrittenEmailDoesNotDoubleAsAUrl() {
        val entity = single("Scrivimi a luca.bianchi@posta-esempio.it grazie")
        assertEquals(EntityType.EMAIL, entity.type)
    }
}
