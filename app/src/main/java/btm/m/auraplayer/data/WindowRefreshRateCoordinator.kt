package btm.m.auraplayer.data

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Window
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Single owner of all window refresh-rate writes.
 *
 * Previously [PlayerRefreshRateController] and [SeamlessAnimationBooster] wrote
 * Window.attributes independently (one could overwrite the other's preferred mode/rate on the
 * same frame, and the booster's finish() always wrote 0/60). This coordinator keeps three
 * independent layers and applies one deterministic effective rate:
 *
 *  1. base targets registered by visible screens (player/AOD/immersive, token-scoped, lowest
 *     requested fps wins);
 *  2. a transient transition boost requested during one-shot/shared-element animations;
 *  3. the optional "limit idle refresh rate to 60Hz" preference, used only when no base target is
 *     registered.
 *
 * A null base target means "highest refresh rate available at the current resolution" (used by
 * normal playback); it is resolved dynamically from Display.Mode instead of assuming 120Hz.
 */
internal object WindowRefreshRateCoordinator {
    private const val TAG = "AuraRefreshRate"
    private const val IDLE_CAP_FPS = 60f

    private class State {
        val baseTargets = LinkedHashMap<Any, Float?>()
        var boost = false
        var idleCap = false
    }

    private val states = WeakHashMap<Activity, State>()

    @Synchronized
    fun setBaseTarget(activity: Activity?, token: Any, targetFps: Float?) {
        if (activity == null) return
        val state = states.getOrPut(activity) { State() }
        state.baseTargets[token] = targetFps
        apply(activity, state)
    }

    @Synchronized
    fun removeBaseTarget(activity: Activity?, token: Any) {
        if (activity == null) return
        val state = states[activity] ?: return
        state.baseTargets.remove(token)
        apply(activity, state)
    }

    @Synchronized
    fun setBoost(activity: Activity?, active: Boolean) {
        if (activity == null) return
        val state = states.getOrPut(activity) { State() }
        if (state.boost == active) return
        state.boost = active
        apply(activity, state)
    }

    @Synchronized
    fun setIdleCap(activity: Activity?, enabled: Boolean) {
        if (activity == null) return
        val state = states.getOrPut(activity) { State() }
        if (state.idleCap == enabled) return
        state.idleCap = enabled
        apply(activity, state)
    }

    /** Re-applies the already-known target after the window regains focus. */
    @Synchronized
    fun reapply(activity: Activity?) {
        if (activity == null) return
        val state = states[activity] ?: return
        apply(activity, state)
    }

    private fun apply(activity: Activity, state: State) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val window: Window = activity.window ?: return
            val display = activity.windowManager.defaultDisplay ?: return
            val currentMode = display.mode ?: return
            val modes = display.supportedModes ?: return
            val sameResolution = modes.filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }.ifEmpty { modes.toList() }

            val hasBaseTarget = state.baseTargets.isNotEmpty()
            val baseTarget = state.baseTargets.values
                .filterNotNull()
                .filter { it > 0f }
                .minOrNull()
            val effectiveTarget: Float? = when {
                state.boost -> null // highest same-resolution mode
                // A registered null target means normal playback at the highest same-resolution
                // mode; it must override the idle 60Hz cap rather than fall through to it.
                hasBaseTarget -> baseTarget
                state.idleCap -> IDLE_CAP_FPS
                else -> null
            }

            val maxRate = sameResolution.maxByOrNull { it.refreshRate }?.refreshRate
                ?: return
            val targetRate = if (effectiveTarget == null) {
                maxRate
            } else {
                val nearest = sameResolution.minByOrNull { abs(it.refreshRate - effectiveTarget) }
                nearest?.refreshRate ?: effectiveTarget.coerceAtMost(maxRate)
            }
            val lowPowerTarget = targetRate <= 60f

            val lp = window.attributes
            var changed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (effectiveTarget != null && targetRate <= 15f) {
                    // Most panels do not expose a 10Hz display mode; explicitly pick the closest
                    // low mode for simulated AOD and let the UI frame driver cache at 10fps.
                    val closest = sameResolution.minByOrNull { abs(it.refreshRate - targetRate) }
                    val wantMode = closest?.modeId ?: 0
                    if (lp.preferredDisplayModeId != wantMode || lp.preferredRefreshRate != 0f) {
                        lp.preferredDisplayModeId = wantMode
                        lp.preferredRefreshRate = 0f
                        changed = true
                    }
                } else {
                    // Official rule: preferredDisplayModeId must be cleared (0) or
                    // preferredRefreshRate is ignored on API 30+.
                    if (lp.preferredDisplayModeId != 0 || lp.preferredRefreshRate != targetRate) {
                        lp.preferredDisplayModeId = 0
                        lp.preferredRefreshRate = targetRate
                        changed = true
                    }
                }
            } else {
                val closest = sameResolution.minByOrNull { abs(it.refreshRate - targetRate) }
                val wantMode = closest?.modeId ?: 0
                if (lp.preferredDisplayModeId != wantMode || lp.preferredRefreshRate != 0f) {
                    lp.preferredDisplayModeId = wantMode
                    lp.preferredRefreshRate = 0f
                    changed = true
                }
            }
            if (changed) window.attributes = lp

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                try {
                    window.frameRateBoostOnTouchEnabled = !lowPowerTarget
                } catch (_: Throwable) {
                }
            }
            try {
                val method = Window::class.java.getMethod(
                    "setFrameRatePowerSavingsBalanced",
                    Boolean::class.javaPrimitiveType,
                )
                method.invoke(window, lowPowerTarget)
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            // Refresh-rate preference is a non-fatal tuning hint; ROMs may reject it.
            Log.d(TAG, "apply refresh rate failed: ${t.javaClass.simpleName}")
        }
    }
}