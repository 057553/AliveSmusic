package btm.m.auraplayer.playback

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 播放链路诊断（只读采集，不做上传）。
 *
 * 记录最近数百条「播放 → 取源 → 解码 → AudioSink → AudioTrack」关键事件；当看门狗判定播放停滞、
 * 播放器报错或用户手动复制时，把事件环 + 当刻播放器/音频输出状态落盘到 filesDir，供定位
 * “拿到封面时长却卡在 0:00、无声、不抛错”的具体环节：
 *  - 取源是否超时/失败（CloudResolve）
 *  - handleBuffer 是否被 AudioTrack 长期顶住不返回 true（backpressure，表示输出不排空）
 *  - AudioTrack 是否创建成功、以什么编码/采样率/缓冲创建、是否被释放
 *  - 播放器处于 BUFFERING 还是 READY、是否被焦点抑制、缓冲进度是否在增长
 *
 * 热路径（handleBuffer）只做 AtomicLong 自增，不分配、不加锁、不写文件；只有状态变化时才写日志。
 */
object PlaybackDiag {
    private const val MAX_LINES = 480
    private const val FILE_NAME = "last_playback_stall.txt"
    private const val LOGCAT_TAG = "AuraPlaybackDiag"
    private const val MAX_FILE_BYTES = 96 * 1024

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)

    @Volatile var stallCount: Int = 0
        private set
    @Volatile var lastStallReason: String = ""
        private set
    @Volatile var lastDumpAtMs: Long = 0L
        private set

    // ---- AudioSink / AudioTrack 实时状态（由 ProcessingAudioSink 更新，读取无锁） ----
    @Volatile var sinkFormat: String = "-"
        private set
    @Volatile var sinkConfigureCount: Int = 0
        private set
    @Volatile var audioTrackInitCount: Int = 0
        private set
    @Volatile var audioTrackReleaseCount: Int = 0
        private set
    @Volatile var lastTrackConfig: String = "-"
        private set
    @Volatile var lastTrackConfigAtMs: Long = 0L
        private set
    @Volatile var lastAudioSinkError: String = ""
        private set
    @Volatile var lastUnderrunAtMs: Long = 0L
        private set

    private val writtenBuffers = AtomicLong(0L)
    private val lastWriteAtMs = AtomicLong(0L)
    private val backpressureSinceMs = AtomicLong(0L)
    private val backpressureLoggedMs = AtomicLong(0L)

    private fun fmt(ms: Long): String = String.format(Locale.US, "%8d", ms)

    fun log(tag: String, message: String) {
        val t = SystemClock.elapsedRealtime()
        val line = "${fmt(t)} [$tag] $message"
        synchronized(lock) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(line)
        }
        runCatching { android.util.Log.w(LOGCAT_TAG, "[$tag] $message") }
    }

    // ---- ProcessingAudioSink 钩子 ----

    fun recordSinkConfigure(desc: String) {
        sinkFormat = desc
        sinkConfigureCount++
        log("SINK", "configure #$sinkConfigureCount $desc")
    }

    fun recordAudioTrackInitialized(desc: String) {
        audioTrackInitCount++
        lastTrackConfig = desc
        lastTrackConfigAtMs = SystemClock.elapsedRealtime()
        log("SINK", "AudioTrack initialized #$audioTrackInitCount $desc")
    }

    fun recordAudioTrackReleased() {
        audioTrackReleaseCount++
        log("SINK", "AudioTrack released")
    }

    fun recordUnderrun() {
        val now = SystemClock.elapsedRealtime()
        val last = lastUnderrunAtMs
        lastUnderrunAtMs = now
        // 欠载可能成串出现，1s 内只记一条，避免把事件环刷满。
        if (last == 0L || now - last >= 1_000L) {
            log("SINK", "underrun (buffer underrun reported by audio output)")
        }
    }

    fun recordAudioSinkError(message: String) {
        lastAudioSinkError = message
        log("SINK", "onAudioSinkError: $message")
    }

    /** 每次 handleBuffer 被底层接受后调用（热路径：只有 AtomicLong 自增）。 */
    fun recordWriteDone() {
        writtenBuffers.incrementAndGet()
        lastWriteAtMs.set(SystemClock.elapsedRealtime())
        val since = backpressureSinceMs.getAndSet(0L)
        if (since != 0L) {
            val logged = backpressureLoggedMs.getAndSet(0L)
            if (logged != 0L) {
                val ms = SystemClock.elapsedRealtime() - since
                if (ms >= 200L) log("SINK", "backpressure cleared after ${ms}ms")
            }
        }
    }

    /** 底层 handleBuffer 返回 false（AudioTrack 暂满 / 未排空）。长时间持续则记一条警告。 */
    fun recordBackpressure() {
        val now = SystemClock.elapsedRealtime()
        val prev = backpressureSinceMs.get()
        if (prev == 0L) backpressureSinceMs.compareAndSet(0L, now)
        val since = backpressureSinceMs.get()
        if (since != 0L && now - since >= 800L && backpressureLoggedMs.get() == 0L &&
            backpressureLoggedMs.compareAndSet(0L, now)
        ) {
            log("SINK", "backpressure: 底层 ${now - since}ms 未接收 PCM（AudioTrack 未排空/未开始消费）")
        }
    }

    fun resetSinkStats() {
        writtenBuffers.set(0L)
        lastWriteAtMs.set(0L)
        backpressureSinceMs.set(0L)
        backpressureLoggedMs.set(0L)
        audioTrackInitCount = 0
        audioTrackReleaseCount = 0
        lastTrackConfig = "-"
        lastTrackConfigAtMs = 0L
        lastAudioSinkError = ""
        lastUnderrunAtMs = 0L
        sinkFormat = "-"
        sinkConfigureCount = 0
    }

    fun sinkSummary(): String {
        val now = SystemClock.elapsedRealtime()
        val lastWrite = lastWriteAtMs.get()
        val bpSince = backpressureSinceMs.get()
        return "sinkFmt=$sinkFormat writtenBuffers=${writtenBuffers.get()} " +
            "lastWrite=${if (lastWrite == 0L) "never" else "${now - lastWrite}ms ago"} " +
            "backpressure=${if (bpSince == 0L) "none" else "${now - bpSince}ms"} " +
            "trackInit=$audioTrackInitCount trackReleased=$audioTrackReleaseCount " +
            "lastTrack=$lastTrackConfig " +
            "lastTrackAge=${if (lastTrackConfigAtMs == 0L) "never" else "${now - lastTrackConfigAtMs}ms"} " +
            "lastUnderrun=${if (lastUnderrunAtMs == 0L) "never" else "${now - lastUnderrunAtMs}ms ago"} " +
            "lastSinkError=${lastAudioSinkError.ifBlank { "none" }}"
    }

    fun dumpLines(): List<String> = synchronized(lock) { lines.toList() }

    /**
     * 当前播放器状态摘要 + 事件环写入 filesDir/last_playback_stall.txt（覆盖旧文件）。
     * 返回写入内容（调用方也可直接展示/复制）。
     */
    fun dump(context: Context, reason: String, snapshot: String): String {
        val nowWall = Date()
        val text = buildString {
            appendLine("==== AliveSmusic 播放诊断 ====")
            appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(nowWall)}")
            appendLine("reason=$reason")
            appendLine("app=${appVersion(context)} device=${Build.MANUFACTURER} ${Build.MODEL} android=${Build.VERSION.RELEASE}(SDK ${Build.VERSION.SDK_INT}) abi=${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}")
            appendLine("stallCount=$stallCount lastStallReason=$lastStallReason")
            appendLine("snapshot=$snapshot")
            appendLine("sink=${sinkSummary()}")
            appendLine("---- events (oldest → newest) ----")
            dumpLines().forEach { appendLine(it) }
        }
        stallCount++
        lastStallReason = reason
        lastDumpAtMs = SystemClock.elapsedRealtime()
        // 文件写入挪到独立后台线程：dump 的调用方（handlePlayerError / 看门狗）都在主线程，
        // 同步 appendText 最多 96KB 会造成换源/恢复瞬间的卡顿掉帧。
        val filesDir = runCatching { context.applicationContext.filesDir }.getOrNull()
        if (filesDir != null) {
            writer.execute {
                runCatching {
                    val file = File(filesDir, FILE_NAME)
                    // 追加历史但限制体积：超过 96KB 时重写为最近内容
                    if (file.exists() && file.length() + text.toByteArray().size > MAX_FILE_BYTES) file.delete()
                    file.appendText(text)
                    file.appendText("\n\n")
                }
            }
        }
        runCatching { android.util.Log.w(LOGCAT_TAG, "dump reason=$reason snapshot=$snapshot sink=${sinkSummary()}") }
        return text
    }

    /** 单线程后台落盘队列：保证 dump 顺序与事件顺序一致。 */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "AuraDiagWriter").apply { isDaemon = true }
    }

    fun loadLastReport(context: Context): String {
        val file = File(context.filesDir, FILE_NAME)
        return runCatching { if (file.exists()) file.readText() else "" }.getOrDefault("")
    }

    fun clearReport(context: Context) {
        runCatching { File(context.filesDir, FILE_NAME).delete() }
        synchronized(lock) { lines.clear() }
        stallCount = 0
        lastStallReason = ""
        lastDumpAtMs = 0L
    }

    /** 性能监视页展示用的精简摘要（最近几条事件 + 停滞次数）。 */
    fun summaryForDisplay(context: Context, maxLines: Int = 8): String {
        val recent = dumpLines().takeLast(maxLines)
        return buildString {
            append("停滞记录 $stallCount 次")
            if (lastStallReason.isNotBlank()) append(" · 最近：$lastStallReason")
            if (recent.isNotEmpty()) {
                append("\n")
                append(recent.joinToString("\n"))
            }
            val fileBytes = runCatching { File(context.filesDir, FILE_NAME).let { if (it.exists()) it.length() else 0L } }.getOrDefault(0L)
            if (fileBytes > 0L) append("\n（已保存诊断文件 ${fileBytes / 1024} KB，可点击“复制播放停滞诊断”获取全文）")
        }
    }

    private fun appVersion(context: Context): String = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        "${info.versionName}($code)"
    }.getOrDefault("unknown")
}