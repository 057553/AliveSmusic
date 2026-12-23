package btm.m.auraplayer.auramix

import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v98: offline analysis used by the arranged vocal bridge before rendering it.
 *
 *  - [gatedRmsDb] measures the useful level of the outgoing outro / incoming intro so the bridge
 *    can level-match B against A by a small (+-4 dB) trim, independently of the global loudness
 *    normalisation switch;
 *  - [keySimilarity] estimates 12-bin chroma profiles with a compact Goertzel filter bank and
 *    compares them at zero transposition. A low value means the two songs are harmonically far
 *    apart (different keys / incompatible harmony) and the composer switches to a bar-by-bar
 *    call-and-response arrangement instead of stacking both harmonies continuously.
 *
 * Both functions run once per transition on Dispatchers.Default and allocate only inside that
 * worker coroutine; the audio thread never calls into this object.
 */
internal object MixBridgeAnalysis {
    /** Active (gated) RMS in dBFS of a region of PCM16 audio; NaN when unavailable. */
    fun gatedRmsDb(
        buffer: AuraMixHeadBuffer,
        startFrame: Int,
        frameCount: Int,
        channels: Int,
    ): Double {
        if (channels <= 0 || startFrame < 0 || frameCount <= 0 || buffer.frames <= 0) return Double.NaN
        val total = min(frameCount, buffer.frames - startFrame)
        if (total <= 0) return Double.NaN
        val sr = buffer.sampleRate.coerceAtLeast(8_000)
        val blockFrames = (sr / 20).coerceAtLeast(1) // 50 ms energy blocks
        val blockSq = ArrayList<Double>(total / blockFrames + 2)
        val end = startFrame + total
        var pos = startFrame
        while (pos < end) {
            val blockEnd = min(end, pos + blockFrames)
            var sum = 0.0
            var count = 0
            var f = pos
            while (f < blockEnd) {
                var mono = 0.0
                for (c in 0 until channels) mono += buffer.rawSample(f, c)
                mono /= channels
                sum += mono * mono
                count++
                f++
            }
            if (count > 0) blockSq.add(sum / count)
            pos = blockEnd
        }
        if (blockSq.isEmpty()) return Double.NaN
        // Drop the quietest 20% of blocks so long silent tails / leading silence do not distort
        // the level comparison, while keeping quiet outros measurable (no absolute gate).
        val sorted = blockSq.sorted()
        val drop = (sorted.size * 0.20).toInt().coerceAtMost(sorted.size - 1)
        var acc = 0.0
        var n = 0
        for (i in drop until sorted.size) {
            val v = sorted[i]
            if (v > 1e-8) {
                acc += v
                n++
            }
        }
        if (n == 0) {
            var mean = 0.0
            for (v in blockSq) mean += v
            mean /= blockSq.size
            return 10.0 * log10(mean + 1e-12)
        }
        return 10.0 * log10(acc / n + 1e-12)
    }

    /**
     * Cosine similarity (0..1) between the pitch-class profiles of two regions. Returns 1.0 when
     * either side cannot be analysed (unknown is treated as compatible: no forced dialogue mode).
     */
    fun keySimilarity(
        aBuffer: AuraMixHeadBuffer,
        aStartFrame: Int,
        bBuffer: AuraMixHeadBuffer,
        bStartFrame: Int,
        frameCount: Int,
        channels: Int,
    ): Double {
        val a = chromaVector(aBuffer, aStartFrame, frameCount, channels) ?: return 1.0
        val b = chromaVector(bBuffer, bStartFrame, frameCount, channels) ?: return 1.0
        var dot = 0.0
        for (i in 0 until 12) dot += a[i] * b[i]
        return dot.coerceIn(0.0, 1.0)
    }

    private fun chromaVector(
        buffer: AuraMixHeadBuffer,
        startFrame: Int,
        frameCount: Int,
        channels: Int,
    ): DoubleArray? {
        if (channels <= 0 || startFrame < 0 || frameCount <= 0) return null
        val sr = buffer.sampleRate
        if (sr < 4_000) return null
        val avail = min(frameCount, buffer.frames - startFrame)
        if (avail < sr / 3) return null
        // Analyse at most 9 s from the middle of the region, downsampled to ~6 kHz.
        val maxInput = min(avail, (sr * 9.0).toInt())
        val inputStart = startFrame + (avail - maxInput) / 2
        val decim = max(1, (sr / 6_000.0).roundToInt())
        val dsr = sr.toDouble() / decim
        if (dsr < 3_000.0) return null
        val monoLen = maxInput / decim
        if (monoLen < 1_024) return null
        val mono = DoubleArray(monoLen)
        var src = inputStart
        for (j in 0 until monoLen) {
            var acc = 0.0
            for (k in 0 until decim) {
                var m = 0.0
                val idx = src + k
                if (idx < buffer.frames) {
                    for (c in 0 until channels) m += buffer.rawSample(idx, c)
                    m /= channels
                }
                acc += m
            }
            mono[j] = acc / decim
            src += decim
        }
        val frameSize = 1_024
        val hop = 1_024
        val window = DoubleArray(frameSize) { 0.5 - 0.5 * cos(2.0 * Math.PI * it / (frameSize - 1)) }
        val noteLo = 48 // C3
        val noteHi = 83 // B5
        val notes = noteHi - noteLo + 1
        val coeff = DoubleArray(notes)
        for (n in 0 until notes) {
            val midi = noteLo + n
            val freq = 440.0 * 2.0.pow((midi - 69) / 12.0)
            coeff[n] = 2.0 * cos(2.0 * Math.PI * freq / dsr)
        }
        val chroma = DoubleArray(12)
        var framesUsed = 0
        var pos = 0
        while (pos + frameSize <= monoLen && framesUsed < 48) {
            var energy = 0.0
            for (i in 0 until frameSize) {
                val v = mono[pos + i]
                energy += v * v
            }
            if (energy / frameSize > 2.0e-5) { // skip near-silent frames (~ -47 dBFS)
                for (n in 0 until notes) {
                    val c = coeff[n]
                    var s1 = 0.0
                    var s2 = 0.0
                    for (i in 0 until frameSize) {
                        val s0 = mono[pos + i] * window[i] + c * s1 - s2
                        s2 = s1
                        s1 = s0
                    }
                    val power = (s1 * s1 + s2 * s2 - c * s1 * s2).coerceAtLeast(0.0)
                    chroma[(noteLo + n) % 12] += sqrt(power)
                }
                framesUsed++
            }
            pos += hop
        }
        if (framesUsed == 0) return null
        var mean = 0.0
        for (v in chroma) mean += v
        mean /= 12.0
        var norm = 0.0
        for (i in 0 until 12) {
            // Subtract most of the broadband floor so percussion / noise does not dominate.
            chroma[i] = (chroma[i] - mean * 0.85).coerceAtLeast(0.0)
            norm += chroma[i] * chroma[i]
        }
        if (norm < 1e-8) return null
        val inv = 1.0 / sqrt(norm)
        for (i in 0 until 12) chroma[i] *= inv
        return chroma
    }
}