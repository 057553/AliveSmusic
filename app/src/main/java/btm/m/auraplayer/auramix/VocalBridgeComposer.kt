package btm.m.auraplayer.auramix

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v96/v98/v99: renders an arrangement-style bridge from two already decoded instrumental regions:
 *
 *   A = the current track's outro, starting at its chosen bridge entry;
 *   B = the next track's intro, positioned so that it ends just before B's first vocal.
 *
 * v99 follows the offline demo the user approved, tuned for real streaming tracks:
 *  - Act 1 (entry): A continues cleanly; B slips in earlier as a thin band-limited pad and
 *    quickly grows a body, while its low-pass / high-pass filters open gradually.
 *  - Act 2 (crafted middle): A's top end closes smoothly like a DJ filter; B is ducked against
 *    the beat grid (A's grid while A leads, then B's own grid) so the two layers breathe as one
 *    groove. Compatible songs get a light 4-beat bar sway; harmonically/stylistically distant
 *    songs alternate more strongly. The <125 Hz low end is pre-ducked on A and handed over at a
 *    real bar line through a ~90 ms overlap (never a bass hole, never a long double-bass stack).
 *  - Act 3 (hand-over): A fades out on a cosine curve over the final third; B opens to full band
 *    and takes over. A reversed, band-passed riser built from B's own intro swells into the join
 *    and fades to zero before the tail. The final 200 ms morphs to the exact raw PCM of B at
 *    the same timeline and gain as the pre-aligned helper player.
 *
 * The buffer is rendered in the final audible level domain: A is scaled by the current player's
 * loudness trim ([aMixGain]) and B by its own loudness trim plus the bridge-only level alignment
 * ([bMixGain], already containing the +-4 dB trim). The processor plays it at unity, so both
 * seams are level-continuous even when global loudness matching is enabled.
 *
 * Beats are phase-locked per source: [aBeatMs]/[aBeatOffsetMs] describe A's decoded grid relative
 * to [aStartMs], [bBeatMs]/[bBeatOffsetMs] describe B's grid relative to [bStartMs]. The old
 * [beatMs]/[beatOffsetMs] remain as a fallback when a dedicated grid is not available.
 *
 * Pure PCM math on two [AuraMixHeadBuffer]s; runs once per transition on Dispatchers.Default.
 */
internal object VocalBridgeComposer {
    private const val TAIL_PURE_MS = 200.0
    private const val TRIM_SETTLE_MS = 1_500.0
    private const val LOW_SPLIT_HZ = 125.0
    private const val RISER_TOP_HZ = 6_500.0
    private const val RISER_BOTTOM_HZ = 350.0
    private const val RISER_RMS = 0.10

    fun compose(
        aBuffer: AuraMixHeadBuffer,
        aWindowStartMs: Long,
        aStartMs: Long,
        bBuffer: AuraMixHeadBuffer,
        bStartMs: Long,
        durationMs: Long,
        beatMs: Double,
        bMixGain: Double,
        beatOffsetMs: Double = 0.0,
        aMixGain: Double = 1.0,
        callResponse: Boolean = false,
        aBeatMs: Double = 0.0,
        aBeatOffsetMs: Double = 0.0,
        bBeatMs: Double = 0.0,
        bBeatOffsetMs: Double = Double.NaN,
        /** v101: optional WSOLA-aligned B stem (same length/timeline as the bridge). */
        bStemBuffer: AuraMixHeadBuffer? = null,
        /**
         * v102: B's normal player gain (without the temporary +-4 dB bridge trim). The last
         * TRIM_SETTLE_MS of the bridge glides B from [bMixGain] to this value so the tail already
         * matches the promoted helper's normal gain and never drops/boosts at the real switch.
         */
        bSettleGain: Double = bMixGain,
    ): AuraMixHeadBuffer? {
        if (durationMs < 1_000L) return null
        val sr = aBuffer.sampleRate
        val ch = aBuffer.channels
        if (sr <= 0 || ch <= 0 || bBuffer.sampleRate != sr || bBuffer.channels != ch) return null
        if (bStemBuffer != null && (bStemBuffer.sampleRate != sr || bStemBuffer.channels != ch)) return null
        val frames = (durationMs * sr / 1000L).toInt()
        if (frames <= 0) return null
        val aOffset = ((aStartMs - aWindowStartMs) * sr / 1000L).toInt()
        val bOffset = 0 // bBuffer frame 0 == bStartMs
        if (aOffset < 0) return null
        if (aBuffer.frames - aOffset < frames) return null
        if (bBuffer.frames - bOffset < frames) return null
        if (bStemBuffer != null && bStemBuffer.frames < frames) return null

        // FloatArray halves the peak heap footprint of the background compose (important for the
        // longest adaptive bridges on memory-constrained devices) while staying well above
        // 16-bit PCM precision.
        val out = FloatArray(frames * ch)
        val aLp = DoubleArray(ch)
        val aLow1 = DoubleArray(ch)
        val aLow2 = DoubleArray(ch)
        val bLp = DoubleArray(ch)
        val bHp = DoubleArray(ch)
        val bLow1 = DoubleArray(ch)
        val bLow2 = DoubleArray(ch)
        val aLowNow = DoubleArray(ch)
        val aHighNow = DoubleArray(ch)
        var aCoef = 1.0
        var bLpCoef = 1.0
        var bHpCoef = 0.0
        val lowCoef = 1.0 - exp(-2.0 * Math.PI * LOW_SPLIT_HZ / sr)
        val fA0 = 22_000.0
        val fA1 = 2_000.0
        val fBLp0 = 800.0
        val fBLp1 = 18_000.0
        val fBHp0 = 300.0
        val fBHp1 = 28.0
        val tailStartP = 1.0 - (TAIL_PURE_MS / durationMs).coerceIn(0.02, 0.30)
        val tailStartFrame = (tailStartP * frames).toInt().coerceIn(1, frames - 1)

        // Per-source beat grids. Fall back to the legacy single grid when a dedicated one is absent.
        val legacyOk = beatMs in 240.0..1_200.0
        val aGridOk = aBeatMs in 240.0..1_200.0
        val bGridOk = bBeatMs in 240.0..1_200.0
        val aGridMs = when {
            aGridOk -> aBeatMs
            legacyOk -> beatMs
            else -> 0.0
        }
        val bGridMs = when {
            bGridOk -> bBeatMs
            legacyOk -> beatMs
            else -> 0.0
        }
        val legacyOffset = if (beatOffsetMs.isFinite()) beatOffsetMs else 0.0
        val aGridOffset = if (aGridOk && aBeatOffsetMs.isFinite()) {
            positiveMod(aBeatOffsetMs, aGridMs)
        } else if (legacyOk && aGridOk) {
            positiveMod(legacyOffset, aGridMs)
        } else {
            0.0
        }
        val bGridOffset = when {
            bGridOk && bBeatOffsetMs.isFinite() -> positiveMod(bBeatOffsetMs, bGridMs)
            bGridOk -> positiveMod(legacyOffset, bGridMs)
            legacyOk -> positiveMod(legacyOffset, bGridMs)
            else -> 0.0
        }
        val aBeatOk = aGridMs > 0.0
        val bBeatOk = bGridMs > 0.0
        val anyBeatOk = aBeatOk || bBeatOk
        val barGridMs = if (bBeatOk) bGridMs else aGridMs
        val barGridOffset = if (bBeatOk) bGridOffset else aGridOffset
        val barMs = if (anyBeatOk) barGridMs * 4.0 else 0.0

        // Low-end hand-over: a single short overlap centred on a real bar line. A's low is
        // pre-ducked over roughly one beat, then A and B cross over in ~90 ms so there is neither
        // a bass hole nor a long double-bass stack.
        var lowSwapMs = durationMs * 0.56
        if (anyBeatOk && barMs > 0.0) {
            val targetMs = durationMs * 0.56
            var k = ceil((targetMs + barGridOffset) / barMs).toLong()
            var cand = k * barMs - barGridOffset
            if (cand < durationMs * 0.42 || cand > durationMs * 0.72) {
                k = ((targetMs + barGridOffset) / barMs).roundToInt().coerceAtLeast(1).toLong()
                cand = k * barMs - barGridOffset
            }
            lowSwapMs = cand.coerceIn(durationMs * 0.38, durationMs * 0.72)
        }
        val lowXfMs = if (anyBeatOk) (barGridMs * 0.16).coerceIn(70.0, 110.0) else 90.0
        val lowXfStartMs = (lowSwapMs - lowXfMs * 0.5).coerceAtLeast(0.0)
        val lowXfEndMs = (lowSwapMs + lowXfMs * 0.5).coerceAtMost(durationMs.toDouble())
        val lowPreDuckMs = if (anyBeatOk) barGridMs.coerceIn(360.0, 900.0) else 700.0
        val lowDuckStartMs = (lowXfStartMs - lowPreDuckMs).coerceAtLeast(0.0)
        val lowDuckSpanMs = (lowXfStartMs - lowDuckStartMs).coerceAtLeast(1.0)
        val lowXfSpanMs = (lowXfEndMs - lowXfStartMs).coerceAtLeast(1.0)

        // Build a reversed, band-passed riser from B's own opening. It swells into the hand-over
        // and reaches zero at the tail start, so B's raw tail stays untouched.
        val riserMs = (durationMs * 0.36).coerceIn(400.0, 4_500.0)
        val riserFrames = (riserMs * sr / 1000L).toInt().coerceIn(0, tailStartFrame)
        val riserStartFrame = (tailStartFrame - riserFrames).coerceAtLeast(0)
        val riserEndFrame = riserStartFrame + riserFrames
        // Match the helper player's gain trim (same clamp range as AuraMixGainController); the
        // tail must end on B with this trim so the hand-off is level-continuous.
        val bScale = if (bMixGain.isFinite()) bMixGain.coerceIn(0.25, 2.0) else 1.0
        val bSettleScale = if (bSettleGain.isFinite()) bSettleGain.coerceIn(0.25, 2.0) else bScale
        val trimSettleStartP = 1.0 - (TRIM_SETTLE_MS / durationMs).coerceIn(0.04, 0.35)
        val aScale = if (aMixGain.isFinite()) aMixGain.coerceIn(0.25, 2.0) else 1.0
        val riserScale = if (riserFrames > 0) {
            val cLpTop = 1.0 - exp(-2.0 * Math.PI * RISER_TOP_HZ / sr)
            val cLpBot = 1.0 - exp(-2.0 * Math.PI * RISER_BOTTOM_HZ / sr)
            val top = DoubleArray(ch)
            val bot = DoubleArray(ch)
            var sumSq = 0.0
            for (j in 0 until riserFrames) {
                val src = (riserFrames - 1 - j).coerceIn(0, bBuffer.frames - 1)
                var mono = 0.0
                for (c in 0 until ch) {
                    val x = bBuffer.rawSample(bOffset + src, c) * bScale
                    top[c] += cLpTop * (x - top[c])
                    bot[c] += cLpBot * (x - bot[c])
                    mono += top[c] - bot[c]
                }
                mono /= ch
                sumSq += mono * mono
            }
            val rms = sqrt(sumSq / riserFrames.coerceAtLeast(1))
            if (rms > 1e-5) (RISER_RMS / rms).coerceIn(0.10, 3.0) else 0.0
        } else {
            0.0
        }
        val riserTop = DoubleArray(ch)
        val riserBot = DoubleArray(ch)
        val riserLpTopCoef = 1.0 - exp(-2.0 * Math.PI * RISER_TOP_HZ / sr)
        val riserLpBotCoef = 1.0 - exp(-2.0 * Math.PI * RISER_BOTTOM_HZ / sr)

        // Compatible songs get a light bar sway (0.22) so the middle still reads as a newly
        // arranged section; harmonically/stylistically opposing songs alternate more clearly.
        // v100: audio-reactive sidechain keyed off A's actual low-band transients. It runs in
        // parallel with the beat-grid pulse so syncopated/off-grid kicks still duck B musically.
        val kickAttackCoef = 1.0 - exp(-1.0 / (sr * 0.006))
        val kickReleaseCoef = 1.0 - exp(-1.0 / (sr * 0.16))
        val kickPeakDecay = exp(-1.0 / (sr * 2.4))
        val kickPulseDecay = exp(-1.0 / (sr * 0.18))
        var kickEnv = 0.0
        var kickPeak = 0.02
        var audioKickPulse = 0.0
        var audioKickHits = 0
        val crDepthTarget = if (callResponse) 0.46 else 0.22
        var peakMid = 0.0
        var peakAll = 0.0
        var riserPeak = 0.0

        for (i in 0 until frames) {
            val p = i.toDouble() / (frames - 1).coerceAtLeast(1)
            if (i % 32 == 0) {
                // A's top end closes gradually like a DJ low-pass; B opens from a thin pad to full.
                val aClose = smooth01((p - 0.28) / 0.48)
                val aFc = fA0 * (fA1 / fA0).pow(aClose)
                aCoef = 1.0 - exp(-2.0 * Math.PI * aFc / sr)
                val bLpOpen = smooth01((p - 0.045) / 0.50)
                val bLpFc = fBLp0 * (fBLp1 / fBLp0).pow(bLpOpen)
                bLpCoef = 1.0 - exp(-2.0 * Math.PI * bLpFc / sr)
                val bHpOpen = smooth01((p - 0.06) / 0.56)
                val bHpFc = fBHp0 * (fBHp1 / fBHp0).pow(bHpOpen)
                bHpCoef = 1.0 - exp(-2.0 * Math.PI * bHpFc / sr)
            }
            val tMs = i * 1000.0 / sr
            // A holds full level through Act 1/2, then leaves on a cosine curve over the final third.
            val aG = 1.0 - cosineFade((p - 0.62) / 0.36)
            // B slips in earlier than v98 and reaches full body before the hand-over.
            val bEnter = smooth01((p - 0.045) / 0.11)
            val bBody = 0.26 + 0.74 * smooth01((p - 0.11) / 0.44)
            val bG = bEnter * bBody

            // Low-end hand-over envelopes (in bridge milliseconds).
            val aLowG: Double
            val bLowG: Double
            when {
                tMs <= lowDuckStartMs -> {
                    aLowG = 1.0
                    bLowG = 0.0
                }
                tMs < lowXfStartMs -> {
                    val u = smooth01((tMs - lowDuckStartMs) / lowDuckSpanMs)
                    aLowG = 1.0 - 0.88 * u
                    bLowG = 0.0
                }
                tMs < lowXfEndMs -> {
                    val u = ((tMs - lowXfStartMs) / lowXfSpanMs).coerceIn(0.0, 1.0)
                    val c = 0.5 - 0.5 * cos(Math.PI * u)
                    aLowG = 0.12 * (1.0 - c)
                    bLowG = c
                }
                else -> {
                    aLowG = 0.0
                    bLowG = 1.0
                }
            }
            val mixScale = 1.0 - 0.08 * smooth01(min(aG, bG) / 0.60)

            // Beat phase helpers.
            var pulseA = 0.0
            if (aBeatOk) {
                val rel = positiveMod(tMs - aGridOffset, aGridMs)
                val inv = 1.0 - rel / aGridMs
                pulseA = inv * inv
            }
            var pulseB = 0.0
            if (bBeatOk) {
                val rel = positiveMod(tMs - bGridOffset, bGridMs)
                val inv = 1.0 - rel / bGridMs
                pulseB = inv * inv
            }
            val pumpGate = smooth01((p - 0.10) / 0.10) *
                (1.0 - smooth01((p - (tailStartP - 0.10)) / 0.10))
            // Sidechain key: follow A's kick while A leads, cross to B's grid during hand-over.
            val gridSwitch = when {
                aBeatOk && bBeatOk -> smooth01((p - 0.56) / 0.14)
                bBeatOk -> 1.0
                else -> 0.0
            }
            val gridPulse = if (aBeatOk && bBeatOk) {
                pulseA * (1.0 - gridSwitch) + pulseB * gridSwitch
            } else if (bBeatOk) {
                pulseB
            } else {
                pulseA
            }
            val aWeave = 1.0 - 0.10 * pulseA * pumpGate

            var crA = 1.0
            var crB = 1.0
            if (anyBeatOk && barMs > 0.0) {
                // Bar-by-bar dialogue: even bars lead with A, odd bars lead with B. The weights
                // are mean-preserving (crA + crB == 2) and fade out before the hand-over.
                val barPhase = (tMs - barGridOffset) / barMs
                val barFrac = barPhase - floor(barPhase)
                val barIdx = floor(barPhase).toInt()
                val edge = smooth01((barFrac - 0.86) / 0.14)
                val evenBar = ((barIdx % 2) + 2) % 2 == 0
                val bLead = if (evenBar) edge else 1.0 - edge
                val depth = crDepthTarget *
                    smooth01((p - 0.20) / 0.08) * (1.0 - smooth01((p - 0.80) / 0.12))
                val half = depth * 0.5
                crA = 1.0 + half * (1.0 - 2.0 * bLead)
                crB = 1.0 + half * (2.0 * bLead - 1.0)
            }

            val tailW = smooth01((p - tailStartP) / max(1e-6, 1.0 - tailStartP))
            // v102: settle the bridge-only trim toward B's normal player gain during the last
            // ~1.5 s, so the hand-over to the promoted helper is level-continuous in both
            // loudness-on and loudness-off modes.
            val settleW = smooth01((p - trimSettleStartP) / max(1e-6, 1.0 - trimSettleStartP))
            val bScaleNow = bScale + (bSettleScale - bScale) * settleW
            val aFrame = aOffset + i
            val bFrame = bOffset + i
            val inRiser = riserFrames > 0 && i in riserStartFrame until riserEndFrame
            var riserEnv = 0.0
            if (inRiser) {
                val j = i - riserStartFrame
                val u = j.toDouble() / (riserFrames - 1).coerceAtLeast(1)
                riserEnv = u.pow(2.2) * (1.0 - smooth01((u - 0.93) / 0.07))
                val src = (riserFrames - 1 - j).coerceIn(0, bBuffer.frames - 1)
                for (c in 0 until ch) {
                    val x = bBuffer.rawSample(bOffset + src, c) * bScale
                    riserTop[c] += riserLpTopCoef * (x - riserTop[c])
                    riserBot[c] += riserLpBotCoef * (x - riserBot[c])
                }
            }
            // Step 1: render/analyze A's two stem bands first so the sidechain envelope can key
            // off the current low-band transient before B is mixed.
            for (c in 0 until ch) {
                val rawA = aBuffer.rawSample(aFrame, c) * aScale
                // Split A into <125 Hz (two cascaded one-poles for a steeper low band) and the rest;
                // low + rest reconstructs rawA exactly, so at p=0 (A untouched) the bridge matches
                // the live main player sample-for-sample.
                aLow1[c] += lowCoef * (rawA - aLow1[c])
                aLow2[c] += lowCoef * (aLow1[c] - aLow2[c])
                val aLow = aLow2[c]
                val aRest = rawA - aLow
                val aHighF: Double
                if (p > 0.26) {
                    aLp[c] += aCoef * (aRest - aLp[c])
                    aHighF = aLp[c]
                } else {
                    // Prime the sweep filter with the un-filtered rest so entering the sweep is
                    // continuous (no step at p=0.26).
                    aLp[c] = aRest
                    aHighF = aRest
                }
                aLowNow[c] = aLow
                aHighNow[c] = aHighF
            }
            var lowMono = 0.0
            for (c in 0 until ch) {
                val v = abs(aLowNow[c])
                if (v > lowMono) lowMono = v
            }
            val envBefore = kickEnv
            kickEnv += (if (lowMono > kickEnv) kickAttackCoef else kickReleaseCoef) * (lowMono - kickEnv)
            val rise = (kickEnv - envBefore) / (kickPeak + 1e-6)
            if (rise > 0.085) {
                audioKickPulse = max(audioKickPulse, smooth01((rise - 0.085) / 0.22))
                audioKickHits++
            } else {
                audioKickPulse *= kickPulseDecay
            }
            kickPeak = max(max(kickPeak * kickPeakDecay, kickEnv), 0.02)
            // v100: combine grid-locked pulse with audio-reactive A-kick pulse. max() avoids
            // double-counting when the grid and the real kick agree.
            val scPulse = max(gridPulse, audioKickPulse * 0.92)
            val bWeave = 1.0 - 0.32 * scPulse * pumpGate

            // Step 2: B stem (optionally WSOLA-aligned v101) + dual-stem mix.
            for (c in 0 until ch) {
                val aLow = aLowNow[c]
                val aHighF = aHighNow[c]
                val rawBOrig = bBuffer.rawSample(bFrame, c) * bScaleNow
                val rawB = if (bStemBuffer != null) bStemBuffer.rawSample(i, c) * bScaleNow else rawBOrig
                // B: same low split; its mid/high goes through the thin -> full band-open sweep.
                bLow1[c] += lowCoef * (rawB - bLow1[c])
                bLow2[c] += lowCoef * (bLow1[c] - bLow2[c])
                val bLow = bLow2[c]
                val bRest = rawB - bLow
                bLp[c] += bLpCoef * (bRest - bLp[c])
                val bHigh = bRest - bLp[c]
                bHp[c] += bHpCoef * (bHigh - bHp[c])
                val bF = bHp[c]
                val aPart = (aHighF * aG + aLow * aLowG) * aWeave * crA
                val bPart = (bF * bG + bLow * bLowG) * bWeave * crB
                var mix = (aPart + bPart) * mixScale
                if (inRiser) {
                    val band = (riserTop[c] - riserBot[c]) * riserScale
                    val riserSample = band * riserEnv
                    mix += riserSample
                    if (abs(riserSample) > riserPeak) riserPeak = abs(riserSample)
                }
                // Tail morphs to the original raw B at the same timeline and loudness trim as the
                // helper player (not filtered/stretched), so the complementary hand-off is
                // sample- and level-continuous even when v101 WSOLA aligned the intro stem.
                val bTail = rawBOrig
                val y = mix * (1.0 - tailW) + bTail * tailW
                out[i * ch + c] = y.toFloat()
                val ay = abs(y)
                if (ay > peakAll) peakAll = ay
                if (p >= 0.22 && p <= tailStartP - 0.10 && ay > peakMid) peakMid = ay
            }
        }
        if (peakAll < 1e-4) return null
        // v96: never normalise the whole bridge; that would step the level at both seams.
        // If A+B overlap peaks, apply a smooth mid-bridge dip only where the layers coexist,
        // keeping the first/last 300 ms untouched for seamless joins.
        val dip = if (peakMid > 0.98) (1.0 - 0.96 / peakMid).coerceIn(0.0, 0.45) else 0.0
        val bytes = frames * ch * 2
        val bb = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val p = i.toDouble() / (frames - 1).coerceAtLeast(1)
            val g = if (dip > 0.0) {
                val w = smooth01((p - 0.12) / 0.15) *
                    (1.0 - smooth01((p - (tailStartP - 0.12)) / 0.12))
                1.0 - dip * w
            } else {
                1.0
            }
            for (c in 0 until ch) {
                val v = (out[i * ch + c].toDouble() * g * 32767.0).roundToInt().coerceIn(-32768, 32767)
                bb.putShort(v.toShort())
            }
        }
        bb.flip()
        val buffer = AuraMixHeadBuffer(sr, ch, frames + sr / 4)
        buffer.append(bb)
        if (buffer.frames < frames) {
            buffer.markFailed("bridge buffer short ${buffer.frames}/$frames")
            return null
        }
        buffer.markClosed()
        AuraMixDiag.log(
            "vocal bridge v99 rendered frames=$frames mode=${if (callResponse) "call-response" else "weave"} " +
                "aScale=${((aScale * 100).roundToInt() / 100.0)} bScale=${((bScale * 100).roundToInt() / 100.0)} " +
                "gridA=${(aGridMs * 10).roundToInt() / 10.0}/${(aGridOffset * 10).roundToInt() / 10.0} " +
                "gridB=${(bGridMs * 10).roundToInt() / 10.0}/${(bGridOffset * 10).roundToInt() / 10.0} " +
                "lowSwap=${lowSwapMs.roundToInt()}ms xf=${lowXfMs.roundToInt()}ms preDuck=${lowPreDuckMs.roundToInt()}ms " +
                "riser=${riserFrames * 1000L / sr}ms/${((riserPeak * 100).roundToInt() / 100.0)} " +
                "wsola=${if (bStemBuffer != null) "on" else "off"} scHits=$audioKickHits " +
                "peakMid=${((peakMid * 100).roundToInt() / 100.0)} dip=${((dip * 100).roundToInt() / 100.0)}",
        )
        return buffer
    }

    private fun smooth01(x: Double): Double {
        val c = x.coerceIn(0.0, 1.0)
        return c * c * (3.0 - 2.0 * c)
    }

    /** Cosine fade: 1 at x<=0, 0 at x>=1, smooth at both ends. */
    private fun cosineFade(x: Double): Double {
        val c = x.coerceIn(0.0, 1.0)
        return 0.5 - 0.5 * cos(Math.PI * c)
    }

    private fun positiveMod(x: Double, m: Double): Double {
        if (m <= 0.0 || !x.isFinite()) return 0.0
        val r = x % m
        return if (r < 0.0) r + m else r
    }
}