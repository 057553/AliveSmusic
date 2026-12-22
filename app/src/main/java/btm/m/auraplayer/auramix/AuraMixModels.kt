package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** The transition modes exposed by AuraMix. OFF preserves Media3's normal item transition. */
enum class AuraMixMode { OFF, TRADITIONAL, SMART }

/** v97: adaptive-duration gear. All gears keep the same smooth hand-off; they differ in how much
 *  of the outro/intro is used for the arranged bridge and how late the bridge may enter. */
enum class AuraMixAdaptiveTier { COMPACT, BALANCED, LONG }

data class AudioFeatures(
    val durationMs: Long,
    val contentStartMs: Long,
    val contentEndMs: Long,
    val leadingSilenceMs: Long,
    val trailingSilenceMs: Long,
    val rmsDb: Double,
    val peakDb: Double,
    val confidence: Double,
    val loudnessLufs: Double = Double.NaN,
    val bpm: Double = 0.0,
    val beatConfidence: Double = 0.0,
    val firstBeatMs: Long = -1L,
    val lastBeatMs: Long = -1L,
    /** v93: energy share of the <180 Hz band (0..1); measured offline from decoded PCM. */
    val lowBandRatio: Double = 0.0,
    /** v93: energy share of the 180 Hz–2.4 kHz band (0..1). */
    val midBandRatio: Double = 0.0,
    /** v93: energy share of the >2.4 kHz band (0..1). */
    val highBandRatio: Double = 0.0,
    /** v93: fraction of active 20 ms windows that contain a fresh transient onset (0..1). */
    val onsetRate: Double = 0.0,
    /**
     * v95: absolute media-time (ms) where the final/outro section starts, measured from the
     * decoded tail contour. 0 = no clear sustained outro (planner falls back to beats).
     */
    val outroStartMs: Long = 0L,
    /**
     * v96: first sustained sung-vocal start in the analysed HEAD window (absolute media ms).
     * 0 = not confidently detected (planner falls back to energy/beat adaptive mode).
     */
    val vocalStartMs: Long = 0L,
    /**
     * v96: end of the last sustained sung-vocal phrase in the analysed TAIL window (absolute
     * media ms). 0 = not confidently detected.
     */
    val vocalEndMs: Long = 0L,
    /** v96: detector confidence (0..1) for the vocal boundary above. */
    val vocalConfidence: Double = 0.0,
) {
    val analyzable: Boolean get() = confidence >= .45 && durationMs > 0
    val hasLoudness: Boolean get() = loudnessLufs.isFinite() && loudnessLufs > -70.0
    val beatReliable: Boolean get() = beatConfidence >= .42 && bpm in 55.0..190.0
    val hasStyleProfile: Boolean get() = lowBandRatio + midBandRatio + highBandRatio > 0.01
}

enum class TransitionStrategy { CUT, CROSSFADE }

/**
 * v96/v97: vocal-aware arrangement bridge. P1's last vocal ends at [altoVocalEndMs]; v97 lets a
 * short settle pad pass before [bridgeStartMs] so A's own outro is not cut in on too early. The
 * next player is pre-positioned at [joinStartMs] and after [bridgeMs] continues naturally to its
 * first vocal at [vocalStartMs] (with the decoded entry guard already covered by the helper).
 */
data class VocalBridgePlan(
    val bridgeStartMs: Long,
    val bridgeEndMs: Long,
    val joinStartMs: Long,
    val vocalStartMs: Long,
    val altoVocalEndMs: Long,
    val bridgeMs: Long,
)

data class TransitionPlan(
    val strategy: TransitionStrategy,
    val overlapMs: Long,
    val fadeOutMs: Long,
    val fadeInMs: Long,
    val reason: String,
    val fadeStartMs: Long? = null,
    val fadeEndMs: Long? = null,
    val nextStartMs: Long = 0L,
    val beatMatched: Boolean = false,
    /** v92: beat-locked dynamic fusion (beat swap + beat pumping) when both songs share a tempo. */
    val beatMash: Boolean = false,
    /** v92: tempo of the current track (ms per beat); > 0 when its beat grid is usable. */
    val beatMs: Double = 0.0,
    /** v92: media-time anchor of an audible beat of the current track (usually the aligned fade end). */
    val beatAnchorMs: Long = 0L,
    /** v92: tempo of the next track (ms per beat); used to land its first beat on the current grid. */
    val nextBeatMs: Double = 0.0,
    /** v93: 0 = similar timbre/density, 1 = clearly different style; drives the fusion curve. */
    val styleDistance: Double = 0.0,
    /** v96: non-null when the transition is a vocal-aware arranged bridge. */
    val vocalBridge: VocalBridgePlan? = null,
) {
    val enabled get() = strategy == TransitionStrategy.CROSSFADE && overlapMs > 0
    companion object { val CUT = TransitionPlan(TransitionStrategy.CUT, 0, 0, 0, "cut") }
}

/** Equal-power gains keep perceived loudness steadier than a linear ramp. */
object CrossfadeCurve {
    fun gains(progress: Double): Pair<Double, Double> {
        val p = progress.coerceIn(0.0, 1.0)
        val fadeOut = cos(p * PI * .5)
        val fadeIn = cos((1.0 - p) * PI * .5)
        return fadeOut to fadeIn
    }
}

object TransitionPlanner {
    fun plan(
        mode: AuraMixMode,
        configuredMs: Long,
        current: AudioFeatures?,
        next: AudioFeatures?,
        adaptiveDuration: Boolean = false,
        allowVocalBridge: Boolean = true,
        adaptiveTier: AuraMixAdaptiveTier = AuraMixAdaptiveTier.LONG,
    ): TransitionPlan {
        if (mode == AuraMixMode.OFF) return TransitionPlan.CUT
        val configured = configuredMs.coerceIn(120L, 12_000L)
        if (mode == AuraMixMode.TRADITIONAL) {
            val duration = current?.durationMs?.takeIf { it > 0 } ?: 0L
            val start = (duration - configured).coerceAtLeast(0L)
            return TransitionPlan(TransitionStrategy.CROSSFADE, configured, configured, configured, "traditional", start,
                duration, 0L)
        }
        if (current == null || next == null || !current.analyzable || !next.analyzable) return TransitionPlan.CUT
        if (current.durationMs < 2_000 || next.durationMs < 1_500) return TransitionPlan.CUT

        // v96: vocal-aware arranged bridge — takes precedence over energy/outro adaptive mode when
        // both boundaries are confidently detected and enough instrumental material exists.
        if (adaptiveDuration && allowVocalBridge) {
            buildVocalBridgePlan(current, next, adaptiveTier)?.let { return it }
        }

        // Use real content boundaries. Silent tails/heads are excluded from the overlap so a
        // quiet ending does not get mixed with a quiet beginning and create a perceived dropout.
        val availableCurrent = current.contentEndMs.coerceAtLeast(0L)
        val availableNext = (next.durationMs - next.contentStartMs).coerceAtLeast(0L)
        val contentEnd = current.contentEndMs.coerceIn(0L, current.durationMs)
        var fadeEnd = contentEnd
        val contentStart = current.contentStartMs.coerceIn(0L, current.durationMs)
        val bothBeats = current.beatReliable && next.beatReliable
        val tempoDiff = abs(current.bpm - next.bpm)
        val tempoClose = bothBeats && tempoDiff <= max(2.5, max(current.bpm, next.bpm) * 0.025)
        // v95: "自适应" duration follows the decoded outro contour when one is clearly present;
        // otherwise it falls back to a comfortable two-bar (tempo-matched) / four-beat window.
        // v94's 1-bar cap made the hand-off feel rushed and starved the muted helper player of
        // pre-roll, so a fixed preset now always honours the user's chosen duration again.
        // The lower bound (5 s) guarantees the helper has >4.2 s to buffer/align and the
        // final EQ hand-off completes before the 760 ms hand-off gate starts (no switch dip).
        val beatAMs = if (current.beatReliable) 60_000.0 / current.bpm else 0.0
        val outroLenMs = current.outroStartMs
            .takeIf { it in contentStart until contentEnd }
            ?.let { contentEnd - it } ?: 0L
        val tierMinMs = adaptiveMinMs(adaptiveTier)
        val tierMaxMs = adaptiveMaxMs(adaptiveTier)
        val tempoCloseBeats = when (adaptiveTier) {
            AuraMixAdaptiveTier.COMPACT -> 8.0
            AuraMixAdaptiveTier.BALANCED -> 12.0
            AuraMixAdaptiveTier.LONG -> 16.0
        }
        val adaptiveRawMs = when {
            outroLenMs in 3_600L..18_000L -> {
                if (beatAMs > 0.0) {
                    val beats = (outroLenMs / beatAMs).roundToLong().coerceIn(4L, 48L)
                    (beats * beatAMs).roundToLong()
                } else {
                    outroLenMs
                }
            }
            tempoClose -> (tempoCloseBeats * beatAMs).roundToLong()
            beatAMs > 0.0 -> (4.0 * beatAMs).roundToLong()
            else -> 5_200L
        }
        val adaptiveWindowMs = adaptiveRawMs.coerceIn(tierMinMs, tierMaxMs)
        val targetMs = if (adaptiveDuration) adaptiveWindowMs else configured
        val overlap = min(targetMs, min(availableCurrent, availableNext))
        if (overlap < 240L) return TransitionPlan.CUT
        val fadeOut = min(overlap, max(240L, overlap))
        val fadeIn = min(overlap, max(240L, overlap))
        var beatEndAligned = false

        // v92: snap the window end onto the current track's last usable beat whenever its beat
        // grid is reliable. The next track's head is beat-aligned separately when arming, so even
        // mismatched-tempo pairs start their blend on a real beat instead of an arbitrary point.
        if (current.beatReliable) {
            val beatMs = 60_000.0 / current.bpm
            val beatStep = beatMs.roundToLong().coerceAtLeast(1L)
            var lastBeat = current.lastBeatMs
            if (lastBeat > contentEnd && lastBeat > 0L) {
                val steps = (lastBeat - contentEnd + beatStep - 1L) / beatStep
                lastBeat -= steps * beatStep
            }
            if (lastBeat in contentStart..contentEnd &&
                lastBeat - contentStart >= fadeOut &&
                contentEnd - lastBeat <= max(overlap, (beatMs * 1.5).toLong())
            ) {
                fadeEnd = lastBeat
                beatEndAligned = true
            }
        }
        val fadeStart = (fadeEnd - fadeOut).coerceAtLeast(contentStart)
        val actualFade = (fadeEnd - fadeStart).coerceAtLeast(0L)
        if (actualFade < 240L) return TransitionPlan.CUT
        // The next decoder starts at the first active frame. Starting earlier would reintroduce
        // the detected head silence into the overlap and make the transition sound delayed.
        val nextStart = next.contentStartMs.coerceIn(0L, next.durationMs)
        val beatAnchor = if (beatEndAligned && current.beatReliable) fadeEnd else 0L
        val reason = when {
            beatEndAligned && tempoClose -> "beat-mixed"
            beatEndAligned && bothBeats -> "beat-synced"
            beatEndAligned -> "beat-aligned"
            else -> "content-boundaries"
        }
        return TransitionPlan(
            TransitionStrategy.CROSSFADE,
            actualFade,
            actualFade,
            min(actualFade, fadeIn),
            reason,
            fadeStart,
            fadeEnd,
            nextStart,
            beatMatched = beatEndAligned && bothBeats,
            beatMash = beatEndAligned && tempoClose,
            beatMs = if (beatEndAligned && current.beatReliable) 60_000.0 / current.bpm else 0.0,
            beatAnchorMs = beatAnchor,
            nextBeatMs = if (next.beatReliable) 60_000.0 / next.bpm else 0.0,
            styleDistance = styleDistance(current, next),
        )
    }

    /**
     * v93: coarse stylistic distance from the decoded tail/head timbre profiles. A large value
     * means the two songs differ in spectral balance, transient density or overall level; the
     * PCM stage then shortens the period where both full mixes are audible and leans harder on
     * filter-like band handoff + envelope-sidechain glue so the pair reads as one transition
     * instead of two songs playing at once.
     */
    /** v95/v97 adaptive-duration bounds; per-tier bounds keep the dual-player hand-off fed. */
    const val MIN_ADAPTIVE_MS = 5_000L
    const val MAX_ADAPTIVE_MS = 9_000L

    /** v96/v97 vocal bridge bounds. v97 allows longer bridges and delays the entry into the outro. */
    const val MIN_VOCAL_BRIDGE_MS = 4_500L
    const val MAX_VOCAL_BRIDGE_MS = 18_000L
    const val MIN_VOCAL_CONFIDENCE = 0.28
    const val BRIDGE_TAIL_GUARD_MS = 300L
    /** v97: keep the bridge/hand-off clear of B's first detected vocal (detector smoothing + breath). */
    const val VOCAL_ENTRY_GUARD_MS = 240L

    private fun adaptiveMinMs(tier: AuraMixAdaptiveTier): Long = when (tier) {
        AuraMixAdaptiveTier.COMPACT -> 4_500L
        AuraMixAdaptiveTier.BALANCED -> 5_200L
        AuraMixAdaptiveTier.LONG -> 6_000L
    }

    private fun adaptiveMaxMs(tier: AuraMixAdaptiveTier): Long = when (tier) {
        AuraMixAdaptiveTier.COMPACT -> 9_000L
        AuraMixAdaptiveTier.BALANCED -> 13_000L
        AuraMixAdaptiveTier.LONG -> 15_000L
    }

    private fun vocalBridgeMaxMs(tier: AuraMixAdaptiveTier): Long = when (tier) {
        AuraMixAdaptiveTier.COMPACT -> 9_500L
        AuraMixAdaptiveTier.BALANCED -> 13_500L
        AuraMixAdaptiveTier.LONG -> MAX_VOCAL_BRIDGE_MS
    }

    /** v97: how long A's own outro plays after the last vocal before the bridge takes over. */
    private fun bridgeSettleMs(tier: AuraMixAdaptiveTier): Long = when (tier) {
        AuraMixAdaptiveTier.COMPACT -> 900L
        AuraMixAdaptiveTier.BALANCED -> 1_500L
        AuraMixAdaptiveTier.LONG -> 2_100L
    }

    private fun bridgeFallbackTargetMs(tier: AuraMixAdaptiveTier): Long = when (tier) {
        AuraMixAdaptiveTier.COMPACT -> 7_500L
        AuraMixAdaptiveTier.BALANCED -> 10_000L
        AuraMixAdaptiveTier.LONG -> 13_500L
    }

    private fun buildVocalBridgePlan(
        current: AudioFeatures,
        next: AudioFeatures,
        tier: AuraMixAdaptiveTier,
    ): TransitionPlan? {
        if (current.vocalConfidence < MIN_VOCAL_CONFIDENCE || next.vocalConfidence < MIN_VOCAL_CONFIDENCE) return null
        val contentStart = current.contentStartMs.coerceIn(0L, current.durationMs)
        val contentEnd = current.contentEndMs.coerceIn(0L, current.durationMs)
        val vocalEnd = current.vocalEndMs
        val vocalStart = next.vocalStartMs
        if (vocalEnd <= contentStart + 4_000L || vocalEnd >= contentEnd) return null
        if (vocalStart <= next.contentStartMs || vocalStart > next.durationMs - 1_000L) return null
        val rawTailRoom = contentEnd - vocalEnd - BRIDGE_TAIL_GUARD_MS
        if (rawTailRoom < MIN_VOCAL_BRIDGE_MS) return null
        // v100: elastic entry/tail. A clearly shaped outro (starts after the last vocal and is
        // not just trailing silence) keeps the breathing settle pad and, on the LONG gear with a
        // compatible tempo/timbre, may use up to 20 s of structured outro. Tracks without a clear
        // outro shape enter the bridge sooner instead of leaving an unstructured tail hanging.
        val hasOutroShape = current.outroStartMs > 0L &&
            current.outroStartMs >= vocalEnd + 600L &&
            current.outroStartMs <= contentEnd - 1_500L
        val baseSettle = bridgeSettleMs(tier)
        val desiredSettle = if (hasOutroShape) {
            baseSettle + ((rawTailRoom - 4_000L).coerceAtLeast(0L) * 0.045)
                .toLong().coerceIn(0L, 900L)
        } else {
            (baseSettle * 0.68).toLong().coerceAtLeast(600L)
        }
        val settleMs = min(desiredSettle, (rawTailRoom - MIN_VOCAL_BRIDGE_MS).coerceAtLeast(0L))
        val bridgeStart = vocalEnd + settleMs
        val tailAvail = rawTailRoom - settleMs
        // v97: finish the bridge a little before the detected first vocal, then let the aligned
        // helper carry B's own short pre-vocal breath into the vocal without any gate on it.
        val bBridgeEnd = vocalStart - VOCAL_ENTRY_GUARD_MS
        if (bBridgeEnd <= next.contentStartMs) return null
        val introAvail = bBridgeEnd - next.contentStartMs
        if (introAvail < MIN_VOCAL_BRIDGE_MS || tailAvail < MIN_VOCAL_BRIDGE_MS) return null
        val beatMs = if (current.beatReliable) 60_000.0 / current.bpm
            else if (next.beatReliable) 60_000.0 / next.bpm else 0.0
        val style = styleDistance(current, next)
        // v96: very different tempi or timbres keep the short 2-bar arrangement so the two
        // instrumental layers do not fight each other for the whole bridge.
        val tempoConflict = current.beatReliable && next.beatReliable &&
            abs(current.bpm - next.bpm) > max(4.0, max(current.bpm, next.bpm) * 0.06)
        val elasticCap = if (tier == AuraMixAdaptiveTier.LONG && hasOutroShape && !tempoConflict && style < 0.42) {
            20_000L
        } else {
            vocalBridgeMaxMs(tier)
        }
        val limit = min(min(introAvail, tailAvail), elasticCap)
        val beatsMenu = if (tempoConflict || style > 0.62) listOf(8, 6, 4)
            else listOf(40, 36, 32, 28, 24, 20, 18, 16, 14, 12, 10, 8, 6, 4)
        var bridgeMs = 0L
        if (beatMs >= 240.0 && beatMs <= 1_200.0) {
            for (beats in beatsMenu) {
                val candidate = (beats * beatMs).roundToLong()
                if (candidate in MIN_VOCAL_BRIDGE_MS..limit) { bridgeMs = candidate; break }
            }
        }
        if (bridgeMs <= 0L) {
            bridgeMs = min(bridgeFallbackTargetMs(tier), limit)
        }
        if (bridgeMs < MIN_VOCAL_BRIDGE_MS) return null
        val bridgeEnd = bridgeStart + bridgeMs
        if (bridgeEnd > contentEnd - BRIDGE_TAIL_GUARD_MS) return null
        val joinStart = bBridgeEnd - bridgeMs
        if (joinStart < next.contentStartMs) return null
        return TransitionPlan(
            strategy = TransitionStrategy.CROSSFADE,
            overlapMs = bridgeMs,
            fadeOutMs = bridgeMs,
            fadeInMs = bridgeMs,
            reason = "vocal-bridge",
            fadeStartMs = bridgeStart,
            fadeEndMs = bridgeEnd,
            nextStartMs = joinStart,
            beatMatched = false,
            beatMash = false,
            beatMs = if (current.beatReliable) 60_000.0 / current.bpm else 0.0,
            beatAnchorMs = 0L,
            nextBeatMs = if (next.beatReliable) 60_000.0 / next.bpm else 0.0,
            styleDistance = style,
            vocalBridge = VocalBridgePlan(
                bridgeStartMs = bridgeStart,
                bridgeEndMs = bridgeEnd,
                joinStartMs = joinStart,
                vocalStartMs = vocalStart,
                altoVocalEndMs = vocalEnd,
                bridgeMs = bridgeMs,
            ),
        )
    }

    private fun styleDistance(current: AudioFeatures, next: AudioFeatures): Double {
        if (!current.hasStyleProfile || !next.hasStyleProfile) return 0.0
        val bandDelta = (abs(current.lowBandRatio - next.lowBandRatio) +
            abs(current.midBandRatio - next.midBandRatio) +
            abs(current.highBandRatio - next.highBandRatio)) * 0.5
        val onsetDelta = (abs(current.onsetRate - next.onsetRate) / 0.14).coerceIn(0.0, 1.0)
        val energyDelta = (abs(current.rmsDb - next.rmsDb) / 18.0).coerceIn(0.0, 1.0)
        return (bandDelta.coerceIn(0.0, 1.0) * 0.45 + onsetDelta * 0.35 + energyDelta * 0.20)
            .coerceIn(0.0, 1.0)
    }
}