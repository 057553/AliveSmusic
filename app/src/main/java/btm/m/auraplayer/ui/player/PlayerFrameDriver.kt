package btm.m.auraplayer.ui.player

import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.CopyOnWriteArrayList

internal const val PLAYER_FRAME_10_FPS = 10
internal const val PLAYER_FRAME_30_FPS = 30
internal const val PLAYER_FRAME_40_FPS = 40
internal const val PLAYER_FRAME_50_FPS = 50
internal const val PLAYER_FRAME_60_FPS = 60
internal const val PLAYER_FRAME_90_FPS = 90
internal const val PLAYER_FRAME_120_FPS = 120

/**
 * 播放页共享帧驱动（Choreographer vsync 版）：
 * 同一时刻只有一个 vsync 回调，按所有订阅里最早的到期时间 `postFrameCallbackDelayed` 调度，
 * 不为了 10/30fps 订阅在 120Hz 屏上空转。显示刷新率上限由 [updateDisplayRefreshRate] 注入，
 * 订阅频率会按当前屏幕刷新率封顶（例如 60Hz 屏上 120fps 歌词按 60fps 派发）。
 */
internal object PlayerFrameDriver {
    internal interface Subscription {
        fun cancel()
    }

    private class Subscriber(
        val fps: Int,
        val onFrame: (Long) -> Unit,
    ) : Subscription {
        @Volatile
        var active = true
        var nextDueMs = 0L

        override fun cancel() {
            if (!active) return
            active = false
            PlayerFrameDriver.remove(this)
        }
    }

    private val subscribers = CopyOnWriteArrayList<Subscriber>()
    private val choreographer by lazy(LazyThreadSafetyMode.NONE) { Choreographer.getInstance() }
    private var displayCapFps = 0
    private var frameScheduled = false
    private val frameCallback = Choreographer.FrameCallback { onFrameCallback() }

    private fun normalizeFps(fps: Int): Int = when {
        fps >= PLAYER_FRAME_120_FPS -> PLAYER_FRAME_120_FPS
        fps >= PLAYER_FRAME_90_FPS -> PLAYER_FRAME_90_FPS
        fps >= PLAYER_FRAME_60_FPS -> PLAYER_FRAME_60_FPS
        fps >= PLAYER_FRAME_50_FPS -> PLAYER_FRAME_50_FPS
        fps >= PLAYER_FRAME_40_FPS -> PLAYER_FRAME_40_FPS
        fps >= PLAYER_FRAME_30_FPS -> PLAYER_FRAME_30_FPS
        else -> PLAYER_FRAME_10_FPS
    }

    /** 把显示刷新率映射到不高于它的档位；0 表示未知/不限制。 */
    private fun normalizeDisplayCap(hz: Float): Int = when {
        hz <= 0f -> 0
        hz >= 119f -> PLAYER_FRAME_120_FPS
        hz >= 89f -> PLAYER_FRAME_90_FPS
        hz >= 59.5f -> PLAYER_FRAME_60_FPS
        hz >= 49.5f -> PLAYER_FRAME_50_FPS
        hz >= 39.5f -> PLAYER_FRAME_40_FPS
        hz >= 29.5f -> PLAYER_FRAME_30_FPS
        else -> PLAYER_FRAME_10_FPS
    }

    private fun effectiveFps(subscriberFps: Int): Int {
        val capped = if (displayCapFps > 0) minOf(subscriberFps, displayCapFps) else subscriberFps
        return normalizeFps(capped)
    }

    private fun intervalMs(fps: Int): Long = (1000L / fps.coerceAtLeast(1)).coerceAtLeast(8L)

    fun subscribe(fps: Int, onFrame: (Long) -> Unit): Subscription {
        val subscriber = Subscriber(normalizeFps(fps), onFrame)
        subscribers.add(subscriber)
        reschedule()
        return subscriber
    }

    private fun remove(subscriber: Subscriber) {
        subscribers.remove(subscriber)
        if (subscribers.isEmpty()) {
            cancelScheduled()
        } else {
            reschedule()
        }
    }

    /** 从 PlayerHost 注入当前屏幕刷新率；传 0 取消显示上限。 */
    fun updateDisplayRefreshRate(hz: Float) {
        val cap = normalizeDisplayCap(hz)
        if (cap == displayCapFps) return
        displayCapFps = cap
        if (subscribers.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        for (subscriber in subscribers) {
            if (!subscriber.active || subscriber.nextDueMs == 0L) continue
            // 提高上限时把下一次到期拉近，降低上限时下一拍后自然按新间隔走。
            val maxDue = now + intervalMs(effectiveFps(subscriber.fps))
            if (subscriber.nextDueMs > maxDue) subscriber.nextDueMs = maxDue
        }
        reschedule()
    }

    private fun cancelScheduled() {
        if (!frameScheduled) return
        frameScheduled = false
        runCatching { choreographer.removeFrameCallback(frameCallback) }
    }

    private fun reschedule() {
        cancelScheduled()
        scheduleNext()
    }

    private fun scheduleNext() {
        if (frameScheduled) return
        if (subscribers.none { it.active }) return
        val now = SystemClock.uptimeMillis()
        var earliest = Long.MAX_VALUE
        for (subscriber in subscribers) {
            if (!subscriber.active) continue
            val due = if (subscriber.nextDueMs == 0L) now else subscriber.nextDueMs
            if (due < earliest) earliest = due
        }
        if (earliest == Long.MAX_VALUE) return
        // 提前 1ms 投递，确保落在最近的 vsync 上而不是错过一拍。
        val delayMs = (earliest - now - 1L).coerceAtLeast(0L)
        frameScheduled = true
        runCatching {
            if (delayMs <= 0L) choreographer.postFrameCallback(frameCallback)
            else choreographer.postFrameCallbackDelayed(frameCallback, delayMs)
        }.onFailure {
            frameScheduled = false
        }
    }

    private fun onFrameCallback() {
        frameScheduled = false
        if (subscribers.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        for (subscriber in subscribers) {
            if (!subscriber.active) continue
            val interval = intervalMs(effectiveFps(subscriber.fps))
            val due = if (subscriber.nextDueMs == 0L) now else subscriber.nextDueMs
            if (now + 1L >= due) {
                subscriber.nextDueMs = if (subscriber.nextDueMs == 0L) {
                    now + interval
                } else {
                    maxOf(subscriber.nextDueMs + interval, now - interval / 2)
                }
                dispatch(subscriber, now)
            }
        }
        scheduleNext()
    }

    private fun dispatch(subscriber: Subscriber, nowMs: Long) {
        runCatching { subscriber.onFrame(nowMs) }
    }
}

/**
 * Compose 侧共享帧订阅。仅在 enabled 且页面处于 RESUMED 时订阅，切后台自动停表。
 */
@Composable
internal fun PlayerFrameEffect(
    enabled: Boolean,
    fps: Int,
    onFrame: (Long) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val latestOnFrame by rememberUpdatedState(onFrame)
    DisposableEffect(enabled && resumed, fps) {
        if (!enabled || !resumed) {
            onDispose { }
        } else {
            val subscription = PlayerFrameDriver.subscribe(fps) { nowMs -> latestOnFrame(nowMs) }
            onDispose { subscription.cancel() }
        }
    }
}