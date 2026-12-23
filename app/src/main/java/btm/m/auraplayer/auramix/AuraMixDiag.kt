package btm.m.auraplayer.auramix

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import btm.m.auraplayer.playback.PlaybackDiag
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Temporary v81 diagnostics for the smart overlap transition.
 *
 * A dedicated, persistent event log for everything AuraMix does (head pre-decode, ready gate,
 * arming, PCM mix, handoff seek). It exists so a real-device test can be exported from the app
 * (设置 → 音效 → 导出混音测试日志) and sent back for analysis.
 *
 *  - every line goes to an in-memory ring (for quick reading) and is appended to
 *    `filesDir/auramix_diag.log` on a single background writer thread (never blocks the caller,
 *    never blocks the audio thread);
 *  - the file is capped at ~3 MB and trimmed to the newest ~1 MB so it cannot grow forever;
 *  - lines are also forwarded to [PlaybackDiag] under the AURAMIX tag, so the existing stall dump
 *    keeps showing them;
 *  - [runtime] holds the latest manager snapshot (config, plan, gain flags, head job state).
 */
object AuraMixDiag {
    private const val TAG = "AURAMIX"
    private const val MAX_MEMORY_LINES = 4_000
    private const val FILE_NAME = "auramix_diag.log"
    private const val MAX_FILE_BYTES = 3L * 1024L * 1024L
    private const val KEEP_BYTES = 1_000_000
    private const val REPORT_MAX_LINES = 3_500

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_MEMORY_LINES)
    private val stampLock = Any()
    private val wallFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile private var filesDir: File? = null

    /** Latest runtime snapshot written by the manager (shown at the top of the exported report). */
    @Volatile var runtime: String = ""
        private set

    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AuraMixDiagWriter").apply { isDaemon = true }
    }

    fun init(context: Context) {
        if (filesDir == null) {
            filesDir = runCatching { context.applicationContext.filesDir }.getOrNull()
        }
    }

    fun setRuntime(snapshot: String) {
        runtime = snapshot
    }

    fun log(message: String) {
        // runCatching also lets pure-JVM unit tests exercise mixing code without Android stubs.
        val elapsed = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        val wall = synchronized(stampLock) { wallFormat.format(Date()) }
        val line = "$wall +${elapsed}ms $message"
        synchronized(lock) {
            if (lines.size >= MAX_MEMORY_LINES) lines.removeFirst()
            lines.addLast(line)
        }
        runCatching { PlaybackDiag.log(TAG, message) }
        val dir = filesDir
        if (dir != null) {
            runCatching { writer.execute { append(dir, line) } }
        }
    }

    private fun append(dir: File, line: String) {
        runCatching {
            val file = File(dir, FILE_NAME)
            file.appendText(line + "\n")
            if (file.length() > MAX_FILE_BYTES) trim(file)
        }
    }

    private fun trim(file: File) {
        runCatching {
            val bytes = file.readBytes()
            var from = (bytes.size - KEEP_BYTES).coerceAtLeast(0)
            while (from < bytes.size && bytes[from] != '\n'.code.toByte()) from++
            val start = (from + 1).coerceAtMost(bytes.size)
            file.writeBytes(bytes.copyOfRange(start, bytes.size))
        }
    }

    /** Waits (briefly) until every queued line has been appended to the file. */
    private fun flush() {
        runCatching { writer.submit { }.get(2, TimeUnit.SECONDS) }
    }

    fun clear(context: Context) {
        init(context)
        synchronized(lock) { lines.clear() }
        runCatching { filesDir?.let { File(it, FILE_NAME).delete() } }
        runtime = ""
    }

    /** Builds the full text report: header + runtime snapshot + event log. Never throws. */
    fun buildReport(context: Context): String {
        init(context)
        flush()
        val dir = filesDir
        val fileText = dir?.let { d ->
            runCatching { File(d, FILE_NAME).takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault("")
        }.orEmpty()
        val raw = if (fileText.isNotBlank()) fileText else synchronized(lock) { lines.joinToString("\n") }
        val rawLines = raw.lines()
        val body = if (rawLines.size > REPORT_MAX_LINES) rawLines.takeLast(REPORT_MAX_LINES).joinToString("\n") else raw
        return buildString {
            appendLine("==== AliveSmusic 混音衔接诊断日志 ====")
            appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}")
            appendLine(
                "app=${appVersion(context)} device=${Build.MANUFACTURER} ${Build.MODEL} " +
                    "android=${Build.VERSION.RELEASE}(SDK ${Build.VERSION.SDK_INT})",
            )
            appendLine("runtime=${runtime.ifBlank { "-" }}")
            appendLine("---- AURAMIX events (oldest → newest, ${rawLines.size} lines total) ----")
            append(body)
            if (!body.endsWith("\n")) appendLine()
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
        val code = info.longVersionCode
        "${info.versionName}($code)"
    }.getOrDefault("unknown")
}