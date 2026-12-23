package btm.m.auraplayer.auramix

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v101: offline WSOLA time-alignment for the next track's no-vocal intro.
 *
 * When B is 1.2%–6% faster than A, B's bridge intro is stretched slightly so its beat period
 * matches A. The source span is anchored to END exactly at the bridge's B end point (the
 * pre-vocal join), so the arranged tail still hands over sample-continuously to the raw B
 * timeline that the muted helper player continues from. Only the B *stem* is stretched; the
 * raw B buffer and the final hand-over tail remain untouched.
 *
 * Scope is intentionally narrow: no real-time stretching on the audio thread, no stretching of
 * vocals or full tracks, and no stretch when the tempo difference is outside 1.2%–6% (those pairs
 * keep the v99/v100 beat-grid arrangement). Runs once per transition on Dispatchers.Default.
 *
 * Performance: this is the only O(n) signal-processing pass besides the composer itself. It uses a
 * pre-flattened mono buffer, coarse candidate/tap strides (4 / 8 samples) and float accumulation so
 * a 20 s stereo 48 kHz bridge stays a few hundred milliseconds and a few MB of heap instead of
 * blocking the device or triggering GC pauses near the transition.
 */
internal object WsolaTempoAligner {
    private const val MIN_SCALE = 1.012
    private const val MAX_SCALE = 1.060
    private const val SEARCH_WINDOW_MS = 6.0
    private const val SEARCH_STEP = 4
    private const val CORR_STEP = 8

    data class Result(
        val buffer: AuraMixHeadBuffer,
        val scale: Double,
        val inputFrames: Int,
        val searchedLagMs: Double,
    )

    /** True when a B-faster tempo pair is eligible for the v101 offline intro alignment. */
    fun eligibleScale(aBeatMs: Double, bBeatMs: Double): Double {
        if (aBeatMs !in 240.0..1_200.0 || bBeatMs !in 240.0..1_200.0) return 0.0
        val s = aBeatMs / bBeatMs
        return if (s in MIN_SCALE..MAX_SCALE) s else 0.0
    }

    /**
     * Stretches `source[srcOffset until srcOffset + spanFrames]` (the B bridge timeline) by
     * [scale] into exactly [spanFrames] output frames, anchored at the END of the span.
     */
    fun alignToEnd(
        source: AuraMixHeadBuffer,
        srcOffset: Int,
        spanFrames: Int,
        scale: Double,
        sampleRate: Int,
        channels: Int,
    ): Result? {
        if (scale !in MIN_SCALE..MAX_SCALE) return null
        if (sampleRate <= 0 || channels <= 0) return null
        if (spanFrames < sampleRate / 2) return null // < 500 ms: not worth aligning
        if (srcOffset < 0 || srcOffset + spanFrames > source.frames) return null
        val inputFrames = (spanFrames / scale).roundToInt()
        if (inputFrames < sampleRate / 2 || inputFrames >= spanFrames) return null
        val inStart = spanFrames - inputFrames // anchored at span end
        val inEnd = spanFrames
        val frame = frameSize(sampleRate)
        if (inputFrames < frame * 2) return null
        val hop = frame / 2
        val search = (sampleRate * SEARCH_WINDOW_MS / 1000.0).roundToInt().coerceAtLeast(8)
        // Pre-flatten the span once; correlation then reads a contiguous FloatArray.
        val mono = FloatArray(spanFrames)
        for (i in 0 until spanFrames) {
            if (channels == 1) {
                mono[i] = source.rawSample(srcOffset + i, 0).toFloat()
            } else {
                var sum = 0.0
                for (c in 0 until channels) sum += source.rawSample(srcOffset + i, c)
                mono[i] = (sum / channels).toFloat()
            }
        }
        val out = FloatArray(spanFrames * channels)
        val wSum = FloatArray(spanFrames)
        val window = FloatArray(frame) { n ->
            (0.5 - 0.5 * cos(2.0 * PI * n / frame)).toFloat()
        }
        val maxPos = inEnd - frame
        val ratio = inputFrames.toDouble() / spanFrames.toDouble()
        var prevPos = -1
        var lagSum = 0.0
        var lagCount = 0
        var outPos = 0
        while (outPos < spanFrames) {
            val ideal = (inStart + (outPos * ratio).roundToInt()).coerceIn(inStart, maxPos)
            var bestPos = ideal
            if (prevPos >= 0) {
                val natural = prevPos + hop
                if (natural + hop <= inEnd) {
                    var bestScore = -1.0
                    val lo = max(inStart, ideal - search)
                    val hi = min(ideal + search, maxPos)
                    var p = lo
                    while (p <= hi) {
                        var dot = 0.0
                        var eNew = 0.0
                        var eNat = 0.0
                        var k = 0
                        while (k < hop) {
                            val a = mono[p + k].toDouble()
                            val b = mono[natural + k].toDouble()
                            dot += a * b
                            eNew += a * a
                            eNat += b * b
                            k += CORR_STEP
                        }
                        val score = dot / sqrt(eNew * eNat + 1e-12)
                        if (score > bestScore) {
                            bestScore = score
                            bestPos = p
                        }
                        p += SEARCH_STEP
                    }
                    lagSum += abs(bestPos - ideal).toDouble()
                    lagCount++
                }
            }
            val remaining = spanFrames - outPos
            val copyLen = min(frame, remaining)
            for (n in 0 until copyLen) {
                val w = window[n]
                val o = (outPos + n) * channels
                val sFrame = srcOffset + bestPos + n
                for (c in 0 until channels) {
                    out[o + c] += source.rawSample(sFrame, c).toFloat() * w
                }
                wSum[outPos + n] += w
            }
            prevPos = bestPos
            outPos += hop
        }
        // The periodic Hann + 50% hop OLA sums to exactly 1.0 through the interior. Only the
        // FINAL hop can be left without a trailing overlap (short last block), which would fade
        // the ending to ~0.5; normalise just that tail. Leaving the opening hop unnormalised gives
        // its natural short fade-in instead of a step at sample 1.
        val tailNormStart = spanFrames - hop
        var peak = 0.0
        for (i in 0 until spanFrames) {
            val o = i * channels
            if (i >= tailNormStart) {
                val ws = wSum[i]
                if (ws > 1e-3f) {
                    val inv = 1f / ws
                    for (c in 0 until channels) out[o + c] *= inv
                }
            }
            for (c in 0 until channels) {
                val a = abs(out[o + c].toDouble())
                if (a > peak) peak = a
            }
        }
        if (peak < 1e-4) return null
        // Only guard rare edge overshoot above full scale with a transparent headroom trim;
        // never normalise the whole stem (that would step its level at both seams).
        val trim = if (peak > 0.99) 0.99 / peak else 1.0
        val bb = ByteBuffer.allocateDirect(spanFrames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until spanFrames * channels) {
            val v = (out[i] * trim * 32767.0).roundToInt().coerceIn(-32768, 32767)
            bb.putShort(v.toShort())
        }
        bb.flip()
        val buffer = AuraMixHeadBuffer(sampleRate, channels, spanFrames + 32)
        buffer.append(bb)
        if (buffer.frames < spanFrames) {
            buffer.markFailed("wsola short ${buffer.frames}/$spanFrames")
            return null
        }
        buffer.markClosed()
        val avgLagMs = if (lagCount > 0) lagSum / lagCount * 1000.0 / sampleRate else 0.0
        AuraMixDiag.log(
            "v101 wsola align frames=$spanFrames input=$inputFrames scale=${(scale * 1000).roundToInt() / 1000.0} " +
                "avgSearchLag=${((avgLagMs * 10).roundToInt() / 10.0)}ms peak=${((peak * 100).roundToInt() / 100.0)} " +
                "trim=${((trim * 100).roundToInt() / 100.0)}",
        )
        return Result(buffer, scale, inputFrames, avgLagMs)
    }

    private fun frameSize(sampleRate: Int): Int {
        // ~42 ms window, even, within a safe range for 32–192 kHz.
        val raw = (sampleRate * 42L / 1000L).toInt().coerceIn(1024, 4096)
        return raw and 1.inv()
    }
}