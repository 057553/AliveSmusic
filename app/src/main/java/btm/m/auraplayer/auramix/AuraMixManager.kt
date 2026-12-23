package btm.m.auraplayer.auramix

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Plans smart transitions and loudness matching on the existing Media3 queue.
 *
 * AuraMix deliberately keeps one audible renderer: two independent ExoPlayer AudioTracks cannot
 * share a sample clock and the handoff caused a stall after the progress bar moved to the next
 * item. All audible changes are expressed as sample-accurate PCM gain in [AuraAudioProcessor];
 * player/user volume is never touched here, so the sleep timer, fade-in/out transport and mute
 * watchdog keep working exactly as before.
 *
 * Since v78 the transition is a true overlap mix (QQ-Music style): shortly before the fade window
 * the next track's head is decoded silently into an [AuraMixHeadBuffer]; inside the window
 * AuraAudioProcessor outputs `A * cos(pπ/2) + B * sin(pπ/2)` so both tracks sound at once, then the
 * main player seeks into the next track right after the part of its head that already played. If
 * anything about the head decode is unavailable or fails, the transition falls back to the v77
 * sequential fade-out → seek → fade-in.
 *
 * v79: with overlap mixing on, the window is no longer the short configured fade length but the
 * last [OVERLAP_WINDOW_MS] of the current track, so the two songs start blending well before the
 * end instead of only at the switch itself.
 *
 * v80: the head is captured by [AuraMixHeadSource] (plain MediaExtractor + MediaCodec on a worker
 * thread) instead of a second ExoPlayer, and the window is [OVERLAP_WINDOW_MS] = 5 s. An overlap is
 * only armed once that buffer is complete and verified; if it is not ready shortly before the
 * window, the transition is re-planned as the short sequential crossfade, so the current track is
 * never faded out for a head that cannot be heard.
 */
@UnstableApi
class AuraMixManager(
    private val context: Context,
    private val main: ExoPlayer,
    /** Shared data source (resolve + cache) used to read a remote next track's head; null = local only. */
    private val headDataSourceFactory: DataSource.Factory?,
    val settings: AuraMixSettings,
    private val scope: CoroutineScope,
    /** v86: service bridge that can pre-play the next track on a muted helper player and swap to it. */
    private val handoffHost: HandoffHost? = null,
    /** v86: gain controller wired to the processor of [main]; defaults to the shared settings gain. */
    private val gainController: AuraMixGainController? = null,
    /** v86 hand-off: feature cache inherited from the previous manager so loudness never resets. */
    private val initialFeatures: Map<String, AudioFeatures>? = null,
) : Player.Listener {
    private val features = ConcurrentHashMap<String, AudioFeatures>()
    private val gain = gainController ?: settings.gain
    private var watcher: Job? = null
    private var analysisJob: Job? = null
    private var loudnessJob: Job? = null
    private var loudnessJobKey: String? = null
    private var loudnessSource: AuraMixHeadSource? = null
    private val loudnessTriedAt = ConcurrentHashMap<String, Long>()
    private val profileStore: LoudnessProfileStore = LoudnessProfileStore.get(context)
    private var analysisKey: String? = null
    private var transition: ActiveTransition? = null
    private var plannedKey: String? = null
    private var plannedPlan: TransitionPlan? = null
    private var armedOutKey: String? = null
    private var overlapArmedKey: String? = null
    private var headJob: HeadJob? = null
    private var featuresVersion = 0
    /** Plan key whose overlap window was abandoned because the head never became ready. */
    private var headFallbackKey: String? = null
    /** Next-track key whose head preparation already failed, with how many attempts were spent. */
    private var headAttemptKey: String? = null
    private var headAttempts = 0
    private var headSpawns = 0
    /** Diagnostic log throttles for the AuraMix test report. */
    private var lastHeadWaitLogAtMs = 0L
    private var lastSnapshotAtMs = 0L
    private var headExhaustLoggedKey: String? = null
    // v92: streaming tail probe (real content end, trailing silence and beat grid of current track).
    private var tailProbeKey: String? = null
    private var tailProbeDoneKey: String? = null
    private var tailProbeSource: AuraMixHeadSource? = null
    private var tailProbeBuffer: AuraMixHeadBuffer? = null
    private var tailProbeWindowStartMs = 0L
    private var tailProbeTotalMs = 0L
    private var tailProbeStartedAtMs = 0L
    // v96: retained tail PCM (last 30 s, adaptive mode) for the arranged vocal bridge.
    private var tailPcmKey: String? = null
    private var tailPcmBuffer: AuraMixHeadBuffer? = null
    private var tailPcmWindowStartMs = 0L
    // v96: silent intro probe of the next track (first 24 s) to find its first vocal boundary.
    private var introProbeKey: String? = null
    private var introProbeDoneKey: String? = null
    private var introProbeSource: AuraMixHeadSource? = null
    private var introProbeBuffer: AuraMixHeadBuffer? = null
    private var introProbeStartedAtMs = 0L
    private var introProbeDurationMs = 0L
    // v96: arranged bridge buffer preparation (composed off the main thread once head+tail are ready).
    private var bridgeJob: Job? = null
    private var bridgeKey: String? = null
    private var bridgeBuffer: AuraMixHeadBuffer? = null
    private var bridgePreparedFor: String? = null
    private var bridgeStartedAtMs = 0L
    /** v99: bumped whenever bridge prep is invalidated so an in-flight compose can never land after a source swap. */
    private var bridgeGeneration = 0L
    // v98: bridge-only loudness alignment + harmonic/stylistic routing results for this pair.
    private var bridgeTrimDb = 0.0
    private var bridgeHelperGainDb: Double? = null
    private var bridgeMode = "weave"
    private var bridgeKeySim = 1.0
    private data class BridgeRenderResult(
        val buffer: AuraMixHeadBuffer?,
        val aRmsDb: Double,
        val bRmsDb: Double,
        val appliedTrimDb: Double,
        val totalGainDb: Double,
        /** v102: B's normal player gain after the bridge-only trim settles (helper hand-over). */
        val helperGainDb: Double,
        val aScale: Double,
        val keySim: Double,
        val callResponse: Boolean,
        val bBeatMs: Double,
        val bBeatOffsetMs: Double,
        /** v101: "off" / "on scale=..." / "failed" for the diagnostic log. */
        val wsola: String,
    )
    /** Route key for which the vocal bridge failed/aborted; standard adaptive runs for this pair. */
    private var noBridgeRouteKey: String? = null
    private companion object {
        /** Arm the fade-out at most this long before its window starts. */
        const val ARM_LEAD_MS = 8_000L
        /** An armed fade that never commits must not keep the stream muted. */
        const val ARMED_GRACE_MS = 400L
        /** Start pre-decoding the next track's head at most this long before the window. */
        const val HEAD_PREP_LEAD_MS = 32_000L
        /**
         * Length of the overlap window when true overlap mixing is on: the two tracks start
         * blending this long before the current one ends.
         */
        const val OVERLAP_WINDOW_MS = 5_000L
        /** Never allocate a head buffer larger than this (high sample rates); fall back instead. */
        const val HEAD_BUFFER_MAX_BYTES = 16L * 1024L * 1024L
        /** A head that is still not ready this close to the window aborts the overlap attempt. */
        const val HEAD_READY_DEADLINE_MS = 300L
        /** A head that cannot be prepared is retried at most this often per next track. */
        const val MAX_HEAD_ATTEMPTS = 2
        /** Absolute cap on head decodes per next track, whatever re-plans happen in between. */
        const val MAX_HEAD_SPAWNS = 6
        /**
         * v84 smart entry: the head decode always grabs this much extra audio beyond the mix
         * window so leading silence can be detected and skipped before the overlap starts.
         */
        const val HEAD_LEAD_MARGIN_MS = 3_000L
        /** v92: a freshly spawned head decode gets this long before the late-window deadline can abort it. */
        const val FRESH_HEAD_GRACE_MS = 2_500L
        /** v92: allow arming/joining an overlap window that has just started when the head became ready late. */
        const val LATE_ARM_MIN_REMAIN_MS = 900L
        /** v92: analyse the current streaming track's last 12 s from this remaining-time window. */
        const val TAIL_PROBE_MAX_REMAINING_MS = 90_000L
        const val TAIL_PROBE_WINDOW_MS = 12_000L
        /** v96/v97: adaptive/vocal mode decodes the last 38 s so a later, longer bridge still fits. */
        const val TAIL_PROBE_WINDOW_VOCAL_MS = 38_000L
        /** v96: intro probe decodes the first 24 s of the next track to find its first vocal. */
        const val INTRO_PROBE_WINDOW_MS = 28_000L
        const val INTRO_PROBE_MAX_REMAINING_MS = 75_000L
        const val INTRO_PROBE_MIN_REMAINING_MS = 12_000L
        /** v96: vocal bridge ends on a short complementary gate so B's first vocal is untouched. */
        const val VOCAL_BRIDGE_RAMP_LEAD_MS = 240L
        const val VOCAL_BRIDGE_RAMP_MS = 200L
        /**
         * v85: issue the hand-off seek this much BEFORE the fade window ends (capped at 3 % of the
         * window, min 20 ms). At that point the current track is already ≈ -26 dB and the mixed
         * head is at full level, so cutting the last few dozen milliseconds is inaudible — while
         * the wider window guarantees the 20 ms watcher tick never misses it and lets ExoPlayer
         * fall back to natural end-of-item advance. The resume point is computed from the audible
         * position, so the next track continues exactly where the mixed head stopped.
         */
        const val HANDOFF_MAX_LEAD_MS = 150L
        const val HANDOFF_LEAD_PERMILLE = 30L
        const val HANDOFF_FADE_IN_MS = 25

        // ---- v86 zero-gap dual-player hand-off ----
        /** Start closing the old player's hand-off gate this long before the overlap window ends (media/audible time). */
        const val HANDOFF_RAMP_START_LEAD_MS = 760L
        /** Length of the complementary crossfade: old player's gate 1 -> 0 while the helper ramps 0 -> 1. */
        const val HANDOFF_RAMP_MS = 300L
        /** After the ramp finishes, wait this much audible progress before swapping the player proxy. */
        const val HANDOFF_SWAP_MARGIN_MS = 35L
        /**
         * v102: helper volume ticks run on the main looper every ~20 ms while the main player's
         * hand-off gate runs on the audio clock. Lead the helper curve by one tick so a late poll
         * never leaves the complementary sum below unity during the crossfade.
         */
        const val HANDOFF_VOLUME_LEAD_MS = 20L
        /**
         * Helper content alignment tolerance before / during the crossfade.
         * v91: 20 ms was tighter than remote seek jitter (~20-40 ms), which made the aligner issue a
         * correction seek every 260 ms until the gate deadline and left the helper BUFFERING at cut
         * time (audible v85 fallback). 40 ms is below the audible position-jump threshold for the
         * next song's intro while still locking after 1-3 correction seeks.
         */
        const val HANDOFF_ALIGN_TOLERANCE_MS = 40L
        const val HANDOFF_ALIGN_MAX_ERR_MS = 90L
        /** Minimum time between helper correction seeks while pre-aligning it behind the muted stream. */
        const val HANDOFF_ALIGN_STEP_GUARD_MS = 260L
        /** v91: stop issuing correction seeks this long before the gate so the helper can settle READY. */
        const val HANDOFF_ALIGN_STOP_LEAD_MS = 1_000L
        /** v91: hard go/no-go deadline before the gate window is committed to the main AudioTrack. */
        const val HANDOFF_READY_DEADLINE_LEAD_MS = 420L
        const val HANDOFF_ALIGN_MAX_SEEKS = 5
        const val HANDOFF_ALIGN_STARTUP_COMP_MS = 45L
        const val HANDOFF_ALIGN_COMP_MAX_MS = 260L
        /** Emergency fast ramp when the main renderer advances to the next stream before our swap. */
        const val HANDOFF_FAST_RAMP_MS = 80L
        /** Abort the dual-player hand-off if the swap has not completed this long after the ramp started. */
        const val HANDOFF_RAMP_TIMEOUT_MS = 1_500L
        /** v88: arm the hand-off gate only this close to its ramp so late source switches can still cancel it cleanly. */
        const val HANDOFF_GATE_ARM_LEAD_MS = 600L
        /** v88: minimum remaining time for re-gluing a full overlap mix after a source replacement. */
        const val MIN_REGLUE_WINDOW_MS = 1_200L
        /** v88: grace before a new late window starts so the bridge release finishes first. */
        const val LATE_REGLUE_LEAD_MS = 90L
        /** v88: minimum remaining time for a short sequential fade re-glue; below it let the track end naturally. */
        const val MIN_REGLUE_SEQ_MS = 350L
        /** v88: wait budget before a late re-glued window so a freshly spawned head can decode. */
        const val REPLAN_DECODE_LEAD_MS = 1_200L
        /** v88: manager-side guard that keeps arming paused while the audio thread runs the 160 ms bridge. */
        const val REPLAN_BRIDGE_GUARD_MS = 200L
        /** v88: keep the prepared next head / bridge alive while a replaced source briefly rebuffers. */
        const val REPLAN_HOLD_MS = 3_000L
    }
    private var observedCurrentKey: String? = null
    private var lastLoudnessConfig: Pair<Boolean, Double>? = null
    @Volatile private var synchronizing = false

    // ---- v86 helper player state ----
    private var helper: ExoPlayer? = null
    private var helperGain: AuraMixGainController? = null
    /** This pair's helper could not be prepared: the legacy v85 seek hand-off handles it. */
    private var helperFailed = false
    private var helperAlignCompMs = HANDOFF_ALIGN_STARTUP_COMP_MS
    private var helperAlignLastSeekAtMs = 0L
    private var helperAlignLastErrMs = 0L
    private var helperAlignSeeks = 0
    private var helperAlignedLocked = false
    private var helperPlaying = false
    /** v91: a seamless current-source helper swap is preparing; freeze planning until it commits/aborts. */
    @Volatile private var sourceSwapPending = false
    private var handoffRampStarted = false
    private var handoffRampStartAtMs = 0L
    private var handoffRampTargetVolume = 1f
    private var handoffFastRampUntilMs = 0L
    /** v88: true once the delayed hand-off gate window has been pushed to the gain controller. */
    private var handoffGateArmed = false
    /** v88: frozen start of a shortened late overlap window for the current plannedKey. */
    private var lateWindowStartMs = 0L
    private var lateWindowPlanKey: String? = null
    /** v93: geometry/route of the frozen late window so feature-version replans don't move it. */
    private var lateWindowBaseStartMs = -1L
    private var lateWindowEndMs = -1L
    private var lateWindowRouteKey: String? = null
    /** v88: wall-clock until which the watcher must not re-arm while the audio thread releases an old overlap. */
    @Volatile private var replanBridgeUntilMs = 0L
    /** v88: wall-clock until which a brief post-replacement BUFFERING must not cancel the next head/bridge. */
    @Volatile private var replanHoldUntilMs = 0L
    /** v88: window that was playing when a smart source switch triggered a re-plan (for head continuity). */
    private var replanOldStartMs = 0L
    private var replanOldEndMs = 0L
    private var replanOldOverlapMs = 0L
    /** v88: lead before a late window starts; longer when the replacement head still has to decode. */
    private var replanLateLeadMs = LATE_REGLUE_LEAD_MS
    @Volatile private var closed = false

    /** 是否正在做跨曲淡变（仅用于看门狗/视觉状态；主音量本身不再被压低）。 */
    val isTransitioning: Boolean get() = transition != null || synchronizing

    private data class ActiveTransition(
        val currentKey: String,
        val nextKey: String,
        val nextMediaId: String,
        val plan: TransitionPlan,
        val nextIndex: Int,
        val startedAtMs: Long,
        /** True when the next track's head is being mixed under the fading tail (overlap mix). */
        var overlapMix: Boolean = false,
        /** Wall clock when the hand-off seek was issued (0 until then), used for the diag log. */
        var handoffAtMs: Long = 0L,
        /** v84: leading-silence frames skipped at the start of the mixed head buffer. */
        var headSkipFrames: Int = 0,
        /** v84: the same skip expressed in milliseconds (added to the hand-off seek target). */
        var headOnsetMs: Long = 0L,
    )

    /** v92: prepared beat-fusion parameters forwarded to the PCM processor. */
    private data class BeatCommand(
        val beatMash: Boolean,
        val beatMs: Double,
        val beatAnchorUs: Long,
        val nextBeatMs: Double,
        val nextBeatAnchorUs: Long,
        val bassSwapAtUs: Long,
        val bassSwapLenUs: Long,
    ) {
        fun describe(): String {
            val bpmA = if (beatMs > 0) (60_000.0 / beatMs * 10).roundToInt() / 10.0 else 0.0
            val bpmB = if (nextBeatMs > 0) (60_000.0 / nextBeatMs * 10).roundToInt() / 10.0 else 0.0
            return "mash=$beatMash ${bpmA}/${bpmB}bpm anchor=${beatAnchorUs / 1000}/${nextBeatAnchorUs / 1000}ms " +
                "swap=${bassSwapAtUs / 1000}ms/${bassSwapLenUs / 1000}ms"
        }
    }

    /**
     * Pre-decoded head of the next track. The buffer is filled by [AuraMixHeadSource] (released as
     * soon as it stops writing) and stays alive until the transition finishes/cancels.
     */
    private class HeadJob(
        val nextKey: String,
        val nextStartMs: Long,
        val overlapMs: Long,
        /** How many frames were requested: overlap + smart-entry lead margin. */
        val neededFrames: Int,
        /** How many frames actually get mixed (the overlap window itself). */
        val overlapFrames: Int,
        val buffer: AuraMixHeadBuffer,
        var source: AuraMixHeadSource?,
        /** Kept after the decode thread stops so a running cache warm-up can be cancelled. */
        var warm: AuraMixHeadSource? = null,
        /** v84: computed once the buffer is closed — onset skip and measured head loudness. */
        var statsReady: Boolean = false,
        var onsetFrames: Int = 0,
        var onsetMs: Long = 0L,
        var headRmsDb: Double = Double.NaN,
        /**
         * v88: frames skipped inside the buffer after the onset, used when a source replacement
         * re-glues the overlap mid-window so the already-heard part of the next track is not replayed.
         */
        val startOffsetFrames: Int = 0,
        /** v92: metadata duration of the next track so head analysis can register usable features. */
        val durationMs: Long = 0L,
        /** v92: wall clock when this decode was spawned (protects fresh jobs from instant fallback). */
        val spawnedAtMs: Long = SystemClock.elapsedRealtime(),
        /** v92: beat analysis result of the decoded head (window starts at [nextStartMs]). */
        var beatAnalyzed: Boolean = false,
        var beatInfo: BeatInfo? = null,
        /** v92: extra frames skipped after silence/offset so the next track's beat lands on a beat of A. */
        var beatAlignFrames: Int = 0,
        /**
         * v96: exact-start head for the arranged vocal bridge. Frame 0 maps to [nextStartMs]
         * (the next track's join point), with no onset skip and no beat-alignment skip, so the
         * helper player aligns its content clock exactly to the bridge timeline.
         */
        val exactStart: Boolean = false,
    ) {
        val totalSkipFrames: Int get() = onsetFrames + startOffsetFrames + beatAlignFrames
    }

    init {
        if (!initialFeatures.isNullOrEmpty()) {
            features.putAll(initialFeatures)
            featuresVersion++
        }
        gain.setLoudness(settings.state.value.loudnessMatch, settings.state.value.targetLufs)
        gain.streamChangeHook = {
            scope.launch(Dispatchers.Main.immediate) { onHandoffStreamCut() }
        }
        main.addListener(this)
        applyGainFor(main.currentMediaItem)
        watcher = scope.launch(Dispatchers.Main.immediate) { watch() }
        scope.launch(Dispatchers.IO) {
            profileStore.warmUp()
            withContext(Dispatchers.Main.immediate) {
                if (!closed) applyGainFor(main.currentMediaItem)
            }
        }
    }

    private suspend fun watch() {
        while (scope.isActive) {
            if (SystemClock.elapsedRealtime() < replanBridgeUntilMs) {
                // v88: let the audio thread finish releasing the old overlap before re-planning.
                delay(25)
                continue
            }
            if (sourceSwapPending) {
                // v91: the old player keeps playing untouched while the source-swap helper buffers
                // and aligns; do not arm fades / spawn head decoders for the soon-to-be-replaced player.
                publishRuntime()
                delay(35)
                continue
            }
            val config = settings.state.value
            val loudnessConfig = config.loudnessMatch to config.targetLufs
            if (loudnessConfig != lastLoudnessConfig) {
                lastLoudnessConfig = loudnessConfig
                applyGainFor(main.currentMediaItem)
            }
            if (!config.enabled && !config.loudnessMatch) {
                if (hasPendingMixWork()) cancelTransition()
                // Nothing to plan or measure: suspend until either feature is enabled instead
                // of waking the main thread every 110 ms for the lifetime of the service.
                settings.state.first { it.enabled || it.loudnessMatch }
                lastLoudnessConfig = null
                continue
            }

            val current = main.currentMediaItem
            if (current == null) {
                if (hasPendingMixWork()) cancelTransition()
                delay(110)
                continue
            }
            val currentKey = identity(current)
            if (currentKey != observedCurrentKey) {
                observedCurrentKey = currentKey
                plannedKey = null
                plannedPlan = null
                val active = transition
                if (active == null && SystemClock.elapsedRealtime() < replanHoldUntilMs) {
                    // v88: identity mismatch right after a source replacement (same logical track
                    // from a new provider). Keep the bridge and the prepared next head intact.
                    applyGainFor(current)
                } else if (active == null) {
                    // No committed transition: any fade-out still armed belongs to the previous
                    // track and must not attenuate the new one.
                    cancelArmedFade("current item changed")
                } else if (active.nextKey == currentKey) {
                    // Committed transition landed on the planned next track: keep its fade-in
                    // (and, if the player beat our own hand-off, correct the position first).
                    landOnNext(active)
                } else {
                    cancelTransition()
                }
                applyGainFor(current)
            }

            val activeOn = config.enabled && config.mode != AuraMixMode.OFF &&
                !main.pauseAtEndOfMediaItems && main.repeatMode != Player.REPEAT_MODE_ONE &&
                main.playWhenReady
            if (!activeOn) {
                if (hasPendingMixWork()) cancelTransition()
                if (config.loudnessMatch) scheduleHeadAnalysis(current, currentKey)
                delay(110)
                continue
            }
            if (!main.isPlaying) {
                val activeNow = transition
                if (activeNow != null && identity(current) == activeNow.nextKey) {
                    landOnNext(activeNow)
                }
                if (transition == null && SystemClock.elapsedRealtime() < replanHoldUntilMs &&
                    main.playWhenReady && main.playbackState == Player.STATE_BUFFERING
                ) {
                    // v88: the replaced source is briefly rebuffering (seek/replace flush). Do not
                    // cancel the bridge or discard the already-decoded next head; wait to resume.
                    publishRuntime()
                    delay(50)
                    continue
                }
                if (transition == null) {
                    cancelArmedFade("paused")
                    if (helper != null) releaseHandoffHelper("paused")
                } else if (!handoffRampStarted) {
                    // Keep the muted helper aligned with the paused/buffering main player.
                    helper?.let { h -> if (h.playWhenReady) runCatching { h.pause() } }
                }
                if (config.loudnessMatch) scheduleHeadAnalysis(current, currentKey)
                delay(80)
                continue
            }

            val nextIndex = main.nextMediaItemIndex
            val next = if (nextIndex != C.INDEX_UNSET && nextIndex != main.currentMediaItemIndex &&
                nextIndex in 0 until main.mediaItemCount
            ) {
                main.getMediaItemAt(nextIndex)
            } else {
                null
            }
            val duration = main.duration.takeIf { it > 0L } ?: 0L
            if (next == null || duration <= 0L) {
                if (hasPendingMixWork()) cancelTransition()
                if (config.loudnessMatch) scheduleHeadAnalysis(current, currentKey)
                delay(110)
                continue
            }
            val nextKey = identity(next)
            val routeKey = "$currentKey->$nextKey"
            if (tailPcmKey != null && tailPcmKey != currentKey) {
                tailPcmKey = null
                tailPcmBuffer = null
            }
            if (noBridgeRouteKey != null && noBridgeRouteKey != routeKey) noBridgeRouteKey = null
            val active = transition
            if (active != null && (active.currentKey != currentKey || active.nextKey != nextKey)) {
                cancelTransition()
            }

            driveTailProbe(current, currentKey, duration, config)
            driveIntroProbe(current, currentKey, next, nextKey, duration, config)
            scheduleAnalysis(current, next, currentKey, nextKey)
            if (config.loudnessMatch) scheduleLoudnessMatch(current, next, currentKey, nextKey)
            val planKey = "$currentKey->$nextKey:${config.mode}:${config.autoCalculate}:${config.durationMs}:" +
                "${config.overlapDurationMs}:${config.overlapMix}:${config.adaptiveDuration}:${config.adaptiveTier}:$featuresVersion"
            if (plannedKey != planKey) {
                plannedKey = planKey
                // v93: keep the frozen late window across feature-version replans when the route
                // and base geometry are unchanged; deriveLatePlan invalidates it otherwise.
                plannedPlan = buildPlan(config, current, next, duration, noBridgeRouteKey != routeKey)
                if (headFallbackKey == planKey) plannedPlan = shortSequentialPlan(config, plannedPlan, duration)
                if (bridgePreparedFor != null && bridgePreparedFor != plannedKey &&
                    transition == null && armedOutKey == null
                ) {
                    resetVocalBridgePrep("plan changed")
                }
                val p = plannedPlan
                val tailF = features["$currentKey:${AudioEdge.TAIL.name}"]
                val nextF = features["$nextKey:${AudioEdge.HEAD.name}"]
                AuraMixDiag.log(
                    "plan enabled=${p?.enabled} start=${p?.fadeStartMs} end=${p?.fadeEndMs} overlapMs=${p?.overlapMs} " +
                        "nextStart=${p?.nextStartMs} strategy=${p?.strategy} reason=${p?.reason} " +
                        "beat{mash=${p?.beatMash} bpmA=${p?.beatMs?.takeIf { it > 0 }?.let { (60_000.0 / it * 10).roundToInt() / 10.0 } ?: "-"} " +
                        "bpmB=${p?.nextBeatMs?.takeIf { it > 0 }?.let { (60_000.0 / it * 10).roundToInt() / 10.0 } ?: "-"} anchor=${p?.beatAnchorMs}} " +
                        "style=${((p?.styleDistance ?: 0.0) * 100).roundToInt() / 100.0} " +
                        "vocal{tailEnd=${tailF?.vocalEndMs ?: 0} tailConf=${((tailF?.vocalConfidence ?: 0.0) * 100).roundToInt() / 100.0} " +
                        "headStart=${nextF?.vocalStartMs ?: 0} headConf=${((nextF?.vocalConfidence ?: 0.0) * 100).roundToInt() / 100.0}} " +
                        "bridge=${p?.vocalBridge?.let { "start=${it.bridgeStartMs} end=${it.bridgeEndMs} join=${it.joinStartMs} vocal=${it.vocalStartMs} ms=${it.bridgeMs} settle=${it.bridgeStartMs - it.altoVocalEndMs}" } ?: "-"} " +
                        "noBridge=${noBridgeRouteKey == routeKey} " +
                        "cfg{overlap=${config.overlapMix},auto=${config.autoCalculate},dur=${config.durationMs}," +
                        "overlapDur=${config.overlapDurationMs},adaptive=${config.adaptiveDuration},tier=${config.adaptiveTier},loud=${config.loudnessMatch}} " +
                        "dur=$duration pos=${main.currentPosition} cur=${currentKey.take(56)} next=${nextKey.take(56)}",
                )
            }
            val currentTransition = transition
            val basePlan = plannedPlan
            // v93: always use the frozen late plan while inside its window. The old v92
            // freshHead guard fell back to basePlan while the head job was spawned for the late
            // window (different overlapMs), so ensureHeadJob released it as "plan changed" on
            // every tick and the overlap never got a head buffer.
            // v96: the arranged vocal bridge is never late-derived; if its start was missed the
            // bridge is abandoned in favour of the standard adaptive window.
            val plan = if (currentTransition == null) {
                if (basePlan?.vocalBridge != null) basePlan
                else deriveLatePlan(basePlan, main.currentPosition, plannedKey, routeKey)
            } else {
                basePlan
            }
            if (currentTransition == null) {
                val start = plan?.fadeStartMs
                val end = plan?.fadeEndMs
                if (plan?.enabled == true && start != null && end != null) {
                    val position = main.currentPosition
                    val lateSequential = plan.reason.contains("late-short")
                    val overlapAllowed = config.overlapMix && headFallbackKey != plannedKey && !lateSequential
                    val vocalBridgePlan = plan.vocalBridge
                    if (!config.overlapMix &&
                        (headJob != null || overlapArmedKey != null || gain.headMix != null || gain.vocalBridge != null)
                    ) {
                        // Sub-switch turned off (or no longer eligible): drop the overlap and fall
                        // back to the sequential fade (v77 behaviour) on the next line.
                        cancelArmedFade("overlap disabled")
                    } else if (overlapAllowed) {
                        ensureHeadJob(plan, next, nextKey, start, end, position)
                        if (vocalBridgePlan != null) {
                            ensureVocalBridgeBuffer(plan, next, nextKey, currentKey, start, end, position)
                        }
                    }
                    if (overlapAllowed && armedOutKey == null && position < start &&
                        position >= start - HEAD_READY_DEADLINE_MS &&
                        readyHeadBufferFor(plan, nextKey, start, end) == null &&
                        !(headJob != null && SystemClock.elapsedRealtime() - headJob!!.spawnedAtMs < FRESH_HEAD_GRACE_MS)
                    ) {
                        // v80 ready gate: the head is still missing right before the window, so an
                        // overlap would only fade the current track out into nothing.
                        val why = headState(plan, nextKey, start, end)
                        if (vocalBridgePlan != null) {
                            fallbackNoVocalBridge("head not ready before bridge window ($why)", routeKey)
                            delay(30)
                            continue
                        }
                        headFallbackKey = plannedKey
                        lateWindowStartMs = 0L
                        lateWindowPlanKey = null
                        releaseHeadJob("head not ready before window")
                        plannedPlan = shortSequentialPlan(config, plan, duration)
                        AuraMixDiag.log(
                            "head NOT READY by deadline ($why) pos=$position → sequential fallback " +
                                "${plannedPlan?.fadeStartMs}..${plannedPlan?.fadeEndMs} ms",
                        )
                        delay(30)
                        continue
                    }
                    if (armedOutKey != null && position > end + ARMED_GRACE_MS) {
                        // The fade window passed without the transition committing (queue edit,
                        // next item swapped, pause). Recover the audio instead of staying mute.
                        cancelArmedFade("window passed without commit")
                    } else {
                        // Arm the time-bounded fade-out shortly before the window. The PCM
                        // processor only changes gain once its media timestamps enter the fade
                        // window, so renderer look-ahead no longer clips the start of the fade.
                        if (armedOutKey != plannedKey) {
                            val preWindow = position < start && start - position <= ARM_LEAD_MS
                            val lateJoin = position >= start && position < end - LATE_ARM_MIN_REMAIN_MS
                            var bridgeArmedThisTick = false
                            if (vocalBridgePlan != null) {
                                // v96: arranged bridge is armed with its pre-rendered buffer; it
                                // needs the head buffer ready (for helper alignment) and the
                                // composed bridge buffer ready before start.
                                if (position >= start) {
                                    // Bridge start already passed without an arm: do not fade A
                                    // out mid-outro; drop back to the standard adaptive plan.
                                    fallbackNoVocalBridge("bridge start missed pos=$position", routeKey)
                                } else if (preWindow) {
                                    val prepared = bridgePreparedFor == plannedKey && bridgeBuffer != null
                                    if (prepared) {
                                        val bufB = bridgeBuffer!!
                                        gain.armVocalBridge(start, end, bufB, 1.0)
                                        overlapArmedKey = plannedKey
                                        armedOutKey = plannedKey
                                        bridgeArmedThisTick = true
                                        val bGain = headMixGainFor(next, headJob)
                                        AuraMixDiag.log(
                                            "arm vocal bridge ${start}..${end} ms pos=$position " +
                                                "bridge=${vocalBridgePlan.bridgeMs}ms join=${vocalBridgePlan.joinStartMs} " +
                                                "vocalStart=${vocalBridgePlan.vocalStartMs} bufferFrames=${bufB.frames} " +
                                                "nextStart=${plan.nextStartMs} bGain=${((bGain * 100).roundToInt() / 100.0)} " +
                                                "trim=${(bridgeTrimDb * 10).roundToInt() / 10.0}dB " +
                                                "helperGainDb=${bridgeHelperGainDb?.let { (it * 10).roundToInt() / 10.0 }} " +
                                                "keySim=${(bridgeKeySim * 100).roundToInt() / 100.0} mode=$bridgeMode " +
                                                "headJob=${headJob?.let { "frames=${it.buffer.frames} exact=${it.exactStart}" } ?: "-"}",
                                        )
                                    } else {
                                        val now = SystemClock.elapsedRealtime()
                                        val composing = bridgeJob?.isActive == true && now - bridgeStartedAtMs < FRESH_HEAD_GRACE_MS
                                        if (position >= start - HEAD_READY_DEADLINE_MS && !composing) {
                                            fallbackNoVocalBridge(
                                                "bridge buffer not ready before window (prepared=${bridgePreparedFor == plannedKey} job=${bridgeJob?.isActive == true})",
                                                routeKey,
                                            )
                                        } else if (now - lastHeadWaitLogAtMs >= 1_500L) {
                                            lastHeadWaitLogAtMs = now
                                            AuraMixDiag.log(
                                                "waiting for vocal bridge buffer (ready=${bridgeBuffer != null} " +
                                                    "prepared=${bridgePreparedFor == plannedKey} composing=${bridgeJob?.isActive == true}) " +
                                                    "pos=$position head=${headState(plan, nextKey, start, end)}",
                                            )
                                        }
                                    }
                                }
                            }
                            if (!bridgeArmedThisTick && vocalBridgePlan == null) {
                                if (preWindow || lateJoin) {
                                    val headBuffer = if (overlapAllowed) readyHeadBufferFor(plan, nextKey, start, end) else null
                                    if (headBuffer != null && lateJoin && position >= start) {
                                        // v92: late join — arm with the original window start so the PCM
                                        // processor joins the already-running overlap at the right offset.
                                        val job = headJob
                                        val skipFrames = job?.totalSkipFrames ?: 0
                                        val skipOnsetMs = headSkipMs(job)
                                        val bGain = headMixGainFor(next, job)
                                        val beat = beatCommandFor(plan, job, start, end)
                                        gain.armOverlapTransition(
                                            start, end, headBuffer, bGain, skipFrames,
                                            beatMash = beat?.beatMash == true, beatMs = beat?.beatMs ?: 0.0,
                                            beatAnchorUs = beat?.beatAnchorUs ?: 0L,
                                            nextBeatMs = beat?.nextBeatMs ?: 0.0,
                                            nextBeatAnchorUs = beat?.nextBeatAnchorUs ?: 0L,
                                            bassSwapAtUs = beat?.bassSwapAtUs ?: 0L,
                                            bassSwapLenUs = beat?.bassSwapLenUs ?: 0L,
                                            styleDistance = plan.styleDistance,
                                        )
                                        overlapArmedKey = plannedKey
                                        armedOutKey = plannedKey
                                        AuraMixDiag.log(
                                            "arm overlap mix LATE-JOIN ${start}..${end} ms pos=$position frames=${headBuffer.frames} " +
                                                "skip=$skipFrames onsetMs=$skipOnsetMs bGain=${((bGain * 100).roundToInt() / 100.0)} " +
                                                "beat=${beat?.describe() ?: "smooth"}",
                                        )
                                    } else if (headBuffer != null) {
                                        val job = headJob
                                        val skipFrames = job?.totalSkipFrames ?: 0
                                        val skipOnsetMs = headSkipMs(job)
                                        val bGain = headMixGainFor(next, job)
                                        val beat = beatCommandFor(plan, job, start, end)
                                        gain.armOverlapTransition(
                                            start, end, headBuffer, bGain, skipFrames,
                                            beatMash = beat?.beatMash == true, beatMs = beat?.beatMs ?: 0.0,
                                            beatAnchorUs = beat?.beatAnchorUs ?: 0L,
                                            nextBeatMs = beat?.nextBeatMs ?: 0.0,
                                            nextBeatAnchorUs = beat?.nextBeatAnchorUs ?: 0L,
                                            bassSwapAtUs = beat?.bassSwapAtUs ?: 0L,
                                            bassSwapLenUs = beat?.bassSwapLenUs ?: 0L,
                                            styleDistance = plan.styleDistance,
                                        )
                                        overlapArmedKey = plannedKey
                                        armedOutKey = plannedKey
                                        val offsetNote = buildString {
                                            if ((job?.startOffsetFrames ?: 0) > 0) {
                                                append(" headOffset=${job?.startOffsetFrames}f/${headOffsetMs(job)}ms")
                                            }
                                            if ((job?.beatAlignFrames ?: 0) > 0) {
                                                append(" beatSkip=${job?.beatAlignFrames}f/${headBeatSkipMs(job)}ms")
                                            }
                                            append(" reason=${plan.reason}")
                                        }
                                        AuraMixDiag.log(
                                            "arm overlap mix ${start}..${end} ms pos=$position frames=${headBuffer.frames} " +
                                                "skip=$skipFrames onsetMs=$skipOnsetMs bGain=${((bGain * 100).roundToInt() / 100.0)} " +
                                                "nextStart=${plan.nextStartMs} beat=${beat?.describe() ?: "smooth"}$offsetNote",
                                        )
                                    } else if (!overlapAllowed) {
                                        gain.clearHeadMix()
                                        gain.armFadeOut(start, end)
                                        overlapArmedKey = null
                                        armedOutKey = plannedKey
                                        AuraMixDiag.log("arm fade-out (sequential) ${start}..${end} ms pos=$position")
                                    } else {
                                        val now = SystemClock.elapsedRealtime()
                                        if (now - lastHeadWaitLogAtMs >= 1_500L) {
                                            lastHeadWaitLogAtMs = now
                                            AuraMixDiag.log(
                                                "waiting for head before arming (${headState(plan, nextKey, start, end)}) " +
                                                    "pos=$position armLead=${ARM_LEAD_MS}ms",
                                            )
                                        }
                                    }
                                    // else: overlap wanted but the head is still decoding — arm nothing
                                    // yet, the ready gate above decides what happens at the deadline.
                                } else {
                                    // The plan changed (or arrived inside its own window): a fade
                                    // still armed for the previous plan must not fire at a stale
                                    // position and mute the track. v82: only an ARMED fade is stale
                                    // here — a head pre-decode that is still legitimately running for
                                    // this plan (spawned up to 25 s before the window) must not be
                                    // cancelled, otherwise every spawn is killed before ARM_LEAD.
                                    val hasArmedFade = armedOutKey != null || overlapArmedKey != null ||
                                        gain.fadeOut != null || gain.headMix != null || gain.vocalBridge != null
                                    if (hasArmedFade) {
                                        cancelArmedFade(if (position >= start) "plan arrived inside window" else "plan changed")
                                    }
                                }
                            }
                        }
                        if (armedOutKey == plannedKey && position >= start - 80L && position < end) {
                            begin(plan, next, currentKey, nextKey, nextIndex)
                        }
                    }
                } else {
                    if (headJob != null) releaseHeadJob("no enabled plan")
                    resetVocalBridgePrep("no enabled plan")
                    if (armedOutKey != null || helper != null || handoffRampStarted) cancelArmedFade("no enabled plan")
                }
            } else {
                updateTransition(currentTransition)
                if (closed) return
            }
            publishRuntime()
            delay(if (transition != null) 20 else 75)
        }
    }

    private fun hasPendingMixWork(): Boolean =
        transition != null || armedOutKey != null || headJob != null || gain.headMix != null ||
            gain.vocalBridge != null || bridgeJob?.isActive == true || bridgePreparedFor != null ||
            helper != null || handoffRampStarted || gain.handoffActive

    /**
     * Starts (or stops) the silent pre-decode of the next track's head once the fade window is
     * within [HEAD_PREP_LEAD_MS]. Never blocks the watcher: anything that goes wrong simply
     * leaves [headJob] empty so the transition falls back to the sequential v77 fade.
     */
    private fun ensureHeadJob(
        plan: TransitionPlan,
        next: MediaItem,
        nextKey: String,
        startMs: Long,
        endMs: Long,
        position: Long,
    ) {
        if (overlapArmedKey != null) return
        if (headFallbackKey == plannedKey) return
        if (headAttemptKey != nextKey) {
            headAttemptKey = nextKey
            headAttempts = 0
            headSpawns = 0
        }
        val overlapMs = (endMs - startMs).coerceAtLeast(0L)
        if (overlapMs < 120L) return
        val sampleRate = gain.inputSampleRate
        val channels = gain.inputChannels
        val formatOk = sampleRate in 8_000..192_000 && channels in 1..2
        // v88: when re-gluing inside an already-running window, continue the next track's head from
        // the point the listener already heard instead of replaying its intro.
        // v96: bridge next start is exact, never reglued from a previous window.
        val offsetMs = if (plan.vocalBridge != null) 0L else lateReglueOffsetMs(startMs, endMs)
        val desiredOffsetFrames = if (formatOk && offsetMs > 0L) {
            ((offsetMs * sampleRate + 999L) / 1000L).toInt().coerceAtLeast(0)
        } else {
            0
        }
        val overlapFramesWanted = if (formatOk) {
            ((overlapMs * sampleRate + 999L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            0
        }
        val existing = headJob
        if (existing != null) {
            val buf = existing.buffer
            if (existing.nextKey == nextKey && existing.nextStartMs == plan.nextStartMs &&
                !existing.statsReady && buf.closed && !buf.failed
            ) {
                refreshHeadStats(existing)
            }
            if (!existing.exactStart) ensureBeatAlignment(existing, plan)
            val matches = existing.nextKey == nextKey && existing.nextStartMs == plan.nextStartMs &&
                existing.overlapMs == overlapMs && existing.startOffsetFrames == desiredOffsetFrames &&
                existing.exactStart == (plan.vocalBridge != null)
            val readyFrames = existing.totalSkipFrames + existing.overlapFrames
            val canRebase = !matches && formatOk && existing.nextKey == nextKey &&
                existing.nextStartMs == plan.nextStartMs && existing.overlapMs > overlapMs &&
                existing.statsReady && buf.closed && !buf.failed &&
                !existing.exactStart && plan.vocalBridge == null &&
                buf.frames >= existing.onsetFrames + desiredOffsetFrames + overlapFramesWanted
            if (canRebase) {
                val rebased = HeadJob(
                    nextKey, plan.nextStartMs, overlapMs, existing.neededFrames, overlapFramesWanted,
                    buf, existing.source, existing.warm, true, existing.onsetFrames, existing.onsetMs,
                    existing.headRmsDb, desiredOffsetFrames, existing.durationMs, existing.spawnedAtMs,
                    existing.beatAnalyzed, existing.beatInfo, 0, exactStart = existing.exactStart,
                )
                existing.source = null
                existing.warm = null
                headJob = rebased
                overlapArmedKey = null
                AuraMixDiag.log(
                    "mix replan head rebase window=${existing.overlapMs}->${overlapMs}ms " +
                        "offset=${desiredOffsetFrames}f/${headOffsetMs(rebased)}ms onset=${existing.onsetFrames}f " +
                        "frames=${buf.frames} pos=$position",
                )
            } else {
                when {
                    !matches -> releaseHeadJob("plan changed")
                    buf.failed -> {
                        headAttempts++
                        releaseHeadJob("head decode failed (${buf.failure ?: "unknown"})")
                    }
                    buf.closed && buf.frames < existing.overlapFrames + existing.startOffsetFrames -> {
                        headAttempts++
                        releaseHeadJob(
                            "head ended early frames=${buf.frames}/${existing.overlapFrames + existing.startOffsetFrames}",
                        )
                    }
                    existing.statsReady && buf.frames >= existing.totalSkipFrames + existing.overlapFrames ->
                        releaseHeadSource(
                            existing,
                            "head ready frames=${buf.frames}/${existing.totalSkipFrames + existing.overlapFrames} " +
                                "onset=${existing.onsetFrames} offset=${existing.startOffsetFrames}",
                        )
                    position >= startMs ->
                        releaseHeadJob("window started before head ready frames=${buf.frames}/$readyFrames")
                }
            }
        }
        if (headJob != null) return
        // A head that keeps failing must not spawn a new decode on every watcher tick. Re-planning
        // (features arriving) does not count as a failure, so a healthy head is never starved.
        if (headAttempts >= MAX_HEAD_ATTEMPTS || headSpawns >= MAX_HEAD_SPAWNS) {
            if (headExhaustLoggedKey != nextKey) {
                headExhaustLoggedKey = nextKey
                AuraMixDiag.log(
                    "head attempts exhausted (attempts=$headAttempts spawns=$headSpawns) for next=${nextKey.take(56)} " +
                        "→ waiting for deadline fallback",
                )
            }
            return
        }
        if (position >= startMs || startMs - position > HEAD_PREP_LEAD_MS) return
        if (main.repeatMode == Player.REPEAT_MODE_ONE || main.pauseAtEndOfMediaItems) return
        if (!formatOk) return
        val overlapFrames = overlapFramesWanted.coerceAtLeast(1)
        // v84: decode a little extra so leading silence can be detected and skipped (smart entry).
        val leadMarginFrames = (sampleRate.toLong() * HEAD_LEAD_MARGIN_MS / 1000L).toInt().coerceAtLeast(0)
        val decodeFrames = desiredOffsetFrames + overlapFrames + leadMarginFrames
        // Half a second of headroom so backpressure never hits before readiness is observed.
        val capacityFrames = decodeFrames + sampleRate / 2
        if (capacityFrames.toLong() * channels * 2L > HEAD_BUFFER_MAX_BYTES) {
            AuraMixDiag.log("head predecode skipped: buffer too large (${capacityFrames}f@$sampleRate/$channels)")
            return
        }
        val buffer = AuraMixHeadBuffer(sampleRate, channels, capacityFrames)
        val source = AuraMixHeadSource(context, headDataSourceFactory, buffer, decodeFrames)
        headSpawns++
        if (!source.start(next, plan.nextStartMs)) {
            source.release()
            headAttempts++
            AuraMixDiag.log(
                "head predecode failed to start (attempt=$headAttempts/$MAX_HEAD_ATTEMPTS): ${buffer.failure ?: "unknown"}",
            )
            return
        }
        val nextDurationMs = next.mediaMetadata.durationMs?.takeIf { it > 0L }
            ?: features["${nextKey}:${AudioEdge.HEAD.name}"]?.durationMs?.takeIf { it > 0L } ?: 0L
        headJob = HeadJob(
            nextKey, plan.nextStartMs, overlapMs, decodeFrames, overlapFrames, buffer, source,
            startOffsetFrames = desiredOffsetFrames,
            durationMs = nextDurationMs,
            spawnedAtMs = SystemClock.elapsedRealtime(),
            exactStart = plan.vocalBridge != null,
        )
        val nextUri = next.localConfiguration?.uri
        AuraMixDiag.log(
            "head predecode start spawn=$headSpawns nextStart=${plan.nextStartMs}ms overlap=${overlapMs}ms " +
                "need=$decodeFrames frames (mix=$overlapFrames+offset=$desiredOffsetFrames+lead=$leadMarginFrames) " +
                "sr=$sampleRate ch=$channels pos=$position " +
                "src=${nextUri?.scheme}://${nextUri?.host}${nextUri?.path?.take(28).orEmpty()} " +
                "dataSource=${headDataSourceFactory?.javaClass?.simpleName}",
        )
    }

    /**
     * Human-readable snapshot of the head pre-decode state, used only by the AuraMix diagnostic log
     * so the exported report explains exactly why a transition can or cannot overlap.
     */
    private fun headState(plan: TransitionPlan, nextKey: String, startMs: Long, endMs: Long): String {
        val job = headJob
        if (job == null) {
            return "job=null fallback=${headFallbackKey != null} attempts=$headAttempts/$MAX_HEAD_ATTEMPTS " +
                "spawns=$headSpawns/$MAX_HEAD_SPAWNS gains=${gain.inputSampleRate}Hz/${gain.inputChannels}ch"
        }
        val buf = job.buffer
        val keyMatch = job.nextKey == nextKey && job.nextStartMs == plan.nextStartMs &&
            job.overlapMs == (endMs - startMs).coerceAtLeast(0L)
        val formatMatch = buf.sampleRate == gain.inputSampleRate && buf.channels == gain.inputChannels
        return "job{frames=${buf.frames}/${job.neededFrames + job.onsetFrames} mix=${job.neededFrames} onset=${job.onsetFrames}f/${job.onsetMs}ms offset=${job.startOffsetFrames}f " +
            "rms=${if (job.headRmsDb.isFinite()) ((job.headRmsDb * 10).roundToInt() / 10.0) else "-"} cap=${buf.capacityFrames} closed=${buf.closed} " +
            "failed=${buf.failed} fmt=${buf.sampleRate}Hz/${buf.channels}ch proc=${gain.inputSampleRate}Hz/${gain.inputChannels}ch " +
            "keyMatch=$keyMatch fmtMatch=$formatMatch failure=${buf.failure ?: "-"} " +
            "attempts=$headAttempts/$MAX_HEAD_ATTEMPTS spawns=$headSpawns/$MAX_HEAD_SPAWNS}"
    }

    /**
     * Returns the ready head buffer for this exact plan/window, or null when overlap is not possible.
     * The buffer must be complete, immutable and formatted exactly like the PCM the main processor
     * is rendering, otherwise the mix would silently drop out mid-window.
     */
    private fun readyHeadBufferFor(plan: TransitionPlan, nextKey: String, startMs: Long, endMs: Long): AuraMixHeadBuffer? {
        val job = headJob ?: return null
        if (job.nextKey != nextKey) return null
        if (job.nextStartMs != plan.nextStartMs || job.overlapMs != (endMs - startMs).coerceAtLeast(0L)) return null
        val buf = job.buffer
        if (!job.statsReady) refreshHeadStats(job)
        if (!job.exactStart) ensureBeatAlignment(job, plan)
        if (buf.failed || !buf.closed || !job.statsReady || buf.frames < job.overlapFrames + job.totalSkipFrames) return null
        if (buf.sampleRate != gain.inputSampleRate || buf.channels != gain.inputChannels) return null
        return buf
    }

    /**
     * v84 smart entry analysis, run once when the head buffer closes. Leading silence (dead air or
     * dither before the first note) is skipped so the musical overlap starts exactly on the next
     * track's first audible sound, and the RMS of the usable head gives a measured loudness match
     * for streaming tracks that have no offline analysis features.
     */
    private fun refreshHeadStats(job: HeadJob) {
        if (job.statsReady) return
        val buf = job.buffer
        if (!buf.closed || buf.failed || buf.frames < job.overlapFrames) return
        val sr = buf.sampleRate.coerceAtLeast(1)
        val ch = buf.channels.coerceAtLeast(1)
        // v92 fix: neededFrames already equals mix + lead margin, so subtracting it left zero
        // scan room and onset was always 0. Scan the actual lead margin beyond the mix/offset so
        // leading silence is really skipped (and beat analysis sees true entry timing).
        val maxLead = (buf.frames - job.startOffsetFrames - job.overlapFrames).coerceAtLeast(0)
        var onset = 0
        if (!job.exactStart) {
            var found = -1
            val win = (sr / 100).coerceAtLeast(1) // 10 ms energy window
            val ampThresh = 0.005             // ≈ -46 dBFS: below this is silence / noise floor
            var i = 0
            while (i + win * 3 <= maxLead) {
                if (windowRms(buf, i, win, ch) > ampThresh &&
                    windowRms(buf, i + win, win, ch) > ampThresh * 0.5 &&
                    windowRms(buf, i + win * 2, win, ch) > ampThresh * 0.5
                ) {
                    found = i
                    break
                }
                i += win
            }
            if (found > 0) onset = found
        }
        val mixStart = (onset + job.startOffsetFrames).coerceAtMost(buf.frames)
        val end = (mixStart + job.overlapFrames).coerceAtMost(buf.frames)
        var sq = 0.0
        var n = 0
        for (f in mixStart until end) {
            for (c in 0 until ch) {
                val s = buf.rawSample(f, c)
                sq += s * s
                n++
            }
        }
        val rms = if (n > 0) kotlin.math.sqrt(sq / n) else 0.0
        job.headRmsDb = if (rms > 1e-5) 20.0 * kotlin.math.log10(rms) else Double.NaN
        job.onsetFrames = onset
        job.onsetMs = onset.toLong() * 1000L / sr
        // v92: analyse the decoded head for BPM / beat phase so streaming next tracks can be
        // beat-aligned and fused instead of falling back to a plain time-based overlap.
        var headFeat: AudioFeatures? = null
        if (!job.beatAnalyzed) {
            job.beatAnalyzed = true
            headFeat = PcmFeatureAnalyzer.analyzeHead(buf, job.nextStartMs, job.durationMs, job.onsetMs, job.headRmsDb)
            if (headFeat != null && headFeat.bpm > 0.0) {
                job.beatInfo = BeatInfo(
                    headFeat.bpm, headFeat.beatConfidence, headFeat.firstBeatMs, headFeat.lastBeatMs,
                )
            }
        }
        job.statsReady = true
        if (headFeat != null && (headFeat.bpm > 0.0 || headFeat.hasStyleProfile || headFeat.vocalStartMs > 0L || headFeat.hasLoudness)) {
            val featureKey = "${job.nextKey}:${AudioEdge.HEAD.name}"
            val existing = features[featureKey]
            val needBeat = existing == null || !existing.beatReliable
            val needStyle = headFeat.hasStyleProfile && (existing == null || !existing.hasStyleProfile)
            // v96: preserve a vocal boundary already found by the intro probe (or cache); only
            // fall back to the head window's own detection when none is known.
            val needVocal = headFeat.vocalStartMs > 0L &&
                (existing == null || existing.vocalStartMs <= 0L || existing.vocalConfidence <= 0.0)
            val needLoudness = headFeat.hasLoudness && (existing == null || !existing.hasLoudness)
            if (needBeat || needStyle || needVocal || needLoudness) {
                val baseMerged = if (existing != null) {
                    existing.copy(
                        bpm = if (needBeat && headFeat.bpm > 0.0) headFeat.bpm else existing.bpm,
                        beatConfidence = if (needBeat && headFeat.bpm > 0.0) headFeat.beatConfidence else existing.beatConfidence,
                        firstBeatMs = if (needBeat && headFeat.bpm > 0.0) headFeat.firstBeatMs else existing.firstBeatMs,
                        lastBeatMs = if (needBeat && headFeat.bpm > 0.0) headFeat.lastBeatMs else existing.lastBeatMs,
                        lowBandRatio = if (headFeat.hasStyleProfile) headFeat.lowBandRatio else existing.lowBandRatio,
                        midBandRatio = if (headFeat.hasStyleProfile) headFeat.midBandRatio else existing.midBandRatio,
                        highBandRatio = if (headFeat.hasStyleProfile) headFeat.highBandRatio else existing.highBandRatio,
                        onsetRate = if (headFeat.hasStyleProfile) headFeat.onsetRate else existing.onsetRate,
                        vocalStartMs = if (needVocal) headFeat.vocalStartMs else existing.vocalStartMs,
                        vocalConfidence = if (needVocal) headFeat.vocalConfidence else existing.vocalConfidence,
                        loudnessLufs = if (!existing.hasLoudness && headFeat.hasLoudness) headFeat.loudnessLufs else existing.loudnessLufs,
                        peakDb = if (!existing.hasLoudness && headFeat.hasLoudness) headFeat.peakDb else existing.peakDb,
                    )
                } else {
                    headFeat
                }
                val merged = baseMerged
                putFeature(featureKey, merged)
                val canReplan = transition == null && armedOutKey == null && overlapArmedKey == null && !synchronizing
                featuresVersion++
                if (canReplan) plannedKey = null
                AuraMixDiag.log(
                    "head feature registered bpm=${(headFeat.bpm * 10).roundToInt() / 10.0} " +
                        "conf=${(headFeat.beatConfidence * 100).roundToInt() / 100.0} " +
                        "first=${headFeat.firstBeatMs}ms last=${headFeat.lastBeatMs}ms dur=${merged.durationMs}ms " +
                        "style=${((headFeat.lowBandRatio * 100).roundToInt() / 100.0)}/" +
                        "${((headFeat.midBandRatio * 100).roundToInt() / 100.0)}/" +
                        "${((headFeat.highBandRatio * 100).roundToInt() / 100.0)} onset=${((headFeat.onsetRate * 100).roundToInt() / 100.0)} " +
                        "vocalStart=${headFeat.vocalStartMs}ms vocalConf=${((headFeat.vocalConfidence * 100).roundToInt() / 100.0)} " +
                        "replan=$canReplan key=${job.nextKey.take(48)}",
                )
            }
        }
        val bi = job.beatInfo
        AuraMixDiag.log(
            "head stats onsetFrames=$onset onsetMs=${job.onsetMs} offset=${job.startOffsetFrames} maxLead=$maxLead rmsDb=" +
                "${if (job.headRmsDb.isFinite()) ((job.headRmsDb * 10).roundToInt() / 10.0) else "-"} " +
                "frames=${buf.frames} needed=${job.neededFrames} sr=$sr ch=$ch " +
                "beat=${bi?.let { "bpm=${(it.bpm * 10).roundToInt() / 10.0} conf=${(it.confidence * 100).roundToInt() / 100.0} first=${it.firstBeatMs} last=${it.lastBeatMs}" } ?: "none"} " +
                "style=${headFeat?.let { "${((it.lowBandRatio * 100).roundToInt() / 100.0)}/${((it.midBandRatio * 100).roundToInt() / 100.0)}/${((it.highBandRatio * 100).roundToInt() / 100.0)} onset=${((it.onsetRate * 100).roundToInt() / 100.0)}" } ?: "-"}",
        )
    }

    private fun windowRms(buf: AuraMixHeadBuffer, start: Int, win: Int, ch: Int): Double {
        var sum = 0.0
        var n = 0
        val end = (start + win).coerceAtMost(buf.frames)
        for (f in start until end) {
            var m = 0.0
            for (c in 0 until ch) m += buf.rawSample(f, c)
            m /= ch
            sum += m * m
            n++
        }
        return if (n > 0) kotlin.math.sqrt(sum / n) else 0.0
    }

    /** v88: extra millisecond offset skipped inside the decoded head after its onset. */
    private fun headOffsetMs(job: HeadJob?): Long = job?.let {
        it.startOffsetFrames.toLong() * 1000L / it.buffer.sampleRate.coerceAtLeast(1).toLong()
    } ?: 0L

    /** v92: extra offset skipped to land the next track's beat on the current beat grid. */
    private fun headBeatSkipMs(job: HeadJob?): Long = job?.let {
        it.beatAlignFrames.toLong() * 1000L / it.buffer.sampleRate.coerceAtLeast(1).toLong()
    } ?: 0L

    /** v92: total media offset into the next track represented by the first mixed frame. */
    private fun headSkipMs(job: HeadJob?): Long = job?.let {
        it.totalSkipFrames.toLong() * 1000L / it.buffer.sampleRate.coerceAtLeast(1).toLong()
    } ?: 0L

    /**
     * v88: when a source switch triggers a shortened late window for the same track tail, the next
     * track's head inside the new window starts this far into the old overlap (so it continues
     * from what was already audible). Returns 0 for a fresh/ordinary window.
     */
    private fun lateReglueOffsetMs(startMs: Long, endMs: Long): Long {
        if (replanOldEndMs <= 0L || replanOldOverlapMs <= 0L) return 0L
        if (kotlin.math.abs(endMs - replanOldEndMs) > 1_500L) return 0L
        val delta = startMs - replanOldStartMs
        if (delta <= 40L) return 0L
        return delta.coerceAtMost((replanOldOverlapMs - 200L).coerceAtLeast(0L))
    }

    /**
     * v88: derive a shortened late window when a plan's window start is already in the past
     * (source replacement, late decode readiness). Once frozen per planKey the window stays stable
     * so the controller arming and the head buffer agree tick to tick.
     */
    private fun deriveLatePlan(base: TransitionPlan?, position: Long, key: String?, routeKey: String): TransitionPlan? {
        if (base == null || !base.enabled) return base
        val start = base.fadeStartMs ?: return base
        val end = base.fadeEndMs ?: return base
        if (position < start - 80L || position >= end - 60L) return base
        if (position < start) return base
        val sameGeometry = lateWindowBaseStartMs == start && lateWindowEndMs == end &&
            lateWindowRouteKey == routeKey
        if (lateWindowStartMs <= 0L || !sameGeometry) {
            val remaining = end - position
            if (remaining < MIN_REGLUE_SEQ_MS) return base
            val desiredLead = if (headFallbackKey == key) 50L else replanLateLeadMs
            val lead = if (remaining >= MIN_REGLUE_WINDOW_MS + desiredLead + 120L) desiredLead else 50L
            lateWindowStartMs = (position + lead).coerceAtMost(end - 60L)
            lateWindowPlanKey = key
            lateWindowBaseStartMs = start
            lateWindowEndMs = end
            lateWindowRouteKey = routeKey
            AuraMixDiag.log(
                "mix replan late-window base=${start}..${end}ms pos=$position remaining=${remaining}ms " +
                    "lateStart=$lateWindowStartMs mode=${if (end - lateWindowStartMs >= MIN_REGLUE_WINDOW_MS) "late-reglue" else "late-short"} " +
                    "offset=${lateReglueOffsetMs(lateWindowStartMs, end)}ms",
            )
        } else if (lateWindowPlanKey != key) {
            // Feature-version replan for the same route/window: keep the frozen late start.
            lateWindowPlanKey = key
        }
        val lateStart = lateWindowStartMs
        val lateMs = end - lateStart
        if (lateMs < 120L) return base
        val mode = if (lateMs >= MIN_REGLUE_WINDOW_MS) "late-reglue" else "late-short"
        return base.copy(
            overlapMs = lateMs,
            fadeOutMs = lateMs,
            fadeInMs = lateMs,
            reason = "${base.reason}+$mode",
            fadeStartMs = lateStart,
            fadeEndMs = end,
        )
    }

    /** Linear gain applied to the next track's head while mixed in; mirrors its loudness match. */
    private fun headMixGainFor(next: MediaItem, job: HeadJob? = null): Double {
        if (!settings.state.value.loudnessMatch) return 1.0
        val featureDb = gainFrom(headFeatureFor(next))
        if (featureDb != null) return 10.0.pow(featureDb / 20.0)
        // v84: streaming tracks have no offline features — balance the head against A's live level.
        val live = gain.liveOutputRmsDb
        val headDb = job?.headRmsDb ?: Double.NaN
        if (live.isFinite() && headDb.isFinite()) {
            val db = (live.toDouble() - headDb).coerceIn(-5.0, 5.0)
            return 10.0.pow(db / 20.0)
        }
        return 1.0
    }

    private fun posModDouble(value: Double, mod: Double): Double {
        if (mod <= 0.0) return 0.0
        val r = value % mod
        return if (r < 0.0) r + mod else r
    }

    /**
     * v92: choose the extra head offset that lands the next track's first beat on a beat of the
     * current track (after silence skip / reglue offset). Without a reliable grid this is a no-op.
     */
    private fun ensureBeatAlignment(job: HeadJob?, plan: TransitionPlan) {
        if (job == null) return
        if (job.exactStart || plan.vocalBridge != null) {
            if (job.beatAlignFrames != 0) job.beatAlignFrames = 0
            return
        }
        val info = job.beatInfo
        val beatA = plan.beatMs
        // The decoded head is the actual audio that will be mixed, so its own grid wins over the
        // metadata/cached feature when the two estimates differ slightly.
        val beatB = if (info != null && info.confidence >= 0.30 && info.bpm in 50.0..200.0) {
            60_000.0 / info.bpm
        } else {
            plan.nextBeatMs
        }
        val startMs = plan.fadeStartMs ?: 0L
        val usable = job.statsReady && job.beatAnalyzed && info != null && !job.buffer.failed &&
            info.confidence >= 0.30 && info.bpm in 50.0..200.0 && info.firstBeatMs >= 0L &&
            beatA in 220.0..1500.0 && beatB in 220.0..1500.0 && plan.beatAnchorMs > 0L &&
            startMs >= 0L && job.startOffsetFrames == 0
        if (!usable) {
            if (job.beatAlignFrames != 0) job.beatAlignFrames = 0
            return
        }
        val sr = job.buffer.sampleRate.coerceAtLeast(1)
        val skip0Ms = (job.onsetFrames + job.startOffsetFrames) * 1000.0 / sr
        val bStart0Ms = job.nextStartMs + skip0Ms
        val aOffsetMs = posModDouble((plan.beatAnchorMs - startMs).toDouble(), beatA)
        val rawSkipMs = posModDouble(info.firstBeatMs - bStart0Ms - aOffsetMs, beatB)
        var frames = (rawSkipMs * sr / 1000.0).roundToInt().coerceAtLeast(0)
        val overlapFrames = (plan.overlapMs * sr / 1000L).toInt().coerceAtLeast(1)
        val baseSkip = job.onsetFrames + job.startOffsetFrames
        if (frames > 0 && job.buffer.frames < baseSkip + frames + overlapFrames) {
            frames = 0
        }
        if (frames == job.beatAlignFrames) return
        val old = job.beatAlignFrames
        job.beatAlignFrames = frames
        if (frames > 0) {
            val bpmA = (60_000.0 / beatA * 10).roundToInt() / 10.0
            val bpmB = (60_000.0 / beatB * 10).roundToInt() / 10.0
            AuraMixDiag.log(
                "head beat align: skip=${frames}f/${(frames * 1000L / sr)}ms aOffset=${aOffsetMs.roundToInt()}ms " +
                    "bpm=$bpmA/$bpmB firstBeat=${info.firstBeatMs}ms onset=${job.onsetMs}ms nextStart=${job.nextStartMs} " +
                    "buffer=${job.buffer.frames} oldSkip=${old}f",
            )
        } else {
            AuraMixDiag.log(
                "head beat align skipped: buffer=${job.buffer.frames} baseSkip=$baseSkip " +
                    "overlap=$overlapFrames rawSkip=${(rawSkipMs * sr / 1000.0).roundToInt()}f",
            )
        }
    }

    /**
     * v92: build the beat-fusion command for the PCM processor. Returns null for smooth EQ3
     * fusion (mismatched tempo or missing grid) so the two songs still cross-fade safely.
     */
    private fun beatCommandFor(plan: TransitionPlan, job: HeadJob?, startMs: Long, endMs: Long): BeatCommand? {
        if (!plan.beatMash || job == null) return null
        val info = job.beatInfo ?: return null
        if (!info.reliable || info.bpm !in 50.0..200.0) return null
        val beatA = plan.beatMs
        val beatB = 60_000.0 / info.bpm
        if (beatA !in 250.0..1400.0 || beatB !in 250.0..1400.0) return null
        if (plan.beatAnchorMs <= 0L || plan.fadeStartMs == null) return null
        val windowMs = (endMs - startMs).coerceAtLeast(240L)
        val sr = job.buffer.sampleRate.coerceAtLeast(1)
        val bStartMediaMs = job.nextStartMs + job.totalSkipFrames * 1000.0 / sr
        // Exact phase of B's beat grid in A's timeline after the beat-alignment skip.
        val bOffsetMs = posModDouble(info.firstBeatMs - bStartMediaMs, beatB)
        val bAnchorMs = startMs + bOffsetMs
        // v94: hand bass ownership over across the final beat so the incoming track's
        // downbeat lands already full, matching the QQ-style build-and-drop handoff.
        val swapLenMs = min(min(beatA * 0.62, 360.0), windowMs * 0.55)
            .coerceIn(140.0, 420.0).roundToLong()
        val swapMs = (endMs - swapLenMs / 2.0).roundToLong()
            .coerceIn(startMs, endMs)
        return BeatCommand(
            beatMash = true,
            beatMs = beatA,
            beatAnchorUs = plan.beatAnchorMs * 1000L,
            nextBeatMs = beatB,
            nextBeatAnchorUs = (bAnchorMs * 1000.0).roundToLong(),
            bassSwapAtUs = swapMs * 1000L,
            bassSwapLenUs = swapLenMs * 1000L,
        )
    }

    private fun releaseHeadSource(job: HeadJob, reason: String) {
        val source = job.source ?: return
        job.source = null
        if (reason.startsWith("head ready")) {
            // The decode is already complete; leave the worker to unwind on its own so it can
            // start the cache warm-up, and keep the reference so it can be cancelled later.
            job.warm = source
        } else {
            source.release()
            job.warm?.cancelWarm()
        }
        AuraMixDiag.log("head predecode stop ($reason)")
    }

    private fun releaseHeadJob(reason: String) {
        val job = headJob ?: return
        headJob = null
        releaseHeadSource(job, reason)
        job.warm?.cancelWarm()
        job.warm = null
        if (overlapArmedKey != null) overlapArmedKey = null
        val buf = job.buffer
        AuraMixDiag.log(
            "head job released ($reason) frames=${buf.frames}/${job.neededFrames} " +
                "closed=${buf.closed} failed=${buf.failed}",
        )
    }

    /**
     * v80: the overlap window was abandoned because the head never became ready. Re-plan this one
     * transition as the short sequential crossfade (v77 behaviour) ending at the same point, so the
     * current track is never faded out for a next track that cannot be heard.
     */
    private fun shortSequentialPlan(config: AuraMixConfig, plan: TransitionPlan?, duration: Long): TransitionPlan? {
        val end = plan?.fadeEndMs ?: return plan
        val base = plan.overlapMs.coerceAtLeast(240L)
        val short = config.durationMs.coerceIn(240L, 12_000L)
            .coerceAtMost(base)
            .coerceAtMost((duration / 3).coerceAtLeast(240L))
        val start = (end - short).coerceAtLeast(0L)
        if (end - start < 120L) return plan
        return plan.copy(
            overlapMs = end - start,
            fadeOutMs = end - start,
            fadeInMs = end - start,
            reason = "head-not-ready-fallback",
            fadeStartMs = start,
            fadeEndMs = end,
            vocalBridge = null,
        )
    }

    /**
     * v92: silently probe the last ~12 s of a streaming current track via the shared cache/data
     * source. This yields the real musical ending (trailing silence excluded), the last beat and
     * BPM for the current song, enabling beat-aligned windows and beat-mash transitions regardless
     * of provider (Kugou / QQ / NetEase).
     */
    private fun driveTailProbe(current: MediaItem, currentKey: String, durationMs: Long, config: AuraMixConfig) {
        val activeKey = tailProbeKey
        if (activeKey != null && activeKey != currentKey) {
            releaseTailProbe("current item changed")
            tailProbeKey = null
            tailProbeBuffer = null
        }
        if (tailPcmKey != null && tailPcmKey != currentKey) {
            tailPcmKey = null
            tailPcmBuffer = null
        }
        val probeKey = tailProbeKey
        val buf = tailProbeBuffer
        if (probeKey == currentKey && buf != null) {
            if (buf.closed) {
                // Detach the finished buffer and analyse it off the main thread: the watcher runs on
                // Main.immediate and scanning 12 s of PCM here would hitch the UI while music plays.
                val elapsed = SystemClock.elapsedRealtime() - tailProbeStartedAtMs
                val frames = buf.frames
                val failed = buf.failed
                val failure = buf.failure
                val sr = buf.sampleRate.coerceAtLeast(1)
                val windowStart = tailProbeWindowStartMs
                val total = tailProbeTotalMs
                val keySnapshot = currentKey
                val endingSource = tailProbeSource
                tailProbeSource = null
                endingSource?.release()
                tailProbeKey = null
                tailProbeBuffer = null
                tailProbeDoneKey = currentKey
                if (!failed && frames >= sr * 2) {
                    // v96: keep the decoded tail PCM so the vocal bridge can arrange A's outro.
                    tailPcmKey = keySnapshot
                    tailPcmBuffer = buf
                    tailPcmWindowStartMs = windowStart
                    scope.launch(Dispatchers.Default) {
                        val feat = PcmFeatureAnalyzer.analyzeTail(buf, windowStart, total)
                        withContext(Dispatchers.Main.immediate) {
                            if (closed) return@withContext
                            if (feat != null) {
                                val featureKey = "${keySnapshot}:${AudioEdge.TAIL.name}"
                                val existing = features[featureKey]
                                val needBeat = existing == null || !existing.beatReliable
                                val needStyle = feat.hasStyleProfile && (existing == null || !existing.hasStyleProfile)
                                val needBoundary = existing == null || existing.contentEndMs <= 0L ||
                                    abs(existing.contentEndMs - feat.contentEndMs) > 50L
                                val needOutro = feat.outroStartMs > 0L && (existing == null || existing.outroStartMs <= 0L)
                                val needVocal = feat.vocalEndMs > 0L && (existing == null || existing.vocalEndMs <= 0L)
                                val needLoudness = feat.hasLoudness && (existing == null || !existing.hasLoudness)
                                if (needBeat || needStyle || needBoundary || needOutro || needVocal || needLoudness) {
                                    val merged = if (existing != null) {
                                        existing.copy(
                                            durationMs = max(existing.durationMs, feat.durationMs),
                                            contentEndMs = if (needBoundary) feat.contentEndMs else existing.contentEndMs,
                                            trailingSilenceMs = if (needBoundary) feat.trailingSilenceMs else existing.trailingSilenceMs,
                                            outroStartMs = if (needOutro) feat.outroStartMs else existing.outroStartMs,
                                            bpm = if (needBeat && feat.bpm > 0.0) feat.bpm else existing.bpm,
                                            beatConfidence = if (needBeat && feat.bpm > 0.0) feat.beatConfidence else existing.beatConfidence,
                                            firstBeatMs = if (needBeat && feat.bpm > 0.0) feat.firstBeatMs else existing.firstBeatMs,
                                            lastBeatMs = if (needBeat && feat.bpm > 0.0) feat.lastBeatMs else existing.lastBeatMs,
                                            lowBandRatio = if (feat.hasStyleProfile) feat.lowBandRatio else existing.lowBandRatio,
                                            midBandRatio = if (feat.hasStyleProfile) feat.midBandRatio else existing.midBandRatio,
                                            highBandRatio = if (feat.hasStyleProfile) feat.highBandRatio else existing.highBandRatio,
                                            onsetRate = if (feat.hasStyleProfile) feat.onsetRate else existing.onsetRate,
                                            vocalEndMs = if (needVocal) feat.vocalEndMs else existing.vocalEndMs,
                                            vocalConfidence = if (needVocal) feat.vocalConfidence else existing.vocalConfidence,
                                            loudnessLufs = if (!existing.hasLoudness && feat.hasLoudness) feat.loudnessLufs else existing.loudnessLufs,
                                            peakDb = if (!existing.hasLoudness && feat.hasLoudness) feat.peakDb else existing.peakDb,
                                        )
                                    } else feat
                                    putFeature(featureKey, merged)
                                    val canReplan = transition == null && armedOutKey == null &&
                                        overlapArmedKey == null && !synchronizing
                                    featuresVersion++
                                    if (canReplan) plannedKey = null
                                    AuraMixDiag.log(
                                        "tail probe result bpm=${(feat.bpm * 10).roundToInt() / 10.0} " +
                                            "conf=${(feat.beatConfidence * 100).roundToInt() / 100.0} " +
                                            "first=${feat.firstBeatMs}ms last=${feat.lastBeatMs}ms " +
                                            "contentEnd=${feat.contentEndMs}ms trailing=${feat.trailingSilenceMs}ms outro=${feat.outroStartMs}ms dur=${feat.durationMs}ms " +
                                            "vocalEnd=${feat.vocalEndMs}ms vocalConf=${((feat.vocalConfidence * 100).roundToInt() / 100.0)} " +
                                            "style=${((feat.lowBandRatio * 100).roundToInt() / 100.0)}/" +
                                            "${((feat.midBandRatio * 100).roundToInt() / 100.0)}/" +
                                            "${((feat.highBandRatio * 100).roundToInt() / 100.0)} onset=${((feat.onsetRate * 100).roundToInt() / 100.0)} " +
                                            "frames=$frames elapsed=${elapsed}ms replan=$canReplan",
                                    )
                                }
                            } else {
                                if (tailPcmKey == keySnapshot) {
                                    tailPcmKey = null
                                    tailPcmBuffer = null
                                }
                                AuraMixDiag.log("tail probe empty result frames=$frames elapsed=${elapsed}ms")
                            }
                        }
                    }
                } else {
                    AuraMixDiag.log(
                        "tail probe failed reason=${failure ?: "short"} frames=$frames elapsed=${elapsed}ms",
                    )
                }
            }
            return
        }
        val existingTail = features["${currentKey}:${AudioEdge.TAIL.name}"]
        // v96: adaptive mode needs the tail PCM retained for the arranged bridge even after a
        // manager swap inherited the feature map (known vocal end, but no PCM yet).
        val needTailPcmForBridge = config.adaptiveDuration && existingTail != null &&
            existingTail.vocalEndMs > 0L && tailPcmKey != currentKey
        if (probeKey == null && tailProbeDoneKey != currentKey && !isLocal(current) &&
            config.enabled && config.overlapMix && transition == null && !sourceSwapPending && !synchronizing &&
            durationMs > 0L && main.playbackState == Player.STATE_READY &&
            (existingTail == null || needTailPcmForBridge)
        ) {
            val position = runCatching { main.currentPosition }.getOrDefault(0L)
            val remaining = durationMs - position
            val windowCap = if (config.adaptiveDuration) TAIL_PROBE_WINDOW_VOCAL_MS else TAIL_PROBE_WINDOW_MS
            val minRemain = if (config.adaptiveDuration) windowCap + 4_000L
                else config.overlapDurationMs + 9_000L
            if (remaining in minRemain..TAIL_PROBE_MAX_REMAINING_MS) {
                val sr = gain.inputSampleRate
                val ch = gain.inputChannels
                if (sr in 8_000..192_000 && ch in 1..2) {
                    val windowMs = min(windowCap, durationMs).coerceAtLeast(3_000L)
                    val startMs = (durationMs - windowMs).coerceAtLeast(0L)
                    val needed = (windowMs * sr / 1000L).toInt().coerceAtLeast(1)
                    val capacity = needed + sr / 2
                    val probe = AuraMixHeadBuffer(sr, ch, capacity)
                    val source = AuraMixHeadSource(context, headDataSourceFactory, probe, needed)
                    // Analysis only: never start the cache warm-up (that path is for the next head).
                    source.cancelWarm()
                    if (source.start(current, startMs)) {
                        tailProbeKey = currentKey
                        tailProbeBuffer = probe
                        tailProbeSource = source
                        tailProbeWindowStartMs = startMs
                        tailProbeTotalMs = durationMs
                        tailProbeStartedAtMs = SystemClock.elapsedRealtime()
                        AuraMixDiag.log(
                            "tail probe start window=${startMs}..${durationMs}ms need=${needed}f " +
                                "sr=$sr ch=$ch remaining=${remaining}ms pos=$position",
                        )
                    } else {
                        source.release()
                        tailProbeDoneKey = currentKey
                        AuraMixDiag.log("tail probe failed to start: ${probe.failure ?: "unknown"}")
                    }
                }
            }
        }
    }

    private fun releaseTailProbe(reason: String) {
        val src = tailProbeSource
        val buf = tailProbeBuffer
        tailProbeSource = null
        if (src != null) {
            src.cancelWarm()
            src.release()
            AuraMixDiag.log(
                "tail probe stop ($reason) frames=${buf?.frames ?: 0} elapsed=" +
                    "${if (tailProbeStartedAtMs > 0L) SystemClock.elapsedRealtime() - tailProbeStartedAtMs else 0}ms",
            )
        }
    }

    /**
     * v96/v97: silently probe the first 28 s of the next streaming track to find the end of its
     * instrumental intro / first sustained vocal. Runs only after the current tail PCM exists and
     * the current tail detector found a confident vocal end; otherwise the standard adaptive
     * transition handles the pair with no extra network work.
     */
    private fun driveIntroProbe(
        current: MediaItem,
        currentKey: String,
        next: MediaItem,
        nextKey: String,
        durationMs: Long,
        config: AuraMixConfig,
    ) {
        val activeKey = introProbeKey
        if (activeKey != null && activeKey != nextKey) {
            releaseIntroProbe("next item changed")
            introProbeKey = null
            introProbeBuffer = null
        }
        if (introProbeDoneKey == nextKey) return
        val probeBuf = introProbeBuffer
        if (introProbeKey == nextKey && probeBuf != null) {
            if (!probeBuf.closed) return
            val elapsed = SystemClock.elapsedRealtime() - introProbeStartedAtMs
            val frames = probeBuf.frames
            val failed = probeBuf.failed
            val failure = probeBuf.failure
            val sr = probeBuf.sampleRate.coerceAtLeast(1)
            val keySnapshot = nextKey
            val nextDuration = introProbeDurationMs
            val src = introProbeSource
            introProbeSource = null
            src?.release()
            introProbeKey = null
            introProbeBuffer = null
            introProbeDoneKey = nextKey
            if (!failed && frames >= sr * 2) {
                scope.launch(Dispatchers.Default) {
                    val feat = PcmFeatureAnalyzer.analyzeHead(probeBuf, 0L, nextDuration, 0L, Double.NaN)
                    withContext(Dispatchers.Main.immediate) {
                        if (closed) return@withContext
                        if (feat != null) {
                            val featureKey = "$keySnapshot:${AudioEdge.HEAD.name}"
                            val existing = features[featureKey]
                            val merged = if (existing != null) {
                                val keepBeat = existing.beatReliable
                                val keepStyle = existing.hasStyleProfile
                                val keepVocal = existing.vocalStartMs > 0L && existing.vocalConfidence > 0.0
                                existing.copy(
                                    durationMs = if (existing.durationMs > 0L) existing.durationMs else feat.durationMs,
                                    bpm = if (keepBeat) existing.bpm else feat.bpm,
                                    beatConfidence = if (keepBeat) existing.beatConfidence else feat.beatConfidence,
                                    firstBeatMs = if (keepBeat) existing.firstBeatMs else feat.firstBeatMs,
                                    lastBeatMs = if (keepBeat) existing.lastBeatMs else feat.lastBeatMs,
                                    lowBandRatio = if (keepStyle) existing.lowBandRatio else feat.lowBandRatio,
                                    midBandRatio = if (keepStyle) existing.midBandRatio else feat.midBandRatio,
                                    highBandRatio = if (keepStyle) existing.highBandRatio else feat.highBandRatio,
                                    onsetRate = if (keepStyle) existing.onsetRate else feat.onsetRate,
                                    vocalStartMs = if (keepVocal) existing.vocalStartMs else feat.vocalStartMs,
                                    vocalConfidence = if (keepVocal) existing.vocalConfidence else feat.vocalConfidence,
                                    confidence = max(existing.confidence, feat.confidence),
                                    loudnessLufs = if (!existing.hasLoudness && feat.hasLoudness) feat.loudnessLufs else existing.loudnessLufs,
                                    peakDb = if (!existing.hasLoudness && feat.hasLoudness) feat.peakDb else existing.peakDb,
                                )
                            } else {
                                feat
                            }
                            putFeature(featureKey, merged)
                            val canReplan = transition == null && armedOutKey == null &&
                                overlapArmedKey == null && !synchronizing
                            featuresVersion++
                            if (canReplan) plannedKey = null
                            AuraMixDiag.log(
                                "intro probe result vocalStart=${feat.vocalStartMs}ms " +
                                    "vocalConf=${((feat.vocalConfidence * 100).roundToInt() / 100.0)} " +
                                    "bpm=${(feat.bpm * 10).roundToInt() / 10.0} style=${feat.hasStyleProfile} " +
                                    "frames=$frames elapsed=${elapsed}ms dur=${nextDuration}ms " +
                                    "replan=$canReplan key=${keySnapshot.take(48)}",
                            )
                        } else {
                            AuraMixDiag.log("intro probe empty result frames=$frames elapsed=${elapsed}ms")
                        }
                    }
                }
            } else {
                AuraMixDiag.log("intro probe failed reason=${failure ?: "short"} frames=$frames elapsed=${elapsed}ms")
            }
            return
        }
        if (!config.enabled || !config.overlapMix || !config.adaptiveDuration) return
        if (transition != null || armedOutKey != null || overlapArmedKey != null || sourceSwapPending || synchronizing) return
        if (tailPcmKey != currentKey || tailPcmBuffer == null) return
        val tailFeat = features["${currentKey}:${AudioEdge.TAIL.name}"] ?: return
        if (tailFeat.vocalEndMs <= 0L || tailFeat.vocalConfidence < TransitionPlanner.MIN_VOCAL_CONFIDENCE) return
        val existingHead = features["${nextKey}:${AudioEdge.HEAD.name}"]
        if (existingHead != null && existingHead.vocalStartMs > 0L && existingHead.vocalConfidence > 0.0) {
            introProbeDoneKey = nextKey
            return
        }
        if (isLocal(next)) return
        val position = runCatching { main.currentPosition }.getOrDefault(0L)
        val remaining = durationMs - position
        if (remaining !in INTRO_PROBE_MIN_REMAINING_MS..INTRO_PROBE_MAX_REMAINING_MS) return
        val sr = gain.inputSampleRate
        val ch = gain.inputChannels
        if (sr !in 8_000..192_000 || ch !in 1..2) return
        val nextDuration = existingHead?.durationMs?.takeIf { it > 0L }
            ?: next.mediaMetadata.durationMs?.takeIf { it > 0L } ?: 0L
        val windowMs = min(
            INTRO_PROBE_WINDOW_MS,
            if (nextDuration > 0L) nextDuration else INTRO_PROBE_WINDOW_MS,
        ).coerceAtLeast(5_000L)
        val needed = (windowMs * sr / 1000L).toInt().coerceAtLeast(1)
        val capacity = needed + sr / 2
        if (capacity.toLong() * ch * 2L > HEAD_BUFFER_MAX_BYTES) return
        val probe = AuraMixHeadBuffer(sr, ch, capacity)
        val source = AuraMixHeadSource(context, headDataSourceFactory, probe, needed)
        source.cancelWarm()
        if (source.start(next, 0L)) {
            introProbeKey = nextKey
            introProbeBuffer = probe
            introProbeSource = source
            introProbeStartedAtMs = SystemClock.elapsedRealtime()
            introProbeDurationMs = nextDuration
            AuraMixDiag.log(
                "intro probe start need=${needed}f sr=$sr ch=$ch remaining=${remaining}ms pos=$position " +
                    "next=${nextKey.take(48)}",
            )
        } else {
            source.release()
            introProbeDoneKey = nextKey
            AuraMixDiag.log("intro probe failed to start: ${probe.failure ?: "unknown"}")
        }
    }

    private fun releaseIntroProbe(reason: String) {
        val src = introProbeSource
        val buf = introProbeBuffer
        introProbeSource = null
        if (src != null) {
            src.cancelWarm()
            src.release()
            AuraMixDiag.log("intro probe stop ($reason) frames=${buf?.frames ?: 0}")
        }
    }

    /**
     * v96: compose the arranged bridge buffer once the exact-start head and the retained tail PCM
     * are both ready. Runs on Dispatchers.Default; arming waits for [bridgePreparedFor].
     */
    private fun ensureVocalBridgeBuffer(
        plan: TransitionPlan,
        next: MediaItem,
        nextKey: String,
        currentKey: String,
        startMs: Long,
        endMs: Long,
        position: Long,
    ) {
        val vp = plan.vocalBridge ?: return
        if (sourceSwapPending) return
        if (overlapArmedKey != null) return
        if (bridgePreparedFor == plannedKey && bridgeBuffer != null) return
        if (bridgeJob?.isActive == true && bridgeKey == plannedKey) return
        val job = headJob ?: return
        val buf = job.buffer
        if (!job.statsReady || !buf.closed || buf.failed) return
        if (!job.exactStart || job.nextStartMs != vp.joinStartMs || job.overlapMs != vp.bridgeMs) return
        val routeKey = "$currentKey->$nextKey"
        val sr = buf.sampleRate
        val ch = buf.channels
        val needed = (vp.bridgeMs * sr / 1000L).toInt().coerceAtLeast(1)
        if (buf.frames < needed) {
            fallbackNoVocalBridge("head buffer short for bridge ${buf.frames}/$needed", routeKey)
            return
        }
        val tailBuf = tailPcmBuffer
        if (tailPcmKey != currentKey || tailBuf == null) {
            fallbackNoVocalBridge("tail PCM unavailable", routeKey)
            return
        }
        if (tailBuf.failed || tailBuf.sampleRate != sr || tailBuf.channels != ch) {
            fallbackNoVocalBridge(
                "tail PCM format mismatch ${tailBuf.sampleRate}Hz/${tailBuf.channels}ch vs ${sr}Hz/${ch}ch",
                routeKey,
            )
            return
        }
        val aStartOffset = ((vp.bridgeStartMs - tailPcmWindowStartMs) * sr / 1000L).toInt()
        if (aStartOffset < 0 || tailBuf.frames - aStartOffset < needed) {
            fallbackNoVocalBridge(
                "tail PCM lacks bridge material offset=$aStartOffset need=$needed have=${tailBuf.frames}",
                routeKey,
            )
            return
        }
        val beatMs = if (plan.beatMs in 240.0..1_200.0) plan.beatMs
            else if (plan.nextBeatMs in 240.0..1_200.0) plan.nextBeatMs else 0.0
        // v98/v100: high sample-rate memory guard for the arranged bridge + its transient compose
        // buffers. The bridge is rendered on Dispatchers.Default while playback continues, so if
        // the heap cannot comfortably hold the compose working set, degrade to the standard
        // adaptive route instead of risking an OOM/GC pause in the audio path.
        val bridgeBytes = needed.toLong() * ch * 2L
        if (bridgeBytes > 24L * 1024L * 1024L) {
            fallbackNoVocalBridge("bridge PCM too large ${bridgeBytes / (1024 * 1024)}MB", routeKey)
            return
        }
        val runtime = Runtime.getRuntime()
        val freeHeap = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        // Peak working set: WSOLA (float out + mono + int16 stem) then composer (float out +
        // int16 output). Budget ~5x the int16 bridge size; below that use the light route.
        val minHeapBudget = bridgeBytes * 5L
        if (freeHeap in 1L until minHeapBudget) {
            fallbackNoVocalBridge(
                "low heap for bridge free=${freeHeap / (1024 * 1024)}MB need=${minHeapBudget / (1024 * 1024)}MB",
                routeKey,
            )
            return
        }
        val bGainRaw = headMixGainFor(next, job)
        val loudnessOn = settings.state.value.loudnessMatch
        val featDbA = if (loudnessOn) gainFrom(features["$currentKey:${AudioEdge.HEAD.name}"]) else null
        val liveOutDb = gain.liveOutputRmsDb.toDouble()
        val keySnapshot = plannedKey
        val aWindowStart = tailPcmWindowStartMs
        val styleDistanceSnapshot = plan.styleDistance
        // v96/v99: lock the arrangement to each source's own decoded beat grid. A's grid is
        // anchored at the bridge start (from its tail analysis), B's grid at its own join point
        // (from its head analysis). Falling back to the legacy single grid stays supported.
        val nextHeadFeat = features["$nextKey:${AudioEdge.HEAD.name}"]
        val currentTailFeat = features["$currentKey:${AudioEdge.TAIL.name}"]
        val bBeatMs = plan.nextBeatMs.takeIf { it in 240.0..1_200.0 }
        val weaveBeatMs = if (nextHeadFeat?.beatReliable == true && bBeatMs != null) bBeatMs else beatMs
        val weaveOffsetMs = if (nextHeadFeat?.beatReliable == true && bBeatMs != null &&
            nextHeadFeat.firstBeatMs >= 0L
        ) {
            val rel = (nextHeadFeat.firstBeatMs - vp.joinStartMs) % bBeatMs
            if (rel < 0.0) rel + bBeatMs else rel
        } else {
            0.0
        }
        val aBeatMs = if (currentTailFeat?.beatReliable == true &&
            plan.beatMs in 240.0..1_200.0
        ) {
            plan.beatMs
        } else {
            0.0
        }
        val aBeatAnchorMs = when {
            currentTailFeat == null -> -1L
            currentTailFeat.lastBeatMs >= 0L -> currentTailFeat.lastBeatMs
            else -> currentTailFeat.firstBeatMs
        }
        val aBeatOffsetMs = if (aBeatMs > 0.0 && aBeatAnchorMs >= 0L) {
            val rel = (aBeatAnchorMs - vp.bridgeStartMs) % aBeatMs
            if (rel < 0.0) rel + aBeatMs else rel
        } else {
            0.0
        }
        val bBeatForCompose = if (nextHeadFeat?.beatReliable == true) bBeatMs ?: 0.0 else 0.0
        val bBeatOffsetForCompose = if (bBeatForCompose > 0.0) weaveOffsetMs else 0.0
        bridgeKey = keySnapshot
        val generationSnapshot = bridgeGeneration
        bridgeStartedAtMs = SystemClock.elapsedRealtime()
        bridgeJob = scope.launch {
            val result = withContext(Dispatchers.Default) {
                val aRmsDb = MixBridgeAnalysis.gatedRmsDb(tailBuf, aStartOffset, needed, ch)
                val bRmsDb = MixBridgeAnalysis.gatedRmsDb(buf, 0, needed, ch)
                val rawGainDb = if (bGainRaw > 1e-6) 20.0 * log10(bGainRaw) else 0.0
                var aScale = 1.0
                if (loudnessOn) {
                    aScale = when {
                        featDbA != null -> 10.0.pow(featDbA / 20.0)
                        liveOutDb.isFinite() && aRmsDb.isFinite() ->
                            10.0.pow(((liveOutDb - aRmsDb).coerceIn(-12.0, 6.0)) / 20.0)
                        else -> 1.0
                    }.coerceIn(0.25, 2.0)
                }
                val aScaleDb = if (aScale > 1e-6) 20.0 * log10(aScale) else 0.0
                // v98: independent bridge-only level alignment (+-4 dB). Compare what the
                // listener actually hears — A's raw PCM after its gain vs B's raw PCM after its
                // own loudness gain — then fold the trim into B's helper gain so tail == helper.
                val desiredTrim = if (aRmsDb.isFinite() && bRmsDb.isFinite()) {
                    ((aRmsDb + aScaleDb) - (bRmsDb + rawGainDb)).coerceIn(-4.0, 4.0)
                } else {
                    0.0
                }
                val totalGainDb = (rawGainDb + desiredTrim)
                    .coerceIn(AuraMixGainController.MIN_GAIN_DB, AuraMixGainController.MAX_GAIN_DB)
                val appliedTrimDb = totalGainDb - rawGainDb
                val bScale = 10.0.pow(totalGainDb / 20.0)
                // v102: after the bridge, B plays at its normal gain (offline loudness gain when
                // loudness matching is on, unity when off) — the composer glides its trim to this
                // value during the last ~1.5 s and the promoted helper starts here, so there is no
                // level jump when the UI/track actually switches.
                val helperGainDb = if (loudnessOn) rawGainDb else 0.0
                val bSettleScale = 10.0.pow(helperGainDb / 20.0)
                val keySim = MixBridgeAnalysis.keySimilarity(
                    tailBuf, aStartOffset, buf, 0, needed, ch,
                )
                val callResponse = keySim < 0.60 || styleDistanceSnapshot > 0.66
                // v101: when B's intro is 1.2%–6% faster than A, offline-WSOLA align only B's
                // no-vocal intro stem to A's tempo, anchored at the pre-vocal join so the raw B
                // hand-over tail is untouched. Other tempo pairs keep the v99/v100 grid weave.
                var bStem: AuraMixHeadBuffer? = null
                var composeBBeatMs = bBeatForCompose
                var composeBOffset = bBeatOffsetForCompose
                var wsolaInfo = "off"
                val wsolaScale = WsolaTempoAligner.eligibleScale(aBeatMs, bBeatForCompose)
                if (wsolaScale > 0.0 && nextHeadFeat != null && nextHeadFeat.firstBeatMs >= 0L) {
                    val aligned = WsolaTempoAligner.alignToEnd(
                        source = buf,
                        srcOffset = 0,
                        spanFrames = needed,
                        scale = wsolaScale,
                        sampleRate = sr,
                        channels = ch,
                    )
                    if (aligned != null) {
                        bStem = aligned.buffer
                        composeBBeatMs = aBeatMs
                        val inputStartMs = vp.joinStartMs + vp.bridgeMs - vp.bridgeMs / wsolaScale
                        val origBeat = nextHeadFeat.firstBeatMs.toDouble()
                        val steps = ceil((inputStartMs - origBeat) / bBeatForCompose).coerceAtLeast(0.0)
                        val beatInSpanMs = origBeat + steps * bBeatForCompose
                        val outBeatMs = (beatInSpanMs - inputStartMs) * wsolaScale
                        val rel = outBeatMs % aBeatMs
                        composeBOffset = if (rel < 0.0) rel + aBeatMs else rel
                        wsolaInfo = "on scale=${(wsolaScale * 1000).roundToInt() / 1000.0}"
                    } else {
                        wsolaInfo = "failed"
                    }
                }
                val composed = VocalBridgeComposer.compose(
                    aBuffer = tailBuf,
                    aWindowStartMs = aWindowStart,
                    aStartMs = vp.bridgeStartMs,
                    bBuffer = buf,
                    bStartMs = vp.joinStartMs,
                    durationMs = vp.bridgeMs,
                    beatMs = weaveBeatMs,
                    bMixGain = bScale,
                    beatOffsetMs = weaveOffsetMs,
                    aMixGain = aScale,
                    callResponse = callResponse,
                    aBeatMs = aBeatMs,
                    aBeatOffsetMs = aBeatOffsetMs,
                    bBeatMs = composeBBeatMs,
                    bBeatOffsetMs = composeBOffset,
                    bStemBuffer = bStem,
                    bSettleGain = bSettleScale,
                )
                BridgeRenderResult(
                    buffer = composed,
                    aRmsDb = aRmsDb,
                    bRmsDb = bRmsDb,
                    appliedTrimDb = appliedTrimDb,
                    totalGainDb = totalGainDb,
                    helperGainDb = helperGainDb,
                    aScale = aScale,
                    keySim = keySim,
                    callResponse = callResponse,
                    bBeatMs = composeBBeatMs,
                    bBeatOffsetMs = composeBOffset,
                    wsola = wsolaInfo,
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (closed) return@withContext
                if (bridgeGeneration != generationSnapshot || bridgeKey != keySnapshot) return@withContext
                bridgeJob = null
                val composed = result.buffer
                if (composed == null) {
                    AuraMixDiag.log("vocal bridge compose FAILED → standard adaptive fallback route=$routeKey")
                    if (transition == null && armedOutKey == null) {
                        fallbackNoVocalBridge("compose failed", routeKey)
                    }
                } else {
                    bridgeBuffer = composed
                    bridgePreparedFor = keySnapshot
                    bridgeTrimDb = result.appliedTrimDb
                    bridgeHelperGainDb = result.helperGainDb
                    bridgeKeySim = result.keySim
                    bridgeMode = if (result.callResponse) "call-response" else "weave"
                    val elapsed = SystemClock.elapsedRealtime() - bridgeStartedAtMs
                    AuraMixDiag.log(
                        "vocal bridge composed frames=${composed.frames} ms=${vp.bridgeMs} " +
                            "aStart=${vp.bridgeStartMs} bJoin=${vp.joinStartMs} bVocal=${vp.vocalStartMs} " +
                            "beatMs=${(beatMs * 10).roundToInt() / 10.0} weaveBeat=${(weaveBeatMs * 10).roundToInt() / 10.0} " +
                            "weaveOff=${(weaveOffsetMs * 10).roundToInt() / 10.0} " +
                            "gridA=${(aBeatMs * 10).roundToInt() / 10.0}/${(aBeatOffsetMs * 10).roundToInt() / 10.0} " +
                            "gridB=${(result.bBeatMs * 10).roundToInt() / 10.0}/${(result.bBeatOffsetMs * 10).roundToInt() / 10.0} " +
                            "wsola=${result.wsola} " +
                            "bGain=${((bGainRaw * 100).roundToInt() / 100.0)} " +
                            "aRms=${(result.aRmsDb * 10).roundToInt() / 10.0}dB bRms=${(result.bRmsDb * 10).roundToInt() / 10.0}dB " +
                            "trim=${(result.appliedTrimDb * 10).roundToInt() / 10.0}dB " +
                            "gainDb=${(result.totalGainDb * 10).roundToInt() / 10.0} helperDb=${(result.helperGainDb * 10).roundToInt() / 10.0} aScale=${((result.aScale * 100).roundToInt() / 100.0)} " +
                            "keySim=${((result.keySim * 100).roundToInt() / 100.0)} mode=$bridgeMode " +
                            "elapsed=${elapsed}ms pos=$position",
                    )
                }
            }
        }
    }

    private fun resetVocalBridgePrep(reason: String) {
        bridgeGeneration++
        val had = bridgeJob != null || bridgeBuffer != null || bridgePreparedFor != null
        bridgeJob?.cancel()
        bridgeJob = null
        bridgeKey = null
        bridgeBuffer = null
        bridgePreparedFor = null
        bridgeStartedAtMs = 0L
        bridgeTrimDb = 0.0
        bridgeHelperGainDb = null
        bridgeMode = "weave"
        bridgeKeySim = 1.0
        if (had) AuraMixDiag.log("vocal bridge prep cleared ($reason)")
    }

    /** Abandons the arranged bridge for this route; the watcher re-plans the v95 adaptive window. */
    private fun fallbackNoVocalBridge(reason: String, routeKey: String) {
        if (transition != null) return
        AuraMixDiag.log("vocal bridge fallback → standard adaptive: $reason")
        noBridgeRouteKey = routeKey
        val hadArm = armedOutKey != null || overlapArmedKey != null || gain.vocalBridge != null
        armedOutKey = null
        overlapArmedKey = null
        resetVocalBridgePrep(reason)
        if (hadArm) gain.cancelTransition() else if (gain.vocalBridge != null) gain.clearVocalBridge()
        releaseHeadJob("vocal bridge fallback: $reason")
        plannedKey = null
        plannedPlan = null
        lateWindowStartMs = 0L
        lateWindowPlanKey = null
    }

    private fun scheduleHeadAnalysis(item: MediaItem, key: String) {
        val head = features["$key:${AudioEdge.HEAD.name}"]
        if (head?.hasLoudness == true || profileStore.peek(canonicalKey(item)) != null) return
        scheduleLoudnessForItem(item, key)
    }

    /**
     * Loudness prefetch for the current/next track. Local files use the offline analyzer; online
     * tracks decode a short cached head through the shared data source and measure it with the
     * same BS.1770 meter, so streamed songs no longer sit on the live fallback for the whole track.
     */
    private fun scheduleLoudnessMatch(current: MediaItem, next: MediaItem, currentKey: String, nextKey: String) {
        val currentHead = features["$currentKey:${AudioEdge.HEAD.name}"]
        val currentNeeds = currentHead?.hasLoudness != true &&
            profileStore.peek(canonicalKey(current)) == null
        if (currentNeeds) {
            scheduleLoudnessForItem(current, currentKey)
            return
        }
        val nextHead = features["$nextKey:${AudioEdge.HEAD.name}"]
        val nextNeeds = nextHead?.hasLoudness != true &&
            profileStore.peek(canonicalKey(next)) == null
        if (nextNeeds) scheduleLoudnessForItem(next, nextKey)
    }

    private fun scheduleLoudnessForItem(item: MediaItem, key: String) {
        val edgeKey = "$key:HEAD"
        if (loudnessJobKey == edgeKey && loudnessJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        val last = loudnessTriedAt[key]
        if (last != null && now - last < 15_000L) return
        if (loudnessTriedAt.size > 96) loudnessTriedAt.clear()
        loudnessTriedAt[key] = now
        loudnessJobKey = edgeKey
        loudnessJob?.cancel()
        loudnessSource?.release()
        loudnessSource = null
        if (!isLocal(item) && headDataSourceFactory == null) return
        loudnessJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                delay(350)
                if (isLocal(item)) {
                    val head = withContext(Dispatchers.IO) { feature(item, AudioEdge.HEAD) }
                    if (head != null) {
                        featuresVersion++
                        plannedKey = null
                        val nowCurrent = main.currentMediaItem
                        if (nowCurrent != null && identity(nowCurrent) == key) applyGainFor(item)
                    }
                } else {
                    analyzeStreamLoudness(item, key)
                }
            } catch (_: CancellationException) {
            } finally {
                if (loudnessJobKey == edgeKey) {
                    loudnessSource?.release()
                    loudnessSource = null
                }
            }
        }
    }

    private suspend fun analyzeStreamLoudness(item: MediaItem, key: String) {
        val sr = 44_100
        val ch = 2
        val neededFrames = sr * 8
        val buffer = AuraMixHeadBuffer(sr, ch, neededFrames)
        val source = AuraMixHeadSource(context, headDataSourceFactory, buffer, neededFrames)
        loudnessSource = source
        if (!source.start(item, 0L)) {
            loudnessSource = null
            source.release()
            return
        }
        val deadline = SystemClock.elapsedRealtime() + 9_000L
        while (!buffer.closed && SystemClock.elapsedRealtime() < deadline && scope.isActive) {
            delay(50)
        }
        source.release()
        if (loudnessSource === source) loudnessSource = null
        if (buffer.failed || buffer.frames < sr / 2) return
        val measured = withContext(Dispatchers.Default) {
            PcmFeatureAnalyzer.measureLoudness(buffer)
        } ?: return
        val durationMs = item.mediaMetadata.durationMs?.takeIf { it > 0L } ?: 0L
        val featureKey = "$key:${AudioEdge.HEAD.name}"
        val existing = features[featureKey]
        val measuredFeatures = AudioFeatures(
            durationMs = durationMs,
            contentStartMs = 0L,
            contentEndMs = durationMs,
            leadingSilenceMs = 0L,
            trailingSilenceMs = 0L,
            rmsDb = Double.NaN,
            peakDb = measured.peakDb,
            confidence = 0.9,
            loudnessLufs = measured.loudnessLufs,
        )
        val merged = if (existing != null) {
            if (existing.hasLoudness) existing else existing.copy(
                loudnessLufs = measured.loudnessLufs,
                peakDb = measured.peakDb,
            )
        } else {
            measuredFeatures
        }
        putFeature(featureKey, merged)
        profileStore.put(canonicalKey(item), measured.loudnessLufs, measured.peakDb)
        AuraMixDiag.log(
            "stream loudness profile key=${key.take(48)} lufs=${(measured.loudnessLufs * 10).roundToInt() / 10.0} " +
                "peak=${if (measured.peakDb.isFinite()) (measured.peakDb * 10).roundToInt() / 10.0 else "-"} " +
                "frames=${buffer.frames} closed=${buffer.closed}",
        )
        val nowCurrent = main.currentMediaItem
        if (nowCurrent != null && identity(nowCurrent) == key) applyGainFor(item)
    }

    private fun scheduleAnalysis(current: MediaItem, next: MediaItem, currentKey: String, nextKey: String) {
        val key = "$currentKey->$nextKey"
        if (analysisKey == key && analysisJob != null) return
        analysisKey = key
        analysisJob?.cancel()
        if (!isLocal(current) && !isLocal(next)) return
        analysisJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                // Let the new track settle before touching the decoder/IO thread. Any track,
                // source or queue change cancels this job so playback never waits on analysis.
                delay(420)
                if (isLocal(current)) {
                    val head = withContext(Dispatchers.IO) { feature(current, AudioEdge.HEAD) }
                    if (head != null) {
                        featuresVersion++
                        val nowCurrent = main.currentMediaItem
                        if (nowCurrent != null && identity(nowCurrent) == currentKey) applyGainFor(current)
                        plannedKey = null
                    }
                    val tail = withContext(Dispatchers.IO) { feature(current, AudioEdge.TAIL) }
                    if (tail != null) {
                        featuresVersion++
                        plannedKey = null
                    }
                }
                if (isLocal(next)) {
                    val nextHead = withContext(Dispatchers.IO) { feature(next, AudioEdge.HEAD) }
                    if (nextHead != null) {
                        featuresVersion++
                        plannedKey = null
                        val nowCurrent = main.currentMediaItem
                        if (nowCurrent != null && identity(nowCurrent) == nextKey) applyGainFor(next)
                    }
                }
            } catch (_: CancellationException) {
                // A track/source change cancelled stale analysis; the next watcher tick reschedules.
            }
        }
    }

    private suspend fun feature(item: MediaItem, edge: AudioEdge): AudioFeatures? {
        val key = "${identity(item)}:${edge.name}"
        features[key]?.let { return it }
        if (!isLocal(item)) return null
        val uri = item.localConfiguration?.uri ?: return null
        val value = AudioAnalyzer.analyze(context, uri, edge) ?: return null
        putFeature(key, value)
        if (edge == AudioEdge.HEAD && value.hasLoudness) {
            profileStore.put(canonicalKey(item), value.loudnessLufs, value.peakDb)
        }
        return value
    }

    private fun putFeature(key: String, value: AudioFeatures) {
        features[key] = value
        if (features.size > 512) {
            val iterator = features.keys.iterator()
            var remove = 64
            while (iterator.hasNext() && remove > 0) {
                iterator.next()
                iterator.remove()
                remove--
            }
        }
    }

    /**
     * Logical identity used for persistent loudness profiles. Smart source-swap replaces both
     * the mediaId (provider-qualified song key) and the URI with a different provider, so the
     * profile key is based on normalized track metadata; mediaId is only a fallback when a
     * media item has no usable title/artist.
     */
    private fun canonicalKey(item: MediaItem): String {
        val md = item.mediaMetadata
        val title = md.title?.toString()?.trim()?.lowercase().orEmpty()
        val artist = md.artist?.toString()?.trim()?.lowercase().orEmpty()
        val album = md.albumTitle?.toString()?.trim()?.lowercase().orEmpty()
        if (title.isNotBlank() && artist.isNotBlank()) {
            return "meta:$title|$artist|$album"
        }
        val id = item.mediaId.ifBlank { item.localConfiguration?.uri?.toString().orEmpty() }
        return "id:$id|${md.durationMs ?: 0L}"
    }

    private fun identity(item: MediaItem): String {
        val uri = item.localConfiguration?.uri?.toString().orEmpty()
        return "${item.mediaId}|$uri|${item.mediaMetadata.durationMs ?: 0L}"
    }

    private fun isLocal(item: MediaItem): Boolean {
        val scheme = item.localConfiguration?.uri?.scheme.orEmpty()
        return scheme != "aura" && scheme != "http" && scheme != "https"
    }

    private fun buildPlan(
        config: AuraMixConfig,
        current: MediaItem,
        next: MediaItem,
        duration: Long,
        allowVocalBridge: Boolean = true,
    ): TransitionPlan {
        val mode = if (config.autoCalculate) AuraMixMode.SMART else AuraMixMode.TRADITIONAL
        if (mode == AuraMixMode.OFF) return TransitionPlan.CUT
        // v79/v80: with true overlap mixing the two tracks must start blending well before the
        // switch, so the window is the last [AuraMixConfig.overlapDurationMs] (v91: user-selectable,
        // default 5 s) of the current track instead of the short sequential fade length.
        val configuredMs = if (config.overlapMix) {
            config.overlapDurationMs.coerceIn(3_000L, 12_000L)
        } else {
            config.durationMs
        }
        val analyzedTailRaw = features["${identity(current)}:${AudioEdge.TAIL.name}"]
        val currentHeadFeature = features["${identity(current)}:${AudioEdge.HEAD.name}"]
        val nextHead = features["${identity(next)}:${AudioEdge.HEAD.name}"]
        val playerDuration = duration.takeIf { it > 0L }
        // The container duration reported by the analyzer can disagree with what the player
        // actually renders (VBR headers, trimmed streams). A window taken from the wrong length
        // would silence the track mid-way, so fall back to the player's own duration.
        val analyzedTail = if (playerDuration != null && analyzedTailRaw != null &&
            analyzedTailRaw.durationMs > 0L &&
            kotlin.math.abs(analyzedTailRaw.durationMs - playerDuration) > max(1_500L, playerDuration / 20L)
        ) {
            null
        } else {
            analyzedTailRaw
        }
        val currentDuration = playerDuration
            ?: analyzedTail?.durationMs?.takeIf { it > 0L }
            ?: current.mediaMetadata.durationMs
            ?: 0L
        if (currentDuration <= 0L) return TransitionPlan.CUT
        // v92: streaming tracks get tail features from the silent tail probe; if that probe has
        // not finished yet, extrapolate the beat grid from the inherited head feature so the
        // planner can still snap the window end / align the next track's beat.
        val tailFromHead = currentHeadFeature?.let { tailFeatureFromHead(it, currentDuration) }
        val currentTail = when {
            analyzedTail == null -> tailFromHead
            !analyzedTail.beatReliable && tailFromHead?.beatReliable == true -> analyzedTail.copy(
                bpm = tailFromHead.bpm,
                beatConfidence = tailFromHead.beatConfidence,
                firstBeatMs = tailFromHead.firstBeatMs,
                lastBeatMs = tailFromHead.lastBeatMs,
            )
            else -> analyzedTail
        }
        val nextDuration = nextHead?.durationMs?.takeIf { it > 0L }
            ?: next.mediaMetadata.durationMs
            ?: currentDuration
        if (mode == AuraMixMode.TRADITIONAL) {
            val curF = currentTail?.copy(durationMs = currentDuration)
                ?: AudioFeatures(currentDuration, 0, currentDuration, 0, 0, -18.0, -1.0, .5)
            val nextF = nextHead ?: AudioFeatures(nextDuration, 0, nextDuration, 0, 0, -18.0, -1.0, .5)
            return clampToStream(TransitionPlanner.plan(mode, configuredMs, curF, nextF), currentDuration)
        }
        // Before the next head is decoded (online tracks) the current tail can still place the
        // real content boundary. A neutral next descriptor keeps the window at contentEnd so it
        // does not jump backwards later when the head beat feature arrives.
        val nextForPlan = nextHead ?: AudioFeatures(
            durationMs = nextDuration.takeIf { it > 0L } ?: currentDuration,
            contentStartMs = 0L,
            contentEndMs = nextDuration.takeIf { it > 0L } ?: currentDuration,
            leadingSilenceMs = 0L,
            trailingSilenceMs = 0L,
            rmsDb = -18.0,
            peakDb = -1.0,
            confidence = 0.50,
        )
        val planned = clampToStream(
            TransitionPlanner.plan(
                mode, configuredMs, currentTail, nextForPlan,
                adaptiveDuration = config.adaptiveDuration,
                allowVocalBridge = allowVocalBridge,
                adaptiveTier = config.adaptiveTier,
            ),
            currentDuration,
        )
        if (planned.enabled) return planned
        // Unknown/unsupported sources (online streams, protected containers, failed codec
        // inspection) still get a bounded fade when duration is known instead of a hard cut.
        if (currentDuration <= 1_500L) return TransitionPlan.CUT
        val fadeMs = configuredMs.coerceIn(240L, (currentDuration / 3).coerceAtLeast(240L))
        val curF = currentTail?.copy(durationMs = currentDuration)
            ?: AudioFeatures(currentDuration, 0, currentDuration, 0, 0, -18.0, -1.0, .5)
        val nextF = nextHead
            ?: AudioFeatures(nextDuration, 0, nextDuration, 0, 0, -18.0, -1.0, .5)
        return clampToStream(TransitionPlanner.plan(AuraMixMode.TRADITIONAL, fadeMs, curF, nextF), currentDuration)
    }

    /** v92: turn a beat-grid head feature into a tail feature for streaming tracks without tail data. */
    private fun tailFeatureFromHead(head: AudioFeatures, durationMs: Long): AudioFeatures {
        val beatOk = head.beatReliable
        val beatMs = if (beatOk) 60_000.0 / head.bpm else 0.0
        val last = if (beatOk && head.firstBeatMs >= 0L && durationMs > head.firstBeatMs + 120L) {
            val steps = floor((durationMs - head.firstBeatMs - 120.0) / beatMs).coerceAtLeast(0.0)
            (head.firstBeatMs + steps * beatMs).roundToLong()
        } else {
            head.lastBeatMs
        }
        return head.copy(
            durationMs = durationMs,
            contentStartMs = 0L,
            contentEndMs = durationMs,
            leadingSilenceMs = 0L,
            trailingSilenceMs = 0L,
            confidence = max(head.confidence, 0.55),
            lastBeatMs = last,
        )
    }

    /** Never let a plan place a fade window outside the stream that is actually playing. */
    private fun clampToStream(plan: TransitionPlan, duration: Long): TransitionPlan {
        if (!plan.enabled || duration <= 0L) return plan
        val start = plan.fadeStartMs ?: return plan
        val end = plan.fadeEndMs ?: return plan
        if (start >= 0L && end <= duration && end - start >= 120L) return plan
        if (duration <= 1_500L) return TransitionPlan.CUT
        val fade = plan.overlapMs.coerceIn(240L, (duration / 3).coerceAtLeast(240L))
        return TransitionPlan(
            TransitionStrategy.CROSSFADE, fade, fade, fade, "clamped-to-stream",
            (duration - fade).coerceAtLeast(0L), duration, 0L,
        )
    }

    private fun gainFrom(features: AudioFeatures?): Double? {
        if (features == null || !features.hasLoudness) return null
        val config = settings.state.value
        val desired = config.targetLufs - features.loudnessLufs
        val peakLimit = if (features.peakDb.isFinite() && features.peakDb > -70.0) -1.0 - features.peakDb else AuraMixGainController.MAX_GAIN_DB
        val capped = min(desired, min(AuraMixGainController.MAX_GAIN_DB, peakLimit))
        return capped.coerceIn(AuraMixGainController.MIN_GAIN_DB, AuraMixGainController.MAX_GAIN_DB)
    }

    private fun headFeatureFor(item: MediaItem): AudioFeatures? {
        val mapped = features["${identity(item)}:${AudioEdge.HEAD.name}"]
        if (mapped?.hasLoudness == true) return mapped
        val profile = profileStore.peek(canonicalKey(item)) ?: return mapped
        if (mapped != null) {
            return mapped.copy(
                loudnessLufs = profile.loudnessLufs,
                peakDb = if (profile.peakDb.isFinite()) profile.peakDb else mapped.peakDb,
            )
        }
        val duration = item.mediaMetadata.durationMs?.takeIf { it > 0L } ?: 0L
        return AudioFeatures(
            durationMs = duration,
            contentStartMs = 0L,
            contentEndMs = duration,
            leadingSilenceMs = 0L,
            trailingSilenceMs = 0L,
            rmsDb = Double.NaN,
            peakDb = profile.peakDb,
            confidence = 0.9,
            loudnessLufs = profile.loudnessLufs,
        )
    }

    private fun applyGainFor(item: MediaItem?) {
        if (item == null) {
            gain.setOfflineGain(null)
            return
        }
        val head = headFeatureFor(item)
        if (head?.hasLoudness == true) {
            profileStore.put(canonicalKey(item), head.loudnessLufs, head.peakDb)
        }
        gain.setOfflineGain(gainFrom(head))
    }

    private fun begin(plan: TransitionPlan, next: MediaItem, currentKey: String, nextKey: String, nextIndex: Int) {
        if (transition != null || !main.isPlaying || main.pauseAtEndOfMediaItems ||
            main.repeatMode == Player.REPEAT_MODE_ONE
        ) return
        val current = main.currentMediaItem ?: return
        val start = plan.fadeStartMs ?: return
        val end = plan.fadeEndMs ?: return
        if (end <= start) return
        if (!isQueuedNext(nextIndex, nextKey)) return
        val vbPlan = plan.vocalBridge
        val headBuffer: AuraMixHeadBuffer?
        var overlap: Boolean
        var noOverlapReason = ""
        if (vbPlan != null) {
            val armed = overlapArmedKey == plannedKey && gain.vocalBridge != null &&
                bridgePreparedFor == plannedKey && bridgeBuffer != null
            if (!armed) {
                fallbackNoVocalBridge("begin without armed bridge command", "$currentKey->$nextKey")
                return
            }
            headBuffer = headJob?.buffer
            overlap = true
        } else {
            headBuffer = readyHeadBufferFor(plan, nextKey, start, end)
            overlap = headBuffer != null && overlapArmedKey != null && overlapArmedKey == plannedKey && gain.headMix != null
            noOverlapReason = when {
                overlap -> ""
                headBuffer == null -> "head buffer not ready"
                overlapArmedKey != plannedKey -> "not armed for this plan"
                gain.headMix == null -> "controller has no head mix command"
                else -> "unknown"
            }
        }
        if (vbPlan == null && !overlap && gain.headMix != null) {
            // The head disappeared after the overlap was armed (very unlikely: the buffer is
            // immutable once ready). Drop the mix command so the audio thread stops adding it and
            // continue as a plain sequential fade instead of fading out into silence.
            gain.clearHeadMix()
            overlapArmedKey = null
        }
        val job = headJob
        val skipFrames = if (vbPlan != null) 0 else if (overlap) job?.totalSkipFrames ?: 0 else 0
        val onsetMs = if (vbPlan != null) 0L else if (overlap) headSkipMs(job) else 0L
        transition = ActiveTransition(
            currentKey, nextKey, next.mediaId, plan, nextIndex, SystemClock.elapsedRealtime(),
            overlap, 0L, skipFrames, onsetMs,
        )
        armedOutKey = plannedKey
        // In overlap mode the next track is already fading in through the mixed-in head PCM;
        // a sequential fade-in after the seek would dip its gain a second time.
        if (!overlap) gain.armFadeIn(plan.fadeInMs.toInt())
        AuraMixDiag.log(
            when {
                overlap && vbPlan != null ->
                    "transition begin: VOCAL BRIDGE ${start}..${end} ms bridge=${vbPlan.bridgeMs}ms " +
                        "joinStart=${vbPlan.joinStartMs} vocalStart=${vbPlan.vocalStartMs} " +
                        "bufferFrames=${bridgeBuffer?.frames} nextStart=${plan.nextStartMs} strategy=${plan.strategy}"
                overlap ->
                    "transition begin: OVERLAP mix ${start}..${end} ms headFrames=${headBuffer?.frames} skip=$skipFrames " +
                        "onsetMs=$onsetMs bGain=${((headMixGainFor(next, job) * 100).roundToInt() / 100.0)} " +
                        "nextStart=${plan.nextStartMs} fusion=${if (gain.headMix?.beatMash == true) "beat-mash" else "eq3"} " +
                        "mode=${if (settings.state.value.overlapMix) "overlap" else "sequential"} strategy=${plan.strategy}"
                else ->
                    "transition begin: SEQUENTIAL ${start}..${end} ms (overlap skipped: $noOverlapReason) " +
                        "headState=${headState(plan, nextKey, start, end)}"
            },
        )
        // v92: keep the player page on the current track during the audible overlap. Cover,
        // title and background update only when the real item switch happens (helper swap or
        // hand-off seek), driven by the player/media-session state — no early visual crossfade.
        settings.publishVisual(null)
        val committed = transition
        if (committed != null && committed.overlapMix) {
            // v86: start the muted helper player now so it is buffered and aligned long before
            // the final crossfade; if it cannot be created the legacy v85 seek path takes over.
            helperFailed = false
            ensureHandoffHelper(committed)
            if (vbPlan != null && helperFailed) {
                // Arranged bridge requires the pre-aligned helper; without it fall back to the
                // v95 adaptive window instead of risking a bridge that cuts off at its end.
                AuraMixDiag.log("vocal bridge fallback: helper unavailable at begin")
                noBridgeRouteKey = "$currentKey->$nextKey"
                cancelTransition()
                return
            }
        }
    }

    private fun updateTransition(active: ActiveTransition) {
        val current = main.currentMediaItem
        if (current == null) {
            cancelTransition()
            return
        }
        val currentKey = identity(current)
        if (currentKey == active.nextKey) {
            landOnNext(active)
            return
        }
        if (currentKey != active.currentKey) {
            if (!synchronizing) cancelTransition()
            return
        }
        val start = active.plan.fadeStartMs ?: return
        val end = active.plan.fadeEndMs ?: return
        val position = main.currentPosition
        val elapsed = SystemClock.elapsedRealtime() - active.startedAtMs
        if (elapsed > active.plan.overlapMs + 5_000L) {
            cancelTransition()
            return
        }
        if (active.overlapMix) {
            val buf = headJob?.buffer
            if (buf == null || buf.failed) {
                // Defensive: the mixed head is gone. Stop mixing it and resume the next track from
                // its start instead of seeking past audio the listener never heard.
                if (active.plan.vocalBridge != null) gain.clearVocalBridge() else gain.clearHeadMix()
                active.overlapMix = false
                releaseHandoffHelper("overlap downgraded")
                AuraMixDiag.log("overlap downgraded: head buffer unavailable (buf=${buf != null} failed=${buf?.failed})")
            }
        }
        if (active.overlapMix && !synchronizing) {
            // v86: helper-player hand-off (zero gap). Returns true when the proxy was swapped
            // and this manager has been closed by the service.
            if (advanceHandoff(active, position, start, end)) return
            if (closed) return
        }
        val handoffEngaged = active.overlapMix && helper != null
        if (!synchronizing && !handoffEngaged && position >= end - handoffLeadMs(active.plan.overlapMs)) {
            val index = main.nextMediaItemIndex
            if (isQueuedNext(index, active.nextKey)) {
                synchronizing = true
                // v85: resume exactly where the mixed head was AUDIBLY playing. The head mix maps
                // media time `position` to head offset (position - start); using the player position
                // (the audio track's playback head) avoids both the renderer look-ahead overshoot
                // and the 20 ms polling miss that ended in a full reload / restart.
                val playedInWindow = (position - start).coerceIn(0L, active.plan.overlapMs)
                val seekTarget = if (active.overlapMix) {
                    // v86 fix: resume exactly where the mixed head was audibly playing (the old
                    // call added back the remaining window and always seeked to its very end).
                    clampSeekTarget(
                        main.getMediaItemAt(index),
                        active.plan.nextStartMs + active.headOnsetMs + playedInWindow,
                        0L,
                    )
                } else {
                    active.plan.nextStartMs.coerceAtLeast(0L)
                }
                if (active.overlapMix) {
                    // The audio thread clears its copy on the seek flush; drop the command now
                    // so the passthrough shortcut can resume as soon as the new stream is up.
                    val renderedAtSeek = if (active.plan.vocalBridge != null) gain.vocalBridgeRenderedFrames
                        else gain.headMixRenderedFrames
                    gain.clearHeadMix()
                    gain.clearVocalBridge()
                    // v85: keep the cache warm-up running — it is filling exactly the bytes this
                    // seek is about to read; cancelling it caused the network "reload" stall.
                    detachHeadForHandoff()
                    active.handoffAtMs = SystemClock.elapsedRealtime()
                    AuraMixDiag.log(
                        "overlap handoff seekTo index=$index target=${seekTarget}ms " +
                            "nextStart=${active.plan.nextStartMs}ms onsetMs=${active.headOnsetMs}ms " +
                            "played=${playedInWindow}ms/${active.plan.overlapMs}ms pos=$position " +
                            "rendered=$renderedAtSeek state=${main.playbackState}",
                    )
                } else {
                    AuraMixDiag.log(
                        "sequential handoff seekTo index=$index target=${seekTarget}ms pos=$position " +
                            "fade=${start}..${end}",
                    )
                }
                runCatching {
                    main.seekTo(index, seekTarget)
                    if (active.overlapMix) {
                        // Short micro fade-in: hides any click if the resumed head starts mid-wave
                        // without dipping below the head mix that was just playing at full gain.
                        gain.armFadeIn(HANDOFF_FADE_IN_MS)
                    }
                }.onFailure {
                    cancelTransition()
                }
            } else {
                cancelTransition()
            }
        }
    }

    private fun handoffLeadMs(overlapMs: Long): Long =
        (overlapMs * HANDOFF_LEAD_PERMILLE / 1000L).coerceIn(20L, HANDOFF_MAX_LEAD_MS)

    /** v96: arranged bridge uses a short tail gate so B's first vocal is never attenuated. */
    private fun handoffRampLeadMs(plan: TransitionPlan): Long =
        if (plan.vocalBridge != null) VOCAL_BRIDGE_RAMP_LEAD_MS else HANDOFF_RAMP_START_LEAD_MS

    private fun handoffRampMs(plan: TransitionPlan): Long =
        if (plan.vocalBridge != null) VOCAL_BRIDGE_RAMP_MS else HANDOFF_RAMP_MS

    // ---------------------------------------------------------------------------------------
    // v86 zero-gap hand-off: a muted helper ExoPlayer plays the next track from the exact
    // resume point behind the overlap mix; its content timeline is aligned to the audible head
    // mix, then a short complementary crossfade (old player's media-time gate 1 -> 0, helper
    // volume 0 -> 1) hands the output over before any flush/seek happens, and the player proxy
    // is swapped to the helper. The listener never hears the old player seek or rebuffer.
    // ---------------------------------------------------------------------------------------

    private fun ensureHandoffHelper(active: ActiveTransition) {
        if (helperFailed || helper != null) return
        val host = handoffHost
        if (host == null) {
            helperFailed = true
            return
        }
        val start = active.plan.fadeStartMs ?: return
        val end = active.plan.fadeEndMs ?: return
        val rampLead = handoffRampLeadMs(active.plan)
        val rampMs = handoffRampMs(active.plan)
        val gateStart = end - rampLead
        if (gateStart <= start + 50L || gateStart >= end - 50L) {
            helperFailed = true
            return
        }
        val nextIndex = active.nextIndex
        if (!isQueuedNext(nextIndex, active.nextKey)) {
            helperFailed = true
            return
        }
        val nextItem = main.getMediaItemAt(nextIndex)
        val items = (0 until main.mediaItemCount).map { main.getMediaItemAt(it) }
        val config = settings.state.value
        val helperCtl = AuraMixGainController()
        // Muted pre-roll must not feed the shared visualizer / AuraSing / smart-style state.
        helperCtl.sideChannelsEnabled = false
        helperCtl.setLoudness(config.loudnessMatch, config.targetLufs)
        val bridgeGainDb = if (active.plan.vocalBridge != null) bridgeHelperGainDb else null
        if (config.loudnessMatch) {
            // v98: the bridge helper must reproduce the exact gain baked into the bridge tail
            // (B gain + bridge-only trim), not merely B's generic offline loudness gain.
            helperCtl.setOfflineGain(
                bridgeGainDb ?: gainFrom(features["${identity(nextItem)}:${AudioEdge.HEAD.name}"]),
            )
        } else if (bridgeGainDb != null) {
            helperCtl.setFixedGain(bridgeGainDb)
        }
        val currentPos = runCatching { main.currentPosition }.getOrDefault(start)
        if (currentPos >= gateStart - 1_000L) {
            // The transition began too late to buffer and align the helper before the gate window
            // is written into the main AudioTrack: let the legacy seek hand-off take over cleanly.
            helperFailed = true
            AuraMixDiag.log("handoff helper skipped: begin too late pos=$currentPos gateStart=$gateStart")
            return
        }
        val headStartMs = (active.plan.nextStartMs + active.headOnsetMs).coerceAtLeast(0L)
        val startOffset = (currentPos - start).coerceIn(0L, active.plan.overlapMs)
        val initialPos = clampSeekTarget(nextItem, headStartMs + startOffset, 0L)
        val created = runCatching { host.createHandoffPlayer(items, nextIndex, initialPos, helperCtl) }.getOrNull()
        if (created == null) {
            helperFailed = true
            AuraMixDiag.log("handoff helper create failed → v85 seek fallback")
            return
        }
        helper = created
        helperGain = helperCtl
        helperFailed = false
        helperPlaying = false
        helperAlignCompMs = HANDOFF_ALIGN_STARTUP_COMP_MS
        helperAlignLastSeekAtMs = 0L
        helperAlignLastErrMs = 0L
        helperAlignSeeks = 0
        helperAlignedLocked = false
        handoffRampStarted = false
        handoffFastRampUntilMs = 0L
        val gateEnd = (gateStart + rampMs).coerceAtMost(end - 30L)
        // v89 fix: arm the gate window right when the helper is created (v86 timing). Delaying it
        // to gateStart-600 raced the renderer/AudioTrack write-ahead on devices with a large audio
        // buffer: the gate command arrived after PCM inside the ramp had already been queued at
        // full gain, causing an abrupt level drop / stall feel at the hand-off. The gate is a
        // no-op until its media-time window starts, so arming early costs nothing.
        handoffGateArmed = true
        gain.armHandoffGateWindow(gateStart, gateEnd)
        AuraMixDiag.log(
            "handoff helper created: index=$nextIndex startPos=${initialPos}ms gate=${gateStart}..${gateEnd}ms " +
                "plan=${start}..${end}ms items=${items.size} onsetMs=${active.headOnsetMs} " +
                "loud=${config.loudnessMatch} offGain=${helperCtl.offlineGainDb} " +
                "fixedGain=${helperCtl.fixedGainDb} bridgeGainDb=${bridgeGainDb} " +
                "bridgeMode=$bridgeMode gateArmedEarly=true",
        )
    }

    /**
     * Keeps the muted helper's content position locked to the audible overlap mix:
     * desired(next-track media time) = nextStart + onset + (audible position - window start).
     * Correction seeks are hidden behind P1 (helper is muted); the measured drift learns the
     * seek restart latency so the next correction lands within a few milliseconds.
     */
    private fun alignHelper(active: ActiveTransition, h: ExoPlayer, position: Long, start: Long) {
        // v92: wait until the overlap is audibly running; at start+0 the helper has not started
        // advancing yet, so a zero error was a false 'locked' signal that hid the first drift.
        if (position < start + 120L) return
        val gateStart = (active.plan.fadeEndMs ?: return) - handoffRampLeadMs(active.plan)
        val nextStart = active.plan.nextStartMs.coerceAtLeast(0L)
        val onset = active.headOnsetMs
        val desired = (nextStart + onset + (position - start)).coerceAtLeast(nextStart + onset)
        val p2 = runCatching { h.currentPosition }.getOrDefault(-1L)
        if (p2 < 0L) return
        val err = p2 - desired
        helperAlignLastErrMs = err
        if (kotlin.math.abs(err) <= HANDOFF_ALIGN_TOLERANCE_MS) {
            if (!helperAlignedLocked) {
                helperAlignedLocked = true
                AuraMixDiag.log(
                    "handoff helper locked: pos=$position desired=$desired p2=$p2 err=${err}ms " +
                        "seeks=$helperAlignSeeks/$HANDOFF_ALIGN_MAX_SEEKS (tol=$HANDOFF_ALIGN_TOLERANCE_MS ms)",
                )
            }
            return
        }
        helperAlignedLocked = false
        // v91: stop correcting well before the gate window so the final seek has time to settle
        // READY; keep measuring the residual error so the go/no-go check uses fresh data.
        if (position >= gateStart - HANDOFF_ALIGN_STOP_LEAD_MS) return
        val now = SystemClock.elapsedRealtime()
        if (now - helperAlignLastSeekAtMs < HANDOFF_ALIGN_STEP_GUARD_MS) return
        if (helperAlignSeeks >= HANDOFF_ALIGN_MAX_SEEKS) return
        if (helperAlignLastSeekAtMs > 0L) {
            // Both players advance at 1x, so the residual error equals comp - restart latency.
            helperAlignCompMs = (helperAlignCompMs - err).coerceIn(0L, HANDOFF_ALIGN_COMP_MAX_MS)
        }
        val target = (desired + helperAlignCompMs).coerceAtLeast(0L)
        helperAlignLastSeekAtMs = now
        helperAlignSeeks++
        runCatching { h.seekTo(active.nextIndex, target) }
        AuraMixDiag.log(
            "handoff helper align #$helperAlignSeeks/$HANDOFF_ALIGN_MAX_SEEKS: p1=${position}ms desired=${desired}ms " +
                "p2=${p2}ms err=${err}ms comp=${helperAlignCompMs}ms → seekTo=${target}ms",
        )
    }

    private fun helperTargetVolume(): Float =
        runCatching { main.volume }.getOrDefault(1f).let { if (it > 0.01f) it else 1f }.coerceIn(0f, 1f)

    private fun startHandoffRamp(active: ActiveTransition, h: ExoPlayer, position: Long) {
        val now = SystemClock.elapsedRealtime()
        if (!handoffGateArmed) {
            val endMs = active.plan.fadeEndMs ?: 0L
            val rampLead = handoffRampLeadMs(active.plan)
            val rampMs = handoffRampMs(active.plan)
            val gs = (endMs - rampLead).coerceAtLeast(1L)
            val ge = (gs + rampMs).coerceAtMost((endMs - 30L).coerceAtLeast(gs + 1L))
            gain.armHandoffGateWindow(gs, ge)
            handoffGateArmed = true
            AuraMixDiag.log("handoff gate armed late ${gs}..${ge}ms pos=$position")
        }
        handoffRampStarted = true
        handoffRampStartAtMs = now
        handoffFastRampUntilMs = 0L
        handoffRampTargetVolume = helperTargetVolume()
        runCatching { h.volume = 0f }
        AuraMixDiag.log(
            "handoff ramp start: pos=${position} end=${active.plan.fadeEndMs} ramp=${handoffRampMs(active.plan)}ms " +
                "helperPos=${runCatching { h.currentPosition }.getOrDefault(-1L)}ms err=${helperAlignLastErrMs}ms " +
                "targetVol=${(handoffRampTargetVolume * 100).roundToInt() / 100.0} alignSeeks=$helperAlignSeeks " +
                "gate=${gain.handoffGate?.let { "${it.startUs / 1000}..${it.endUs / 1000}ms" } ?: "-"}",
        )
    }

    /** Runs the helper pre-alignment, the complementary crossfade and the final proxy swap. */
    private fun advanceHandoff(active: ActiveTransition, position: Long, start: Long, end: Long): Boolean {
        val h = helper ?: return false
        if (!active.overlapMix) {
            releaseHandoffHelper("overlap downgraded")
            return false
        }
        val now = SystemClock.elapsedRealtime()
        val error = runCatching { h.playerError }.getOrNull()
        if (error != null) {
            failHandoff("helper player error ${error.errorCodeName}")
            return false
        }
        val state = runCatching { h.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            failHandoff("helper state=$state")
            return false
        }
        val gateStart = (end - handoffRampLeadMs(active.plan)).coerceAtLeast(start + 1L)
        val gateEnd = (gateStart + handoffRampMs(active.plan)).coerceAtMost(end - 30L)
        if (!handoffRampStarted) {
            if (state == Player.STATE_READY && h.isPlaying) {
                helperPlaying = true
                alignHelper(active, h, position, start)
            } else {
                helperPlaying = false
                if (!h.playWhenReady && state != Player.STATE_IDLE) {
                    // main is playing again after a brief buffering pause: resume the muted helper
                    runCatching { h.playWhenReady = true }
                }
            }
            // v89: gate window is armed at helper creation. Keep this only as a defensive fallback
            // (e.g. a helper created by a replan path) so the ramp always has a command.
            if (!handoffGateArmed) {
                gain.armHandoffGateWindow(gateStart, gateEnd)
                handoffGateArmed = true
                AuraMixDiag.log("handoff gate armed (fallback) ${gateStart}..${gateEnd}ms pos=$position")
            }
            val ready = helperPlaying && state == Player.STATE_READY && h.isPlaying &&
                kotlin.math.abs(helperAlignLastErrMs) <= HANDOFF_ALIGN_MAX_ERR_MS
            // The main renderer writes ~320 ms ahead of the audible position, so gate PCM for
            // [gateStart, gateEnd] is already in the AudioTrack before `position` reaches gateStart.
            // Decide go/no-go BEFORE that point: a late failure would leave a baked-in fade to
            // silence on the main player and turn the fallback into an audible hole. v91: correction
            // seeks stop at gateStart - 1000 ms, so anything still not READY here is a real failure.
            if (!ready && position >= gateStart - HANDOFF_READY_DEADLINE_LEAD_MS) {
                failHandoff(
                    "helper not ready before gate commit (pos=$position gateStart=$gateStart " +
                        "state=$state playing=${h.isPlaying} helperPlayed=$helperPlaying " +
                        "err=${helperAlignLastErrMs}ms seeks=$helperAlignSeeks/$HANDOFF_ALIGN_MAX_SEEKS)",
                )
                return false
            }
            if (position >= gateStart) {
                if (ready) startHandoffRamp(active, h, position)
                else {
                    failHandoff("helper not ready at ramp gate (state=$state playing=${h.isPlaying} err=${helperAlignLastErrMs}ms)")
                    return false
                }
            }
            return false
        }
        // ---- complementary crossfade: helper volume 0 -> user volume while P1 gate 1 -> 0 ----
        // Both gains are driven by the SAME audible media clock: P1's gate ramps on its media
        // timestamps in [gateStart, gateEnd], the helper volume mirrors (pos - gateStart) / span.
        // A late tick therefore catches up instead of leaving a level dip, and playback speed
        // needs no special handling.
        val fast = handoffFastRampUntilMs > 0L
        val elapsed = now - handoffRampStartAtMs
        val span = (gateEnd - gateStart).coerceAtLeast(1L)
        val frac = if (fast) {
            (elapsed.toFloat() / HANDOFF_FAST_RAMP_MS.toFloat()).coerceIn(0f, 1f)
        } else {
            ((position - gateStart + HANDOFF_VOLUME_LEAD_MS).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        }
        // v102: equal-power hand-off curve (sin on the helper, cos on the main gate). A linear
        // complementary fade between two copies of the same next-track audio that are only
        // aligned to within ExoPlayer seek jitter (~5-40 ms) loses ~3 dB at the midpoint — heard
        // as a short "volume dip" exactly when the track switches. Equal-power keeps summed
        // power flat for the decorrelated case and also fixes non-vocal hand-offs.
        val vol = handoffRampTargetVolume * sin(frac * PI * 0.5).toFloat()
        if (runCatching { h.volume }.getOrDefault(-1f) != vol) runCatching { h.volume = vol }
        val swapReady = if (fast) elapsed >= HANDOFF_FAST_RAMP_MS + 12L
            else position >= gateEnd + HANDOFF_SWAP_MARGIN_MS
        if (swapReady) {
            if (tryCompleteHandoff(active, h, position)) return true
            return false
        }
        if (elapsed > HANDOFF_RAMP_TIMEOUT_MS + handoffRampMs(active.plan)) {
            failHandoff("ramp timeout elapsed=${elapsed}ms pos=$position frac=$frac")
            return false
        }
        return false
    }

    private fun tryCompleteHandoff(active: ActiveTransition, h: ExoPlayer, position: Long): Boolean {
        val host = handoffHost ?: return false
        val ctl = helperGain ?: return false
        val now = SystemClock.elapsedRealtime()
        val helperPos = runCatching { h.currentPosition }.getOrDefault(-1L)
        AuraMixDiag.log(
            "handoff swap request: pos=$position end=${active.plan.fadeEndMs} helperPos=${helperPos}ms " +
                "err=${helperAlignLastErrMs}ms rampElapsed=${if (handoffRampStarted) now - handoffRampStartAtMs else -1L}ms " +
                "alignSeeks=$helperAlignSeeks state=${runCatching { h.playbackState }.getOrDefault(-1)}",
        )
        active.handoffAtMs = now
        helper = null
        helperGain = null
        helperPlaying = false
        helperAlignedLocked = false
        handoffRampStarted = false
        handoffFastRampUntilMs = 0L
        handoffGateArmed = false
        val ok = runCatching { host.completeHandoff(h, main, ctl) }.getOrDefault(false)
        if (!ok) {
            runCatching { h.volume = 0f; h.pause(); h.release() }
            helperFailed = true
            gain.clearHandoffGate()
            AuraMixDiag.log("handoff swap rejected by host → v85 seek fallback")
            return false
        }
        return true
    }

    private fun failHandoff(reason: String) {
        val h = helper
        helper = null
        helperGain = null
        helperFailed = true
        helperPlaying = false
        helperAlignedLocked = false
        handoffRampStarted = false
        handoffFastRampUntilMs = 0L
        handoffGateArmed = false
        helperAlignLastSeekAtMs = 0L
        gain.clearHandoffGate()
        if (h != null) runCatching { h.volume = 0f; h.pause(); h.release() }
        AuraMixDiag.log("handoff helper failed → v85 seek fallback: $reason")
    }

    private fun releaseHandoffHelper(reason: String) {
        val h = helper
        val hadWork = h != null || helperGain != null || handoffRampStarted || handoffFastRampUntilMs > 0L ||
            gain.handoffActive || gain.handoffStayMuted || gain.handoffGate != null
        helper = null
        helperGain = null
        helperFailed = false
        helperPlaying = false
        helperAlignedLocked = false
        handoffRampStarted = false
        handoffFastRampUntilMs = 0L
        handoffGateArmed = false
        helperAlignCompMs = HANDOFF_ALIGN_STARTUP_COMP_MS
        helperAlignLastSeekAtMs = 0L
        helperAlignLastErrMs = 0L
        helperAlignSeeks = 0
        if (h != null) runCatching { h.volume = 0f; h.pause(); h.release() }
        gain.clearHandoffGate()
        if (hadWork) AuraMixDiag.log("handoff helper released ($reason)")
    }

    /** Audio thread observed the main renderer advancing to the next stream (write-ahead early). */
    private fun onHandoffStreamCut() {
        if (closed) return
        val active = transition
        val h = helper
        if (active == null || h == null || !active.overlapMix) {
            gain.clearHandoffGate()
            return
        }
        val now = SystemClock.elapsedRealtime()
        AuraMixDiag.log(
            "handoff stream cut observed: rampStarted=$handoffRampStarted helperState=${h.playbackState} " +
                "helperPlaying=${helperPlaying} item=${main.currentMediaItemIndex} pos=${main.currentPosition}",
        )
        if (!handoffRampStarted) {
            val state = runCatching { h.playbackState }.getOrDefault(Player.STATE_IDLE)
            val helperReady = state == Player.STATE_READY && (h.isPlaying || helperPlaying)
            if (helperReady) {
                val curKey = main.currentMediaItem?.let { identity(it) }
                if (curKey != active.currentKey) {
                    // The item transition listener (landOnNext) owns the swap from here.
                    gain.forceHandoffMuteNow()
                    return
                }
                handoffRampTargetVolume = helperTargetVolume()
                startHandoffRamp(active, h, main.currentPosition)
                // Emergency path (main thread stalled past the gate): the main output is already
                // gated to silence, so skip the slow ramp — let the next tick cut over at once.
                handoffRampStartAtMs = now - HANDOFF_FAST_RAMP_MS - 30L
                runCatching { h.volume = handoffRampTargetVolume }
            } else {
                failHandoff("stream cut with helper state=$state playing=${h.isPlaying} played=$helperPlaying")
                return
            }
        }
        // Non-zero marker: next ticks ramp the helper at the fast rate and swap as soon as full.
        handoffFastRampUntilMs = now + HANDOFF_RAMP_TIMEOUT_MS
    }

    /**
     * v85: hand-off happened — the main player is about to read this track from the shared cache.
     * Do NOT cancel the background cache warm-up here: it is writing exactly the bytes the seek
     * needs, and cancelling it mid-flight left the hand-off reading from the network (the
     * "reload" feeling). Let it finish its bounded budget on its own; the buffer is dropped for GC.
     */
    private fun detachHeadForHandoff() {
        val job = headJob ?: return
        headJob = null
        if (overlapArmedKey != null) overlapArmedKey = null
        val warm = job.warm
        job.warm = null
        // job.source is already null after "head ready"; the warm thread owns its source now.
        job.source?.release()
        job.source = null
        AuraMixDiag.log(
            "head detached at handoff (warm=${if (warm != null) "left running" else "none"} " +
                "frames=${job.buffer.frames}/${job.neededFrames})",
        )
    }

    private fun isQueuedNext(index: Int, identity: String): Boolean =
        index != C.INDEX_UNSET && index in 0 until main.mediaItemCount &&
            identity(main.getMediaItemAt(index)) == identity

    /**
     * Where the main player must resume the next track after an overlap mix: right after the part
     * of its head that was already mixed in. Never past the end of that track, otherwise the seek
     * would run into the following item.
     */
    private fun clampSeekTarget(next: MediaItem, nextStartMs: Long, overlapMs: Long): Long {
        val start = nextStartMs.coerceAtLeast(0L)
        val target = start + overlapMs.coerceAtLeast(0L)
        val known = features["${identity(next)}:${AudioEdge.HEAD.name}"]?.durationMs?.takeIf { it > 0L }
            ?: next.mediaMetadata.durationMs?.takeIf { it > 0L }
            ?: return target
        return target.coerceAtMost((known - 1_000L).coerceAtLeast(start))
    }

    /**
     * v84: the player landed on the next item before our own hand-off seek fired. That happens
     * when the renderer reaches the natural end of the current item first — e.g. the main thread
     * was briefly busy on the end-of-track tick, or the real stream ended a little earlier than
     * the reported duration. The mixed-in head has already played up to
     * [AuraMixGainController.headMixRenderedFrames], so continue exactly there instead of letting
     * the next track restart from its beginning (which reset the whole fade-in and sounded awful).
     */
    private fun landOnNext(active: ActiveTransition) {
        if (active.overlapMix && active.handoffAtMs == 0L) {
            val h = helper
            if (h != null) {
                val state = runCatching { h.playbackState }.getOrDefault(Player.STATE_IDLE)
                val helperReady = state == Player.STATE_READY && (h.isPlaying || helperPlaying)
                if (helperReady) {
                    if (!handoffRampStarted || handoffRampTargetVolume <= 0f) {
                        handoffRampTargetVolume = helperTargetVolume()
                    }
                    runCatching { h.volume = handoffRampTargetVolume }
                    AuraMixDiag.log(
                        "landOnNext with ready helper → direct swap instead of corrective seek " +
                            "(rampStarted=$handoffRampStarted helperPos=${runCatching { h.currentPosition }.getOrDefault(-1L)}ms " +
                            "err=${helperAlignLastErrMs}ms)",
                    )
                    if (tryCompleteHandoff(active, h, main.currentPosition)) return
                    // swap rejected: tryCompleteHandoff already released h & cleared the gate;
                    // fall through to the legacy corrective seek below.
                } else {
                    releaseHandoffHelper("landOnNext helper not ready state=$state")
                    helperFailed = true
                }
            }
        }
        if (active.overlapMix && active.handoffAtMs == 0L) {
            val renderedFrames = if (active.plan.vocalBridge != null) gain.vocalBridgeRenderedFrames
                else gain.headMixRenderedFrames
            val rate = (headJob?.buffer?.sampleRate ?: gain.inputSampleRate).coerceAtLeast(1)
            val renderedMs = if (renderedFrames > 0) {
                (renderedFrames.toLong() * 1000L / rate).coerceIn(0L, active.plan.overlapMs)
            } else {
                0L
            }
            val index = main.currentMediaItemIndex
            val item = if (index in 0 until main.mediaItemCount) main.getMediaItemAt(index) else null
            if (item != null && identity(item) == active.nextKey) {
                val resumeAt = active.plan.nextStartMs + active.headOnsetMs + renderedMs
                val target = clampSeekTarget(item, resumeAt, 0L)
                gain.clearHeadMix()
                gain.clearVocalBridge()
                detachHeadForHandoff()
                active.handoffAtMs = SystemClock.elapsedRealtime()
                AuraMixDiag.log(
                    "overlap landed naturally before handoff: rendered=${renderedMs}ms/${active.plan.overlapMs}ms " +
                        "onsetMs=${active.headOnsetMs}ms → corrective seekTo index=$index target=${target}ms " +
                        "pos=${main.currentPosition}",
                )
                runCatching {
                    synchronizing = true
                    main.seekTo(index, target)
                    gain.armFadeIn(HANDOFF_FADE_IN_MS)
                }.onFailure {
                    AuraMixDiag.log(
                        "corrective handoff seek failed: ${it.javaClass.simpleName}: ${it.message.orEmpty().take(60)}",
                    )
                }
            }
        }
        finishTransition()
    }

    private fun finishTransition() {
        releaseHandoffHelper("transition finished")
        val ended = transition
        val handoffAt = ended?.handoffAtMs ?: 0L
        transition = null
        synchronizing = false
        plannedKey = null
        plannedPlan = null
        armedOutKey = null
        overlapArmedKey = null
        handoffGateArmed = false
        lateWindowStartMs = 0L
        lateWindowPlanKey = null
        replanOldStartMs = 0L
        replanOldEndMs = 0L
        replanOldOverlapMs = 0L
        replanLateLeadMs = LATE_REGLUE_LEAD_MS
        replanHoldUntilMs = 0L
        noBridgeRouteKey = null
        gain.clearHeadMix()
        gain.clearVocalBridge()
        resetVocalBridgePrep("transition finished")
        releaseHeadJob("transition finished")
        settings.publishVisual(null)
        applyGainFor(main.currentMediaItem)
        if (handoffAt > 0L) {
            AuraMixDiag.log(
                "overlap handoff finished in ${SystemClock.elapsedRealtime() - handoffAt}ms " +
                    "overlap=${ended?.overlapMix} pos=${main.currentPosition}",
            )
        }
    }

    /**
     * v88: the preflight probe wants to swap the next queue item. Once the hand-off tail has begun
     * arming its media-time gate (or is already ramping/swapping), the next item is frozen for the
     * last few hundred milliseconds; the probe defers instead of invalidating baked audio.
     */
    fun canReplaceNextItemNow(): Boolean {
        if (handoffRampStarted || handoffGateArmed || gain.handoffGate != null) return false
        val active = transition
        if (active != null) {
            val start = active.plan.fadeStartMs
            val end = active.plan.fadeEndMs
            if (active.plan.vocalBridge != null) {
                // Keep the arranged bridge intact once its audible window is about to start; before
                // that smart source switching may still replace the next item and replan cleanly.
                if (start != null && main.currentPosition >= start - VOCAL_BRIDGE_RAMP_LEAD_MS) return false
            }
            if (end != null && main.currentPosition >= end - handoffRampLeadMs(active.plan) - 60L) return false
            return true
        }
        val planned = plannedPlan
        if (gain.vocalBridge != null && planned?.fadeStartMs != null &&
            main.currentPosition >= planned.fadeStartMs!! - VOCAL_BRIDGE_RAMP_LEAD_MS
        ) return false
        if (armedOutKey != null && planned?.fadeEndMs != null &&
            main.currentPosition >= planned.fadeEndMs!! - handoffRampLeadMs(planned) - 60L
        ) return false
        return true
    }

    /**
     * v90: current-source smart switch can create its own muted helper player and swap the
     * stable proxy without flushing the audible player. Only safe when AuraMix is not in the
     * middle of an overlap/armed fade or already owns a hand-off helper.
     */
    fun canSeamlessSourceSwap(): Boolean =
        !sourceSwapPending && transition == null && !synchronizing && helper == null &&
            !handoffRampStarted && !handoffGateArmed && gain.handoffGate == null &&
            gain.vocalBridge == null &&
            !gain.handoffActive && !gain.handoffStayMuted && !gain.audioEnvelopeActive

    /**
     * v103: 混音相位快照，供智能换源仲裁（PlaybackService.requestSmartSwitch）。
     *  - "window"：过渡已进窗口或交接尾段（bridge/gate/ramp 渲染中）→ 换源必须让路，任何取消都会
     *    把音频线程增益瞬间拉回 1.0（爆音）或留下静音缺口；
     *  - "armed"：只提前 armed 了淡出但还没进窗口 → 换源可以先行，armed 由 onSourceSwapPending 瞬时拆除；
     *  - "idle"：无混音工作。
     */
    fun mixPhase(): String = when {
        closed -> "closed"
        transition != null || synchronizing ||
            handoffRampStarted || handoffGateArmed || gain.handoffGate != null ||
            gain.vocalBridge != null || gain.handoffStayMuted || gain.handoffActive -> "window"
        armedOutKey != null || overlapArmedKey != null ||
            bridgePreparedFor != null || bridgeJob?.isActive == true -> "armed"
        else -> "idle"
    }

    /**
     * v91: called before a current-source helper swap starts. The old player keeps playing its
     * current PCM untouched, but AuraMix freezes planning / head predecode so no fade or helper is
     * armed for the player that is about to be retired. Safe only when [canSeamlessSourceSwap].
     */
    fun onSourceSwapPending() {
        if (closed) return
        sourceSwapPending = true
        // v103: head 预解码属于即将被替换的播放器/带宽，换源期间释放，换源结束后按剩余时间重排。
        if (headJob != null) releaseHeadJob("source swap pending")
        if (transition != null || armedOutKey != null || overlapArmedKey != null || headJob != null ||
            helper != null || gain.headMix != null || gain.vocalBridge != null ||
            bridgePreparedFor != null || bridgeJob?.isActive == true ||
            gain.fadeOut != null || gain.pendingFadeIn != null ||
            gain.handoffGate != null || gain.audioEnvelopeActive || gain.handoffActive || gain.handoffStayMuted
        ) {
            cancelTransition()
        }
        plannedKey = null
        plannedPlan = null
        lateWindowStartMs = 0L
        lateWindowPlanKey = null
        settings.publishVisual(null)
        AuraMixDiag.log("source swap pending: mix planning frozen while helper prepares")
    }

    /** The helper swap did not commit (fallback to in-place replace / aborted): resume AuraMix. */
    fun onSourceSwapAborted() {
        if (closed || !sourceSwapPending) return
        sourceSwapPending = false
        plannedKey = null
        plannedPlan = null
        observedCurrentKey = null
        replanBridgeUntilMs = 0L
        replanHoldUntilMs = 0L
        headFallbackKey = null
        headExhaustLoggedKey = null
        noBridgeRouteKey = null
        resetVocalBridgePrep("source swap aborted")
        applyGainFor(main.currentMediaItem)
        AuraMixDiag.log("source swap aborted: mix planning resumed")
    }

    /**
     * v88: smart source switch replaced the currently playing track ("current_replaced").
     * - Before the overlap is audible: silently replan, keeping the next track's decoded head.
     * - Inside the audible overlap: the audio thread releases the old head smoothly (bridge) while
     *   A returns to full, then the watcher derives a shortened late window at the same tail end
     *   and re-glues the mix; the next track's head continues from where the listener already was.
     * - During the hand-off tail: complete fallback — release the helper/gate so the new source
     *   plays at full level with no residual mute.
     */
    fun onCurrentSourceReplaced(item: MediaItem?) {
        val active = transition
        val startMs = active?.plan?.fadeStartMs ?: plannedPlan?.fadeStartMs ?: 0L
        val endMs = active?.plan?.fadeEndMs ?: plannedPlan?.fadeEndMs ?: 0L
        val position = runCatching { main.currentPosition }.getOrDefault(0L)
        val remaining = (endMs - position).coerceAtLeast(0L)
        val now = SystemClock.elapsedRealtime()
        val vocalBridgeEngaged = gain.vocalBridge != null
        val tail = handoffRampStarted || handoffGateArmed || gain.handoffGate != null ||
            gain.handoffStayMuted || vocalBridgeEngaged ||
            (active?.plan?.vocalBridge != null && position >= (active.plan.fadeStartMs ?: 0L) - VOCAL_BRIDGE_RAMP_LEAD_MS)
        if (tail) {
            releaseHandoffHelper("current replaced in handoff tail")
            gain.clearHandoffGate()
            transition = null
            synchronizing = false
            armedOutKey = null
            overlapArmedKey = null
            lateWindowStartMs = 0L
            lateWindowPlanKey = null
            replanOldEndMs = 0L
            replanOldStartMs = 0L
            replanOldOverlapMs = 0L
            plannedKey = null
            plannedPlan = null
            resetVocalBridgePrep("current replaced in handoff/bridge")
            tailPcmKey = null
            tailPcmBuffer = null
            tailProbeDoneKey = null
            noBridgeRouteKey = null
            AuraMixDiag.log(
                "mix replan reason=current_replaced phase=handoff-tail remainingMs=$remaining action=fallback",
            )
            gain.cancelTransition()
            observedCurrentKey = item?.let { identity(it) }
            replanBridgeUntilMs = now + REPLAN_BRIDGE_GUARD_MS
            replanHoldUntilMs = now + REPLAN_HOLD_MS
            applyGainFor(item)
            settings.publishVisual(null)
            return
        }
        // Armed-but-not-yet-audible (pre-window) must not record a head offset; an active
        // transition or an envelope already inside its window does.
        val inAudibleWindow = active != null ||
            (endMs > 0L && position >= startMs && gain.audioEnvelopeActive)
        val phase = when {
            active?.overlapMix == true -> "overlap"
            active != null -> "fade"
            armedOutKey != null || gain.headMix != null || gain.vocalBridge != null || gain.fadeOut != null -> "armed"
            else -> "pre-window"
        }
        val action = when {
            !inAudibleWindow -> "replan"
            remaining >= MIN_REGLUE_WINDOW_MS + 200L -> "short-reglue"
            else -> "sequential"
        }
        // Keep the old window for head-offset continuation only when it was actually started.
        if (inAudibleWindow) {
            replanOldStartMs = startMs
            replanOldEndMs = endMs
            replanOldOverlapMs = (endMs - startMs).coerceAtLeast(0L)
        } else {
            replanOldStartMs = 0L
            replanOldEndMs = 0L
            replanOldOverlapMs = 0L
        }
        // Next item is unchanged: if its head is already decoded (the common mid-window case) the
        // shortened window can re-glue right away; otherwise wait for a fresh decode.
        val headReadyForReuse = headJob?.let { it.statsReady && it.buffer.closed && !it.buffer.failed } == true
        replanLateLeadMs = if (headReadyForReuse) LATE_REGLUE_LEAD_MS else REPLAN_DECODE_LEAD_MS
        if (inAudibleWindow) {
            gain.beginBridgeRelease(AuraMixGainController.REPLAN_BRIDGE_MS)
        } else {
            gain.cancelTransition()
        }
        releaseHandoffHelper("current source replaced")
        transition = null
        synchronizing = false
        armedOutKey = null
        overlapArmedKey = null
        resetVocalBridgePrep("current source replaced")
        tailPcmKey = null
        tailPcmBuffer = null
        tailProbeDoneKey = null
        noBridgeRouteKey = null
        lateWindowStartMs = 0L
        lateWindowPlanKey = null
        // Next item is unchanged: keep headJob (ensureHeadJob rebases it for the shorter window)
        // but allow a fresh decode if it never finished.
        headAttemptKey = null
        headAttempts = 0
        headSpawns = 0
        headFallbackKey = null
        headExhaustLoggedKey = null
        plannedKey = null
        plannedPlan = null
        replanBridgeUntilMs = now + REPLAN_BRIDGE_GUARD_MS
        replanHoldUntilMs = now + REPLAN_HOLD_MS
        observedCurrentKey = item?.let { identity(it) }
        AuraMixDiag.log(
            "mix replan reason=current_replaced phase=$phase remainingMs=$remaining action=$action " +
                "pos=$position window=$startMs..$endMs",
        )
        applyGainFor(item)
        settings.publishVisual(null)
    }

    /**
     * v88: smart source switch replaced the queued next item ("next_replaced").
     * - Before / inside an overlap: bridge-release the old provider's head if audible, discard the
     *   old head decode, reset retry counters, and let the watcher re-plan/re-decode immediately
     *   (with a shortened late window if the overlap already started).
     * - During the hand-off tail: the service defers the swap; as a safety net cancel the
     *   transition cleanly and never release the active player.
     */
    fun onNextItemReplaced() {
        val active = transition
        val now = SystemClock.elapsedRealtime()
        val startMs = active?.plan?.fadeStartMs ?: plannedPlan?.fadeStartMs ?: 0L
        val endMs = active?.plan?.fadeEndMs ?: plannedPlan?.fadeEndMs ?: 0L
        val position = runCatching { main.currentPosition }.getOrDefault(0L)
        val remaining = (endMs - position).coerceAtLeast(0L)
        if (active != null && (handoffRampStarted || handoffGateArmed || gain.handoffGate != null ||
                gain.vocalBridge != null)
        ) {
            AuraMixDiag.log(
                "mix replan reason=next_replaced phase=handoff-tail remainingMs=$remaining action=fallback",
            )
            noBridgeRouteKey = null
            cancelTransition()
            resetVocalBridgePrep("next item replaced")
            return
        }
        val phase = when {
            active?.overlapMix == true -> "overlap"
            active != null -> "fade"
            armedOutKey != null || gain.headMix != null || gain.vocalBridge != null || gain.fadeOut != null -> "armed"
            else -> "pre-window"
        }
        val audible = active != null
        val action = when {
            audible && remaining >= MIN_REGLUE_WINDOW_MS + 200L -> "short-reglue"
            audible -> "sequential"
            else -> "replan"
        }
        if (audible) {
            replanOldStartMs = startMs
            replanOldEndMs = endMs
            replanOldOverlapMs = (endMs - startMs).coerceAtLeast(0L)
        } else {
            replanOldStartMs = 0L
            replanOldEndMs = 0L
            replanOldOverlapMs = 0L
        }
        // Old provider's head is discarded: give the new source head time to decode before the
        // shortened late window starts, matching the A timeline via the head offset.
        replanLateLeadMs = REPLAN_DECODE_LEAD_MS
        if (audible) {
            gain.beginBridgeRelease(AuraMixGainController.REPLAN_BRIDGE_MS)
        } else {
            gain.cancelTransition()
        }
        releaseHandoffHelper("next item replaced")
        transition = null
        synchronizing = false
        armedOutKey = null
        overlapArmedKey = null
        resetVocalBridgePrep("next item replaced")
        noBridgeRouteKey = null
        lateWindowStartMs = 0L
        lateWindowPlanKey = null
        if (headJob != null) releaseHeadJob("next item replaced")
        headFallbackKey = null
        headAttemptKey = null
        headAttempts = 0
        headSpawns = 0
        headExhaustLoggedKey = null
        plannedKey = null
        plannedPlan = null
        replanBridgeUntilMs = now + REPLAN_BRIDGE_GUARD_MS
        replanHoldUntilMs = now + REPLAN_HOLD_MS
        AuraMixDiag.log(
            "mix replan reason=next_replaced phase=$phase remainingMs=$remaining action=$action pos=$position",
        )
        settings.publishVisual(null)
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (SystemClock.elapsedRealtime() < replanBridgeUntilMs && transition == null) {
            // v88: a source replacement is updating the current item; do not cancel the in-flight
            // smooth bridge or drop the prepared head for the unchanged next track.
            plannedKey = null
            plannedPlan = null
            applyGainFor(mediaItem)
            return
        }
        val active = transition
        val id = mediaItem?.let { identity(it) }
        if (active != null) {
            if (id == active.nextKey) {
                landOnNext(active)
                return
            }
            cancelTransition()
            applyGainFor(mediaItem)
            return
        }
        plannedKey = null
        plannedPlan = null
        cancelArmedFade("media item transition")
        applyGainFor(mediaItem)
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        val active = transition
        if (active != null) {
            val index = main.currentMediaItemIndex
            val nextIndex = main.nextMediaItemIndex
            val nextOk = nextIndex != C.INDEX_UNSET && nextIndex in 0 until main.mediaItemCount &&
                identity(main.getMediaItemAt(nextIndex)) == active.nextKey
            if (index == C.INDEX_UNSET || !nextOk) cancelTransition()
        }
        plannedKey = null
        plannedPlan = null
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK && !synchronizing &&
            (transition != null || armedOutKey != null)
        ) {
            cancelTransition()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (transition == null && SystemClock.elapsedRealtime() < maxOf(replanBridgeUntilMs, replanHoldUntilMs) &&
            (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_IDLE)
        ) {
            // v88: replacement seek/rebuffer state; keep replan state until the guard expires.
            return
        }
        val active = transition
        val handoffAt = active?.handoffAtMs ?: 0L
        if (handoffAt > 0L || playbackState == Player.STATE_BUFFERING) {
            // v85 diagnostics: how long the player spends buffering right after the hand-off.
            AuraMixDiag.log(
                "handoff playbackState=$playbackState" +
                    (if (handoffAt > 0L) " +${SystemClock.elapsedRealtime() - handoffAt}ms" else "") +
                    " pos=${main.currentPosition} item=${main.currentMediaItemIndex}",
            )
        }
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) cancelTransition()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) {
            if (transition == null && SystemClock.elapsedRealtime() < replanHoldUntilMs) return
            cancelTransition()
        }
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        if (repeatMode == Player.REPEAT_MODE_ONE) cancelTransition()
    }

    fun close() {
        closed = true
        sourceSwapPending = false
        releaseTailProbe("manager closed")
        tailProbeKey = null
        tailProbeBuffer = null
        tailPcmKey = null
        tailPcmBuffer = null
        releaseIntroProbe("manager closed")
        introProbeKey = null
        introProbeBuffer = null
        resetVocalBridgePrep("manager closed")
        watcher?.cancel(); watcher = null
        analysisJob?.cancel(); analysisJob = null
        analysisKey = null
        loudnessJob?.cancel(); loudnessJob = null
        loudnessJobKey = null
        loudnessSource?.release(); loudnessSource = null
        loudnessTriedAt.clear()
        cancelTransition()
        gain.cancelTransition()
        gain.streamChangeHook = null
        settings.publishVisual(null)
        main.removeListener(this)
    }

    /** v86: hands the analyzed feature cache over to the manager that takes over after a swap. */
    fun snapshotFeatures(): Map<String, AudioFeatures> = HashMap(features)

    /** Drops an armed fade-out without touching the cached plan, so audio recovers immediately. */
    private fun cancelArmedFade(reason: String) {
        if (armedOutKey == null && overlapArmedKey == null && gain.fadeOut == null &&
            gain.pendingFadeIn == null && gain.headMix == null && gain.vocalBridge == null &&
            headJob == null && helper == null && !handoffRampStarted && !gain.handoffActive &&
            !gain.handoffStayMuted && bridgePreparedFor == null && bridgeJob == null
        ) return
        armedOutKey = null
        overlapArmedKey = null
        releaseHandoffHelper("armed fade cancelled ($reason)")
        gain.cancelTransition()
        resetVocalBridgePrep("armed fade cancelled ($reason)")
        releaseHeadJob("armed fade cancelled ($reason)")
        AuraMixDiag.log("armed fade cancelled ($reason)")
    }

    /**
     * Publishes a compact runtime snapshot to [AuraMixDiag] a few times per second so the exported
     * report shows the live state (mode, gain controller flags, head decode progress) even in the
     * stretches where no event fires.
     */
    private fun publishRuntime() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSnapshotAtMs < 500L) return
        lastSnapshotAtMs = now
        val config = settings.state.value
        val plan = plannedPlan
        val job = headJob
        val buf = job?.buffer
        val gainDesc = "gain{rev=${gain.headRevision} vbRev=${gain.vocalBridgeRevision} cancel=${gain.cancelRevision} fadeOut=" +
            "${gain.fadeOut?.let { "${it.startUs / 1000}..${it.endUs / 1000}ms" } ?: "-"} " +
            "headMix=${gain.headMix?.let { "start=${it.startUs / 1000}ms end=${it.endUs / 1000}ms frames=${it.buffer.frames} bGain=${(it.bGain * 100).roundToInt() / 100.0}" } ?: "-"} " +
            "vocalBridge=${gain.vocalBridge?.let { "start=${it.startUs / 1000}ms end=${it.endUs / 1000}ms frames=${it.buffer.frames}" } ?: "-"} " +
            "in=${gain.inputSampleRate}Hz/${gain.inputChannels}ch env=${gain.audioEnvelopeActive} " +
            "liveRms=${gain.liveOutputRmsDb.takeIf { it.isFinite() }?.let { ((it * 10).roundToInt() / 10.0) } ?: "-"} " +
            "rendered=${gain.headMixRenderedFrames}/${gain.vocalBridgeRenderedFrames}}"
        val headDesc = if (job == null || buf == null) "head=-" else
            "head{frames=${buf.frames}/${job.neededFrames} closed=${buf.closed} failed=${buf.failed} " +
                "failure=${buf.failure ?: "-"} attempts=$headAttempts/$MAX_HEAD_ATTEMPTS spawns=$headSpawns/$MAX_HEAD_SPAWNS}"
        val planDesc = "plan{enabled=${plan?.enabled} start=${plan?.fadeStartMs} end=${plan?.fadeEndMs} " +
            "overlapMs=${plan?.overlapMs} nextStart=${plan?.nextStartMs} strategy=${plan?.strategy} reason=${plan?.reason}}"
        val transitionDesc = "transition=${transition?.let { "overlapMix=${it.overlapMix} plan=${it.plan.fadeStartMs}..${it.plan.fadeEndMs}" } ?: "-"} " +
            "sync=$synchronizing armed=${armedOutKey != null} overlapArmed=${overlapArmedKey != null} fallback=${headFallbackKey != null} " +
            "swapPending=$sourceSwapPending " +
            "vocalProbe{tailKey=${tailPcmKey != null} tailFrames=${tailPcmBuffer?.frames ?: 0} intro=${introProbeKey != null} " +
            "introDone=${introProbeDoneKey != null} bridgePrep=${bridgePreparedFor != null} bridgeJob=${bridgeJob?.isActive == true} " +
            "bridgeFrames=${bridgeBuffer?.frames ?: 0} noBridge=${noBridgeRouteKey != null}}"
        val helperDesc = "helper=${helper?.let { h ->
            "state=${h.playbackState} playing=${h.isPlaying} pos=${h.currentPosition} vol=${((h.volume * 100).roundToInt() / 100.0)}"
        } ?: "-"} " +
            "handoff{ramp=$handoffRampStarted fast=${handoffFastRampUntilMs > 0L} failed=$helperFailed played=$helperPlaying " +
            "gateArmed=$handoffGateArmed bridge=${gain.replanBridge != null} locked=$helperAlignedLocked " +
            "err=${helperAlignLastErrMs}ms comp=${helperAlignCompMs}ms seeks=$helperAlignSeeks " +
            "gate=${gain.handoffActive}/${gain.handoffStayMuted} " +
            "window=${gain.handoffGate?.let { "${it.startUs / 1000}..${it.endUs / 1000}ms" } ?: "-"}}"
        AuraMixDiag.setRuntime(
            "cfg{enabled=${config.enabled} overlap=${config.overlapMix} auto=${config.autoCalculate} dur=${config.durationMs} " +
                "overlapDur=${config.overlapDurationMs} adaptive=${config.adaptiveDuration} tier=${config.adaptiveTier} loud=${config.loudnessMatch} target=${config.targetLufs}} " +
                "player{playing=${main.isPlaying} playWhenReady=${main.playWhenReady} state=${main.playbackState} " +
                "pos=${main.currentPosition} dur=${main.duration} repeat=${main.repeatMode} pauseAtEnd=${main.pauseAtEndOfMediaItems}} " +
                "$transitionDesc $helperDesc $planDesc $headDesc $gainDesc",
        )
    }

    private fun cancelTransition() {
        val hadTransition = transition != null || synchronizing || armedOutKey != null || overlapArmedKey != null ||
            gain.fadeOut != null || gain.pendingFadeIn != null || gain.headMix != null ||
            gain.vocalBridge != null || headJob != null || bridgePreparedFor != null || bridgeJob != null ||
            helper != null || handoffRampStarted || gain.handoffActive || gain.handoffStayMuted
        releaseHandoffHelper("transition cancelled")
        transition = null
        synchronizing = false
        plannedKey = null
        plannedPlan = null
        armedOutKey = null
        overlapArmedKey = null
        handoffGateArmed = false
        resetVocalBridgePrep("transition cancelled")
        lateWindowStartMs = 0L
        lateWindowPlanKey = null
        replanOldStartMs = 0L
        replanOldEndMs = 0L
        replanOldOverlapMs = 0L
        replanLateLeadMs = LATE_REGLUE_LEAD_MS
        replanHoldUntilMs = 0L
        if (headJob != null) releaseHeadJob("transition cancelled")
        if (hadTransition) {
            gain.cancelTransition()
            settings.publishVisual(null)
        } else {
            gain.clearVocalBridge()
        }
    }
}