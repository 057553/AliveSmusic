package btm.m.auraplayer.auramix

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v96: lightweight on-device singing-vocal activity detector used by the vocal-aware bridge.
 *
 * It does not try to transcribe lyrics or separate stems. Instead it tracks a 50 ms contour of
 * vocal-band energy (250 Hz–4 kHz), vocal presence (1–4 kHz relative to the body band) and syllabic
 * envelope modulation, then finds sustained vocal clusters near a decoded edge. The planner only
 * needs two coarse boundaries:
 *  - HEAD: where the first sustained vocal phrase of the next track starts (end of its intro);
 *  - TAIL: where the last sustained vocal phrase of the current track ends (start of its outro).
 *
 * Everything is relative to the clip's own upper-quartile vocal score, so quiet/loud masters and
 * different genres do not need per-track thresholds. Low-confidence results return 0 and the
 * existing energy/beat adaptive transition remains the fallback.
 */
internal class VocalActivityDetector(sampleRate: Int, channels: Int) {
    data class Result(
        val firstVocalStartMs: Long,
        val lastVocalEndMs: Long,
        val confidence: Double,
        val vocalFrames: Int,
        val totalFrames: Int,
        val threshold: Double,
    ) {
        companion object {
            val NONE = Result(0L, 0L, 0.0, 0, 0, 0.0)
        }
    }

    private data class Frame(
        val db: Double,
        val midRatio: Double,
        val presRatio: Double,
        val midRms: Double,
    )

    private val sr = sampleRate.coerceAtLeast(1)
    private val ch = channels.coerceAtLeast(1)
    private val hop = (sr / 20).coerceAtLeast(1) // 50 ms
    private val cLow = 1.0 - exp(-2.0 * Math.PI * 250.0 / sr)
    private val cMid = 1.0 - exp(-2.0 * Math.PI * 4_000.0 / sr)
    private val cPres = 1.0 - exp(-2.0 * Math.PI * 1_000.0 / sr)

    private var lpLow = 0.0
    private var lpMid = 0.0
    private var lpPres = 0.0
    private var lowE = 0.0
    private var midE = 0.0
    private var highE = 0.0
    private var presE = 0.0
    private var accN = 0
    private var totalFrames = 0L
    private val frames = ArrayList<Frame>(720)

    fun acceptMono(samples: FloatArray, offset: Int = 0, count: Int = samples.size) {
        val end = min(samples.size, offset + count)
        for (i in offset until end) {
            val m = samples[i].toDouble()
            lpLow += cLow * (m - lpLow)
            lpMid += cMid * (m - lpMid)
            lpPres += cPres * (m - lpPres)
            val low = lpLow
            val mid = lpMid - lpLow
            val high = m - lpMid
            val pres = lpMid - lpPres
            lowE += low * low
            midE += mid * mid
            highE += high * high
            presE += pres * pres
            accN++
            totalFrames++
            if (accN >= hop) flushWindow()
        }
    }

    private fun flushWindow() {
        if (accN <= 0) return
        val low = lowE / accN
        val mid = midE / accN
        val high = highE / accN
        val pres = presE / accN
        val total = low + mid + high
        val db = 10.0 * log10(total + 1e-12)
        val midRms = sqrt(mid + 1e-12)
        val midRatio = if (total > 1e-12) mid / total else 0.0
        val presRatio = if (mid > 1e-12) pres / mid else 0.0
        frames.add(Frame(db, midRatio, presRatio, midRms))
        lowE = 0.0; midE = 0.0; highE = 0.0; presE = 0.0; accN = 0
    }

    private fun smooth01(x: Double): Double {
        val c = x.coerceIn(0.0, 1.0)
        return c * c * (3.0 - 2.0 * c)
    }

    /**
     * @param windowStartMs media time of frame 0.
     * @param activeEndMs media time where audible content ends (trailing silence excluded).
     */
    fun finish(windowStartMs: Long, activeEndMs: Long): Result {
        if (accN > 0 && totalFrames > 0L) flushWindow()
        val frameMs = hop * 1000L / sr
        val usable = min(frames.size, ((activeEndMs - windowStartMs).coerceAtLeast(0L) / frameMs).toInt())
        if (usable < MIN_FRAMES) return Result.NONE

        val dbs = DoubleArray(usable) { frames[it].db }
        val sortedDb = dbs.copyOf(); sortedDb.sort()
        val p85Db = sortedDb[((usable - 1) * 0.85).toInt()]

        val scores = DoubleArray(usable)
        for (i in 0 until usable) {
            val f = frames[i]
            val prev = frames[max(0, i - 2)].midRms
            val mod = abs(f.midRms - prev) / (f.midRms + prev + 1e-4)
            val level = if (f.db > p85Db - 15.0) 1.0 else 0.0
            val m = smooth01((f.midRatio - 0.32) / 0.30)
            val p = smooth01((f.presRatio - 0.12) / 0.26)
            val mo = smooth01((mod - 0.04) / 0.22)
            scores[i] = (0.45 * m + 0.30 * p + 0.25 * mo) * level
        }
        // 150 ms smoothing keeps syllable-level flicker from splitting a vocal phrase.
        val smooth = DoubleArray(usable)
        for (i in 0 until usable) {
            var sum = 0.0; var n = 0
            for (j in max(0, i - 1)..min(usable - 1, i + 1)) { sum += scores[j]; n++ }
            smooth[i] = sum / n
        }
        val sortedScore = smooth.copyOf(); sortedScore.sort()
        val hi = sortedScore[((usable - 1) * 0.85).toInt()]
        // No region looks like a sung phrase: treat the whole edge as instrumental.
        if (hi < 0.52) return Result.NONE
        val threshold = max(0.46, hi * 0.78)

        val clusters = ArrayList<IntArray>() // [startFrame, endFrameExclusive]
        var start = -1
        var lastVocal = -1
        val gapTolerance = 4 // 200 ms
        var vocalCount = 0
        for (i in 0 until usable) {
            val vocal = smooth[i] >= threshold && dbs[i] > p85Db - 16.0
            if (vocal) {
                vocalCount++
                if (start < 0) start = i
                lastVocal = i
            } else if (start >= 0 && i - lastVocal > gapTolerance) {
                clusters.add(intArrayOf(start, lastVocal + 1))
                start = -1
            }
        }
        if (start >= 0) clusters.add(intArrayOf(start, lastVocal + 1))
        val sustained = clusters.filter { it[1] - it[0] >= MIN_CLUSTER_FRAMES }
        if (sustained.isEmpty()) return Result.NONE

        val first = sustained.first()
        val lastSustained = sustained.last()
        fun clusterAvg(c: IntArray): Double {
            var sum = 0.0
            for (i in c[0] until c[1]) sum += smooth[i]
            return sum / (c[1] - c[0]).coerceAtLeast(1)
        }
        // v97: a short final ad-lib / held note after the last long phrase used to be ignored,
        // which made the detector report the vocal as ending too early and started the bridge
        // over the real outro centre. Include a confident short trailing phrase close to the
        // last sustained cluster, then pad a small release for reverb / consonant decay.
        val tailWindowLimit = lastSustained[1] + 80 // within 4 s of the last sustained phrase
        val last = clusters.lastOrNull {
            it === lastSustained || (
                it[1] - it[0] >= MIN_TRAIL_CLUSTER_FRAMES &&
                    it[0] <= tailWindowLimit &&
                    it[1] > lastSustained[1] &&
                    clusterAvg(it) >= threshold
                )
        } ?: lastSustained
        val firstStartMs = windowStartMs + first[0].toLong() * frameMs
        val releasedFrame = min(last[1] + RELEASE_FRAMES, usable)
        val lastEndMs = min(
            windowStartMs + releasedFrame.toLong() * frameMs,
            activeEndMs,
        )
        val avg = clusterAvg(lastSustained)
        val confidence = (avg * (0.6 + 0.4 * min(1.0, (lastSustained[1] - lastSustained[0]) / 30.0)))
            .coerceIn(0.0, 1.0)
        return Result(firstStartMs, lastEndMs, confidence, vocalCount, usable, threshold)
    }

    companion object {
        private const val MIN_FRAMES = 14           // 0.7 s clip minimum
        private const val MIN_CLUSTER_FRAMES = 14  // 0.7 s sustained vocal phrase
        private const val MIN_TRAIL_CLUSTER_FRAMES = 6 // 300 ms trailing ad-lib / held syllable
        private const val RELEASE_FRAMES = 4       // ~200 ms vocal release / reverb decay
    }
}