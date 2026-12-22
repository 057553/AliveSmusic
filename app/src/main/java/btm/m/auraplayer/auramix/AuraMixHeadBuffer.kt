package btm.m.auraplayer.auramix

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Fixed-capacity PCM16 (little-endian) frame store holding the head of the next track captured
 * by [AuraMixHeadSource]. Only one producer (the head decode thread, [append]) and
 * one consumer (the main playback thread's AuraAudioProcessor, [rawSample]) exist.
 *
 * Lock-free: the producer fills the backing array first and then publishes the frame count with
 * a release store; the consumer only reads frames below the count it observes (volatile acquire
 * read), so it can never observe a partially written frame.
 */
class AuraMixHeadBuffer(
    val sampleRate: Int,
    val channels: Int,
    val capacityFrames: Int,
) {
    private val pcm = ShortArray(capacityFrames * channels.coerceAtLeast(1))
    private val written = AtomicInteger(0)

    /** No more frames will ever be written (decoder reached EOS). */
    @Volatile var closed: Boolean = false
        private set

    /** Decoding failed or produced too little audio; the buffer must not be used for mixing. */
    @Volatile var failed: Boolean = false
        private set

    @Volatile var failure: String? = null
        private set

    val frames: Int get() = written.get()

    /** Playback position expressed as if every stored frame had already been rendered. */
    val positionUs: Long
        get() = frames.toLong() * 1_000_000L / sampleRate.coerceAtLeast(1)

    /**
     * Producer only. Copies whole frames from [source] (PCM16 LE, [channels] interleaved).
     * Returns true when every frame in [source] was stored; false leaves the remaining frames
     * in [source] so the sink can retry later (backpressure, no unbounded buffering).
     */
    fun append(source: ByteBuffer): Boolean {
        if (failed || closed) {
            source.position(source.limit())
            return true
        }
        val frameBytes = channels * 2
        val available = source.remaining() / frameBytes
        if (available <= 0) {
            source.position(source.limit())
            return true
        }
        val start = written.get()
        val space = capacityFrames - start
        val count = min(available, space)
        if (count > 0) {
            val previousOrder = source.order()
            source.order(ByteOrder.LITTLE_ENDIAN)
            var idx = start * channels
            for (f in 0 until count) {
                for (c in 0 until channels) pcm[idx++] = source.short
            }
            source.order(previousOrder)
            written.set(start + count)
        }
        return count == available
    }

    /**
     * Consumer only: caller must have checked `frameIndex < frames`. Returns the sample scaled
     * to [-1, 1). No bounds check or volatile read, so the audio loop stays cheap.
     */
    fun rawSample(frameIndex: Int, channel: Int): Double =
        pcm[frameIndex * channels + channel] * INV_FULL_SCALE

    fun markClosed() {
        closed = true
    }

    fun markFailed(reason: String) {
        if (failed) return
        failure = reason
        failed = true
    }

    private companion object {
        const val INV_FULL_SCALE = 1.0 / 32768.0
    }
}