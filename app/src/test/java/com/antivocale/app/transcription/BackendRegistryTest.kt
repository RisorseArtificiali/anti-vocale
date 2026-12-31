package com.antivocale.app.transcription

import com.antivocale.app.testing.RepoFiles
import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.FakePreferencesManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TDD red-phase test for [BackendRegistry] (TASK-254).
 *
 * Contract pinned by this test:
 *   data class BackendDescriptor(
 *       val backendId: String,
 *       val shareAlias: String,
 *       val isStreaming: Boolean,
 *       val displayNameResId: Int?,
 *       val deriveDisplayName: (context: Context, path: String) -> String,
 *       val modelPathFlow: (PreferencesManager) -> Flow<String?>,
 *       val saveModelPath: suspend (PreferencesManager, String) -> Unit,
 *       val clearModelPath: suspend (PreferencesManager) -> Unit,
 *   )
 *   @Singleton class BackendRegistry @Inject constructor(
 *       externalModelStore: ExternalModelStore,
 *       recordsProvider: ExternalModelRecordsProvider,
 *   ) {
 *       val backends: List<BackendDescriptor>
 *       fun byBackendId(backendId: String?): BackendDescriptor?
 *       fun byShareAlias(alias: String?): BackendDescriptor?
 *   }
 *
 * The old bookkeeping [ExtractionService.ModelType] enum is gone (consolidation):
 * sherpa-onnx dispatch keys on the backend-id string everywhere, so there is no
 * byModelType lookup to pin.
 *
 * Share aliases below are pinned against the manifest activity-alias literals
 * (the registry is the single source since TASK-323: ShareReceiverActivity
 * resolves aliases via byShareAlias, so this pins registry <-> manifest).
 */
class BackendRegistryTest {

    // Static-backend fixture: an empty external-model provider derives no dynamic
    // descriptors, so the static tests below pin exactly the static set.
    private val store = com.antivocale.app.data.ExternalModelStore(
        FakePreferencesManager(),
        dirExists = { true },
    )
    private val registry = BackendRegistry(store, emptyRecordsProvider())

    /** The eight enabled backends, in canonical order (default backend first).
     *  TASK-853: whistle joins the static set (own engine; no share alias). */
    private val expectedIds = listOf(
        BuiltInBackendIds.PARAKEET,
        BuiltInBackendIds.WHISPER,
        BuiltInBackendIds.QWEN3_ASR,
        BuiltInBackendIds.NEMOTRON,
        BuiltInBackendIds.GIGAAM,
        BuiltInBackendIds.WHISTLE,
        BuiltInBackendIds.TINYASR,
        BuiltInBackendIds.COHERE_TRANSCRIBE,
        LlmTranscriptionBackend.BACKEND_ID,
        RemoteOmnivoiceBackend.BACKEND_ID,
    )

    /**
     * backendId -> the FakePreferencesManager backing flow its accessors must
     * use. The OmniVoice backend is deliberately absent (TASK-681): its
     * save/clear accessors are inert by design, pinned by the dedicated test
     * below instead of this loop.
     */
    private val expectedPrefFlows: Map<String, (FakePreferencesManager) -> MutableStateFlow<String?>> = mapOf(
        BuiltInBackendIds.PARAKEET to { it._sherpaModelPath(BuiltInBackendIds.PARAKEET) },
        BuiltInBackendIds.WHISPER to { it._sherpaModelPath(BuiltInBackendIds.WHISPER) },
        BuiltInBackendIds.QWEN3_ASR to { it._sherpaModelPath(BuiltInBackendIds.QWEN3_ASR) },
        BuiltInBackendIds.NEMOTRON to { it._sherpaModelPath(BuiltInBackendIds.NEMOTRON) },
        BuiltInBackendIds.GIGAAM to { it._sherpaModelPath(BuiltInBackendIds.GIGAAM) },
        LlmTranscriptionBackend.BACKEND_ID to FakePreferencesManager::_modelPath,
    )

    // The static descriptors are built from the bundled catalog (lazily on first
    // access), so every test that touches the registry needs it seeded.
    @org.junit.Before
    fun seedCatalog() = seedCatalogForTest()

    @Test
    fun `static nine backend ids, dynamic externals counted separately`() {
        val ids = registry.backends.map { it.backendId }
        assertEquals(expectedIds.size, ids.size)
        assertEquals(expectedIds, ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `lookup by backendId round-trips to the registered descriptor`() {
        for (descriptor in registry.backends) {
            val found = registry.byBackendId(descriptor.backendId)
            assertEquals("byBackendId(${descriptor.backendId}) must return the registered descriptor", descriptor, found)
        }
    }

    @Test
    fun `lookup by shareAlias round-trips to the registered descriptor`() {
        for (descriptor in registry.backends) {
            // TASK-681: the blank no-share-target sentinel has no reverse
            // lookup (blank is "no alias given"); only real aliases round-trip.
            if (descriptor.shareAlias.isBlank()) continue
            val found = registry.byShareAlias(descriptor.shareAlias)
            assertEquals("byShareAlias(${descriptor.shareAlias}) must return the registered descriptor", descriptor, found)
        }
    }

    @Test
    fun `share aliases are the manifest activity-alias values and are unique`() {
        // The OmniVoice backend carries the blank sentinel (TASK-681: no
        // share target, the blank alias is a valid value for it), and
        // whistle carries one too (TASK-853: its download is a catalog
        // entry, no share target yet), so uniqueness is asserted over the
        // NON-BLANK aliases only.
        val aliases = registry.backends.map { it.shareAlias }.filter { it.isNotBlank() }
        assertEquals(aliases.size, aliases.toSet().size)
        // TASK-464: the expected set is DERIVED FROM THE MANIFEST on disk
        // (LauncherIconManifestTest's pattern), not a second hand-drawn
        // literal list: a manifest alias rename must fail HERE, not at
        // runtime alias resolution.
        val manifestAliases = readManifestShareAliases()
        assertEquals(
            "registry share aliases must equal the manifest activity-alias set",
            manifestAliases, aliases.toSet())
        // Blank means "no share target": exactly OmniVoice (TASK-681) and
        // whistle (TASK-853, catalog-download entry, no alias yet). A third
        // blank must fail here, not pass silently.
        assertEquals(
            setOf(RemoteOmnivoiceBackend.BACKEND_ID, BuiltInBackendIds.WHISTLE,
                BuiltInBackendIds.TINYASR),
            registry.backends.filter { it.shareAlias.isBlank() }.map { it.backendId }.toSet())
    }

    /** The manifest's activity-alias android:name values, read from disk. */
    private fun readManifestShareAliases(): Set<String> {
        val manifest = RepoFiles.resolve("src/main/AndroidManifest.xml")
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        val builder = factory.newDocumentBuilder()
        val nodes = builder.parse(manifest).getElementsByTagName("activity-alias")
        return (0 until nodes.length)
            .map { nodes.item(it) as org.w3c.dom.Element }
            .mapNotNull { it.getAttribute("android:name").takeIf { name -> name.isNotBlank() } }
            .map { name -> if (name.startsWith(".")) "com.antivocale.app" + name else name }
            .filter { name -> name.startsWith("com.antivocale.app.Share") }
            .filterNot { name -> name.endsWith(".ShareExternal") }
            .toSet()
    }

    @Test
    fun `unknown or null identifiers return null`() {
        assertNull(registry.byBackendId("no-such-backend"))
        assertNull(registry.byBackendId(null))
        assertNull(registry.byShareAlias("com.antivocale.app.ShareNoSuch"))
        assertNull(registry.byShareAlias(null))
    }

    @Test
    fun `the OmniVoice descriptor carries the blank alias without joining alias lookups`() {
        // TASK-681: blank is the no-share-target sentinel; byShareAlias
        // rejects it at the mechanism (blank is "no alias given", never a
        // lookup key), so the sentinel can never leak a backend through an
        // alias resolution.
        val descriptor = registry.byBackendId(RemoteOmnivoiceBackend.BACKEND_ID)
        assertNotNull(descriptor)
        assertEquals("", descriptor!!.shareAlias)
        assertNull("blank must not resolve to any backend",
            registry.byShareAlias(""))
    }

    @Test
    fun `the OmniVoice path accessors are inert and the endpoint is the path identity`() = runTest {
        // TASK-681: Settings owns the endpoint field; the descriptor's
        // save/clear must not write anything, while the path flow mirrors the
        // endpoint preference GATED on the enable toggle (the has-model
        // consumers must see "not installed" while off), and it is the
        // load-path residency identity when on.
        val fake = FakePreferencesManager()
        val descriptor = registry.byBackendId(RemoteOmnivoiceBackend.BACKEND_ID)!!
        fake._remoteOmnivoiceEndpoint.value = "http://192.168.1.10:3900"
        assertNull("off means no path claim even with an endpoint saved",
            descriptor.modelPathFlow(fake).first())
        fake._remoteOmnivoiceEnabled.value = true
        assertEquals("http://192.168.1.10:3900", descriptor.modelPathFlow(fake).first())
        descriptor.saveModelPath(fake, "/somewhere/else")
        assertEquals("saveModelPath must not redirect the endpoint (Settings owns it)",
            "http://192.168.1.10:3900", fake._remoteOmnivoiceEndpoint.value)
        descriptor.clearModelPath(fake)
        assertEquals("clearModelPath must not clear the endpoint (Settings owns it)",
            "http://192.168.1.10:3900", fake._remoteOmnivoiceEndpoint.value)
    }

    @Test
    fun `descriptor identifiers are mutually consistent`() {
        // The two identifier schemes must agree: looking up by one key and
        // re-reading the other yields the same pair everywhere. The blank
        // no-share-target sentinel is exempt (TASK-681: blank never resolves).
        for (descriptor in registry.backends) {
            if (descriptor.shareAlias.isBlank()) continue
            assertEquals(descriptor.backendId, registry.byShareAlias(descriptor.shareAlias)?.backendId)
        }
    }

    @Test
    fun `preference accessors delegate to the per-backend PreferencesManager members`() = runTest {
        for ((backendId, expectedFlow) in expectedPrefFlows) {
            val fake = FakePreferencesManager()
            val descriptor = registry.byBackendId(backendId)!!

            val sentinel = "/models/$backendId"
            descriptor.saveModelPath(fake, sentinel)
            assertEquals("$backendId save must hit its own preference", sentinel, expectedFlow(fake).value)

            // No cross-talk: every other backend's model-path flow is still null.
            for (other in expectedPrefFlows.values) {
                if (other != expectedFlow) {
                    assertNull("$backendId save must not touch other preferences", other(fake).value)
                }
            }

            assertEquals(sentinel, descriptor.modelPathFlow(fake).first())

            descriptor.clearModelPath(fake)
            assertNull("$backendId clear must reset its own preference", expectedFlow(fake).value)
        }
    }

    @Test
    fun `all static backends expose dedicated display-name resources`() {
        assertEquals(R.string.parakeet_name, registry.byBackendId(BuiltInBackendIds.PARAKEET)?.displayNameResId)
        assertEquals(R.string.whisper_title, registry.byBackendId(BuiltInBackendIds.WHISPER)?.displayNameResId)
        assertEquals(R.string.qwen3_asr_title, registry.byBackendId(BuiltInBackendIds.QWEN3_ASR)?.displayNameResId)
        assertEquals(R.string.nemotron_name, registry.byBackendId(BuiltInBackendIds.NEMOTRON)?.displayNameResId)
        assertEquals(R.string.gigaam_name, registry.byBackendId(BuiltInBackendIds.GIGAAM)?.displayNameResId)
        assertEquals(R.string.llm_backend_name, registry.byBackendId(LlmTranscriptionBackend.BACKEND_ID)?.displayNameResId)
        assertEquals(R.string.remote_omnivoice_name, registry.byBackendId(RemoteOmnivoiceBackend.BACKEND_ID)?.displayNameResId)
    }

    @Test
    fun `default display-name derivation falls back to the model file name`() {
        val context = mockk<Context>()
        val descriptor = registry.byBackendId(LlmTranscriptionBackend.BACKEND_ID)!!
        assertEquals("gemma-2b-it.task", descriptor.deriveDisplayName(context, "/data/models/gemma-2b-it.task"))
    }

    @Test
    fun `qwen3 display-name derivation resolves the variant title via the catalog`() {
        val context = mockk<Context>()
        every { context.getString(R.string.qwen3_asr_0_6b_title) } returns "Qwen3-ASR 0.6B"
        val descriptor = registry.byBackendId(BuiltInBackendIds.QWEN3_ASR)!!

        // Directory name carries the 0.6b marker the catalog variant detects.
        assertEquals(
            "Qwen3-ASR 0.6B",
            descriptor.deriveDisplayName(context, "/data/models/qwen3-asr-0.6b"),
        )
        // Unrecognized directory names fall back to the file name.
        assertEquals(
            "qwen3-asr-unknown",
            descriptor.deriveDisplayName(context, "/data/models/qwen3-asr-unknown"),
        )
    }

    @Test
    fun `whisper display-name derivation falls back to the file name for an unrecognized directory`() {
        val context = mockk<Context>(relaxed = true)
        val descriptor = registry.byBackendId(BuiltInBackendIds.WHISPER)!!
        // Not a real model directory on disk, so validateModelDirectory returns null.
        assertEquals(
            File("/models/whisper-foreign-dir").name,
            descriptor.deriveDisplayName(context, "/models/whisper-foreign-dir"),
        )
    }

    @Test
    fun `only nemotron is a streaming backend`() {
        val streaming = registry.backends.filter { it.isStreaming }.map { it.backendId }
        assertEquals(listOf(BuiltInBackendIds.NEMOTRON), streaming)
    }

    @Test
    fun `rtfEstimate parakeet exception, conservative defaults elsewhere`() {
        // TASK-432: cold-start dialog estimate fallback (calibrator samples win after 2 runs)
        assertEquals(15f, registry.byBackendId(BuiltInBackendIds.PARAKEET)!!.rtfEstimate)
        for (descriptor in registry.backends) {
            // TASK-853: whistle's 50f is probe-measured (RTF ~0.02 on the
            // RMX3853: decode is ~50x real time), not a guess; the band
            // covers the sherpa engines whose cold starts it estimates.
            assertTrue(
                "rtfEstimate of ${descriptor.backendId} must stay within the conservative band",
                descriptor.rtfEstimate in 1f..15f ||
                    descriptor.backendId == BuiltInBackendIds.WHISTLE && descriptor.rtfEstimate == 50f)
        }
        assertEquals(4f, registry.byBackendId(BuiltInBackendIds.WHISPER)!!.rtfEstimate)
        assertEquals(1f, registry.byBackendId(LlmTranscriptionBackend.BACKEND_ID)!!.rtfEstimate)
    }

    @Test
    fun `external descriptors get the conservative cluster rtfEstimate`() = runTest {
        val fake = FakePreferencesManager()
        val store = com.antivocale.app.data.ExternalModelStore(fake, dirExists = { true })
        store.add(externalRecord())
        val registry = BackendRegistry(store, providerWith(externalRecord()))
        assertEquals(4f, registry.byBackendId("external:a1b2c3d4e5f6")!!.rtfEstimate)
    }

    // ---- dynamic external descriptors (spec v2a) ----

    private fun externalRecord(id: String = "a1b2c3d4e5f6") = com.antivocale.app.data.ExternalModelRecord(
        id = id, displayName = "GigaAM v3", dir = "/x/gigaam-v3-$id",
        family = com.antivocale.app.data.ModelFamily.TRANSDUCER, modelType = "nemo_transducer",
        languages = listOf("ru"), source = com.antivocale.app.data.ExternalModelSource.LOCAL, sourceUrl = null,
        files = mapOf("encoder.int8.onnx" to com.antivocale.app.data.FilePin("00", verified = true)),
        sizeBytes = 1L, importedAt = 0L,
    )

    private fun providerWith(vararg records: com.antivocale.app.data.ExternalModelRecord): com.antivocale.app.data.ExternalModelRecordsProvider =
        object : com.antivocale.app.data.ExternalModelRecordsProvider {
            override val records = kotlinx.coroutines.flow.MutableStateFlow(records.toList())
        }

    @Test
    fun `external records derive descriptors with no share alias`() = runTest {
        val fake = FakePreferencesManager()
        val store = com.antivocale.app.data.ExternalModelStore(fake, dirExists = { true })
        store.add(externalRecord())
        val registry = BackendRegistry(store, providerWith(externalRecord()))

        val descriptor = registry.byBackendId("external:a1b2c3d4e5f6")
        assertNotNull(descriptor)
        assertEquals("", descriptor!!.shareAlias)
        assertEquals("GigaAM v3", descriptor.deriveDisplayName(mockk(), "/anywhere"))
    }

    @Test
    fun `provider with no records derives nothing`() = runTest {
        val fake = FakePreferencesManager()
        val store = com.antivocale.app.data.ExternalModelStore(fake, dirExists = { false })
        store.add(externalRecord())
        // Empty provider: the real provider filters invalid records out, so nothing derives.
        val registry = BackendRegistry(store, emptyRecordsProvider())
        assertNull(registry.byBackendId("external:a1b2c3d4e5f6"))
    }

    @Test
    fun `static nine plus N external backends coexist and stay unique`() = runTest {
        val fake = FakePreferencesManager()
        val store = com.antivocale.app.data.ExternalModelStore(fake, dirExists = { true })
        store.add(externalRecord("111111111111")); store.add(externalRecord("222222222222"))
        val registry = BackendRegistry(store, providerWith(externalRecord("111111111111"), externalRecord("222222222222")))
        val ids = registry.backends.map { it.backendId }
        assertEquals(expectedIds.size + 2, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(expectedIds, ids.take(expectedIds.size))  // static first, canonical order preserved
    }

    @Test
    fun `model-path accessors delegate to the store record`() = runTest {
        val fake = FakePreferencesManager()
        val store = com.antivocale.app.data.ExternalModelStore(fake, dirExists = { true })
        store.add(externalRecord())
        val registry = BackendRegistry(store, providerWith(externalRecord()))
        val descriptor = registry.byBackendId("external:a1b2c3d4e5f6")!!
        descriptor.saveModelPath(fake, "/new/dir")
        // Store records are keyed by identity, not a path preference: saving redirects the record's dir.
        assertEquals("/new/dir", store.records().first().dir)
    }
    @Test
    fun `punctuation flag is true for every backend`() {
        // 2026-09-06 correction: the e2e GigaAM variant punctuates natively
        // (verified on two 30s lecture windows), so no bundled or imported
        // family carries punctuatesOutput=false today. The field stays for
        // any future model that genuinely needs it.
        val ids = registry.backends.map { it.backendId }
        assertTrue("expected the static eight plus external records", ids.size >= 8)
        for (descriptor in registry.backends) {
            assertTrue("${descriptor.backendId} must be flagged punctuating",
                descriptor.punctuatesOutput)
        }
    }
    /**
     * TASK-552: the static shortcuts' wire literals, pinned from disk (the
     * same shape as the manifest-alias pin above): the Models extra must be
     * the SAME name MainActivity reads, and both entries must target
     * MainActivity explicitly (a drifted literal navigates nowhere,
     * silently).
     */
    @Test
    fun `static shortcuts pin the model-tab extra name and the MainActivity target`() {
        val xml = RepoFiles.resolve("src/main/res/xml/static_shortcuts.xml")
        val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val nodes = builder.parse(xml).getElementsByTagName("shortcut")
        val byId = (0 until nodes.length)
            .map { nodes.item(it) as org.w3c.dom.Element }
            .associateBy { it.getAttribute("android:shortcutId") }
        assertEquals(2, byId.size)

        val history = byId.getValue("history")
        val historyIntent = history.getElementsByTagName("intent").item(0) as org.w3c.dom.Element
        assertEquals("com.antivocale.app.MainActivity", historyIntent.getAttribute("android:targetClass"))

        val models = byId.getValue("models")
        val modelsIntent = models.getElementsByTagName("intent").item(0) as org.w3c.dom.Element
        assertEquals("com.antivocale.app.MainActivity", modelsIntent.getAttribute("android:targetClass"))
        val extra = models.getElementsByTagName("extra").item(0) as org.w3c.dom.Element
        assertEquals("navigate_to_model_tab", extra.getAttribute("android:name"))
    }
}

