package com.antivocale.app.testing

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1125 AC1 spike: the text_links op's JSON is what the phone leg
 * counts entities from, so the mapping (start, end, covered substring,
 * ranked entity types with confidences, reference-time handling) is pinned
 * here against a fake classifier; the system-classifier path itself is the
 * emulator/device leg recorded in the task. The reference-time contract is
 * asserted against the same API 30 boundary the op documents, keeping the
 * test truthful on whatever SDK Robolectric runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TestSpiTextLinksTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val fake = FakePreferencesManager()
    private val classifier = mockk<android.view.textclassifier.TextClassifier>()
    private val ops = TestSpiOps(
        fake, ExternalModelStore(fake), FailLoudExternalImporter,
        appContext = app, textClassifier = classifier)

    private fun linksFor(
        text: String,
        vararg links: Triple<Int, Int, Map<String, Float>>,
    ): android.view.textclassifier.TextLinks {
        val builder = android.view.textclassifier.TextLinks.Builder(text)
        for ((start, end, scores) in links) builder.addLink(start, end, scores)
        return builder.build()
    }

    /** The tags the reply's locales array carries. */
    private fun repliedTags(json: JSONObject): List<String> {
        val array = json.getJSONArray("locales")
        return (0 until array.length()).map { array.getString(it) }
    }

    /** The tags the captured request actually carried (the honest-reporting
     *  twin of repliedTags: the two must never drift). */
    private fun requestedTags(
        requestSlot: io.mockk.CapturingSlot<android.view.textclassifier.TextLinks.Request>,
    ): List<String> {
        val list = requestSlot.captured.defaultLocales ?: return emptyList()
        return (0 until list.size()).map { list.get(it).toLanguageTag() }
    }

    @Test
    fun `blank text answers the usage error before anything runs`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = " "))

        assertEquals("text_links", json.getString("op"))
        assertTrue(json.getString("error").contains("usage: op=text_links"))
    }

    @Test
    fun `a non numeric entry is refused as the reference time`() = runTest {
        val json = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = "ciao", entry = "domani"))

        assertTrue(json.getString("error").contains("epoch millis"))
    }

    @Test
    fun `text over the classifier cap is refused with both lengths`() = runTest {
        every { classifier.maxGenerateLinksTextLength } returns 10

        val json = JSONObject(
            ops.handle(TestSpiOps.OP_TEXT_LINKS, value = "venti caratteri esatti"))

        val error = json.getString("error")
        assertTrue(error.contains("at most 10"))
        assertTrue(error.contains("22"))
    }

    @Test
    fun `links map to start end substring and confidence ranked entities`() = runTest {
        val text = "Ci vediamo domani alle 17:30 in Via Roma 12"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        every { classifier.generateLinks(any()) } returns linksFor(
            text,
            Triple(11, 28, mapOf(android.view.textclassifier.TextClassifier.TYPE_DATE_TIME to 0.9f,
                android.view.textclassifier.TextClassifier.TYPE_DATE to 0.4f)),
            Triple(32, 43, mapOf(android.view.textclassifier.TextClassifier.TYPE_ADDRESS to 0.8f)),
        )

        val json = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text))

        assertEquals("text_links", json.getString("op"))
        assertEquals(classifier.javaClass.name, json.getString("classifier"))
        assertEquals(1000, json.getInt("maxTextLength"))
        assertEquals(2, json.getInt("linkCount"))
        val links = json.getJSONArray("links")
        val first = links.getJSONObject(0)
        assertEquals(11, first.getInt("start"))
        assertEquals(28, first.getInt("end"))
        assertEquals("domani alle 17:30", first.getString("text"))
        val entities = first.getJSONArray("entities")
        assertEquals("datetime", entities.getJSONObject(0).getString("type"))
        assertEquals(0.9, entities.getJSONObject(0).getDouble("confidence"), 1e-6)
        assertEquals("date", entities.getJSONObject(1).getString("type"))
        val second = links.getJSONObject(1)
        assertEquals("Via Roma 12", second.getString("text"))
        assertEquals("address", second.getJSONArray("entities").getJSONObject(0).getString("type"))
        assertFalse(json.getBoolean("referenceTimeApplied"))
        assertTrue(json.isNull("referenceTime"))
        assertTrue(json.getJSONArray("locales").length() >= 1)
    }

    @Test
    @Config(sdk = [29])
    fun `on API 29 an entry is parsed but never applied to the request`() = runTest {
        val text = "Ricordami la chiamata domani"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val json = JSONObject(
            ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, entry = "1735000000000"))

        assertFalse(json.getBoolean("referenceTimeApplied"))
        assertTrue(json.isNull("referenceTime"))
        // The op completed and classified: the API 30 builder/getter surface
        // must not have been touched at all (calling getReferenceTime() here
        // would itself throw NoSuchMethodError under the 29 jar).
        assertTrue(requestSlot.isCaptured)
    }

    @Test
    fun `an epoch millis entry sets the request reference time only on API 30 plus`() = runTest {
        val text = "Ricordami la chiamata domani"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val json = JSONObject(
            ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, entry = "1735000000000"))

        val shouldApply = Build.VERSION.SDK_INT >= 30
        assertEquals(shouldApply, json.getBoolean("referenceTimeApplied"))
        if (shouldApply) {
            // Guarded by shouldApply: the builder only sets the field when applied.
            assertEquals(
                1735000000000L,
                requestSlot.captured.referenceTime!!.toInstant().toEpochMilli())
        } else {
            assertTrue(json.isNull("referenceTime"))
        }
        // The spike's entity pin: no classifier-suggested types ride along,
        // and the resolved set is exactly the requested one.
        val entityConfig = requestSlot.captured.entityConfig
        assertEquals(false, entityConfig?.shouldIncludeTypesFromTextClassifier())
        assertEquals(
            TestSpiOps.LINK_ENTITY_TYPES.toSet(),
            entityConfig?.resolveEntityListModifications(arrayListOf())?.toSet(),
        )
    }

    @Test
    fun `without or with a blank locales extra the device hint is sent and reported as system`() = runTest {
        val text = "Ricordami la chiamata domani"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val absent = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text))
        val blank = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, locales = " "))

        // Today's behavior, plus the source field saying where the hint came
        // from. The list itself is whatever the environment reports; the pin
        // is that the reply and the request agree and are non-empty. The
        // slot holds the LAST capture, so the request-side comparison pairs
        // with the blank call, the final one.
        assertEquals("system", absent.getString("localesSource"))
        assertEquals("system", blank.getString("localesSource"))
        assertEquals(repliedTags(blank), requestedTags(requestSlot))
        assertEquals(repliedTags(absent), repliedTags(blank))
        assertTrue(repliedTags(absent).isNotEmpty())
    }

    @Test
    fun `a single tag locales extra overrides the device hint`() = runTest {
        val text = "Ci vediamo domani alle 17:30"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val json = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, locales = "it-IT"))

        assertEquals("extra", json.getString("localesSource"))
        assertEquals(listOf("it-IT"), repliedTags(json))
        assertEquals(listOf("it-IT"), requestedTags(requestSlot))
    }

    @Test
    fun `a multi tag locales extra keeps the given order and trims elements`() = runTest {
        val text = "Ci vediamo domani alle 17:30"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val json = JSONObject(
            ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, locales = "it-IT, en-US"))

        assertEquals("extra", json.getString("localesSource"))
        assertEquals(listOf("it-IT", "en-US"), repliedTags(json))
        assertEquals(listOf("it-IT", "en-US"), requestedTags(requestSlot))
    }

    @Test
    fun `duplicate tags in a locales extra are dropped and the reply reports the list sent`() = runTest {
        val text = "Ci vediamo domani alle 17:30"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val json = JSONObject(
            ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, locales = "it-IT,it-IT"))

        // The platform LocaleList constructor drops the duplicate; the pin
        // holds the honest-reporting claim: the reply names the list that
        // was actually sent, the short one, never the raw input.
        assertEquals("extra", json.getString("localesSource"))
        assertEquals(listOf("it-IT"), repliedTags(json))
        assertEquals(listOf("it-IT"), requestedTags(requestSlot))
    }

    @Test
    fun `a canonicalizing tag is accepted and the reply reports the canonical form sent`() = runTest {
        val text = "Ci vediamo domani alle 17:30"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        // in-ID is valid BCP 47 whose canonical form is id-ID (the same
        // holds for iw-IL to he-IL and reordered unicode-extension
        // keywords): accepted, sent canonicalized, reported as sent. A
        // round-trip predicate would refuse this tag as invalid.
        val json = JSONObject(ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, locales = "in-ID"))

        assertEquals("extra", json.getString("localesSource"))
        assertEquals(listOf("id-ID"), repliedTags(json))
        assertEquals(listOf("id-ID"), requestedTags(requestSlot))
    }

    @Test
    fun `an invalid locales extra answers the error envelope without classifying`() = runTest {
        val text = "Ci vediamo domani"
        every { classifier.maxGenerateLinksTextLength } returns 1000
        val requestSlot = slot<android.view.textclassifier.TextLinks.Request>()
        every { classifier.generateLinks(capture(requestSlot)) } returns linksFor(text)

        val json = JSONObject(
            ops.handle(TestSpiOps.OP_TEXT_LINKS, value = text, locales = "it-IT,not a locale"))

        val error = json.getString("error")
        assertTrue(error.contains("BCP 47"))
        assertTrue(error.contains("'not a locale'"))
        // No silent fallback: the classifier never ran on the device hint.
        assertFalse(requestSlot.isCaptured)
    }
}
