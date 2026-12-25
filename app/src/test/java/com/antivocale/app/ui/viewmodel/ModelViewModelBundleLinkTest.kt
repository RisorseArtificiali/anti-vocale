package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.RepoFiles
import com.antivocale.app.testing.await
import com.antivocale.app.testing.awaitTimeoutMessage
import android.app.Application
import android.content.Context
import android.net.Uri
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.DefaultExternalModelRecordsProvider
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.LinkedCatalogRef
import com.antivocale.app.data.ModelBundleCodec
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.transcription.staticRegistry
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * TASK-801 (GH #128): the catalog entity link, end to end through the real
 * bundle import. A bundle exported from a built-in entry and imported here
 * must link the resulting external record to that entry's card (presence
 * derived from the link, Use dispatching to the record) WITHOUT writing the
 * entry's saved model path (the TASK-797 alias that died in ModelLoadError).
 *
 * Construction follows ModelViewModelUseModelPersistenceTest (real bundled
 * catalog via a mocked AssetManager) but preferences ride the fake, which is
 * enough for the dispatch contract under test and keeps the suite fast.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ModelViewModelBundleLinkTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var store: ExternalModelStore
    // A field so chainState() can read the hop the catalog awaits wait on.
    private lateinit var recordsProvider: DefaultExternalModelRecordsProvider
    private lateinit var viewModel: ModelViewModel
    private lateinit var mockContext: Context
    private lateinit var importerRoot: File

    /** Served by the mocked ContentResolver for the next bundle import. */
    private var nextBundle: ByteArray = ByteArray(0)

    /** Served by the mocked AssetManager; per-test override re-pins the catalog. */
    private var nextCatalogJson: String = ""

    /** The fixture-bytes source the served gigaam pins are hashed from. */
    private lateinit var gigaamSourceDir: File

    private fun hashFile(f: File) = BundleImportTestSupport.hashFile(f)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakePrefs = FakePreferencesManager()
        store = ExternalModelStore(fakePrefs)
        // The production provider over the real store: the record-driven
        // refreshes this file pins ride the same hot seam the app uses.
        // Deliberately NOT registered with the teardown harness: the
        // provider's collectors observe the store; cancelling the scope at
        // teardown races the dir-missing records refresh and, on CI timing,
        // crashes pending jobs into the NEXT class's Main (the 783de4fa red
        // run). The scope is test-JVM-lifetime bounded either way.
        recordsProvider = DefaultExternalModelRecordsProvider(
            store = store,
            scope = CoroutineScope(SupervisorJob()),
        )
        importerRoot = Files.createTempDirectory("bundle-link-ext").toFile()
        val appFilesDir = Files.createTempDirectory("bundle-link-files").toFile()
        val appCacheDir = Files.createTempDirectory("bundle-link-cache").toFile()

        val realCatalogJson = RepoFiles.readText("src/main/assets/models_catalog.json")
        // The served catalog re-pins the gigaam files onto the fixture bytes
        // the import's identity guard links only byte-identical bundles, and
        // the real pins hash the real 326MB weights no test can ship. The
        // pin-mismatch test re-attaches the unpatched catalog instead.
        gigaamSourceDir = transducerSourceDir()
        val catalogJson = run {
            val catalog = org.json.JSONObject(realCatalogJson)
            val entry = catalog.getJSONArray("models")
                .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
                .first { it.optString("id") == "gigaam" }
            val pins = gigaamSourceDir.listFiles().associate { it.name to hashFile(it) }
            patchCatalogPins(catalog.toString(), pins)
        }
        nextCatalogJson = catalogJson
        val assetManager = mockk<android.content.res.AssetManager>(relaxed = true)
        every { assetManager.open(any()) } answers {
            ByteArrayInputStream(nextCatalogJson.toByteArray(Charsets.UTF_8))
        }
        val resolver = mockk<android.content.ContentResolver>(relaxed = true)
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(nextBundle) }
        mockContext = mockk<Context>(relaxed = true) {
            every { filesDir } returns appFilesDir
            every { cacheDir } returns appCacheDir
            every { assets } returns assetManager
            every { contentResolver } returns resolver
            every { getString(any()) } answers { "str:${args[0]}" }
            every { getString(any(), *anyVararg()) } answers {
                val formatArgs = (args.getOrNull(1) as? Array<*>)?.joinToString(",") ?: ""
                "str:${args[0]}:$formatArgs"
            }
        }
        every { mockContext.applicationContext } returns mockContext
        com.antivocale.app.data.catalog.BundledCatalog.attach(mockContext)

        val sharedDemoter = com.antivocale.app.transcription.SilentModelDemoter(fakePrefs)
        viewModel = register(ModelViewModel(
            preferencesManager = fakePrefs,
            activeModelRepository = ActiveModelRepository(fakePrefs, mockContext, staticRegistry(), FakeExternalRecordsProvider()),
            tokenManager = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            llmManager = mockk(relaxed = true),
            shareTargetManager = mockk(relaxed = true),
            shareShortcutManager = mockk(relaxed = true),
            ctx = mockContext,
            backendRegistry = com.antivocale.app.transcription.BackendRegistry(
                com.antivocale.app.data.ExternalModelStore(fakePrefs),
                object : com.antivocale.app.data.ExternalModelRecordsProvider { override val records = kotlinx.coroutines.flow.MutableStateFlow(emptyList<com.antivocale.app.data.ExternalModelRecord>()) }),
            externalModelStore = store,
            recordsProvider = recordsProvider,
            externalModelImporter = ExternalModelImporter(store = store, filesRoot = { importerRoot }),
            litertLmUrlImporter = mockk(relaxed = true),
            externalCatalogRepository = mockk(relaxed = true),
            applicationScope = applicationScope,
            silentModelDemoter = sharedDemoter,
            modelActivator = com.antivocale.app.transcription.ModelActivator(
                fakePrefs, sharedDemoter, store, staticRegistry()),
        ))
        // LAST: the registry helpers above seed the catalog singleton with
        // the REAL entries; re-seed with the patched ones so the identity
        // guard sees the fixture pins (BundledCatalog caches per process).
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.data.catalog.ModelCatalogJson.parseCatalog(catalogJson))
    }

    override fun afterTeardown() {
        // The patched seed must not leak into later classes sharing this
        // worker JVM (the catalog singleton caches per process).
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.transcription.bundledCatalogEntriesForTest())
    }

    /** Protobuf-framed metadata prop, as ExternalModelImporterTest's sourceDir builds. */
    private fun metadataProp(key: String, value: String): ByteArray =
        key.toByteArray() + byteArrayOf(0x12, value.length.toByte()) + value.toByteArray()

    /** The gigaam-shaped transducer source the importer's validation accepts. */
    private fun transducerSourceDir(): File {
        val dir = Files.createTempDirectory("bundle-src").toFile()
        File(dir, "encoder.int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 8 else 1 } + "vocab_size=1024 subsampling_factor=8 ".toByteArray() +
                metadataProp("model_type", "nemo_transducer"))
        File(dir, "decoder.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 2 })
        File(dir, "joiner.onnx").writeBytes(ByteArray(2048) { if (it == 0) 8 else 3 })
        File(dir, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        return dir
    }

    /**
     * TASK-1155: the v3-shaped fixture (pre-swap file names) so the pins arm
     * can be exercised against the real two-variant gigaam entry.
     */
    private fun gigaamV3SourceDir(withSupplement: Boolean = false): File {
        val dir = Files.createTempDirectory("bundle-src-v3").toFile()
        File(dir, "gigaam_v3_e2e_rnnt_encoder_int8.onnx").writeBytes(
            ByteArray(2048) { if (it == 0) 9 else 1 } + "vocab_size=1024 subsampling_factor=8 ".toByteArray() +
                metadataProp("model_type", "nemo_transducer"))
        File(dir, "gigaam_v3_e2e_rnnt_decoder.onnx").writeBytes(ByteArray(2048) { if (it == 0) 9 else 2 })
        File(dir, "gigaam_v3_e2e_rnnt_joint.onnx").writeBytes(ByteArray(2048) { if (it == 0) 9 else 3 })
        File(dir, "gigaam_v3_e2e_rnnt_tokens.txt").writeText((0..99).joinToString("\n") { "tok$it $it" })
        if (withSupplement) File(dir, "bpe.vocab").writeText("а 0\nб 1\nв 2\n")
        return dir
    }

    /** Re-pins every gigaam variant file or supplement whose name the source dir carries. */
    private fun patchCatalogPins(catalogJson: String, pins: Map<String, String>): String {
        val catalog = org.json.JSONObject(catalogJson)
        val entry = catalog.getJSONArray("models")
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
            .first { it.optString("id") == "gigaam" }
        entry.getJSONArray("variants").let { variants ->
            (0 until variants.length()).forEach { v ->
                listOf("files", "supplements").forEach { key ->
                    val files = variants.getJSONObject(v).optJSONArray(key) ?: return@forEach
                    (0 until files.length()).forEach { i ->
                        val file = files.optJSONObject(i)
                        val name = file?.optString("name") ?: files.optString(i)
                        pins[name]?.let { pin ->
                            if (file != null) file.put("sha256", pin)
                            else files.put(i, org.json.JSONObject().put("name", name).put("sha256", pin))
                        }
                    }
                }
            }
        }
        return catalog.toString()
    }

    /** A bundle zip of the transducer source, stamped with the given catalog identity. */
    private fun gigaamBundle(entryId: String?, variantDir: String?): ByteArray =
        bundleFrom(gigaamSourceDir, entryId, variantDir)

    private fun bundleFrom(dir: File, entryId: String?, variantDir: String?): ByteArray {
        val out = ByteArrayOutputStream()
        ModelBundleCodec.export(
            dir, out,
            ModelBundleCodec.BundleMetadata(
                displayName = "GigaAM v4", family = "TRANSDUCER", modelType = "nemo_transducer",
                languages = listOf("ru", "en"), streaming = false, options = emptyMap(),
                appVersion = "test", catalogEntryId = entryId, catalogVariantDir = variantDir))
        return out.toByteArray()
    }

    private fun importBundle(entryId: String?, variantDir: String?) {
        nextBundle = gigaamBundle(entryId, variantDir)
        viewModel.importExternalFromBundle(mockContext, Uri.parse("content://bundle/test"))
    }

    /** A whisper-family record linked to the whisper "small" variant card. */
    private fun linkedWhisperRecord(dir: File, id: String = "linked1") = ExternalModelRecord(
        id = id, displayName = "Whisper via bundle", dir = dir.absolutePath,
        family = ModelFamily.WHISPER, modelType = "whisper",
        languages = listOf("en"), source = ExternalModelSource.LOCAL, sourceUrl = null,
        files = emptyMap(), sizeBytes = 0L, importedAt = 0L,
        linkedCatalog = LinkedCatalogRef("whisper", "sherpa-onnx-whisper-small"),
    )

    /** The real download path's whisper "small" directory shape. */
    private fun whisperSmallDir(): File {
        val dir = File(SherpaModelManager.of("whisper").getModelStorageDir(mockContext), "sherpa-onnx-whisper-small")
        dir.mkdirs()
        listOf("small-encoder-attn.int8.onnx", "small-decoder-attn.int8.onnx", "small-tokens.txt")
            .forEach { File(dir, it).writeText("placeholder") }
        return dir
    }

    /** The raw record list from the preference, without suspension (poll predicates). */
    private fun storedRecords(): List<ExternalModelRecord> =
        BundleImportTestSupport.storedRecords(fakePrefs._externalModelsJson.value)

    /** TASK-1271 AC7: the observable state of every hop the catalog awaits
     *  poll (the delete test's chain: the store write -> the preference
     *  JSON -> the provider's snapshot -> the catalog sweep ->
     *  catalogStates), rendered for the await timeout message ONLY (the
     *  helper never evaluates this on the green path). Ids, booleans,
     *  counts and file NAMES only; never a dir's absolute path or the raw
     *  JSON, so the message is safe for public CI logs. CAVEAT when
     *  reading a red: the provider hop's FIRST emission runs on
     *  Dispatchers.Default, so under load it can lag the preference hop;
     *  a prefs-record + empty provider pair means "collector has not
     *  emitted yet", not "the write was lost" (a lost write shows as the
     *  preference itself missing the record). */
    private fun chainState(): String = buildString {
        val raw = fakePrefs._externalModelsJson.value
        append("prefs.externalModelsJson=")
        if (raw == null) {
            append("null")
        } else {
            val records = storedRecords()
            if (records.isEmpty()) {
                append("empty(${raw.length} chars)")
            } else {
                records.joinTo(this, prefix = "[", postfix = "]", separator = "; ") { describeRecord(it) }
            }
        }
        append('\n')
        append("provider.records=")
        recordsProvider.records.value.joinTo(this, prefix = "[", postfix = "]", separator = "; ") { describeRecord(it) }
        append('\n')
        append("catalogStates=")
        viewModel.catalogStates.value.entries
            .joinTo(this, separator = ", ") { (id, s) -> "$id=${s.downloadedVariants}" }
        append('\n')
        append("backend=").append(fakePrefs._transcriptionBackend.value)
    }

    /** One record as the timeout message may show it: identity, flags, the
     *  link, and the dir as its NAME plus an existence boolean. */
    private fun describeRecord(record: ExternalModelRecord): String {
        val dir = File(record.dir)
        return "id=${record.id} backend=${record.backendId} quarantined=${record.quarantined} " +
            "dir=${dir.name}(exists=${dir.exists()})" +
            (record.linkedCatalog?.let { " linked=${it.catalogEntryId}/${it.variantDir}" } ?: "")
    }

    /** TASK-1271 AC7: the class's one await shape; binding the renderer
     *  HERE means a future await cannot silently ship without the hop
     *  state. Deliberate opt-outs still call the raw [await]. */
    private suspend fun TestScope.awaitChain(
        what: String,
        budgetMs: Long = 30_000,
        predicate: suspend () -> Boolean,
    ) = await(what, budgetMs = budgetMs, state = ::chainState, predicate = predicate)

    private fun whisperSmallPresent(): Boolean =
        viewModel.catalogStates.value["whisper"]?.downloadedVariants?.contains("small") == true

    // ---- (a) the import pin ----

    @Test
    fun `a byte-identical bundle restores onto the built-in dir instead of linking`() = runTest {
        // TASK-924: the fixture pins match this device's patched catalog, so
        // the bundle no longer becomes a linked external twin (the #124
        // reopen complaint). It lands on the built-in dir and the card
        // derives presence from DISK. Post-924 no bundle import links a
        // record at all (a matching bundle restores; a mismatching one
        // fails the identity pass by definition); the guards below pin the
        // mismatches that still route through the external arm.
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.data.catalog.ModelCatalogJson.parseCatalog(nextCatalogJson))
        importBundle(entryId = "gigaam", variantDir = "gigaam-v4")
        val restored = File(
            SherpaModelManager.of("gigaam").getModelStorageDir(mockContext), "gigaam-v4")
        awaitChain("restored dir present") { restored.isDirectory }
        awaitChain("no record written") { storedRecords().isEmpty() }
        // The TASK-797 alias stays reverted: the restore never writes a
        // saved model path.
        assertEquals(null, fakePrefs._sherpaModelPath("gigaam").value)
        // The card flips to present through the disk-truth computation.
        // TASK-1150: post v4-slot-swap the restored variant's NAME is "v4"
        // (dirName gigaam-v4; "v3" is the legacy second variant on the
        // gigaam-v3 dir), so presence derives for "v4".
        awaitChain("gigaam card present via the restored dir") {
            viewModel.catalogStates.value["gigaam"]?.downloadedVariants?.contains("v4") == true
        }
    }

    // ---- (b) card derivation ----

    @Test
    fun `linked record marks the variant present, quarantined or dir-missing record does not`() = runTest {
        val dir = Files.createTempDirectory("linked-rec").toFile()
        val record = linkedWhisperRecord(dir)
        store.add(record)
        awaitChain("linked record marks whisper small present") { whisperSmallPresent() }

        // Quarantine (the load killed the process): the card must revert.
        store.update(record.copy(quarantined = true))
        awaitChain("quarantined record reverts the card") { !whisperSmallPresent() }

        // Un-quarantined: present again (the flow re-derives both ways).
        store.update(record.copy(quarantined = false))
        awaitChain("un-quarantined record restores the card") { whisperSmallPresent() }

        // Valid flags but a deleted dir: the store's loadability predicate
        // still excludes the record, so the card must stay reverted.
        store.update(record.copy(dir = "/nonexistent/model-dir"))
        awaitChain("dir-missing record reverts the card") { !whisperSmallPresent() }
    }

    @Test
    fun `deleting the linked record reverts the card with no per-site delete code`() = runTest {
        val dir = Files.createTempDirectory("linked-del").toFile()
        val record = linkedWhisperRecord(dir)
        store.add(record)
        awaitChain("linked record marks whisper small present") { whisperSmallPresent() }

        // deleteExternalModel knows nothing about links; the records flow
        // re-derives the catalog state (by construction, TASK-801).
        viewModel.deleteExternalModel(record)
        awaitChain("delete reverts the card") { !whisperSmallPresent() }
        awaitChain("record deleted") { storedRecords().isEmpty() }
    }

    /** TASK-1271 AC7: the delete test's chain, forced to expire, must show
     *  every hop's observable state in the failure itself (a lost write and
     *  a stuck thread read differently), without leaking any absolute path
     *  into logs a public CI run keeps. */
    @Test
    fun `a timeout failure carries every hop's observable state and no absolute path`() = runTest {
        val dir = Files.createTempDirectory("linked-diag").toFile()
        store.add(linkedWhisperRecord(dir))
        val message = awaitTimeoutMessage("a predicate that never holds", 60, ::chainState)
        assertTrue("the preference hop must carry the stored record: $message",
            message.contains("prefs.externalModelsJson=[id=linked1 backend=external:linked1"))
        assertTrue("the provider hop must be present: $message", message.contains("provider.records="))
        assertTrue("the catalog hop must be present: $message", message.contains("catalogStates="))
        assertTrue("the backend hop must be present: $message", message.contains("\nbackend="))
        assertTrue("the record's absolute dir must not leak: $message",
            !message.contains(dir.absolutePath))
    }

    // ---- (c) Use dispatch ----

    @Test
    fun `use on a linked-only variant activates the external record`() = runTest {
        val dir = Files.createTempDirectory("linked-use").toFile()
        val record = linkedWhisperRecord(dir)
        store.add(record)
        awaitChain("linked record marks whisper small present") { whisperSmallPresent() }

        viewModel.useModel("whisper", "small")
        awaitChain("backend switched to the linked record") {
            fakePrefs._transcriptionBackend.value == record.backendId
        }
        assertEquals(record.backendId, fakePrefs._transcriptionBackend.value)
        // The catalog ladder never ran: no saved path was written.
        assertEquals(null, fakePrefs._sherpaModelPath("whisper").value)
    }

    @Test
    fun `a disk copy keeps precedence over the linked record for use`() = runTest {
        val dir = whisperSmallDir()
        val record = linkedWhisperRecord(Files.createTempDirectory("linked-shadowed").toFile())
        store.add(record)
        awaitChain("linked record marks whisper small present") { whisperSmallPresent() }

        viewModel.useModel("whisper", "small")
        awaitChain("disk copy wins the catalog ladder") {
            fakePrefs._transcriptionBackend.value == "whisper"
        }
        assertEquals("whisper", fakePrefs._transcriptionBackend.value)
        assertEquals(dir.absolutePath, fakePrefs._sherpaModelPath("whisper").value)
    }

    // ---- (e) legacy manifests without variant identity ----

    @Test
    fun `legacy manifest without variant restores a single-variant entry`() = runTest {
        // TASK-924: the single variant resolves without a stamped dirName,
        // and the pins match, so the same-bytes bundle restores as builtin
        // (no record) instead of linking (the pre-924 assertion).
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.data.catalog.ModelCatalogJson.parseCatalog(nextCatalogJson))
        importBundle(entryId = "gigaam", variantDir = null)
        val restored = File(
            SherpaModelManager.of("gigaam").getModelStorageDir(mockContext), "gigaam-v4")
        awaitChain("restored dir present") { restored.isDirectory }
        awaitChain("no record written") { storedRecords().isEmpty() }
    }

    @Test
    fun `unstamped v3-pinned bundle restores the v3 builtin slot`() = runTest {
        // TASK-1155: the pins arm. A pre-swap v3 export carries no variantDir
        // and v3-shaped pins; on the two-variant entry it must resolve to v3
        // (not the v4 default) and restore as builtin, supplement included.
        val v3Source = gigaamV3SourceDir(withSupplement = true)
        nextCatalogJson = patchCatalogPins(
            RepoFiles.readText("src/main/assets/models_catalog.json"),
            v3Source.listFiles().associate { it.name to hashFile(it) })
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.data.catalog.ModelCatalogJson.parseCatalog(nextCatalogJson))
        nextBundle = bundleFrom(v3Source, "gigaam", null)
        viewModel.importExternalFromBundle(mockContext, Uri.parse("content://bundle/v3"))
        val restored = File(
            SherpaModelManager.of("gigaam").getModelStorageDir(mockContext), "gigaam-v3")
        awaitChain("restored dir present") { restored.isDirectory }
        awaitChain("no record written") { storedRecords().isEmpty() }
    }

    @Test
    fun `unstamped bundle whose pins match no variant imports plain without a link`() = runTest {
        // The ordering guard: bytes that are neither variant's pins must not
        // fall back to the default variant, or the card would vouch for
        // weights the catalog never named. The tokens file keeps a valid
        // shape (the plain-import arm still has to accept the bundle); only
        // the pin-relevant content differs.
        val stranger = transducerSourceDir()
        File(stranger, "tokens.txt").writeText((0..99).joinToString("\n") { "tok$it ${it + 1000}" })
        nextBundle = bundleFrom(stranger, "gigaam", null)
        viewModel.importExternalFromBundle(mockContext, Uri.parse("content://bundle/stranger"))
        awaitChain("bundle import registered") { storedRecords().isNotEmpty() }
        assertEquals(null, store.records().single().linkedCatalog)
    }

    @Test
    fun `legacy manifest without variant does not link a multi-variant entry`() = runTest {
        // Parakeet has two variants and the same modelType as the bundle; with
        // no variant identity there is nothing sound to link to.
        importBundle(entryId = "sherpa-onnx", variantDir = null)
        awaitChain("bundle import registered") { storedRecords().isNotEmpty() }
        assertEquals(null, store.records().single().linkedCatalog)
    }

    // ---- (g) guard rejections ----

    @Test
    fun `modelType mismatch imports plain without a link`() = runTest {
        // The manifest claims nemo_transducer; the named entry is whisper.
        importBundle(entryId = "whisper", variantDir = "sherpa-onnx-whisper-small")
        awaitChain("bundle import registered") { storedRecords().isNotEmpty() }
        assertEquals(null, store.records().single().linkedCatalog)
    }

    @Test
    fun `a bundle riding extra canonical-named files imports plain without a link`() = runTest {
        // Every catalog pin correct, plus one extra file under a canonical
        // import name: key-set equality must refuse the link, or the importer's
        // role matching could load the substitute while the card vouches for
        // the catalog bytes.
        val src = Files.createTempDirectory("bundle-extra").toFile()
        gigaamSourceDir.listFiles().forEach { it.copyTo(File(src, it.name)) }
        // A loadable substitute: the real encoder bytes under a canonical
        // name (garbage bytes would fail the importer's metadata gate before
        // the link decision, which is not what this test pins).
        // TASK-1150: post v4-slot-swap the live variant's catalog files ARE
        // the plain names (encoder.int8.onnx...), so the extra canonical
        // rider is the int8-less encoder.onnx (pre-swap the roles were
        // mirrored: encoder.int8.onnx rode over the gigaam_v4_* names).
        File(src, "encoder.onnx").writeBytes(
            File(gigaamSourceDir, "encoder.int8.onnx").readBytes())
        nextBundle = bundleFrom(src, "gigaam", "gigaam-v4")
        viewModel.importExternalFromBundle(mockContext, Uri.parse("content://bundle/extra"))
        awaitChain("bundle import registered") { storedRecords().isNotEmpty() }
        assertEquals(null, store.records().single().linkedCatalog)
    }

    @Test
    fun `a bundle whose pins differ from the catalog variant imports plain without a link`() = runTest {
        // The REAL catalog pins the real GigaAM weights; the fixture bytes
        // hash differently, so the identity guard must refuse the card.
        com.antivocale.app.data.catalog.BundledCatalog.seed(
            com.antivocale.app.transcription.bundledCatalogEntriesForTest())
        importBundle(entryId = "gigaam", variantDir = "gigaam-v4")
        awaitChain("bundle import registered") { storedRecords().isNotEmpty() }
        val record = store.records().single()
        assertEquals(null, record.linkedCatalog)
        assertEquals(null, fakePrefs._sherpaModelPath("gigaam").value)
    }

    @Test
    fun `unknown entry id imports plain without a link`() = runTest {
        importBundle(entryId = "no-such-entry", variantDir = "whatever")
        awaitChain("bundle import registered") { storedRecords().isNotEmpty() }
        assertEquals(null, store.records().single().linkedCatalog)
    }
}
