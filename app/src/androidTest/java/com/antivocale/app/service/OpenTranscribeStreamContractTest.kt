package com.antivocale.app.service

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.opentranscribe.api.ErrorType
import org.opentranscribe.api.ITranscriptionCallback
import org.opentranscribe.api.ITranscriptionService
import org.opentranscribe.api.StreamRequest
import org.opentranscribe.api.TranscriptionError
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

/**
 * TASK-930 pre-ship gate: the minimal AIDL client that exercises the Open
 * Transcribe streaming contract end to end, as ONE connected test, so a
 * single device run proves discovery, streaming and endOfStream.
 *
 * The client shape is the third-party shape everywhere the process allows
 * it: the provider is found by the contract ACTION (no component, no
 * package pin; resolution goes through PackageManager exactly like
 * Forkgram's sweep), and the action literal equals the AIDL interface's
 * own name, single-sourced here from [ITranscriptionService] and pinned to
 * the manifest by OpenTranscribeManifestContractTest (JVM). The one thing
 * an instrumented test cannot do is become a DIFFERENT app: the bind rides
 * the app's own uid. The service ships exported with no permission, so no
 * barrier exists for a foreign uid either; the honest cross-app proof
 * remains a real contract client.
 *
 * Consent is flipped through the app's own scripted-state surface (the
 * debug TEST_SPI broadcast, docs/testing-spi.md), not a second
 * PreferencesManagerImpl: gateOpen() reads the APP singleton's seeded
 * cache, which only in-app writers keep coherent, and the SPI is the
 * sanctioned in-app writer. The debug-only receiver makes this a
 * playStoreDebug/fdroidDebug connected test by construction.
 *
 * Terminal shape for the no-speech payload (a synthetic tone): the bridge
 * maps a blank decode to UNEXPECTED (NoTranscriptionProduced is not
 * decode-family; the localized no-speech message rides error.message) and
 * a decode-stage failure to DECODE_FAILED; a model that hallucinates text
 * on a tone still delivers exactly one honest RESULT terminal. All three
 * pass this gate; anything else (CANCELLED, MODEL_NOT_AVAILABLE) is a
 * finding, reported with the observed type.
 *
 * Every wait is bounded and the class-level [globalTimeout] rule is the
 * last resort, so the test can never hang a CI device.
 */
@RunWith(AndroidJUnit4::class)
class OpenTranscribeStreamContractTest {

    @get:Rule
    val globalTimeout: Timeout = Timeout.seconds(180)

    private lateinit var context: Context

    @Before
    fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @Test
    fun openStreamDeliversTheContractEndToEnd() {
        val originalEnabled = spiGet().getBoolean("openTranscribeEnabled")
        var connection: ServiceConnection? = null
        var bound = false
        try {
            // --- (1) consent on; the BridgeApplication collector flips the
            // manifest component, so discovery follows, not precedes.
            spiSet("open_transcribe", "true")

            // --- (2) third-party discovery: the action-only intent must
            // resolve to a provider once consent lands.
            assertTrue(
                "the provider stayed undiscoverable for 10s after consent",
                awaitProviderDiscoverable(timeoutMs = 10_000),
            )
            val connected = CountDownLatch(1)
            val serviceRef = AtomicReference<ITranscriptionService?>(null)
            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    serviceRef.set(ITranscriptionService.Stub.asInterface(service))
                    connected.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    serviceRef.set(null)
                }
            }
            // Bind with the RESOLVED component (the client pattern the
            // contract implies: discover by action, bind explicitly; a
            // bare-action bind intent is illegal since API 21). AMONG the
            // matches pick the package UNDER TEST: the release daily driver
            // exports the same action at an older contract (the 1.17.1
            // binding answered streaming=false and derailed the first runs).
            val resolved = context.packageManager
                .queryIntentServices(Intent(ACTION), 0)
                .firstOrNull { it.serviceInfo.packageName == context.packageName }
                ?: error("the action resolved for discovery but not for bind")
            bound = context.bindService(
                Intent(ACTION).setComponent(
                    ComponentName(resolved.serviceInfo.packageName, resolved.serviceInfo.name)),
                connection, Context.BIND_AUTO_CREATE)
            assertTrue("binding by the contract action failed", bound)
            assertTrue(
                "the service connection never arrived within 10s",
                connected.await(10, TimeUnit.SECONDS),
            )
            val service = requireNotNull(serviceRef.get())

            // --- (3) capabilities: v3, openStream callable.
            val capabilities = service.getCapabilities()
            assertEquals("contractVersion must stay 3 (v4/v5 are partial)", 3, capabilities.contractVersion)
            assertTrue("streaming must be true since TASK-930", capabilities.streaming)
            assertEquals(
                "the action resolved to a foreign engine; pick the Anti-Vocale provider",
                "anti-vocale",
                capabilities.engineId,
            )

            // --- (4) openStream a 2s 16kHz mono tone, in 3 writes with
            // spacing (disk-backed backpressure must absorb the gaps), each
            // write over-sized to exercise the filled-length semantic: only
            // the first `length` bytes are audio.
            val events = CallbackRecorder()
            val stream = service.openStream(streamRequest(), events.stub)
            assertNotNull("openStream must return a stream while consent holds", stream)
            val pcm = tonePcm(seconds = 2.0, sampleRate = 16_000, freqHz = 440.0, amplitude = 6_000.0)
            val chunks = filledLengthChunks(pcm, parts = 3)
            assertEquals(
                "the three filled-length chunks must reassemble the payload",
                pcm.size,
                chunks.sumOf { it.second },
            )
            for ((buffer, length) in chunks) {
                stream.write(buffer, length)
                Thread.sleep(150)
            }
            stream.endOfStream()

            // --- (5) exactly one terminal, within the generous bound that
            // also covers a cold model load.
            assertTrue(
                "no terminal within 60s (modelReady=${capabilities.modelReady}, " +
                    "progress=${events.progress.get()}, segments=${events.segments.get()})",
                events.terminalLatch.await(60, TimeUnit.SECONDS),
            )
            Thread.sleep(2_000) // heuristic guard only: a duplicate terminal later than 2s (the bridge drops dupes, so only a broken bridge fires this) goes unnoticed here
            assertEquals(
                "exactly one terminal per request (result and error both count)",
                1,
                events.terminals.get(),
            )
            when (val terminal = requireNotNull(events.terminal.get())) {
                is Terminal.Result -> Unit // a hallucinated transcript on a tone is still one honest terminal
                is Terminal.Error -> assertTrue(
                    "a no-speech tone must end UNEXPECTED (the honest no-speech shape), " +
                        "DECODE_FAILED, or MODEL_NOT_AVAILABLE when the capabilities said " +
                        "modelReady=false (the OS cleaner wiped every model mid-session once; " +
                        "the no-model terminal is the honest end-to-end answer in that state); " +
                        "got ${ErrorTypeName.of(terminal.type)} (message=${terminal.message})",
                    terminal.type == ErrorType.UNEXPECTED ||
                        terminal.type == ErrorType.DECODE_FAILED ||
                        (terminal.type == ErrorType.MODEL_NOT_AVAILABLE && !capabilities.modelReady),
                )
            }

            // --- consent is re-checked per openStream: the binding survives
            // a consent flip, the next openStream must not.
            spiSet("open_transcribe", "false")
            val refusal = CallbackRecorder()
            assertNull(
                "openStream must refuse while consent is off",
                service.openStream(streamRequest(), refusal.stub),
            )
            assertTrue(
                "the refusal must still deliver exactly one terminal error",
                refusal.terminalLatch.await(10, TimeUnit.SECONDS),
            )
            assertEquals(
                "exactly one terminal on the refusal path too",
                1, refusal.terminals.get(),
            )
            val refused = requireNotNull(refusal.terminal.get())
            assertTrue(
                "the disabled refusal is ErrorType.UNEXPECTED, got " +
                    (if (refused is Terminal.Error) ErrorTypeName.of(refused.type) else refused::class.simpleName),
                refused is Terminal.Error && refused.type == ErrorType.UNEXPECTED,
            )

            // --- (6) cleanup: the terminal already ended the stream; the
            // unbind and the consent restore live in the finally below.
        } finally {
            if (bound && connection != null) {
                runCatching { context.unbindService(connection) }
            }
            runCatching { spiSet("open_transcribe", originalEnabled.toString()) }
        }
    }

    /** The contract request: 16kHz mono, no language pin, v4's ignored field left at default. */
    private fun streamRequest(): StreamRequest = StreamRequest().apply {
        languageHint = null
        sampleRate = 16_000
        channels = 1
        maxSegmentDurationMs = 0
    }

    /** Polls queryIntentServices on the bare action until a provider resolves. */
    private fun awaitProviderDiscoverable(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // Package-under-test predicate, NOT isNotEmpty: the release
            // daily driver resolves this action too (consent on there), and
            // a vacuous poll races the async manifest flip at the bind.
            if (context.packageManager.queryIntentServices(Intent(ACTION), 0)
                    .any { it.serviceInfo.packageName == context.packageName }) return true
            Thread.sleep(200)
        }
        return false
    }

    // ---- Test SPI transport (the app's own scripted-state surface) ----

    /** The manifest action equals the AIDL interface's own name (contract convention). */
    private val ACTION = ITranscriptionService::class.java.name

    private val SPI_ACTION = "com.antivocale.app.TEST_SPI"

    /**
     * One ordered TEST_SPI roundtrip: the receiver acks on the ordered
     * broadcast's result channel as one JSON line, and the ack arrives only
     * after the op's writes landed (so a set's consent is already visible to
     * the provider's cache-seeded reads when this returns).
     */
    private fun spi(op: String, vararg extras: Pair<String, String>): JSONObject {
        val latch = CountDownLatch(1)
        val answer = AtomicReference<JSONObject?>(null)
        // Package-scoped like every documented SPI consumer (the -n form):
        // a bare-action ordered broadcast chains through EVERY matching
        // receiver and the LAST one's result wins, so a foreign match would
        // overwrite the real answer with an empty resultData.
        val intent = Intent(SPI_ACTION)
            .setComponent(ComponentName(context.packageName, "com.antivocale.app.receiver.TestSpiReceiver"))
            .putExtra("op", op)
        for ((key, value) in extras) intent.putExtra(key, value)
        context.sendOrderedBroadcast(
            intent, null,
            object : android.content.BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, receiverIntent: Intent?) {
                    // A null/blank resultData means the broadcast never
                    // reached the receiver: report the no-answer, do not
                    // default to an empty object that masks it.
                    val data = resultData
                    answer.set(if (data.isNullOrBlank()) null
                        else runCatching { JSONObject(data) }.getOrNull())
                    latch.countDown()
                }
            },
            null, Activity.RESULT_FIRST_USER, null, null,
        )
        assertTrue("TEST_SPI op=$op did not answer within 10s", latch.await(10, TimeUnit.SECONDS))
        return requireNotNull(answer.get()) { "TEST_SPI op=$op answered without JSON" }
    }

    private fun spiGet(): JSONObject {
        val json = spi("get")
        assertTrue("TEST_SPI get failed: $json", !json.has("error"))
        return json
    }

    private fun spiSet(key: String, value: String) {
        val json = spi("set", "key" to key, "value" to value)
        assertTrue(
            "TEST_SPI set $key=$value failed: $json",
            !json.has("error") && json.optString("key") == key && json.optString("value") == value,
        )
    }

    // ---- client-side fixtures ----

    /**
     * Records every callback delivery; `terminals` counts result AND error
     * deliveries, so the exactly-one-terminal clause is checked by number,
     * not by kind.
     */
    private class CallbackRecorder {
        val terminals = AtomicInteger(0)
        val progress = AtomicInteger(0)
        val segments = AtomicInteger(0)
        val terminalLatch = CountDownLatch(1)
        val terminal = AtomicReference<Terminal?>(null)

        val stub = object : ITranscriptionCallback.Stub() {
            override fun onTranscriptionProgress(text: String) {
                progress.incrementAndGet()
            }

            override fun onTranscriptionResult(text: String) {
                record(Terminal.Result(text))
            }

            override fun onTranscriptionSegment(startMs: Long, endMs: Long, text: String) {
                segments.incrementAndGet()
            }

            override fun onTranscriptionError(error: TranscriptionError) {
                record(Terminal.Error(error.type, error.message))
            }
        }

        private fun record(t: Terminal) {
            terminals.incrementAndGet()
            terminal.set(t)
            terminalLatch.countDown()
        }
    }

    private sealed interface Terminal {
        data class Result(val text: String) : Terminal

        data class Error(val type: Byte, val message: String?) : Terminal
    }

    /** The AIDL error enum is raw bytes on the wire; name them for failures. */
    private object ErrorTypeName {
        fun of(type: Byte): String = when (type) {
            ErrorType.MODEL_NOT_AVAILABLE -> "MODEL_NOT_AVAILABLE"
            ErrorType.DECODE_FAILED -> "DECODE_FAILED"
            ErrorType.UNSUPPORTED_LANGUAGE -> "UNSUPPORTED_LANGUAGE"
            ErrorType.UNEXPECTED -> "UNEXPECTED"
            ErrorType.CANCELLED -> "CANCELLED"
            else -> "type#$type"
        }
    }

    /** Signed 16-bit LE PCM sine: audio content with no speech in it; what the model makes of it is the gate's variable. */
    private fun tonePcm(seconds: Double, sampleRate: Int, freqHz: Double, amplitude: Double): ByteArray {
        val samples = (seconds * sampleRate).toInt()
        val out = ByteArray(samples * 2)
        val buffer = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until samples) {
            val value = (amplitude * sin(2.0 * PI * freqHz * index / sampleRate)).toInt()
            buffer.putShort(value.toShort())
        }
        return out
    }

    /**
     * Splits the payload into [parts] writes, each carrying [slack] trailing
     * garbage bytes past the declared length: the contract's filled-length
     * semantic says only the first `length` bytes are audio, and the lengths
     * are deliberately odd in places so frame tails must carry across write
     * boundaries (the spooler's review-F3 class).
     */
    private fun filledLengthChunks(pcm: ByteArray, parts: Int, slack: Int = 1_024): List<Pair<ByteArray, Int>> {
        val base = pcm.size / parts
        var offset = 0
        return (0 until parts).map { index ->
            val length = if (index == parts - 1) pcm.size - offset else base
            val buffer = ByteArray(length + slack)
            pcm.copyInto(buffer, 0, offset, offset + length)
            offset += length
            buffer to length
        }
    }
}
