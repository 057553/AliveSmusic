package btm.m.auraplayer.auramix

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * v95: lightweight 100 ms RMS contour over a decoded tail window (last 12 s for streams, last
 * 30 s for local files). It estimates where the song's final/outro section begins so the SMART
 * adaptive-duration planner can enter the transition as the song winds down instead of using a
 * fixed window or rushing the last bar.
 *
 * The detector looks for a sustained, quieter ending: the final ~0.6 s must sit at least 1.2 dB
 * below the track's own upper-quartile level, and a contiguous tail of 3.6–10.0 s must spend at
 * least 80% of its 100 ms windows below baseline − 2.6 dB. A song that ends at full chorus energy
 * returns 0 (unknown) and the planner falls back to a beat-derived window (usually 2 bars).
 */
class OutroDetector(sampleRate: Int, channels: Int) {
    private val sr = sampleRate.coerceAtLeast(1)
    private val ch = channels.coerceAtLeast(1)
    private val hop = (sr / 10).coerceAtLeast(1)
    private var accSq = 0.0
    private var accN = 0
    private var totalFrames = 0L
    private val levels = ArrayList<Double>(320)

    fun acceptInterleaved(samples: FloatArray, frames: Int) {
        var idx = 0
        for (f in 0 until frames) {
            var sum = 0.0
            for (c in 0 until ch) sum += samples[idx++]
            val m = sum / ch
            accSq += m * m
            accN++
            totalFrames++
            if (accN >= hop) flushWindow()
        }
    }

    fun acceptMono(samples: FloatArray, offset: Int = 0, count: Int = samples.size) {
        val end = min(samples.size, offset + count)
        for (i in offset until end) {
            val m = samples[i].toDouble()
            accSq += m * m
            accN++
            totalFrames++
            if (accN >= hop) flushWindow()
        }
    }

    private fun flushWindow() {
        if (accN <= 0) return
        levels.add(10.0 * log10(accSq / accN + 1e-12))
        accSq = 0.0
        accN = 0
    }

    /** @return absolute media-time ms of the detected outro start, or 0 when no clear outro exists. */
    fun finish(windowStartMs: Long, activeEndMs: Long): Long {
        if (accN > 0 && totalFrames > 0L) flushWindow()
        if (levels.size < MIN_WINDOWS) return 0L
        val windowEndMs = windowStartMs + totalFrames * 1000L / sr
        val activeEnd = activeEndMs.coerceIn(windowStartMs, windowEndMs)
        val activeWindows = min(levels.size, ((activeEnd - windowStartMs + 99L) / 100L).toInt())
        if (activeWindows < MIN_WINDOWS) return 0L

        val smooth = DoubleArray(activeWindows)
        for (i in 0 until activeWindows) {
            var sum = 0.0
            var n = 0
            for (j in max(0, i - 2)..min(activeWindows - 1, i + 2)) {
                sum += levels[j]
                n++
            }
            smooth[i] = sum / n
        }
        val sorted = smooth.copyOf()
        sorted.sort()
        val baseline = sorted[((activeWindows - 1) * 0.85).toInt()]
        val tailStart = max(0, activeWindows - 6)
        var endSum = 0.0
        for (i in tailStart until activeWindows) endSum += smooth[i]
        val endLoud = endSum / (activeWindows - tailStart)
        if (endLoud >= baseline - 1.2) return 0L

        val threshold = baseline - 2.6
        var best = -1
        var i = 0
        while (i + MIN_WINDOWS <= activeWindows) {
            val span = activeWindows - i
            if (span <= MAX_WINDOWS) {
                var below = 0
                var sum = 0.0
                for (j in i until activeWindows) {
                    if (smooth[j] < threshold) below++
                    sum += smooth[j]
                }
                if (below.toDouble() / span >= 0.80 && sum / span <= baseline - 2.2) {
                    best = i
                    break
                }
            }
            i++
        }
        if (best < 0) return 0L
        // Include the expressive turn before the measured drop (at most 0.5 s).
        var start = best
        while (start > 0 && best - start < 5 && smooth[start - 1] < baseline - 1.2) start--
        return windowStartMs + start * 100L
    }

    private companion object {
        const val MIN_WINDOWS = 36   // 3.6 s
        const val MAX_WINDOWS = 100  // 10.0 s
    }
}
