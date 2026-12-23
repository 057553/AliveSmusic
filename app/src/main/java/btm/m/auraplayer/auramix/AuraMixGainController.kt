package btm.m.auraplayer.auramix

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow

/**
 * Lock-free control surface between the main-thread AuraMix planner and the audio-thread
 * gain stage. Fade-out is expressed as media-time bounds, so the PCM envelope is exact even
 * when the renderer writes audio ahead of the AudioTrack playback head.
 */
class AuraMixGainController {
    data class FadeOutCommand(val seq: Long, val startUs: Long, val endUs: Long)
    data class FadeInCommand(val seq: Long, val durationMs: Int)

    /**
     * Overlap-mix command: inside the same media-time window as the armed fade-out, the PCM
     * processor adds [buffer]'s head frames (B) on top of the fading current stream (A) with an
     * equal-power curve, so both tracks are audible at once. [bGain] carries B's loudness match.
     */
    data class HeadMixCommand(
        val seq: Long,
        val buffer: AuraMixHeadBuffer,
        val startUs: Long,
        val endUs: Long,
        val bGain: Double,
        /** v84: frames of leading silence skipped at the start of the head buffer. */
        val startFrameOffset: Int = 0,
        /** v84: 3-band EQ-swap fusion (bass late, highs early) instead of plain full-band crossfade. */
        val eqFusion: Boolean = true,
        /** v92: beat-locked fusion (bass swap on a beat, sidechain pump, beat-gated entry). */
        val beatMash: Boolean = false,
        val beatMs: Double = 0.0,
        val beatAnchorUs: Long = 0L,
        val nextBeatMs: Double = 0.0,
        val nextBeatAnchorUs: Long = 0L,
        val bassSwapAtUs: Long = 0L,
        val bassSwapLenUs: Long = 0L,
        /** v93: 0..1 timbre/style distance between the two tracks; adaptive fusion curve. */
        val styleDistance: Double = 0.0,
    )

    /**
     * v86 seamless hand-off gate: a media-time ramp (1 -> 0) applied AFTER every other gain and
     * independent of stream-change/flush cleanup. It lets the audio thread close the current
     * track's output exactly on its media clock (matching the audible playback head) while a
     * pre-aligned helper player takes over the next track, so no flush/seek gap is ever heard.
     */
    data class HandoffGateCommand(val seq: Long, val startUs: Long, val endUs: Long)

    /**
     * v88 smart-source replan bridge: when a source switch or replan cancels an overlap that is
     * already audible (or armed inside the renderer look-ahead), the audio thread must not drop
     * the head mix instantly. It fades the old head out and restores A's full spectrum over
     * [durationMs] from the exact envelope state it had reached, then clears the old commands.
     */
    data class ReplanBridgeCommand(val seq: Long, val durationMs: Int)

    /**
     * v96 vocal-aware arranged bridge: inside [startUs, endUs] the processor replaces P1's output
     * with the pre-rendered [buffer] (A outro + B intro arrangement) and hands over to the
     * pre-aligned helper at the end. [gain] is a linear trim (normally 1.0).
     */
    data class VocalBridgeCommand(
        val seq: Long,
        val buffer: AuraMixHeadBuffer,
        val startUs: Long,
        val endUs: Long,
        val gain: Double = 1.0,
    )

    @Volatile var loudnessEnabled: Boolean = false
        private set
    @Volatile var targetLufs: Double = TARGET_LUFS
        private set
    @Volatile var offlineGainDb: Double = Double.NaN
    /**
     * v98: bridge-only static trim used when global loudness matching is off. The helper player
     * must reproduce the exact tail gain of the arranged bridge (B trim) even without global
     * normalisation; the processor applies this as a fixed norm target while loudness is off.
     * Cleared by [setLoudness] when the helper is promoted to the main player, so B later glides
     * back to its normal unity level.
     */
    @Volatile var fixedGainDb: Double = Double.NaN
        private set

    /** Sample rate / channel count of the PCM the main processor is actually rendering. */
    @Volatile var inputSampleRate: Int = 0
    @Volatile var inputChannels: Int = 0

    @Volatile internal var fadeOut: FadeOutCommand? = null
    @Volatile internal var headMix: HeadMixCommand? = null
    @Volatile internal var vocalBridge: VocalBridgeCommand? = null
    @Volatile internal var pendingFadeIn: FadeInCommand? = null
    @Volatile internal var cancelRevision: Long = 0L
    @Volatile internal var replanBridge: ReplanBridgeCommand? = null
    @Volatile internal var vocalBridgeRevision: Long = 0L

    /** v86 hand-off gate state (audio thread reads these directly every block). */
    @Volatile internal var handoffGate: HandoffGateCommand? = null
    @Volatile var handoffActive: Boolean = false
        private set
    @Volatile var handoffStayMuted: Boolean = false
        private set
    /** Set by AuraMixManager; invoked from the audio thread when the stream changes mid hand-off. */
    @Volatile var streamChangeHook: (() -> Unit)? = null
    /**
     * v86: when false, shared audio side channels (visualizer waveform, AuraSing, smart-style
     * reporting, USB status) are skipped for this player. Helper players start muted here and
     * are enabled when they are promoted to the active player.
     */
    @Volatile var sideChannelsEnabled: Boolean = true
    private val handoffSequence = AtomicLong()
    private val bridgeSequence = AtomicLong()

    /**
     * Bumped by [clearHeadMix] so the audio thread drops the head mix it already picked up.
     * Separate from [cancelRevision] because clearing the head must not disturb the armed fade-out.
     */
    @Volatile internal var headRevision: Long = 0L

    /** Window of the last armed fade-out; survives [consumeFadeOut] so head mix can still attach. */
    @Volatile private var armedFadeStartUs: Long = -1L
    @Volatile private var armedFadeEndUs: Long = -1L

    /** Written by the audio thread only when the PCM fade envelope is actually active. */
    @Volatile internal var audioEnvelopeActive: Boolean = false

    /**
     * v84: number of head-mix frames already rendered in the current overlap window (written by
     * the audio thread once per PCM block; reset to 0 whenever a head mix is armed). When the
     * player lands on the next item before our own hand-off seek fires, this tells the planner
     * exactly where in the head the listener already is, so the corrective seek continues from
     * there instead of replaying the track from its beginning.
     */
    @Volatile var headMixRenderedFrames: Int = 0
        private set

    /** v96: frames of the arranged bridge already rendered (used when landing early on next). */
    @Volatile var vocalBridgeRenderedFrames: Int = 0
        private set

    /** A's live output RMS in dBFS (input RMS + loudness gain), written by the audio thread. */
    @Volatile var liveOutputRmsDb: Float = Float.NaN

    private val sequence = AtomicLong()

    /** True while any PCM gain stage work is needed; false keeps the original passthrough path. */
    val isActive: Boolean
        get() = loudnessEnabled || fixedGainDb.isFinite() || fadeOut != null || pendingFadeIn != null || headMix != null ||
            vocalBridge != null || audioEnvelopeActive || handoffActive || handoffStayMuted || handoffGate != null

    fun setLoudness(enabled: Boolean, target: Double = targetLufs) {
        loudnessEnabled = enabled
        targetLufs = target.coerceIn(-30.0, -8.0)
        // v98: a promoted helper must not keep the bridge-only trim forever; the processor
        // smoothly releases from its current normGain to the normal target.
        fixedGainDb = Double.NaN
        if (!enabled) offlineGainDb = Double.NaN
    }

    fun setOfflineGain(gainDb: Double?) {
        offlineGainDb = if (gainDb != null && gainDb.isFinite()) {
            gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        } else {
            Double.NaN
        }
    }

    fun setFixedGain(gainDb: Double?) {
        fixedGainDb = if (gainDb != null && gainDb.isFinite()) {
            gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        } else {
            Double.NaN
        }
    }

    /**
     * Arm the fade-out early (when the plan is known) so the audio thread sees the command
     * before it writes the fade region ahead of the AudioTrack playback head.
     */
    fun armFadeOut(fadeStartMs: Long, fadeEndMs: Long) {
        if (fadeEndMs <= fadeStartMs) return
        val startUs = (fadeStartMs * 1_000L).coerceAtLeast(0L)
        val endUs = (fadeEndMs * 1_000L).coerceAtLeast(startUs + 1L)
        replanBridge = null
        armedFadeStartUs = startUs
        armedFadeEndUs = endUs
        fadeOut = FadeOutCommand(sequence.incrementAndGet(), startUs, endUs)
        audioEnvelopeActive = true
    }

    /** Armed when the transition is committed; consumed by the next audio sink flush. */
    fun armFadeIn(fadeInMs: Int) {
        replanBridge = null
        pendingFadeIn = FadeInCommand(sequence.incrementAndGet(), fadeInMs.coerceIn(40, 12_000))
        audioEnvelopeActive = true
    }

    fun armTransition(fadeStartMs: Long, fadeEndMs: Long, fadeInMs: Int) {
        armFadeOut(fadeStartMs, fadeEndMs)
        armFadeIn(fadeInMs)
    }

    /**
     * Arm a true overlap transition: fade-out window plus the next track's head PCM mixed in.
     * The head command is published first so the audio thread never sees the fade-out without
     * its matching overlap data.
     */
    fun armOverlapTransition(
        fadeStartMs: Long,
        fadeEndMs: Long,
        buffer: AuraMixHeadBuffer,
        bGain: Double,
        startFrameOffset: Int = 0,
        beatMash: Boolean = false,
        beatMs: Double = 0.0,
        beatAnchorUs: Long = 0L,
        nextBeatMs: Double = 0.0,
        nextBeatAnchorUs: Long = 0L,
        bassSwapAtUs: Long = 0L,
        bassSwapLenUs: Long = 0L,
        styleDistance: Double = 0.0,
    ) {
        if (fadeEndMs <= fadeStartMs) return
        val startUs = (fadeStartMs * 1_000L).coerceAtLeast(0L)
        val endUs = (fadeEndMs * 1_000L).coerceAtLeast(startUs + 1L)
        replanBridge = null
        armedFadeStartUs = startUs
        armedFadeEndUs = endUs
        headMixRenderedFrames = 0
        headMix = HeadMixCommand(
            seq = sequence.incrementAndGet(), buffer = buffer, startUs = startUs, endUs = endUs,
            bGain = if (bGain.isFinite()) bGain.coerceIn(GAIN_LINEAR_MIN, GAIN_LINEAR_MAX) else 1.0,
            startFrameOffset = startFrameOffset.coerceAtLeast(0),
            beatMash = beatMash, beatMs = beatMs, beatAnchorUs = beatAnchorUs,
            nextBeatMs = nextBeatMs, nextBeatAnchorUs = nextBeatAnchorUs,
            bassSwapAtUs = bassSwapAtUs, bassSwapLenUs = bassSwapLenUs,
            styleDistance = if (styleDistance.isFinite()) styleDistance.coerceIn(0.0, 1.0) else 0.0,
        )
        fadeOut = FadeOutCommand(sequence.incrementAndGet(), startUs, endUs)
        audioEnvelopeActive = true
    }

    /**
     * Attach (or upgrade) the head mix to a fade-out that is already armed for the same window.
     * The armed fade-out command itself may already have been consumed by the audio thread, so
     * the window is remembered separately. Returns false when the armed window is different.
     */
    fun armHeadMixOnly(
        fadeStartMs: Long,
        fadeEndMs: Long,
        buffer: AuraMixHeadBuffer,
        bGain: Double,
        startFrameOffset: Int = 0,
        beatMash: Boolean = false,
        beatMs: Double = 0.0,
        beatAnchorUs: Long = 0L,
        nextBeatMs: Double = 0.0,
        nextBeatAnchorUs: Long = 0L,
        bassSwapAtUs: Long = 0L,
        bassSwapLenUs: Long = 0L,
        styleDistance: Double = 0.0,
    ): Boolean {
        val startUs = (fadeStartMs * 1_000L).coerceAtLeast(0L)
        val endUs = (fadeEndMs * 1_000L).coerceAtLeast(startUs + 1L)
        if (armedFadeStartUs != startUs || armedFadeEndUs != endUs) return false
        headMixRenderedFrames = 0
        headMix = HeadMixCommand(
            seq = sequence.incrementAndGet(), buffer = buffer, startUs = startUs, endUs = endUs,
            bGain = if (bGain.isFinite()) bGain.coerceIn(GAIN_LINEAR_MIN, GAIN_LINEAR_MAX) else 1.0,
            startFrameOffset = startFrameOffset.coerceAtLeast(0),
            beatMash = beatMash, beatMs = beatMs, beatAnchorUs = beatAnchorUs,
            nextBeatMs = nextBeatMs, nextBeatAnchorUs = nextBeatAnchorUs,
            bassSwapAtUs = bassSwapAtUs, bassSwapLenUs = bassSwapLenUs,
            styleDistance = if (styleDistance.isFinite()) styleDistance.coerceIn(0.0, 1.0) else 0.0,
        )
        audioEnvelopeActive = true
        return true
    }

    internal fun publishHeadMixRendered(frames: Int) {
        headMixRenderedFrames = frames.coerceAtLeast(0)
    }

    internal fun publishVocalBridgeRendered(frames: Int) {
        vocalBridgeRenderedFrames = frames.coerceAtLeast(0)
    }

    /**
     * v96: arm the arranged vocal bridge. Clears any stale head-mix/fade-out so the processor
     * renders only the bridge buffer during [startMs, endMs]; the hand-off gate is armed later
     * with the bridge-specific short ramp.
     */
    fun armVocalBridge(startMs: Long, endMs: Long, buffer: AuraMixHeadBuffer, gain: Double = 1.0) {
        if (endMs <= startMs) return
        val startUs = (startMs * 1_000L).coerceAtLeast(0L)
        val endUs = (endMs * 1_000L).coerceAtLeast(startUs + 1L)
        replanBridge = null
        if (fadeOut != null) fadeOut = null
        if (pendingFadeIn != null) pendingFadeIn = null
        if (headMix != null) {
            headMix = null
            headRevision++
        }
        vocalBridgeRenderedFrames = 0
        vocalBridge = VocalBridgeCommand(
            seq = sequence.incrementAndGet(),
            buffer = buffer,
            startUs = startUs,
            endUs = endUs,
            gain = if (gain.isFinite()) gain.coerceIn(GAIN_LINEAR_MIN, GAIN_LINEAR_MAX) else 1.0,
        )
        armedFadeStartUs = startUs
        armedFadeEndUs = endUs
        audioEnvelopeActive = true
    }

    fun clearVocalBridge() {
        if (vocalBridge == null) return
        vocalBridge = null
        vocalBridgeRevision++
        vocalBridgeRenderedFrames = 0
    }

    fun clearHeadMix() {
        if (headMix == null) return
        headMix = null
        headRevision++
    }

    fun cancelTransition() {
        val hadWork = fadeOut != null || pendingFadeIn != null || headMix != null || vocalBridge != null ||
            audioEnvelopeActive || replanBridge != null
        fadeOut = null
        pendingFadeIn = null
        replanBridge = null
        if (headMix != null) {
            headMix = null
            headRevision++
        }
        if (vocalBridge != null) {
            vocalBridge = null
            vocalBridgeRevision++
            vocalBridgeRenderedFrames = 0
        }
        armedFadeStartUs = -1L
        armedFadeEndUs = -1L
        if (hadWork) cancelRevision++
    }

    /**
     * v88: smoothly release whatever overlap envelope is currently armed/audible. The audio thread
     * keeps its latched head buffer without a revision bump, ramps old B out and A back to full
     * over [durationMs], then drops the old commands itself. Used when smart source switching
     * replaces a track and the mix has to be re-glued to the new source.
     */
    fun beginBridgeRelease(durationMs: Int = REPLAN_BRIDGE_MS) {
        val active = fadeOut != null || pendingFadeIn != null || headMix != null ||
            vocalBridge != null || audioEnvelopeActive
        if (!active) return
        replanBridge = ReplanBridgeCommand(bridgeSequence.incrementAndGet(), durationMs.coerceIn(80, 600))
        fadeOut = null
        pendingFadeIn = null
        // Deliberately no headRevision / cancelRevision bump: the audio thread owns the latched
        // activeHeadMix buffer until the bridge ramp finishes.
        headMix = null
        if (vocalBridge != null) {
            // The arranged bridge cannot be re-glued to another source; drop it immediately.
            vocalBridge = null
            vocalBridgeRevision++
            vocalBridgeRenderedFrames = 0
        }
        armedFadeStartUs = -1L
        armedFadeEndUs = -1L
        audioEnvelopeActive = true
    }

    /** v88: mark the hand-off gate armed (stream-change mute hook) without starting its ramp yet. */
    fun prepareHandoffGate() {
        handoffActive = true
        handoffStayMuted = false
    }

    /**
     * v86: arm the media-time hand-off gate window [startMs, endMs]. The audio thread ramps its
     * master gain linearly 1 -> 0 across that window (and stays 0 past endMs until cleared).
     */
    fun armHandoffGateWindow(startMs: Long, endMs: Long) {
        if (endMs <= startMs) return
        val startUs = (startMs * 1_000L).coerceAtLeast(0L)
        val endUs = (endMs * 1_000L).coerceAtLeast(startUs + 1L)
        handoffGate = HandoffGateCommand(handoffSequence.incrementAndGet(), startUs, endUs)
        handoffStayMuted = false
        handoffActive = true
    }

    /** Hold the hand-off gate closed immediately (used when the renderer advances early). */
    fun forceHandoffMuteNow() {
        handoffActive = true
        handoffStayMuted = true
    }

    /** Drop the hand-off gate entirely so the player's output returns to full gain at once. */
    fun clearHandoffGate() {
        if (!handoffActive && !handoffStayMuted && handoffGate == null) return
        handoffGate = null
        handoffActive = false
        handoffStayMuted = false
        handoffSequence.incrementAndGet()
    }

    /** Called from the audio thread on stream change: cut the old output at once and notify the planner. */
    internal fun notifyStreamChangedDuringHandoff() {
        if (!handoffActive) return
        if (!handoffStayMuted) handoffStayMuted = true
        streamChangeHook?.invoke()
    }

    internal fun consumeFadeOut(seq: Long) {
        if (fadeOut?.seq == seq) fadeOut = null
    }

    internal fun consumeFadeIn(seq: Long) {
        if (pendingFadeIn?.seq == seq) pendingFadeIn = null
    }

    companion object {
        const val REPLAN_BRIDGE_MS = 160
        const val MIN_GAIN_DB = -12.0
        const val MAX_GAIN_DB = 6.0
        const val TARGET_LUFS = -16.0
        private val GAIN_LINEAR_MIN = 10.0.pow(MIN_GAIN_DB / 20.0)
        private val GAIN_LINEAR_MAX = 10.0.pow(MAX_GAIN_DB / 20.0)
    }
}