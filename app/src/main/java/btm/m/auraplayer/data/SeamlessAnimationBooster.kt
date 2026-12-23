package btm.m.auraplayer.data

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.view.Choreographer
import android.view.View
import java.util.WeakHashMap

/**
 * 一镜展开/收起/返回手势期间的短时性能提示（参照 Megurine 的 AnimationBooster）：
 * - Android 12+ 申请 PerformanceHintManager 会话，并按相邻帧的真实间隔上报实际帧耗时；
 * - 转场期间通过 [WindowRefreshRateCoordinator] 申请“同分辨率最高刷新率”，不再写死 120Hz，
 *   也绝不直接写 0/60f 覆盖播放器自己的刷新率目标；转场结束由协调器恢复基础目标/静止限频；
 * - Choreographer 只在这些短暂动画窗口内运行，静止时不产生额外开销。
 */
internal object SeamlessAnimationBooster {
    private const val TARGET_FRAME_NANOS = 8_333_333L
    private const val MAX_REPORTED_NANOS = 50_000_000L

    private var hintManager: PerformanceHintManager? = null
    private var hintSession: PerformanceHintManager.Session? = null
    private var targetNanos = TARGET_FRAME_NANOS
    private var callbackPosted = false
    private var lastFrameTimeNanos = 0L
    private val boostUntilByActivity = WeakHashMap<Activity, Long>()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            callbackPosted = false
            val now = System.nanoTime()
            val session = hintSession
            if (session != null) {
                // Report the measured frame period instead of fabricating targetNanos * factor.
                val actual = if (lastFrameTimeNanos > 0L) {
                    (frameTimeNanos - lastFrameTimeNanos).coerceIn(1_000_000L, MAX_REPORTED_NANOS)
                } else {
                    targetNanos
                }
                lastFrameTimeNanos = frameTimeNanos
                runCatching { session.reportActualWorkDuration(actual) }
            } else {
                lastFrameTimeNanos = frameTimeNanos
            }
            val iterator = boostUntilByActivity.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value <= now) {
                    val activity = entry.key
                    iterator.remove()
                    WindowRefreshRateCoordinator.setBoost(activity, false)
                }
            }
            if (boostUntilByActivity.isNotEmpty()) {
                postCallback()
            } else {
                finishSession()
            }
        }
    }

    /** 低开销预热：动画开始前提升到最高可用刷新率并建立 ADPF 会话。 */
    fun boost(view: View, critical: Boolean = false, durationMs: Long = 700L) {
        val appContext = view.context.applicationContext
        if (hintManager == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hintManager = appContext.getSystemService(PerformanceHintManager::class.java)
        }
        val activity = findActivity(view.context)
        val deadline = System.nanoTime() + durationMs * 1_000_000L
        if (activity != null) {
            val previous = boostUntilByActivity[activity]
            boostUntilByActivity[activity] = if (previous == null) deadline else maxOf(previous, deadline)
            WindowRefreshRateCoordinator.setBoost(activity, true)
        }
        if (hintSession == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hintSession = runCatching {
                hintManager?.createHintSession(intArrayOf(Process.myTid()), targetNanos)
            }.getOrNull()
        }
        postCallback()
    }

    /** 返回手势随手指持续时延长提频窗口。 */
    fun extend(view: View, durationMs: Long = 450L) {
        if (boostUntilByActivity.isEmpty()) {
            boost(view, critical = false, durationMs = durationMs)
            return
        }
        val activity = findActivity(view.context)
        if (activity == null) {
            boost(view, critical = false, durationMs = durationMs)
            return
        }
        val deadline = System.nanoTime() + durationMs * 1_000_000L
        val previous = boostUntilByActivity[activity]
        boostUntilByActivity[activity] = if (previous == null) deadline else maxOf(previous, deadline)
        WindowRefreshRateCoordinator.setBoost(activity, true)
        postCallback()
    }

    /** 转场结束：撤销本窗口的提频申请，由协调器恢复基础目标或 60Hz 静止限频。 */
    fun release(view: View) {
        val activity = findActivity(view.context)
        if (activity != null) {
            boostUntilByActivity.remove(activity)
            WindowRefreshRateCoordinator.setBoost(activity, false)
        }
        if (boostUntilByActivity.isEmpty()) finishSession()
    }

    /** 同步“非动画状态限制 60Hz”开关；动画进行中时协调器会等提频撤销后再生效。 */
    fun setIdleCap(view: View, enabled: Boolean) {
        val activity = findActivity(view.context)
        if (activity != null) WindowRefreshRateCoordinator.setIdleCap(activity, enabled)
    }

    private fun postCallback() {
        if (callbackPosted) return
        callbackPosted = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun finishSession() {
        lastFrameTimeNanos = 0L
        runCatching { hintSession?.close() }
        hintSession = null
    }

    private tailrec fun findActivity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }
}