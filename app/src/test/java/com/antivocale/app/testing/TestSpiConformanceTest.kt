package com.antivocale.app.testing

import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.PreferencesManager
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-469: the structural drift guards. The set-side dispatch is now a
 * single map (SET_KEYS derives from it), so the remaining drift surfaces are
 * the DOC table, the get() field list, and the fake's write behavior; each
 * gets one conformance test here.
 */
class TestSpiConformanceTest {

    private fun ops(fake: FakePreferencesManager) =
        TestSpiOps(fake, ExternalModelStore(fake), object : ExternalModelImportOperations {
            override suspend fun importFromDirectory(src: java.io.File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException()
            override suspend fun importFromTreeUri(context: android.content.Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException()
            override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException()
        })

    private fun repoRoot(): File =
        listOf(".", "..", "../..").firstOrNull { File(it, "docs/testing-spi.md").isFile }
            ?.let { File(it) }
            ?: error("docs/testing-spi.md not found from " + File(".").absolutePath)

    /** The doc's Set-keys table must name exactly the dispatch map's keys:
     *  a key added to the SPI without a doc row (or a doc row for a key the
     *  SPI dropped) fails here. */
    @Test
    fun `doc set-keys table matches the dispatch map`() {
        val setKeys = ops(FakePreferencesManager()).SET_KEYS
        val docFile = File(repoRoot(), "docs/testing-spi.md")
        val doc = docFile.readText()
        // Scoped to the key table section so a same-shaped table elsewhere in
        // the doc cannot inject phantom keys; digits allowed (qwen3-style).
        val table = Regex("## Action and extras([\\s\\S]*?)\\n## ").find(doc)?.groupValues?.get(1)
            ?: error("key table section not found in " + docFile.absolutePath)
        val docKeys = Regex("^\\| `([a-z0-9_]+)` \\| `save", RegexOption.MULTILINE).findAll(table)
            .map { it.groupValues[1] }.toList()
        assertTrue(
            "no key rows in " + docFile.absolutePath + " (" + doc.length.toString() + " chars, cwd=" +
                File(".").absolutePath + ")",
            docKeys.isNotEmpty())
        assertEquals(
            "docs/testing-spi.md set-keys table and SET_KEYS drifted",
            setKeys.sorted(),
            (docKeys).sorted(),
        )
    }

    /** The doc's op enum line must name every op in OPS plus the
     *  receiver-side nav: an op that dispatches fine but falls out of the
     *  doc fails here, the same drift class the set-keys test deletes. */
    @Test
    fun `doc op enum line names every op and nav`() {
        val docFile = File(repoRoot(), "docs/testing-spi.md")
        val docLine = docFile.readLines().firstOrNull { it.trimStart().startsWith("op ") }
            ?: error("op enum line not found in " + docFile.absolutePath)
        val missing = (TestSpiOps.OPS + "nav").filter { !docLine.contains(it) }
        assertTrue(
            "docs/testing-spi.md op enum line is missing ops: $missing",
            missing.isEmpty())
    }

    /** Every Flow getter on [PreferencesManager] must surface in op=get
     *  (top-level or via an explicit exclusion), and every get key must map
     *  back: the same drift class that motivated the set-side tables. */
    @Test
    fun `get exposes every preference flow and nothing invented`() = runTest {
        val fake = FakePreferencesManager()
        val json = org.json.JSONObject(ops(fake).handle(TestSpiOps.OP_GET))
        val names = json.names() ?: org.json.JSONArray()
        val getKeys = (0 until names.length()).map { names.getString(it) }
            // "paths" is structural; scheduledFoldersTruncated is the cap
            // meta-flag beside its capped row (binder-buffer rationale).
            .filter { it !in setOf("op", "paths", "scheduledFoldersTruncated") }

        // Flows deliberately NOT in get: partial-transcription resume state
        // (write-path only), benchmark history, the one-shot external-migration
        // marker, and the path flows
        // that render inside "paths"/"activeModelPath" instead.
        val excluded = setOf(
            "partialTranscriptionText", "partialTranscriptionTimestamp",
            "allBenchmarkResults",
            "customTransducerModelPath", "customTransducerModelType",
            "externalMigrationDone",
            // TASK-929: session marker (the once-per-update popup state),
            // the same one-shot class as externalMigrationDone.
            "whatsNewLastShownVersion",
            "pendingBackendLoad", // TASK-640: crash marker, write-path only
            // TASK-963: the wiped-repair pending snapshot, repair-internal
            // state (op=records shows the dangling set it names).
            "wipedRepairCapturedActive", "wipedRepairCapturedPin", "wipedRepairDeadSources",
            "modelPath", // rendered as activeModelPath/paths.llm
            "externalModelsJson", // op=records covers it
            // TASK-1223: the retired-model decision reads through op
            // retired_model_state, which owns the scan beside it.
            "retiredModelChoice",
        )
        val flowProps = PreferencesManager::class.java.methods
            .filter { Flow::class.java.isAssignableFrom(it.returnType) && it.parameterCount == 0 }
            .map { it.name.removePrefix("get").replaceFirstChar { c -> c.lowercaseChar() } }
            .filterNot { it in excluded }

        val expectedGetKeys = flowProps.map { prop ->
            // The renames get() carries; every other flow keeps its name.
            when (prop) {
                "progressiveTranscription" -> "progressiveEnabled"
                "keepAliveTimeout" -> "keepAliveTimeoutMinutes"
                // TASK-681: the LAN-offload key is readable only masked.
                "remoteOmnivoiceApiKey" -> "remoteOmnivoiceApiKeyMasked"
                else -> prop
            }
        }.toSet() + "activeModelPath"

        assertEquals(
            "get() fields and the PreferencesManager flows drifted",
            expectedGetKeys.sorted(),
            getKeys.sorted(),
        )
    }

    /** The live-found fake drift class: mutators must apply the same
     *  transformation as the impl (the 500-char prompt cap, now one shared
     *  constant). */
    @Test
    fun `fake prompt mutators cap at the shared constant`() = runTest {
        val fake = FakePreferencesManager()
        val long = "x".repeat(PreferencesManager.PROMPT_CAP + 100)
        fake.saveSummaryPrompt(long)
        fake.savePunctuationPrompt(long)
        fake.saveDefaultPrompt(long)
        assertEquals(PreferencesManager.PROMPT_CAP, fake.summaryPrompt.first().length)
        assertEquals(PreferencesManager.PROMPT_CAP, fake.punctuationPrompt.first().length)
        assertEquals(PreferencesManager.PROMPT_CAP, fake.defaultPrompt.first().length)
    }

    /**
     * The receiver's handleNav body, extracted once for the probe-ordering
     * pins below (the JVM suite cannot instantiate the Hilt receiver, so
     * the ordering is pinned on the source the same way the
     * AppNavigationTest wiring scans pin theirs).
     */
    private fun handleNavBody(): String =
        File(repoRoot(), "app/src/debug/java/com/antivocale/app/receiver/TestSpiReceiver.kt")
            .readText()
            .substringAfter("private suspend fun handleNav", "")
            .substringBefore("\n    override fun onReceive")

    /**
     * The one ordering assertion both probes share: the named probe call
     * must appear in handleNav BEFORE the activity start, so an id the
     * list cannot render answers the error envelope without launching.
     */
    private fun assertProbePrecedesActivityStart(probeNeedle: String, label: String) {
        val handleNav = handleNavBody()
        assertTrue("handleNav not found in the receiver source", handleNav.isNotEmpty())
        val probe = handleNav.indexOf(probeNeedle)
        val start = handleNav.indexOf("context.startActivity")
        assertTrue("the $label probe is missing from handleNav", probe >= 0)
        assertTrue("the activity start is missing from handleNav", start >= 0)
        assertTrue(
            "the $label probe must run before the activity start",
            probe < start)
    }

    /**
     * TASK-1159: the receiver's nav arm must run the history probe BEFORE
     * the activity start (the op's senza-navigare half); a refactor that
     * drops the probe or moves it after the start fails here instead of
     * only in the deferred device leg.
     */
    @Test
    fun `nav history probe precedes the activity start in the receiver`() {
        assertProbePrecedesActivityStart("ops.navHistoryError", "nav history")
    }

    /**
     * TASK-1159 slice B: the same ordering pin for the models card probe
     * (a build-hidden entry must answer the error envelope instead of
     * arming a reveal that can never fire). Sibling of the history scan so
     * a refactor that drops either probe fails its own test; the shared
     * helper's absence failure (handleNav gone) fails both.
     */
    @Test
    fun `nav models probe precedes the activity start in the receiver`() {
        assertProbePrecedesActivityStart("ops.navModelsError", "nav models")
    }

    /**
     * TASK-1159 slice D: the receiver's notify_action name table must
     * carry the wiped-imports pair and forward it into the
     * WipedImportRepairReceiver pipeline (Forget through forgetIntent,
     * the ONE forget dispatch factory its KDoc names; Recover through the
     * receiver's router arm into the repair service). The JVM suite
     * cannot drive the Hilt receiver's broadcast, so the wiring is pinned
     * on the source the same way the nav probe ordering pins are: a
     * refactor that drops a name, retargets the forward, or rebuilds the
     * forget intent outside the factory fails here instead of only on the
     * deferred device leg.
     */
    @Test
    fun `notify_action forwards the wiped pair into the repair pipeline`() {
        val body = File(repoRoot(), "app/src/debug/java/com/antivocale/app/receiver/TestSpiReceiver.kt")
            .readText()
            .substringAfter("private fun handleNotifyAction", "")
            .substringBefore("\n    private fun handleShareOpen")
        assertTrue("handleNotifyAction not found in the receiver source", body.isNotEmpty())
        // Forget rides the factory: a second construction site for the
        // forget intent is the exact drift the factory exists to close.
        assertTrue(
            "the forget_wiped name must ride the ONE forget dispatch factory",
            body.contains("\"forget_wiped\" -> WipedImportRepairReceiver.forgetIntent(context)"))
        assertTrue(
            "the recover_wiped name is missing from the name table",
            body.contains("Intent(WipedImportRepairReceiver.ACTION_REPAIR_WIPED_IMPORTS)"))
        // The pair rides BEFORE the NotificationActionReceiver table: a
        // wiped name must never fall through to the unknown-action envelope.
        // The >= 0 check is NOT redundant: without it a missing sendBroadcast
        // line reads -1 and the ordering comparison passes vacuously.
        val wipedForward = body.indexOf("context.sendBroadcast(wipedForward)")
        val unknownEnvelope = body.indexOf("unknown action")
        assertTrue(wipedForward >= 0)
        assertTrue(
            "the wiped forward must precede the unknown-action envelope",
            wipedForward < unknownEnvelope)
    }
}
