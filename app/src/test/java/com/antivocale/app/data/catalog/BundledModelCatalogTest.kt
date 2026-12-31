package com.antivocale.app.data.catalog

import com.antivocale.app.testing.RepoFiles
import com.antivocale.app.R
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.Language
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fail-fast integrity guard for the bundled catalog asset
 * (`app/src/main/assets/models_catalog.json`): ids must equal the BACKEND_ID
 * constants, resource keys must resolve through [CatalogStringKeys], and the
 * data must stay faithful to the hand-written constants it replaces (sizes,
 * dirs, repos, flags, language sets). Reads the asset from disk; unit tests run
 * with the module directory as working directory (probed relative to it and to
 * the repo root, like StringResourceParityTest).
 */
class BundledModelCatalogTest {

    private fun asset(): File = RepoFiles.resolve("src/main/assets/models_catalog.json")

    private fun catalog(): List<CatalogEntry> =
        ModelCatalogJson.parseCatalog(asset().readText())

    @Test
    fun `catalog covers exactly the nine built-in backends with unique ids`() {
        val models = catalog()
        // TASK-853: five sherpa entries + the whistle engine entry + the
        // Cohere speech2text entry (TASK-1161; downloaded through the same
        // catalog channel) + the TinyASR engine entry (TASK-1409).
        assertEquals(9, models.size)
        assertEquals(BuiltInBackendIds.ALL.toSet(), models.map { it.id }.toSet())
    }

    @Test
    fun `every resource key in the catalog resolves via CatalogStringKeys`() {
        val keys = mutableSetOf<String>()
        fun add(d: CatalogDisplay?) {
            if (d is CatalogDisplay.Resource) keys.add(d.key)
        }
        for (m in catalog()) {
            add(m.display)
            add(m.description)
            m.noteKey?.let { keys.add(it) }
            for (v in m.variants) {
                add(v.title)
                add(v.description)
                v.badgeKey?.let { keys.add(it) }
            }
        }
        assertTrue("catalog should reference some resource keys", keys.isNotEmpty())
        // resolve() throws (fail-fast) on any unmapped key.
        keys.forEach { CatalogStringKeys.resolve(it) }
    }

    @Test
    fun `CatalogStringKeys resolves known keys and rejects unknowns`() {
        assertEquals(R.string.parakeet_name, CatalogStringKeys.resolve("parakeet_name"))
        assertTrue(runCatching { CatalogStringKeys.resolve("no_such_key") }.isFailure)
    }

    @Test
    fun `share aliases match the registry descriptors`() {
        val byId = catalog().associateBy { it.id }
        assertEquals("com.antivocale.app.ShareParakeet", byId.getValue("sherpa-onnx").shareAlias)
        assertEquals("com.antivocale.app.ShareWhisper", byId.getValue("whisper").shareAlias)
        assertEquals("com.antivocale.app.ShareQwen3", byId.getValue("qwen3-asr").shareAlias)
        assertEquals("com.antivocale.app.ShareNemotron", byId.getValue("nemotron-streaming").shareAlias)
        assertEquals("com.antivocale.app.ShareGigaam", byId.getValue("gigaam").shareAlias)
    }

    /**
     * TASK-1381's premise pin: loadWhistleBackend's auto-resolution drift is
     * variant-shaped through the ONE recognizer, and with a single variant
     * every current whistle heal is the same-variant case (the callback lane
     * marks nothing). A second whistle variant ACTIVATES the different-
     * variant stamp there, so adding one must be a conscious act, not a
     * catalog edit the transcription tests never notice.
     */
    @Test
    fun `whistle carries exactly one variant`() {
        val whistle = catalog().first { it.id == "whistle" }
        assertEquals(1, whistle.variants.size)
    }

    /**
     * TASK-1409 B1: the TinyASR pack entry. One variant per engine pack at
     * the pinned revision (38 of them), three gz files EVERY one pinned
     * (gz AND its uncompressed target: a damaged pack can load and decode
     * wrong text with no error), the url source pinned to a full commit
     * revision (never main), the default pack named in flags, and each
     * variant's languages exactly the codes the ENGINE declares for that
     * pack (the post-load agreement gate must hold for all of them).
     */
    @Test
    fun `tinyasr pins its gz files, their unpacked targets and an immutable revision`() {
        val tinyasr = catalog().first { it.id == BuiltInBackendIds.TINYASR }
        assertEquals(38, tinyasr.variants.size)
        assertEquals("en-es-it-pt", tinyasr.flags.defaultVariant)
        assertEquals("en-es-it-pt", tinyasr.variants.first().name)
        for (variant in tinyasr.variants) {
            assertEquals("${variant.name}: three gz files", 3, variant.files.size)
            assertTrue("${variant.name}: languages declared", variant.languages.isNotEmpty())
            for (f in variant.files) {
                assertEquals("${variant.name}/${f.name}: gz pinned", 64, f.sha256!!.length)
                val target = f.gunzip
                assertEquals("${variant.name}/${f.name}: unpacked target declared", true, target != null)
                assertEquals("${variant.name}/${f.name}: unpacked sha pinned", 64, target!!.sha256.length)
                assertTrue("${variant.name}/${f.name}: unpacked size pinned", target.sizeBytes > 0)
                assertTrue("${variant.name}/${f.name}: ends with gz", f.name.endsWith(".gz"))
            }
            assertEquals("${variant.name}: url source", "url", variant.source.kind)
            // The TASK-1318 immutability grammar: a full commit revision, so
            // the health check accepts the resolve/ URL.
            assertTrue("${variant.name}: revision pinned, never main",
                Regex("/resolve/[0-9a-f]{40}/").containsMatchIn(variant.source.template!!))
            assertTrue(variant.source.template!!.contains("TelegramMessenger/TinyASR"))
            assertEquals("tinyasr-${variant.name}", variant.dirName)
            assertTrue(variant.estimatedSizeMB > 0)
        }
    }

    /**
     * TASK-1409 B1 proof: engine-catalog language parity for EVERY variant.
     * The expected sets are the codes the engine itself declared when each
     * pack was loaded (tinyasr_bench langs, 2026-12-31, pinned revision);
     * the runtime post-load gate refuses any drift, this test refuses a
     * catalog edit that would make it refuse.
     */
    @Test
    fun `tinyasr variant languages equal the engine-declared sets for every pack`() {
        val engineDeclared = mapOf(
            "am" to listOf("am"),
            "ar" to listOf("ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA",
                "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR"),
            "be" to listOf("be"),
            "bg-sr-hr-bs-sl-mk" to listOf("bg", "sr", "sr_latn", "hr", "bs", "sl", "mk"),
            "bn" to listOf("bn"),
            "el" to listOf("el"),
            "en-es-it-pt" to listOf("en", "es", "it", "pt"),
            "en-fa" to listOf("en", "fa"),
            "en-km" to listOf("en", "km"),
            "en-ru-uk" to listOf("en", "ru", "uk"),
            "fa" to listOf("fa"),
            "fr-de" to listOf("fr", "de"),
            "gu-bn-pa-si-or-as" to listOf("gu", "bn", "pa", "si", "or", "as"),
            "he" to listOf("he"),
            "hi-mr-ur" to listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur"),
            "hu-fi-et" to listOf("hu", "fi", "et"),
            "id-ms" to listOf("id", "ms"),
            "ja" to listOf("ja", "ja-Hira", "ja-Kana"),
            "ka-hy" to listOf("ka", "hy"),
            "kk-ky" to listOf("kk", "ky"),
            "ko" to listOf("ko"),
            "ku" to listOf("ku-Kurmanji", "ku-Sorani"),
            "lt-lv" to listOf("lt", "lv"),
            "mn" to listOf("mn"),
            "my" to listOf("my"),
            "nl-sv-no-da-is-af" to listOf("nl", "sv", "no-Bokmål", "no-Nynorsk", "da", "is", "af"),
            "pl-cs-sk" to listOf("pl", "cs", "sk"),
            "ro-sq" to listOf("ro", "sq"),
            "ta-te-kn-ml" to listOf("ta", "te", "kn", "ml"),
            "tg" to listOf("tg"),
            "th-lo" to listOf("th", "lo"),
            "tk" to listOf("tk"),
            "tr-az" to listOf("tr", "az"),
            "tt-ba" to listOf("tt", "ba"),
            "uz" to listOf("en", "uz-Latn", "uz-Latin-Russian", "uz-Cyrl"),
            "vi" to listOf("vi"),
            "yue" to listOf("yue"),
            "zh" to listOf("zh-Hans", "zh-Hant"),
        )
        val tinyasr = catalog().first { it.id == BuiltInBackendIds.TINYASR }
        assertEquals(engineDeclared.keys, tinyasr.variants.map { it.name }.toSet())
        for (variant in tinyasr.variants) {
            assertEquals(
                "${variant.name}: engine languages",
                engineDeclared.getValue(variant.name).map { it.lowercase() }.toSet(),
                variant.languages.map { it.lowercase() }.toSet())
        }
        // The shared files (VAD, lid) carry the SAME pins in every variant
        // (the duplication choice): drift between copies would silently
        // make one variant's VAD or lid untrustworthy. The PACK file's own
        // name differs by design.
        fun sharedPins(v: com.antivocale.app.data.catalog.CatalogVariant) =
            v.files.filter { !it.name.endsWith(".tzf.gz") }.map { it.name to it.sha256 }
        val defaultShared = sharedPins(tinyasr.defaultVariant)
        for (variant in tinyasr.variants) {
            assertEquals(
                "${variant.name}: shared-file pins match the default pack",
                defaultShared, sharedPins(variant))
            assertEquals(
                "${variant.name}: exactly one pack file",
                1, variant.files.count { it.name.endsWith(".tzf.gz") })
        }
    }

    @Test
    fun `flags capture the formalized per-model workarounds`() {
        val byId = catalog().associateBy { it.id }

        val parakeet = byId.getValue("sherpa-onnx")
        // TASK-717 reopen (maintainer decision 2026-09-30): the DEVICE matrix
        // through the upgraded kernel put stock-int8 at 4.48% WER vs
        // smoothquant 6.28%, so the default flips. WARNING carried by this
        // pin: tailPadSeconds is ENTRY-LEVEL and the old A/B said the pad
        // COSTS 2.5pp on stock (desktop numbers, measured before the
        // input-chain fix; the device A/B of pad-on-stock is the open
        // follow-up, and a per-variant pad needs flags plumbing).
        assertEquals("stock-int8", parakeet.flags.defaultVariant)
        assertEquals(1.0, parakeet.flags.tailPadSeconds, 0.0)
        assertEquals(listOf("vocab_size", "subsampling_factor", "model_type"), parakeet.flags.metaKeys)
        assertEquals("parakeet-tdt-0.6b-v3-int8", parakeet.defaultVariant.dirName)
        assertEquals(640L, parakeet.defaultVariant.estimatedSizeMB)
        // TASK-406: 380s single-pass peaked at 5.2GiB and 120s chunks still peaked at
        // 2.8GiB across sequential decodes; 60s chunks measured 1.8GiB end-to-end.
        // TranscriptionMemoryPolicy additionally tightens per device below this.
        assertEquals(60, parakeet.flags.chunkDurationSeconds)
        // No declared per-pass cap (ModelInfoProvider's pre-catalog null).
        assertEquals(0, parakeet.flags.maxAudioDurationSeconds)

        val qwen3 = byId.getValue("qwen3-asr")
        assertTrue(qwen3.flags.ensureParentDirs)
        assertTrue(qwen3.variants.single().files.any { it.name.startsWith("tokenizer/") })
        assertEquals(1.0, qwen3.flags.blankPenalty, 0.0)
        assertEquals(2048, qwen3.flags.maxNewTokens)
        // TASK-795: the decode budget covering one 30s chunk (~390 audio
        // tokens at 13/s + prompt + the 2048 generation budget) with 2x
        // headroom; the KV transient scales with it, so 1024 over 2048
        // halves the per-decode cache at no coverage loss for 30s chunks.
        assertEquals(1024, qwen3.flags.maxTotalLen)
        assertEquals(30, qwen3.flags.chunkDurationSeconds)
        assertEquals(30, qwen3.flags.maxAudioDurationSeconds)
        assertEquals("sherpa-onnx-qwen3-asr-0.6b-int4", qwen3.defaultVariant.dirName)
        assertEquals(606L, qwen3.defaultVariant.estimatedSizeMB)

        val nemotron = byId.getValue("nemotron-streaming")
        assertTrue(nemotron.isStreaming)
        assertEquals("", nemotron.modelType)
        assertTrue(nemotron.flags.languageOption)
        assertEquals(1.5, nemotron.flags.tailPadSeconds, 0.0)
        assertEquals(0, nemotron.flags.maxAudioDurationSeconds)
        assertEquals("nemotron-3.5-asr-streaming-0.6b-1120ms-int8", nemotron.defaultVariant.dirName)
        assertEquals(640L, nemotron.defaultVariant.estimatedSizeMB)

        val gigaam = byId.getValue("gigaam")
        assertEquals(1.0, gigaam.flags.tailPadSeconds, 0.0)
        // 200s is the MODEL's own rotary-table limit (5000 positions / 25 per
        // second), not our chunk size; the display fact must state the model
        // capability (research 2026-09-03). The chunk cap: TASK-448 measured
        // quality degrading from ~60s and collapsing by ~90s per pass (macro WER 65% at 180s vs 10.7%
        // at 25s, six Russian lectures); 30s is indistinguishable from Sber's
        // own 25s training max on the same data (research 2026-09-05).
        assertEquals(200, gigaam.flags.maxAudioDurationSeconds)
        assertEquals(listOf("vocab_size", "subsampling_factor", "model_type"), gigaam.flags.metaKeys)
        assertEquals("Altushkins/GigaAM-v4-onnx/gigaam-v4-rnnt", gigaam.defaultVariant.source.repo)
        assertEquals("gigaam-v4", gigaam.defaultVariant.dirName)
        // 30s chunks + the 1s tail pad: quality-bounded, not crash-bounded
        // (TASK-448). Sber trains on 25s utterances; 30s is the measured-safe
        // ceiling and matches the Whisper/Qwen3 chunk size.
        assertEquals(30, gigaam.flags.chunkDurationSeconds)
        // F5 range guard: the chunk cap MUST stay strictly below the native
        // rotary-table limit (GH #76 class). Same invariant style as Parakeet's
        // 30..390 guard in ParakeetCatalogChunkingTest.
        assertTrue("gigaam chunk cap ${gigaam.flags.chunkDurationSeconds}s must stay below the 200s native rotary limit",
            gigaam.flags.chunkDurationSeconds < gigaam.flags.maxAudioDurationSeconds)
        assertEquals(248L, gigaam.defaultVariant.estimatedSizeMB)
        assertTrue("gigaam files must keep their SHA-256 pins", gigaam.defaultVariant.files.all { it.sha256 != null })
        // TASK-1155: the v3 compat variant stays SECOND (never the default) so
        // the 1.18.1 slot swap cannot strand a v3 install: dirName-keyed
        // validation resolves the stale saved path to this variant and no
        // heal fires. Pins must stay byte-identical to the pre-swap catalog
        // (9252b0ff^), or an existing v3 directory would fail validation.
        val v3 = gigaam.variant("v3") ?: error("gigaam must keep the v3 compat variant")
        assertEquals("gigaam-v3", v3.dirName)
        assertEquals(326L, v3.estimatedSizeMB)
        assertEquals("pantinor/gigaam-v3", v3.source.repo)
        assertEquals(listOf("ru"), gigaam.languagesFor(v3))
        assertTrue("gigaam v3 files must keep their SHA-256 pins", v3.files.all { it.sha256 != null })
        assertEquals("v4 stays the default and v3 stays non-default",
            listOf("v4", "v3"), gigaam.variants.map { it.name })
    }

    @Test
    fun `the gemma-4 variants carry the TASK-1222 predecessor pins in history`() {
        // TASK-1226 slice 1: the real two-revision fixture. The 1.19.2 re-pin
        // (32f66eaa) would have failed every install made on the pre-repin
        // bytes at the llm load gate; the history rows keep those installs
        // loading. Byte sizes stay absent (the old bundles are gone upstream;
        // only the shas ever shipped).
        val llm = catalog().first { it.id == "llm" }
        val e2b = llm.variant("gemma-4-e2b") ?: error("gemma-4-e2b variant missing")
        val e4b = llm.variant("gemma-4-e4b") ?: error("gemma-4-e4b variant missing")
        assertEquals(
            listOf(CatalogPin("gemma-4-E2B-it.litertlm",
                "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c", null)),
            e2b.files.single().pinHistory)
        assertEquals(
            listOf(CatalogPin("gemma-4-E4B-it.litertlm",
                "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0", null)),
            e4b.files.single().pinHistory)
        // The current pins stay the re-pinned bytes (the offered revision).
        assertEquals("3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
            e2b.files.single().sha256)
        assertEquals("5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d",
            e4b.files.single().sha256)
    }

    @Test
    fun `whisper variants carry their exact files and sizes`() {
        val whisper = catalog().first { it.id == "whisper" }
        assertEquals("small", whisper.flags.defaultVariant)
        assertTrue(whisper.flags.skipMetadataCheck)
        assertEquals(1000, whisper.flags.whisperTailPaddings)
        // TASK-718: 29, safely under sherpa's whisper decode cap (2950
        // frames = 29.5s; a 30s window silently drops its final ~0.48s).
        assertEquals(29, whisper.flags.chunkDurationSeconds)
        assertEquals(30, whisper.flags.maxAudioDurationSeconds)
        val byName = whisper.variants.associateBy { it.name }
        assertEquals("sherpa-onnx-whisper-small", byName.getValue("small").dirName)
        assertEquals(378L, byName.getValue("small").estimatedSizeMB)
        assertEquals(
            listOf("small-encoder-attn.int8.onnx", "small-decoder-attn.int8.onnx", "small-tokens.txt"),
            byName.getValue("small").files.map { it.name },
        )
        assertEquals(1037L, byName.getValue("turbo").estimatedSizeMB)
        assertEquals(949L, byName.getValue("medium").estimatedSizeMB)
        assertEquals(984L, byName.getValue("distil-large-v3-it").estimatedSizeMB)
        assertEquals("pantinor/sherpa-onnx-whisper-small", byName.getValue("small").source.repo)
    }

    @Test
    fun `language sets match the curated Language constants`() {
        val byId = catalog().associateBy { it.id }
        assertEquals(Language.PARAKEET, byId.getValue("sherpa-onnx").languages.toSet())
        assertEquals(Language.GIGAAM, byId.getValue("gigaam").languages.toSet())
        assertEquals(Language.NEMOTRON, byId.getValue("nemotron-streaming").languages.toSet())
        assertEquals(Language.QWEN3_ASR, byId.getValue("qwen3-asr").languages.toSet())
        assertEquals(Language.WHISPER_MULTILINGUAL, byId.getValue("whisper").variant("small")!!.languages.toSet())
        assertEquals(Language.WHISPER_DISTIL_IT, byId.getValue("whisper").variant("distil-large-v3-it")!!.languages.toSet())
    }

    @Test
    fun `every variant is well-formed and resolvable`() {
        for (m in catalog()) {
            // The SAME set the parser accepts (a mirror here drifted once:
            // the parser widened for litertlm and this pin kept two values).
            assertTrue("${m.id}: runtime", m.runtime in ModelCatalogJson.KNOWN_RUNTIMES)
            // TASK-853: whistle runs its OWN engine (not sherpa), so it
            // carries no sherpa modelType; the pin allows exactly that id.
            // whistle (own engine), llm (the litertlm lane), and the Cohere
            // speech2text exec lane (TASK-1161) carry no sherpa modelType.
            assertTrue("${m.id}: modelType required",
                m.modelType.isNotBlank() || m.isStreaming ||
                    m.id == BuiltInBackendIds.WHISTLE ||
                    m.id == BuiltInBackendIds.TINYASR ||
                    m.id == BuiltInBackendIds.COHERE_TRANSCRIBE ||
                    m.id == com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID)
            assertTrue("${m.id}: variants", m.variants.isNotEmpty())
            for (v in m.variants) {
                assertTrue("${m.id}/${v.name}: dirName", v.dirName.isNotBlank())
                assertTrue("${m.id}/${v.name}: size", v.estimatedSizeMB > 0)
                assertTrue("${m.id}/${v.name}: files", v.files.isNotEmpty())
                assertTrue("${m.id}/${v.name}: source kind", v.source.kind == "huggingface" || v.source.kind == "url")
                if (v.source.kind == "huggingface") {
                    assertTrue("${m.id}/${v.name}: repo", !v.source.repo.isNullOrBlank())
                }
                v.files.forEach { f ->
                    if (f.sha256 != null) {
                        assertEquals("${m.id}/${v.name}/${f.name}: 64-hex sha", 64, f.sha256.length)
                    }
                }
            }
        }
    }
}