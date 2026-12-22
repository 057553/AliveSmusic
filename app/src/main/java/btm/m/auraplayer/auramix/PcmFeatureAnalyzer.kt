package btm.m.auraplayer.auramix

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v92: offline analysis of PCM buffers that AuraMixHeadSource already decoded into memory.
 *
 * Streamed tracks never reached [AudioAnalyzer] (it only reads local files), so every online
 * transition used to fall back to `reason=traditional` and had no BPM / beat grid / real tail.
 * Running [BeatDetector] and [SilenceDetector] over the captured head (next track) and tail
 * (current track) gives streaming songs the same musical metadata as local files without a
 * second network download or a blocking decode on the playback path.
 *
 * v93: also measure a light-weight timbre profile (low/mid/high energy balance and transient
 * density) so the planner can tell when two adjacent songs have very different textures and the
 * PCM fusion can shorten the double-voice region / widen sidechain glue accordingly.
 */
object PcmFeatureAnalyzer {
    private data class StyleProfile(
        val low: Double = 0.0,
        val mid: Double = 0.0,
        val high: Double = 0.0,
        val onsetRate: Double = 0.0,
    ) {
        val valid: Boolean get() = low + mid + high > 0.01
    }

    private data class Measured(
        val beat: BeatInfo,
        val silence: AudioFeatures,
        val style: StyleProfile,
        val outro: OutroDetector,
        val vocal: VocalActivityDetector,
        val loudnessLufs: Double,
        val peakDb: Double,
    )

    data class LoudnessResult(val loudnessLufs: Double, val peakDb: Double)

    private fun measure(buffer: AuraMixHeadBuffer): Measured? {
        val sr = buffer.sampleRate.coerceAtLeast(1)
        val ch = buffer.channels.coerceAtLeast(1)
        val frames = buffer.frames
        if (frames <= 0) return null
        val beat = BeatDetector(sr, ch)
        val silence = SilenceDetector(sr, ch)
        val outro = OutroDetector(sr, ch)
        val vocal = VocalActivityDetector(sr, ch)
        val loudness = LoudnessMeter(sr, ch)
        val chunkFrames = 2048
        val interleaved = FloatArray(chunkFrames * ch)
        val mono = FloatArray(chunkFrames)
        // Same 180 Hz / 2400 Hz 1-pole crossovers as the playback fusion stage, so the measured
        // band balance maps directly onto the band gains that will mix these two buffers.
        val cLow = 1.0 - exp(-2.0 * kotlin.math.PI * 180.0 / sr)
        val cMid = 1.0 - exp(-2.0 * kotlin.math.PI * 2400.0 / sr)
        var lpLow = 0.0
        var lpMid = 0.0
        var eLow = 0.0
        var eMid = 0.0
        var eHigh = 0.0
        val hop = (sr / 50).coerceAtLeast(1) // 20 ms transient/rms windows
        var winSq = 0.0
        var winN = 0
        var prevWinRms = 0.0
        var activeWin = 0
        var riseWin = 0
        var frame = 0
        while (frame < frames) {
            val n = min(chunkFrames, frames - frame)
            for (i in 0 until n) {
                var sum = 0.0
                for (c in 0 until ch) {
                    val v = buffer.rawSample(frame + i, c).toFloat()
                    interleaved[i * ch + c] = v
                    sum += v
                }
                val m = (sum / ch).toFloat()
                mono[i] = m
                val md = m.toDouble()
                lpLow += cLow * (md - lpLow)
                lpMid += cMid * (md - lpMid)
                val low = lpLow
                val mid = lpMid - lpLow
                val high = md - lpMid
                eLow += low * low
                eMid += mid * mid
                eHigh += high * high
                winSq += md * md
                winN++
                if (winN >= hop) {
                    val rms = sqrt(winSq / winN)
                    if (rms > 0.008) {
                        activeWin++
                        if (prevWinRms > 0.006 && rms > prevWinRms * 1.32 + 0.004) riseWin++
                    }
                    prevWinRms = rms
                    winSq = 0.0
                    winN = 0
                }
            }
            silence.accept(mono, 0, n)
            outro.acceptMono(mono, 0, n)
            vocal.acceptMono(mono, 0, n)
            beat.acceptInterleaved(interleaved, n)
            loudness.acceptInterleaved(interleaved, ch, n)
            frame += n
        }
        val info = beat.finish(0L)
        val sil = silence.finish(frames.toLong())
        val total = eLow + eMid + eHigh
        val style = if (total > 1e-12) {
            StyleProfile(
                low = eLow / total,
                mid = eMid / total,
                high = eHigh / total,
                onsetRate = (riseWin.toDouble() / activeWin.coerceAtLeast(1)).coerceIn(0.0, 1.0),
            )
        } else {
            StyleProfile()
        }
        val peak = loudness.peakDb().let { if (it.isFinite()) it else sil.peakDb }
        return Measured(info, sil, style, outro, vocal, loudness.loudnessLufs(), peak)
    }

    /**
     * Lightweight loudness-only measurement for streamed tracks: feeds the decoded head PCM
     * through the same BS.1770 meter used by offline files and the live processor fallback, so
     * every path shares one loudness/peak policy.
     */
    fun measureLoudness(buffer: AuraMixHeadBuffer): LoudnessResult? {
        val sr = buffer.sampleRate.coerceAtLeast(1)
        val ch = buffer.channels.coerceAtLeast(1)
        val frames = buffer.frames
        if (frames <= 0) return null
        val meter = LoudnessMeter(sr, ch)
        val chunkFrames = 2048
        val interleaved = FloatArray(chunkFrames * ch)
        var frame = 0
        while (frame < frames) {
            val n = min(chunkFrames, frames - frame)
            for (i in 0 until n) {
                for (c in 0 until ch) {
                    interleaved[i * ch + c] = buffer.rawSample(frame + i, c).toFloat()
                }
            }
            meter.acceptInterleaved(interleaved, ch, n)
            frame += n
        }
        val lufs = meter.loudnessLufs()
        if (!lufs.isFinite()) return null
        return LoudnessResult(lufs, meter.peakDb())
    }

    fun analyzeHead(
        buffer: AuraMixHeadBuffer,
        windowStartMs: Long,
        durationMs: Long,
        onsetMs: Long,
        rmsDb: Double,
    ): AudioFeatures? {
        val measured = measure(buffer) ?: return null
        val sr = buffer.sampleRate.coerceAtLeast(1)
        val beat = measured.beat.copy(
            firstBeatMs = if (measured.beat.firstBeatMs >= 0L) windowStartMs + measured.beat.firstBeatMs else -1L,
            lastBeatMs = if (measured.beat.lastBeatMs >= 0L) windowStartMs + measured.beat.lastBeatMs else -1L,
        )
        // v93: real streaming songs commonly score 0.21–0.28 autocorrelation confidence even when
        // their pulse is clearly usable (v92 logs: 63.9 BPM @ .25, 168 @ .24, 90.9 @ .22). The old
        // 0.34 cutoff discarded almost every online track, so beat alignment / beat fusion almost
        // never ran. Keep raw weak grids below the threshold, but promote a usable grid so both
        // window-end snapping and next-head beat alignment can run.
        val beatUsable = beat.confidence >= 0.18 && beat.bpm in 55.0..190.0
        val beatConfidence = if (beatUsable) max(beat.confidence, 0.43) else beat.confidence
        val duration = durationMs.takeIf { it > 0L }
            ?: max(15_000L, windowStartMs + buffer.frames * 1000L / sr)
        val style = measured.style
        val bufferEndMs = windowStartMs + buffer.frames * 1000L / sr
        val headActiveEnd = (windowStartMs + measured.silence.contentEndMs).coerceIn(windowStartMs, bufferEndMs)
        val vocal = measured.vocal.finish(windowStartMs, headActiveEnd)
        val vocalStart = if (vocal.confidence > 0.0 && vocal.lastVocalEndMs > vocal.firstVocalStartMs) {
            vocal.firstVocalStartMs.coerceAtLeast(windowStartMs)
        } else 0L
        val vocalConfidence = if (vocalStart > 0L) vocal.confidence else 0.0
        return AudioFeatures(
            durationMs = duration,
            contentStartMs = 0L,
            contentEndMs = duration,
            leadingSilenceMs = onsetMs.coerceAtLeast(0L),
            trailingSilenceMs = 0L,
            rmsDb = if (rmsDb.isFinite()) rmsDb else measured.silence.rmsDb,
            peakDb = measured.peakDb,
            confidence = if (beatUsable) 0.80 else 0.50,
            loudnessLufs = measured.loudnessLufs,
            bpm = beat.bpm,
            beatConfidence = beatConfidence,
            firstBeatMs = beat.firstBeatMs,
            lastBeatMs = beat.lastBeatMs,
            lowBandRatio = style.low,
            midBandRatio = style.mid,
            highBandRatio = style.high,
            onsetRate = style.onsetRate,
            vocalStartMs = vocalStart,
            vocalConfidence = vocalConfidence,
        )
    }

    fun analyzeTail(
        buffer: AuraMixHeadBuffer,
        windowStartMs: Long,
        totalDurationMs: Long,
    ): AudioFeatures? {
        val measured = measure(buffer) ?: return null
        val sr = buffer.sampleRate.coerceAtLeast(1)
        val windowEndMs = windowStartMs + buffer.frames * 1000L / sr
        val duration = if (totalDurationMs > 0L) max(totalDurationMs, windowEndMs) else windowEndMs
        val beat = measured.beat.copy(
            firstBeatMs = if (measured.beat.firstBeatMs >= 0L) windowStartMs + measured.beat.firstBeatMs else -1L,
            lastBeatMs = if (measured.beat.lastBeatMs >= 0L) windowStartMs + measured.beat.lastBeatMs else -1L,
        )
        val activeEnd = (windowStartMs + measured.silence.contentEndMs).coerceIn(windowStartMs, windowEndMs)
        val trailing = (duration - activeEnd).coerceAtLeast(0L)
        val outroStartMs = measured.outro.finish(windowStartMs, activeEnd)
        val confidence = measured.silence.confidence.coerceAtLeast(0.45)
        val beatUsable = beat.confidence >= 0.18 && beat.bpm in 55.0..190.0
        val beatConfidence = if (beatUsable) max(beat.confidence, 0.43) else beat.confidence
        val style = measured.style
        val vocal = measured.vocal.finish(windowStartMs, activeEnd)
        val vocalEnd = if (vocal.confidence > 0.0 && vocal.lastVocalEndMs > windowStartMs &&
            activeEnd - vocal.lastVocalEndMs >= 1_200L
        ) vocal.lastVocalEndMs else 0L
        val vocalConfidence = if (vocalEnd > 0L) vocal.confidence else 0.0
        return AudioFeatures(
            durationMs = duration,
            contentStartMs = 0L,
            contentEndMs = activeEnd,
            leadingSilenceMs = 0L,
            trailingSilenceMs = trailing,
            rmsDb = measured.silence.rmsDb,
            peakDb = measured.peakDb,
            confidence = if (beatUsable) confidence.coerceAtLeast(0.80) else confidence,
            loudnessLufs = measured.loudnessLufs,
            bpm = beat.bpm,
            beatConfidence = beatConfidence,
            firstBeatMs = beat.firstBeatMs,
            lastBeatMs = beat.lastBeatMs,
            lowBandRatio = style.low,
            midBandRatio = style.mid,
            highBandRatio = style.high,
            onsetRate = style.onsetRate,
            outroStartMs = outroStartMs,
            vocalEndMs = vocalEnd,
            vocalConfidence = vocalConfidence,
        )
    }
}