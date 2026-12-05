package com.antivocale.app.service

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * TASK-930: the openStream reception core, pure Kotlin (the
 * OpenTranscribeCapabilities pattern) so the CONTRACT.md "Live audio"
 * semantics are JVM-testable with no Binder in sight. The AIDL stub in
 * [OpenTranscribeProviderService] delegates here; this class owns the
 * byte-level contract.
 *
 * Reception policy (the buffered arm of TASK-930): writes append raw
 * 16-bit LE PCM into a disk-backed WAV spool, so the contract's
 * backpressure is disk I/O and the memory footprint stays at one write
 * buffer regardless of stream length. The WAV container is what lets the
 * finalized spool ride the SAME orchestrator pipeline as the files arm
 * (AudioPreprocessor decodes wav by design; remuxSupported lists it
 * first), rather than a second decode path for headerless PCM.
 *
 * Downmix: the contract names mono/0 default and says multi-channel input
 * is downmixed, so interleaved frames are averaged per frame at
 * reception. sampleRate 0 means 16000 and channels 0 means mono, both per
 * the contract's Data section.
 *
 * The bound: an unbounded stream would fill the target storage, so the
 * total PCM byte count is capped by the caller from the spooler's
 * MAX_SPOOL_SECONDS (a disk-derived bound of its own; the streaming decode
 * path itself refuses no duration, TASK-1122 increment 4). An
 * over-cap write throws IllegalStateException and the stream stays usable
 * (endOfStream and cancel still finalize/refuse as the contract requires);
 * the absorbed prefix survives for the finalize.
 */
class OpenTranscribePcmSpooler(
    private val target: File,
    sampleRateHz: Int,
    channelCount: Int,
) {
    val sampleRate: Int = if (sampleRateHz <= 0) DEFAULT_SAMPLE_RATE else sampleRateHz
    val channels: Int = if (channelCount <= 0) DEFAULT_CHANNELS else channelCount

    private var output: FileOutputStream? = null
    private var pcmBytes = 0L
    private var finalized = false

    /**
     * Bytes carried from a previous append that do not fill a whole
     * frame: a stereo frame split across two write() calls must survive
     * the boundary or every subsequent frame shifts (review F3).
     */
    private var tail: ByteArray? = null

    /**
     * Appends [length] bytes of signed 16-bit LE PCM. The contract's
     * filled-length semantic: only the first [length] bytes of [pcm] are
     * audio; a length past the array or negative is a client bug and
     * throws instead of corrupting the spool. Frame-boundary remainders
     * (an odd byte for mono, a partial frame for multi-channel) carry
     * into the next append; a remainder still pending at finalizeHeader
     * is dropped, because half a sample is not valid PCM.
     */
    fun append(pcm: ByteArray, length: Int) {
        check(length >= 0) { "negative write length" }
        check(length <= pcm.size) { "write length $length exceeds the buffer ${pcm.size}" }
        if (length == 0 && tail == null) return
        val stream = output ?: openStream()
        val carried = tail
        val buffer: ByteArray
        val usableLength: Int
        if (carried != null) {
            buffer = ByteArray(carried.size + length)
            carried.copyInto(buffer)
            pcm.copyInto(buffer, carried.size, 0, length)
            usableLength = buffer.size
            tail = null
        } else {
            buffer = pcm
            usableLength = length
        }
        val frameBytes = channels * 2
        val wholeBytes = usableLength - (usableLength % frameBytes)
        val remainder = usableLength - wholeBytes
        if (remainder > 0) {
            val carriedTail = ByteArray(remainder)
            buffer.copyInto(carriedTail, 0, wholeBytes, usableLength)
            tail = carriedTail
        }
        if (wholeBytes == 0) return
        val mono = if (channels == 1) buffer else downmix(buffer, wholeBytes)
        val bytesToWrite = if (mono === buffer) wholeBytes else mono.size
        stream.write(mono, 0, bytesToWrite)
        pcmBytes += bytesToWrite
    }

    /** True when [append] would push the stream past [maxPcmBytes]. */
    fun exceeds(maxPcmBytes: Long, incomingBytes: Int): Boolean =
        pcmBytes + incomingBytes > maxPcmBytes

    /**
     * Patches the RIFF/data sizes and closes. A true no-op after the
     * first call (review F6: the previous shape re-opened the stream and
     * stamped stale sizes); a stream with zero writes still produces a
     * valid (empty) WAV so the pipeline's decode failure is a
     * contract-meaningful DECODE_FAILED, not a missing file.
     */
    /** Renamed away from finalize(): a same-name method that does NOT
     *  override Object.finalize is a loaded JVM token even when only ever
     *  called explicitly. */
    fun finalizeHeader() {
        if (finalized) return
        finalized = true
        val stream = output ?: openStream()
        stream.fd.sync()
        stream.close()
        output = null
        RandomAccessFile(target, "rw").use { raf ->
            raf.seek(RIFF_SIZE_OFFSET)
            racWriteInt(raf, (36 + pcmBytes).toInt())
            raf.seek(DATA_SIZE_OFFSET)
            racWriteInt(raf, pcmBytes.toInt())
        }
    }

    private fun racWriteInt(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xFF)
        raf.write((value shr 8) and 0xFF)
        raf.write((value shr 16) and 0xFF)
        raf.write((value shr 24) and 0xFF)
    }

    private fun openStream(): FileOutputStream {
        val stream = FileOutputStream(target)
        stream.channel.truncate(0)
        stream.write(header())
        output = stream
        return stream
    }

    private fun header(): ByteArray {
        val byteRate = sampleRate * channels * 2
        return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((36 + pcmBytes).toInt()) // placeholder, patched at finalize
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM format tag
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * 2).toShort()) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.toInt()) // placeholder, patched at finalize
        }.array()
    }

    /** Averages each interleaved frame into one mono sample, LE preserved. */
    private fun downmix(pcm: ByteArray, length: Int): ByteArray {
        val frames = length / (channels * 2)
        val out = ByteArray(frames * 2)
        for (frame in 0 until frames) {
            var sum = 0
            for (ch in 0 until channels) {
                val idx = (frame * channels + ch) * 2
                sum += ((pcm[idx].toInt() and 0xFF) or (pcm[idx + 1].toInt() shl 8)).toShort().toInt()
            }
            val averaged = (sum / channels).toInt()
            out[frame * 2] = (averaged and 0xFF).toByte()
            out[frame * 2 + 1] = ((averaged shr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16000
        const val DEFAULT_CHANNELS = 1
        const val HEADER_BYTES = 44
        const val RIFF_SIZE_OFFSET = 4L
        const val DATA_SIZE_OFFSET = 40L

        /**
         * TASK-930's live-spool bound, DISK-derived (an unbounded stream
         * would fill the cache partition): 4h of PCM at the stream's
         * rate/channels. Deliberately its own constant: it shares the value
         * with AudioDurationPolicy's whole-file clamp today but neither
         * policy moves the other.
         */
        const val MAX_SPOOL_SECONDS = 4 * 3600L

        /** The documented bound: [MAX_SPOOL_SECONDS] of PCM at the stream's rate/channels. */
        fun maxPcmBytes(sampleRate: Int, channels: Int, maxSeconds: Long): Long =
            maxSeconds * sampleRate * channels * 2L
    }
}

/**
 * TASK-930: the openStream lifecycle state machine the provider service's
 * ITranscriptionStream stub delegates to. Exactly one finish signal
 * (endOfStream or cancel) ever reaches the awaiting job; writes after
 * endOfStream are silently not accepted (the contract's own wording),
 * writes after a cancel or a closed write gate (the dead-client rule)
 * throw IllegalStateException, and every spool mutation is lock-ordered so
 * concurrent binder threads cannot interleave appends.
 */
class OpenTranscribeStreamSession(
    target: File,
    sampleRateHz: Int,
    channelCount: Int,
    private val maxPcmBytes: Long,
    /** True while writes are accepted; the service feeds job liveness (the dead-client rule). */
    private val writeGate: () -> Boolean = { true },
) {
    val spooler = OpenTranscribePcmSpooler(target, sampleRateHz, channelCount)

    /** Injectable so the idle-timeout test is deterministic (the orchestrator's throttleClock precedent). */
    internal var clock: () -> Long = System::currentTimeMillis

    private val lock = Any()
    private var state = State.OPEN
    private val finishSignal = CompletableDeferred<Boolean>()

    /** The idle timer starts at construction, when the client received the stream. */
    private var lastActivityAt = clock()

    private enum class State { OPEN, ENDED, CANCELLED }

    /**
     * The contract's write: synchronous, backpressured (disk I/O here),
     * IllegalStateException over the bound with the stream left usable.
     * A write after endOfStream is not accepted, per the contract; after
     * a cancel or a dead gate it is refused loudly, because the pipeline
     * that would consume it is gone.
     */
    fun write(pcm: ByteArray, length: Int) {
        synchronized(lock) {
            when {
                state == State.ENDED -> return
                state == State.CANCELLED || !writeGate() ->
                    throw IllegalStateException("The stream is closed")
            }
            if (spooler.exceeds(maxPcmBytes, length)) {
                throw IllegalStateException(
                    "The stream exceeded its bound of $maxPcmBytes PCM bytes; " +
                        "the stream stays usable for endOfStream and cancel"
                )
            }
            lastActivityAt = clock()
            spooler.append(pcm, length)
        }
    }

    /**
     * Marks the stream ended and wakes the awaiting job exactly once
     * (true on this call, false on a repeat or after a cancel). The
     * header is finalized under the lock, so no write can land after it.
     */
    fun endOfStream(): Boolean {
        synchronized(lock) {
            if (state != State.OPEN) return false
            state = State.ENDED
            spooler.finalizeHeader()
            return finishSignal.complete(true)
        }
    }

    /**
     * Cancels reception and wakes the awaiting job; the spool is left
     * UNfinalized on purpose, the job's own teardown deletes it.
     */
    fun cancel(): Boolean {
        synchronized(lock) {
            if (state != State.OPEN) return false
            state = State.CANCELLED
            return finishSignal.complete(false)
        }
    }

    /**
     * Suspends until endOfStream or cancel: true when THIS await observed
     * an endOfStream, false on a cancel, null when the client went silent
     * for [idleTimeoutMs] without a single write or a finish (review F5:
     * the dead-client rule otherwise only fires on a failed delivery or a
     * refused write, so a client that binds and crashes before writing
     * would pin the foreground notification and liveJobs forever). The
     * timeout measures INACTIVITY, not total lifetime: every write resets
     * it, so a VAD-gated recorder that pauses between utterances stays
     * alive as long as bytes keep arriving. The service treats null as a
     * cancellation.
     */
    suspend fun awaitFinish(idleTimeoutMs: Long = Long.MAX_VALUE): Boolean? {
        while (true) {
            val remaining = synchronized(lock) { idleTimeoutMs - (clock() - lastActivityAt) }
            val finished = withTimeoutOrNull(remaining.coerceAtLeast(1)) { finishSignal.await() }
            if (finished != null) return finished
            // The timeout fired: a write may have landed while we were
            // parked, so the verdict is only silence when the state and
            // the activity stamp BOTH say nothing happened. A completed
            // state (write-then-silence cannot complete the signal without
            // ending) always loses this race to the re-loop.
            val silent = synchronized(lock) {
                state == State.OPEN && clock() - lastActivityAt >= idleTimeoutMs
            }
            if (silent) {
                synchronized(lock) {
                    if (state == State.OPEN && clock() - lastActivityAt >= idleTimeoutMs) {
                        state = State.CANCELLED
                    }
                }
                return null
            }
        }
    }
}
