package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/** One ITU-R BS.1770 K-weighting channel pair (high-shelf pre-filter + RLB high-pass). */
internal class KWeightingFilter(sampleRate: Int) {
    private val sB0: Double; private val sB1: Double; private val sB2: Double
    private val sA1: Double; private val sA2: Double
    private val hB0: Double; private val hB1: Double; private val hB2: Double
    private val hA1: Double; private val hA2: Double
    private var sZ1 = 0.0
    private var sZ2 = 0.0
    private var hZ1 = 0.0
    private var hZ2 = 0.0

    init {
        val fs = sampleRate.coerceAtLeast(8_000).toDouble()
        // Stage 1: high shelf, +4 dB at high frequencies (BS.1770 reference coefficients).
        val f0 = 1681.974450955533
        val g = 3.999843853973347
        val q = 0.7071752369554196
        val k = tan(PI * f0 / fs)
        val vh = Math.pow(10.0, g / 20.0)
        val vb = Math.pow(vh, 0.4996667741545416)
        val a0s = 1.0 + k / q + k * k
        sB0 = (vh + vb * k / q + k * k) / a0s
        sB1 = 2.0 * (k * k - vh) / a0s
        sB2 = (vh - vb * k / q + k * k) / a0s
        sA1 = 2.0 * (k * k - 1.0) / a0s
        sA2 = (1.0 - k / q + k * k) / a0s
        // Stage 2: RLB high-pass.
        val hpF0 = 38.13547087602444
        val hpQ = 0.5003270373238773
        val hk = tan(PI * hpF0 / fs)
        val ha0 = 1.0 + hk / hpQ + hk * hk
        hB0 = 1.0 / ha0
        hB1 = -2.0 / ha0
        hB2 = 1.0 / ha0
        hA1 = 2.0 * (hk * hk - 1.0) / ha0
        hA2 = (1.0 - hk / hpQ + hk * hk) / ha0
    }

    fun process(x: Double): Double {
        val sy = sB0 * x + sZ1
        sZ1 = sB1 * x - sA1 * sy + sZ2
        sZ2 = sB2 * x - sA2 * sy
        val hy = hB0 * sy + hZ1
        hZ1 = hB1 * sy - hA1 * hy + hZ2
        hZ2 = hB2 * sy - hA2 * hy
        return hy
    }

    fun reset() {
        sZ1 = 0.0; sZ2 = 0.0; hZ1 = 0.0; hZ2 = 0.0
    }
}

/**
 * Streaming BS.1770-style integrated loudness meter. All buffers are preallocated; the audio
 * thread feeds one frame at a time without allocating. Short edge windows (30 s) are plenty
 * for the offline estimate and the runtime fallback converges after about a second of music.
 */
class LoudnessMeter(sampleRate: Int, private val channels: Int) {
    private val filters = Array(channels.coerceIn(1, 32)) { KWeightingFilter(sampleRate) }
    private val hopFrames = (sampleRate / 10).coerceAtLeast(1)
    private val hopRing = DoubleArray(4)
    private var hopIndex = 0
    private var hopCount = 0
    private var segmentFrames = 0
    private var segmentSum = 0.0
    private val blockEnergies = DoubleArray(MAX_BLOCKS)
    private var blockCount = 0
    private var maxAbsSample = 0.0

    fun reset() {
        for (filter in filters) filter.reset()
        hopRing.fill(0.0)
        hopIndex = 0; hopCount = 0
        segmentFrames = 0; segmentSum = 0.0
        blockCount = 0
        maxAbsSample = 0.0
    }

    /** Feed one deinterleaved frame. Returns true when a new 400 ms loudness block completed. */
    fun acceptFrame(frame: DoubleArray): Boolean {
        var weighted = 0.0
        for (ch in filters.indices) {
            val x = abs(frame[ch])
            if (x > maxAbsSample) maxAbsSample = x
            val y = filters[ch].process(frame[ch])
            weighted += y * y
        }
        return addFrameEnergy(weighted)
    }

    fun acceptInterleaved(samples: FloatArray, channels: Int, frames: Int): Boolean {
        val count = channels.coerceIn(1, filters.size)
        var index = 0
        var anyBlock = false
        for (frame in 0 until frames) {
            var weighted = 0.0
            for (ch in 0 until count) {
                val x = samples[index++].toDouble()
                val ax = abs(x)
                if (ax > maxAbsSample) maxAbsSample = ax
                val y = filters[ch].process(x)
                weighted += y * y
            }
            if (addFrameEnergy(weighted)) anyBlock = true
        }
        return anyBlock
    }

    private fun addFrameEnergy(weighted: Double): Boolean {
        segmentSum += weighted
        segmentFrames++
        if (segmentFrames < hopFrames) return false
        val hopEnergy = segmentSum / segmentFrames
        segmentSum = 0.0
        segmentFrames = 0
        hopRing[hopIndex] = hopEnergy
        hopIndex = (hopIndex + 1) % hopRing.size
        if (hopCount < hopRing.size) {
            hopCount++
            return false
        }
        val block = (hopRing[0] + hopRing[1] + hopRing[2] + hopRing[3]) * 0.25
        addBlock(block)
        return true
    }

    private fun addBlock(energy: Double) {
        if (blockCount >= blockEnergies.size) {
            val half = blockEnergies.size / 2
            for (i in 0 until half) {
                blockEnergies[i] = (blockEnergies[i * 2] + blockEnergies[i * 2 + 1]) * 0.5
            }
            blockCount = half
        }
        blockEnergies[blockCount++] = energy.coerceAtLeast(0.0)
    }

    val blocks: Int get() = blockCount

    /** Sample peak of the fed signal in dBFS, or NaN when no usable signal was seen. */
    fun peakDb(): Double = if (maxAbsSample > 1e-5) 20.0 * log10(maxAbsSample) else Double.NaN

    /** Gated integrated loudness in LUFS, or NaN when there is not enough active audio. */
    fun loudnessLufs(): Double {
        if (blockCount == 0) return Double.NaN
        var absSum = 0.0
        var absCount = 0
        for (i in 0 until blockCount) {
            val e = blockEnergies[i]
            if (e <= 0.0 || !e.isFinite()) continue
            val l = -0.691 + 10.0 * log10(e)
            if (l > ABSOLUTE_GATE_LUFS) {
                absSum += e
                absCount++
            }
        }
        if (absCount == 0) return Double.NaN
        val relativeGate = -0.691 + 10.0 * log10(absSum / absCount) - 10.0
        var gatedSum = 0.0
        var gatedCount = 0
        for (i in 0 until blockCount) {
            val e = blockEnergies[i]
            if (e <= 0.0 || !e.isFinite()) continue
            val l = -0.691 + 10.0 * log10(e)
            if (l > ABSOLUTE_GATE_LUFS && l > relativeGate) {
                gatedSum += e
                gatedCount++
            }
        }
        if (gatedCount == 0) return Double.NaN
        return -0.691 + 10.0 * log10(gatedSum / gatedCount)
    }

    companion object {
        private const val ABSOLUTE_GATE_LUFS = -70.0
        private const val MAX_BLOCKS = 4096
    }
}

data class BeatInfo(val bpm: Double, val confidence: Double, val firstBeatMs: Long, val lastBeatMs: Long) {
    val reliable: Boolean get() = confidence >= 0.42 && bpm in 55.0..190.0
}

/**
 * Lightweight onset-envelope + autocorrelation tempo estimator. It consumes the same decoded
 * PCM as [AudioAnalyzer], so beat-aware transitions do not add another decode pass.
 */
class BeatDetector(private val sampleRate: Int, private val channels: Int) {
    private val windowFrames = (sampleRate / 50).coerceAtLeast(1) // 20 ms
    private val energies = DoubleArray(MAX_WINDOWS)
    private val onsets = DoubleArray(MAX_WINDOWS)
    private var windowSamples = 0
    private var energySum = 0.0
    private var count = 0

    fun acceptInterleaved(samples: FloatArray, frames: Int) {
        val ch = channels.coerceAtLeast(1)
        var index = 0
        for (frame in 0 until frames) {
            var sq = 0.0
            for (c in 0 until ch) {
                val v = samples[index++].toDouble()
                sq += v * v
            }
            energySum += sq / ch
            windowSamples++
            if (windowSamples >= windowFrames) {
                if (count < energies.size) energies[count++] = sqrt(energySum / windowSamples)
                windowSamples = 0
                energySum = 0.0
            }
        }
    }

    fun reset() {
        windowSamples = 0; energySum = 0.0; count = 0
    }

    fun finish(windowStartMs: Long): BeatInfo {
        if (count < 64) return BeatInfo(0.0, 0.0, -1L, -1L)
        val n = count - 1
        var sumOnset = 0.0
        for (i in 0 until n) {
            val o = max(0.0, ln((energies[i + 1] + 1e-5) / (energies[i] + 1e-5)))
            onsets[i] = o
            sumOnset += o
        }
        val mean = sumOnset / n.coerceAtLeast(1)
        for (i in 0 until n) onsets[i] = (onsets[i] - mean).coerceAtLeast(0.0)
        var totalEnergy = 0.0
        for (i in 0 until n) totalEnergy += onsets[i] * onsets[i]
        if (totalEnergy <= 1e-12) return BeatInfo(0.0, 0.0, -1L, -1L)

        fun corrAt(lag: Int): Double {
            if (lag <= 0 || lag >= n) return 0.0
            var dot = 0.0
            var left = 0.0
            var right = 0.0
            for (i in 0 until n - lag) {
                dot += onsets[i] * onsets[i + lag]
                left += onsets[i] * onsets[i]
                right += onsets[i + lag] * onsets[i + lag]
            }
            val denom = sqrt(left * right)
            if (denom <= 1e-12) return 0.0
            return (dot / denom).coerceIn(0.0, 1.0)
        }
        // 20 ms hop -> 60..180 BPM corresponds to lags 17..50.
        var bestLag = 0
        var bestCorr = 0.0
        for (lag in MIN_LAG..MAX_LAG) {
            if (lag >= n) break
            val corr = corrAt(lag)
            if (corr > bestCorr + 1e-9) {
                bestCorr = corr
                bestLag = lag
            }
        }
        if (bestLag < MIN_LAG || bestCorr < 0.20) return BeatInfo(0.0, 0.0, -1L, -1L)
        // Parabolic interpolation of the autocorrelation peak gives sub-hop tempo precision;
        // rounding to the 20 ms lag grid would make two different tempos look identical and
        // drift apart across a long beat-mixed overlap.
        var frac = 0.0
        val cPrev = corrAt(bestLag - 1)
        val cNext = corrAt(bestLag + 1)
        val curve = cPrev - 2.0 * bestCorr + cNext
        if (curve < -1e-9) {
            frac = (0.5 * (cPrev - cNext) / curve).coerceIn(-0.5, 0.5)
        }

        // Pick the phase on the beat grid that accumulates the strongest positive onsets.
        var bestPhase = 0
        var bestScore = -1.0
        for (phase in 0 until bestLag) {
            var score = 0.0
            var i = phase
            while (i < n) {
                score += onsets[i]
                i += bestLag
            }
            if (score > bestScore) {
                bestScore = score
                bestPhase = phase
            }
        }
        val hopMs = 20L
        // onsets[i] is the rise from window i to i+1, i.e. it happens at (i + 1) * hopMs.
        val first = windowStartMs + (bestPhase + 1) * hopMs
        val lastIndex = if (n - 1 < bestPhase) bestPhase else bestPhase + ((n - 1 - bestPhase) / bestLag) * bestLag
        val last = windowStartMs + (lastIndex + 1) * hopMs
        val periodMs = (bestLag + frac) * hopMs
        val bpm = 60_000.0 / periodMs
        return BeatInfo(bpm, bestCorr, first, last)
    }

    companion object {
        private const val MIN_LAG = 17
        private const val MAX_LAG = 50
        private const val MAX_WINDOWS = 2048
    }
}