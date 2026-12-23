package btm.m.auraplayer.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import btm.m.auraplayer.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 设置项导入导出：只备份纯配置，不触碰账号、密钥、歌库和播放队列。 */
object SettingsBackup {
    private const val APP_MARKER = "AliveSmusic"
    private const val FORMAT_VERSION = 1
    const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    private const val MAX_PREF_FILES = 64
    private const val MAX_KEYS_PER_PREF = 4000

    /** 允许备份/恢复的 SharedPreferences 文件白名单。 */
    val PREF_FILES: List<String> = listOf(
        "aura.settings",
        "aura.now-playing.v1",
        "rear_screen",
        "aura.navigation-material.v1",
        "aura.alive-material.v1",
        "aura.lyrics",
        "aura.playback",
        "aura.audio.effects.v1",
        "aura.mix.v1",
        "aura.llm.translation",
        "aura.floating_lyrics",
        "aura.hyper_island_lyrics",
        "aura.cutout_ring",
        "aura.lyric-share.v1",
        "aura.sing.v1",
        "aura.song.sort",
        "aura.playlist.sort",
        "aura.desktop-widget.v1",
        "aura.performance_monitor",
    )

    /** 这些都是设备本机文件路径，导入到另一台设备反而会指向不存在的文件。 */
    private val EXCLUDED_KEYS = setOf(
        "localAvatarPath",
        "localBannerPath",
    )

    data class ImportSummary(val prefCount: Int, val keyCount: Int)

    fun suggestedFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return "AliveSmusic-settings-$stamp.json"
    }

    fun exportJson(context: Context): String {
        val prefsJson = JSONObject()
        for (name in PREF_FILES) {
            val all = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE).all
            val entries = JSONObject()
            for ((key, raw) in all) {
                if (key in EXCLUDED_KEYS) continue
                val encoded = encodeValue(raw) ?: continue
                entries.put(key, encoded)
            }
            prefsJson.put(name, entries)
        }
        return JSONObject().apply {
            put("app", APP_MARKER)
            put("format", FORMAT_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("versionName", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE)
            put("packageName", context.packageName)
            put("prefs", prefsJson)
        }.toString(2)
    }

    /** 解析并验证备份文件，但不写入；用于导入前的确认提示。 */
    fun validate(raw: String): ImportSummary {
        val staged = parse(raw)
        return ImportSummary(prefCount = staged.size, keyCount = staged.values.sumOf { it.size })
    }

    fun importJson(context: Context, raw: String): ImportSummary {
        val staged = parse(raw)
        val appContext = context.applicationContext
        for ((name, entries) in staged) {
            val prefs = appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
            val editor = prefs.edit().clear()
            for ((key, encoded) in entries) {
                when (val type = encoded.getString("t")) {
                    "b" -> editor.putBoolean(key, encoded.getBoolean("v"))
                    "i" -> editor.putInt(key, encoded.getInt("v"))
                    "l" -> editor.putLong(key, encoded.getLong("v"))
                    "f" -> editor.putFloat(key, encoded.getDouble("v").toFloat())
                    "s" -> editor.putString(key, encoded.getString("v"))
                    "ss" -> {
                        val array = encoded.getJSONArray("v")
                        val set = mutableSetOf<String>()
                        for (i in 0 until array.length()) set.add(array.getString(i))
                        editor.putStringSet(key, set)
                    }
                    else -> error("不支持的设置数据类型：$type")
                }
            }
            check(editor.commit()) { "写入设置失败：$name" }
        }
        return ImportSummary(prefCount = staged.size, keyCount = staged.values.sumOf { it.size })
    }

    /** 导入后需要重新读取各 Store，直接重启进程最稳妥。若系统未自动拉起，重新点开桌面图标即可。 */
    fun restartApp(context: Context) {
        val appContext = context.applicationContext
        val launch = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
            ?: Intent().setClassName(appContext.packageName, "btm.m.auraplayer.MainActivity")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        runCatching {
            val pending = PendingIntent.getActivity(
                appContext,
                0x51,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val alarms = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            alarms?.set(AlarmManager.RTC, System.currentTimeMillis() + 500L, pending)
        }
        Process.killProcess(Process.myPid())
        Runtime.getRuntime().exit(0)
    }

    private fun parse(raw: String): Map<String, Map<String, JSONObject>> {
        require(raw.isNotBlank()) { "备份文件为空" }
        val root = runCatching { JSONObject(raw) }.getOrElse { error("不是有效的 JSON 设置备份文件") }
        require(root.optString("app") == APP_MARKER) { "不是 AliveSmusic 的设置备份文件" }
        require(root.optInt("format", 0) == FORMAT_VERSION) { "不支持此设置备份版本" }
        val prefsJson = root.optJSONObject("prefs") ?: error("备份文件缺少 prefs 内容")
        val names = prefsJson.names() ?: error("备份文件格式错误")
        require(names.length() <= MAX_PREF_FILES) { "设置分组数量异常" }

        val allowed = PREF_FILES.toSet()
        val staged = linkedMapOf<String, Map<String, JSONObject>>()
        for (i in 0 until names.length()) {
            val name = names.getString(i)
            if (name !in allowed) continue
            val entries = prefsJson.optJSONObject(name) ?: continue
            val keys = entries.names() ?: continue
            require(keys.length() <= MAX_KEYS_PER_PREF) { "设置项数量异常：$name" }
            val values = linkedMapOf<String, JSONObject>()
            for (j in 0 until keys.length()) {
                val key = keys.getString(j)
                if (key in EXCLUDED_KEYS) continue
                val item = entries.optJSONObject(key) ?: error("设置项格式错误：$key")
                val type = item.optString("t")
                require(type in setOf("b", "i", "l", "f", "s", "ss")) { "不支持的设置项类型：$type" }
                require(item.has("v")) { "设置项缺少值：$key" }
                values[key] = item
            }
            staged[name] = values
        }
        require(staged.isNotEmpty()) { "备份文件中没有可导入的 AliveSmusic 设置" }
        return staged
    }

    private fun encodeValue(value: Any?): JSONObject? = when (value) {
        is Boolean -> JSONObject().put("t", "b").put("v", value)
        is Int -> JSONObject().put("t", "i").put("v", value)
        is Long -> JSONObject().put("t", "l").put("v", value)
        is Float -> JSONObject().put("t", "f").put("v", value.toDouble())
        is String -> JSONObject().put("t", "s").put("v", value)
        is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray().apply {
            value.filterIsInstance<String>().forEach { put(it) }
        })
        else -> null
    }
}
