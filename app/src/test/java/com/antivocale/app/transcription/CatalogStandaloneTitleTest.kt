package com.antivocale.app.transcription

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.R
import com.antivocale.app.data.catalog.BundledCatalog
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1225: the ONE standalone variant title resolver. A cohere variant
 * title is a bare LANGUAGE name that names nothing on a standalone surface,
 * so that arm composes the entry title with it (the exact TASK-1224
 * "In use:" form); every other entry must resolve EXACTLY as the plain
 * [variantTitle] it replaced, which is the pre-1225 rendering of every
 * adopted surface (benchmark dialog, download notifications, Models
 * snackbars, transfer-bundle metadata, the SPI mirrors).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CatalogStandaloneTitleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BundledCatalog.attach(context)
    }

    @Test
    fun `a cohere variant composes the entry title around the bare language name`() {
        // The premise: the variant title alone is the bare language name.
        assertEquals(
            context.getString(R.string.cohere_transcribe_nano_it_title),
            context.variantTitle(
                CatalogVariantUi.of(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it")))
        // The standalone form: entry title + " (" + variant title + ")".
        assertEquals(
            context.getString(R.string.cohere_transcribe_name) +
                " (" + context.getString(R.string.cohere_transcribe_nano_it_title) + ")",
            context.standaloneVariantTitle(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it"))
    }

    @Test
    fun `the cohere null-variant default composes the same way`() {
        // The ExtractionService notification shape: a null variant falls
        // back to the entry's default variant (nano-en) before composing.
        assertEquals(
            context.getString(R.string.cohere_transcribe_name) +
                " (" + context.getString(R.string.cohere_transcribe_nano_en_title) + ")",
            context.standaloneVariantTitle(BuiltInBackendIds.COHERE_TRANSCRIBE, null))
    }

    @Test
    fun `non-cohere entries resolve exactly as the plain variant title`() {
        // The pre-1225 rendering, pinned: parakeet's plain title, whistle's
        // size-slotted title, qwen3's own variant title, and the null
        // default arm, byte for byte the old variantTitle derivation.
        for ((entryId, variantName) in listOf(
            "sherpa-onnx" to "stock-int8",
            "sherpa-onnx" to "smoothquant",
            "whistle" to "v1",
            "qwen3-asr" to "0.6b-int4",
        )) {
            // The premise first: a fixture drift that silently falls back
            // to the default variant would compare it against itself.
            assertEquals(variantName, CatalogVariantUi.of(entryId, variantName).variantName)
            assertEquals(
                context.variantTitle(CatalogVariantUi.of(entryId, variantName)),
                context.standaloneVariantTitle(entryId, variantName))
        }
        assertEquals(
            context.variantTitle(CatalogVariantUi.of("sherpa-onnx", null)),
            context.standaloneVariantTitle("sherpa-onnx", null))
    }
}
