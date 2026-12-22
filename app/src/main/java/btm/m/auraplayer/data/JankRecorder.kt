// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToLong

data class JankEvent(
    val timestampMs: Long,
    val screen: String,
    val totalMs: Float,
    val layoutMs: Float,
    val drawMs: Float,
    val inputMs: Float,
    val syncMs: Float,
    val commandMs: Float,
    val gpuMs: Float,
    val budgetMs: Float,
    val overBudgetFrames: Int,
    val severe: Boolean,
    val unknownMs: Float = 0f,
    val animationMs: Float = 0f,
    val swapMs: Float = 0f,
    val deadlineMs: Float = 0f,
)

data class JankSummary(
    val generatedAtMs: Long = 0L,
    val sessionStartMs: Long = 0L,
    val totalFrames: Long = 0L,
    val jankFrames: Long = 0L,
    val severeJankFrames: Long = 0L,
    val totalJankMs: Double = 0.0,
    val maxFrameMs: Float = 0f,
    val screenJankCounts: Map<String, Long> = emptyMap(),
    val events: List<JankEvent> = emptyList(),
) {
    val jankRatePercent: Float
        get() = if (totalFrames > 0L) (jankFrames * 100f / totalFrames) else 0f
    val avgJankMs: Float
        get() = if (jankFrames > 0L) (totalJankMs / jankFrames).toFloat() else 0f
    fun topScreens(limit: Int = 4): List<Pair<String, Long>> =
        screenJankCounts.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key to it.value }

    fun lastEvent() = events.firstOrNull()
}

/**
 * 应用级轻量卡顿采集器：跟随前台 Activity 的 Window.FrameMetrics 统计每帧真实耗时。
 * 优先使用 Android 提供的 FrameMetrics.DEADLINE 判定是否错过呈现期限，旧系统无
 * DEADLINE 数据时回退到刷新率预算 1.5x。事件在 IO 线程编解码与持久化，避免阻塞主线程。
 */
object JankRecorder {
    private const val PREFS_NAME = "aura.jank_stats"
    private const val KEY_PAYLOAD = "payload"
    private const val MAX_EVENTS = 80
    private const val MAX_SCREENS = 16
    private const val MONITOR_KEY = "jank_monitor_enabled"
    private const val THROTTLE_MS = 15_000L

    private class WindowAttachment(
        val screen: String,
        val listener: Window.OnFrameMetricsAvailableListener,
        var refreshRateHz: Float,
    )

    private data class FrameKey(
        val screen: String,
        val intendedVsyncNs: Long,
        val vsyncNs: Long,
        val totalNs: Long,
        val layoutNs: Long,
        val drawNs: Long,
        val gpuNs: Long,
    )

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "JankRecorder-io").apply { isDaemon = true }
    }
    private val attachments = WeakHashMap<Activity, WindowAttachment>()
    private var application: Application? = null
    private var resumedActivity: java.lang.ref.WeakReference<Activity>? = null
    private var prefs: SharedPreferences? = null
    private var installed = false
    private var loaded = false
    private var dirty = false
    private var pendingReset = false
    private var lastDedupKey: FrameKey? = null
    private var lastPersistRequestAt = 0L
    @Volatile private var monitoringEnabled = true

    private var sessionStartMs = System.currentTimeMillis()
    private var totalFrames = 0L
    private var jankFrames = 0L
    private var severeJankFrames = 0L
    private var totalJankMs = 0.0
    private var maxFrameMs = 0f
    private val screenJankCounts = LinkedHashMap<String, Long>()
    private val events = ArrayDeque<JankEvent>()

    private val persistRunnable = Runnable { persistNow() }

    fun install(app: Application) {
        val targetPrefs: SharedPreferences
        synchronized(lock) {
            if (installed) return
            installed = true
            application = app
            targetPrefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = targetPrefs
            monitoringEnabled = targetPrefs.getBoolean(MONITOR_KEY, true)
            loaded = false
            dirty = false
        }
        // 历史 JSON 放到后台线程解析，避免冷启动时在主线程读盘/解析。
        ioExecutor.execute {
            val raw = runCatching { targetPrefs.getString(KEY_PAYLOAD, null) }.getOrNull()
            val loadedSummary = raw?.let { runCatching { decode(it) }.getOrNull() }
            val shouldPersist = synchronized(lock) {
                if (pendingReset) {
                    clearStatsLocked()
                    pendingReset = false
                    dirty = true
                } else if (loadedSummary != null) {
                    applySummaryLocked(loadedSummary)
                }
                loaded = true
                dirty
            }
            if (shouldPersist) handler.post { persistNow() }
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) {
                resumedActivity = java.lang.ref.WeakReference(activity)
                attach(activity)
                persistNow()
            }
            override fun onActivityPaused(activity: Activity) {
                detach(activity)
                if (resumedActivity?.get() === activity) resumedActivity = null
                persistNow()
            }
            override fun onActivityDestroyed(activity: Activity) {
                detach(activity)
                if (resumedActivity?.get() === activity) resumedActivity = null
                persistNow()
            }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    fun isMonitoringEnabled(): Boolean = monitoringEnabled

    fun setMonitoringEnabled(context: Context, enabled: Boolean) {
        monitoringEnabled = enabled
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(MONITOR_KEY, enabled).apply()
        if (!enabled) {
            synchronized(lock) {
                attachments.keys.toList().forEach { activity -> detachLocked(activity) }
            }
        } else {
            resumedActivity?.get()?.let { attach(it) }
        }
    }

    private fun attach(activity: Activity) {
        if (!monitoringEnabled) return
        val window = activity.window ?: return
        val screen = activity.javaClass.simpleName.ifBlank { "Activity" }
        val rate = readRefreshRate(activity)
        synchronized(lock) {
            if (attachments.containsKey(activity)) {
                attachments[activity]?.refreshRateHz = rate
                return
            }
            lateinit var attachment: WindowAttachment
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                if (!monitoringEnabled) return@OnFrameMetricsAvailableListener
                record(screen, metrics, attachment.refreshRateHz)
            }
            attachment = WindowAttachment(screen, listener, rate)
            runCatching { window.addOnFrameMetricsAvailableListener(listener, handler) }
                .onSuccess { attachments[activity] = attachment }
        }
    }

    private fun detach(activity: Activity) {
        synchronized(lock) { detachLocked(activity) }
    }

    private fun detachLocked(activity: Activity) {
        val attachment = attachments.remove(activity) ?: return
        runCatching { activity.window?.removeOnFrameMetricsAvailableListener(attachment.listener) }
    }

    private fun readRefreshRate(activity: Activity): Float = runCatching {
        @Suppress("DEPRECATION")
        activity.windowManager?.defaultDisplay?.refreshRate ?: 60f
    }.getOrDefault(60f).coerceIn(10f, 240f)

    private fun rawMetric(metrics: FrameMetrics, id: Int): Long =
        runCatching { metrics.getMetric(id) }.getOrDefault(0L)

    private fun metricMs(metrics: FrameMetrics, id: Int): Float {
        val ns = rawMetric(metrics, id)
        return if (ns > 0L) ns / 1_000_000f else 0f
    }

    private fun record(screen: String, metrics: FrameMetrics, refreshRateHz: Float) {
        val totalNs = rawMetric(metrics, FrameMetrics.TOTAL_DURATION)
        if (totalNs <= 0L || totalNs > 2_000_000_000L) return
        val layoutNs = rawMetric(metrics, FrameMetrics.LAYOUT_MEASURE_DURATION)
        val drawNs = rawMetric(metrics, FrameMetrics.DRAW_DURATION)
        val gpuNs = rawMetric(metrics, FrameMetrics.GPU_DURATION)
        val key = FrameKey(
            screen = screen,
            intendedVsyncNs = rawMetric(metrics, FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
            vsyncNs = rawMetric(metrics, FrameMetrics.VSYNC_TIMESTAMP),
            totalNs = totalNs,
            layoutNs = layoutNs,
            drawNs = drawNs,
            gpuNs = gpuNs,
        )
        // 部分 ROM 会连续回调两次完全相同的 FrameMetrics，按帧特征去重，避免重复计数。
        synchronized(lock) {
            if (key == lastDedupKey) return
            lastDedupKey = key
        }
        val refresh = refreshRateHz.coerceIn(10f, 240f)
        val budgetNs = (1_000_000_000.0 / refresh).toLong().coerceAtLeast(1L)
        val firstDraw = rawMetric(metrics, FrameMetrics.FIRST_DRAW_FRAME) == 1L
        val deadlineNs = rawMetric(metrics, FrameMetrics.DEADLINE)
        val hasDeadline = deadlineNs in 1L..1_000_000_000L
        val jankThresholdNs = if (hasDeadline) deadlineNs else (budgetNs * 1.5).toLong()
        val severeThresholdNs = if (hasDeadline) deadlineNs * 2L else (budgetNs * 2.5).toLong()
        synchronized(lock) {
            // FrameMetrics 文档明确建议首次窗口布局帧不参与 jank 判定，也不计入累计帧数。
            if (firstDraw) return
            totalFrames++
            if (totalNs <= jankThresholdNs) return
            val totalMs = totalNs / 1_000_000f
            val severe = totalNs > severeThresholdNs
            jankFrames++
            if (severe) severeJankFrames++
            totalJankMs += totalMs.toDouble()
            if (totalMs > maxFrameMs) maxFrameMs = totalMs
            if (screenJankCounts.containsKey(screen) || screenJankCounts.size < MAX_SCREENS) {
                screenJankCounts[screen] = (screenJankCounts[screen] ?: 0L) + 1L
            }
            val overBudget = ((totalNs.toDouble() / budgetNs.toDouble()).roundToLong() - 1L)
                .coerceAtLeast(1L).toInt()
            events.addFirst(
                JankEvent(
                    timestampMs = System.currentTimeMillis(),
                    screen = screen,
                    totalMs = totalMs,
                    layoutMs = layoutNs / 1_000_000f,
                    drawMs = drawNs / 1_000_000f,
                    inputMs = metricMs(metrics, FrameMetrics.INPUT_HANDLING_DURATION),
                    syncMs = metricMs(metrics, FrameMetrics.SYNC_DURATION),
                    commandMs = metricMs(metrics, FrameMetrics.COMMAND_ISSUE_DURATION),
                    gpuMs = gpuNs / 1_000_000f,
                    budgetMs = budgetNs / 1_000_000f,
                    overBudgetFrames = overBudget,
                    severe = severe,
                    unknownMs = metricMs(metrics, FrameMetrics.UNKNOWN_DELAY_DURATION),
                    animationMs = metricMs(metrics, FrameMetrics.ANIMATION_DURATION),
                    swapMs = metricMs(metrics, FrameMetrics.SWAP_BUFFERS_DURATION),
                    deadlineMs = if (hasDeadline) deadlineNs / 1_000_000f else 0f,
                ),
            )
            while (events.size > MAX_EVENTS) events.removeLast()
            dirty = true
            schedulePersistLocked()
        }
    }

    private fun schedulePersistLocked() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPersistRequestAt < THROTTLE_MS) return
        lastPersistRequestAt = now
        handler.removeCallbacks(persistRunnable)
        handler.postDelayed(persistRunnable, 5_000L)
    }

    fun summary(): JankSummary = synchronized(lock) {
        snapshotLocked()
    }

    private fun snapshotLocked(): JankSummary = JankSummary(
        generatedAtMs = System.currentTimeMillis(),
        sessionStartMs = sessionStartMs,
        totalFrames = totalFrames,
        jankFrames = jankFrames,
        severeJankFrames = severeJankFrames,
        totalJankMs = totalJankMs,
        maxFrameMs = maxFrameMs,
        screenJankCounts = screenJankCounts.toMap(),
        events = events.toList(),
    )

    fun reset() {
        val shouldPersist: Boolean
        synchronized(lock) {
            clearStatsLocked()
            dirty = true
            if (!loaded) pendingReset = true
            shouldPersist = loaded
        }
        handler.removeCallbacks(persistRunnable)
        if (shouldPersist) persistNow()
    }

    fun formatEventTime(timestampMs: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        .format(Date(timestampMs))

    private fun persistNow() {
        val snapshot: JankSummary
        val targetPrefs: SharedPreferences
        synchronized(lock) {
            if (!dirty || !loaded) return
            dirty = false
            snapshot = snapshotLocked()
            targetPrefs = prefs ?: return
        }
        ioExecutor.execute {
            val payload = runCatching { encode(snapshot) }.getOrNull() ?: return@execute
            runCatching { targetPrefs.edit().putString(KEY_PAYLOAD, payload).apply() }
        }
    }

    private fun clearStatsLocked() {
        totalFrames = 0L
        jankFrames = 0L
        severeJankFrames = 0L
        totalJankMs = 0.0
        maxFrameMs = 0f
        screenJankCounts.clear()
        events.clear()
        lastDedupKey = null
        sessionStartMs = System.currentTimeMillis()
    }

    private fun applySummaryLocked(summary: JankSummary) {
        sessionStartMs = summary.sessionStartMs
        totalFrames = summary.totalFrames
        jankFrames = summary.jankFrames
        severeJankFrames = summary.severeJankFrames
        totalJankMs = summary.totalJankMs
        maxFrameMs = summary.maxFrameMs
        screenJankCounts.clear()
        screenJankCounts.putAll(summary.screenJankCounts)
        events.clear()
        events.addAll(summary.events.slice(0 until minOf(summary.events.size, MAX_EVENTS)))
    }

    private fun encode(summary: JankSummary): String {
        val root = JSONObject()
        root.put("sessionStartMs", summary.sessionStartMs)
        root.put("totalFrames", summary.totalFrames)
        root.put("jankFrames", summary.jankFrames)
        root.put("severeJankFrames", summary.severeJankFrames)
        root.put("totalJankMs", summary.totalJankMs)
        root.put("maxFrameMs", summary.maxFrameMs.toDouble())
        val screens = JSONObject()
        summary.screenJankCounts.forEach { (key, value) -> screens.put(key, value) }
        root.put("screens", screens)
        val list = JSONArray()
        summary.events.forEach { event ->
            list.put(JSONObject().apply {
                put("timestampMs", event.timestampMs)
                put("screen", event.screen)
                put("totalMs", event.totalMs.toDouble())
                put("layoutMs", event.layoutMs.toDouble())
                put("drawMs", event.drawMs.toDouble())
                put("inputMs", event.inputMs.toDouble())
                put("syncMs", event.syncMs.toDouble())
                put("commandMs", event.commandMs.toDouble())
                put("gpuMs", event.gpuMs.toDouble())
                put("budgetMs", event.budgetMs.toDouble())
                put("overBudgetFrames", event.overBudgetFrames)
                put("severe", event.severe)
                put("unknownMs", event.unknownMs.toDouble())
                put("animationMs", event.animationMs.toDouble())
                put("swapMs", event.swapMs.toDouble())
                put("deadlineMs", event.deadlineMs.toDouble())
            })
        }
        root.put("events", list)
        return root.toString()
    }

    private fun decode(raw: String): JankSummary {
        val root = JSONObject(raw)
        val screens = LinkedHashMap<String, Long>()
        root.optJSONObject("screens")?.let { obj ->
            obj.keys().forEach { key -> screens[key] = obj.optLong(key, 0L) }
        }
        val list = ArrayList<JankEvent>()
        root.optJSONArray("events")?.let { array ->
            for (i in 0 until minOf(array.length(), MAX_EVENTS)) {
                val item = array.optJSONObject(i) ?: continue
                list.add(
                    JankEvent(
                        timestampMs = item.optLong("timestampMs", 0L),
                        screen = item.optString("screen", ""),
                        totalMs = item.optDouble("totalMs", 0.0).toFloat(),
                        layoutMs = item.optDouble("layoutMs", 0.0).toFloat(),
                        drawMs = item.optDouble("drawMs", 0.0).toFloat(),
                        inputMs = item.optDouble("inputMs", 0.0).toFloat(),
                        syncMs = item.optDouble("syncMs", 0.0).toFloat(),
                        commandMs = item.optDouble("commandMs", 0.0).toFloat(),
                        gpuMs = item.optDouble("gpuMs", 0.0).toFloat(),
                        budgetMs = item.optDouble("budgetMs", 0.0).toFloat(),
                        overBudgetFrames = item.optInt("overBudgetFrames", 0),
                        severe = item.optBoolean("severe", false),
                        unknownMs = item.optDouble("unknownMs", 0.0).toFloat(),
                        animationMs = item.optDouble("animationMs", 0.0).toFloat(),
                        swapMs = item.optDouble("swapMs", 0.0).toFloat(),
                        deadlineMs = item.optDouble("deadlineMs", 0.0).toFloat(),
                    ),
                )
            }
        }
        return JankSummary(
            sessionStartMs = root.optLong("sessionStartMs", System.currentTimeMillis()),
            totalFrames = root.optLong("totalFrames", 0L),
            jankFrames = root.optLong("jankFrames", 0L),
            severeJankFrames = root.optLong("severeJankFrames", 0L),
            totalJankMs = root.optDouble("totalJankMs", 0.0),
            maxFrameMs = root.optDouble("maxFrameMs", 0.0).toFloat(),
            screenJankCounts = screens,
            events = list,
        )
    }
}