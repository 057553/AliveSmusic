// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃自动捕获落盘（借鉴 PEACE-MUSIC 的诊断思路）。
 *
 * 只挂一条默认未捕获异常处理器：用 runCatching 尽力把一条精简文本（时间/版本/机型/线程/异常/堆栈）
 * 写到 filesDir/crash-logs/，写完立刻原样交还给原有处理器（系统默认或其它库的），
 * 不吞异常、不改变崩溃行为、不阻塞后续系统崩溃弹窗/上报；写入失败也绝不影响原流程。
 * 只保留最近 [MAX_FILES] 份，单条超过 [MAX_BYTES_PER_FILE] 直接放弃写入。
 */
object CrashLogStore {
    private const val DIR = "crash-logs"
    private const val MAX_FILES = 10
    private const val MAX_BYTES_PER_FILE = 256 * 1024
    private const val MAX_STACK_CHARS = 64 * 1024
    private const val PREF = "aura.crash"
    private const val KEY_LAST_SEEN = "last_seen_ms"

    @Volatile private var installed = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { record(app, thread, throwable) }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    /** 写入一条崩溃记录，返回写入的文件；失败返回 null（绝不抛出）。 */
    fun record(context: Context, thread: Thread, throwable: Throwable): File? = runCatching {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val file = File(dir, "crash-$stamp-${thread.id}.txt")
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val stack = sw.toString().let {
            if (it.length > MAX_STACK_CHARS) it.substring(0, MAX_STACK_CHARS) + "\n…(truncated)" else it
        }
        val appInfo = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
            "${info.versionName} ($code)"
        }.getOrDefault("unknown")
        val text = buildString {
            append("time=").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))).append('\n')
            append("app=").append(appInfo).append('\n')
            append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("thread=").append(thread.name).append(" (id=").append(thread.id).append(")\n")
            append("exception=").append(throwable.javaClass.name).append(": ").append(throwable.message.orEmpty()).append('\n')
            append("--- stack trace ---\n")
            append(stack)
        }
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES_PER_FILE) return@runCatching null
        file.writeText(text)
        // 只保留最近 MAX_FILES 份（按最后修改时间倒序）
        runCatching {
            dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("crash-") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_FILES)
                ?.forEach { it.delete() }
        }
        runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong(KEY_LAST_SEEN, now).apply()
        }
        file
    }.getOrNull()

    fun lastCrashAt(context: Context): Long =
        runCatching { context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_LAST_SEEN, 0L) }
            .getOrDefault(0L)

    fun list(context: Context): List<File> = runCatching {
        File(context.filesDir, DIR)
            .listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }.getOrDefault(emptyList())

    fun read(file: File): String = runCatching { file.readText() }.getOrDefault("")

    fun delete(file: File): Boolean = runCatching { file.delete() }.getOrDefault(false)

    fun clear(context: Context): Int = list(context).count { delete(it) }
}