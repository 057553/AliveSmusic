package btm.m.auraplayer.playback

import android.content.Context
import btm.m.auraplayer.data.PROVIDER_KUGOU
import btm.m.auraplayer.data.PROVIDER_QQ

enum class StreamQuality(val level: String) { STANDARD("standard"), HIGHER("higher"), HIGH("exhigh"), LOSSLESS("lossless"), HIRES("hires"), SPATIAL("jyeffect"), SURROUND("sky"), DOLBY("dolby"), VIVID("vivid"), MASTER("jymaster") }
enum class LyricTranslationSource { LLM, NETWORK }
enum class NextTrackPreloadPolicy { OFF, WIFI_ONLY, WIFI_AND_CELLULAR }

/** Kept separate from appearance/library preferences; shared with the playback service. */
class PlaybackPreferences(context: Context) {
    companion object {
        const val CELLULAR_QUALITY_FOLLOW = "follow"
        const val DEFAULT_AUDIO_CACHE_MAX_MB = 2048
        val AUDIO_CACHE_LIMIT_OPTIONS_MB = listOf(512, 1024, 2048, 4096, 8192)
    }

    private val prefs = context.getSharedPreferences("aura.playback", Context.MODE_PRIVATE)
    private val bootCount = android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    var quality: StreamQuality
        get() = StreamQuality.entries.firstOrNull { it.level == prefs.getString("quality", "standard") } ?: StreamQuality.STANDARD
        set(value) { prefs.edit().putString("quality", value.level).apply() }
    var neteaseQuality: StreamQuality
        get() {
            val raw = prefs.getString("netease_quality", null) ?: prefs.getString("quality", StreamQuality.STANDARD.level)
            return StreamQuality.entries.firstOrNull { it.level == raw } ?: StreamQuality.STANDARD
        }
        set(value) { prefs.edit().putString("netease_quality", value.level).putString("quality", value.level).apply() }
    var qqQuality: StreamQuality
        get() = StreamQuality.entries.firstOrNull { it.level == prefs.getString("qq_quality", StreamQuality.STANDARD.level) }
            ?: StreamQuality.STANDARD
        set(value) { prefs.edit().putString("qq_quality", value.level).apply() }

    /** 酷狗音质：标准 128 / 高品 320 / 无损 flac 三档，默认标准。 */
    var kugouQuality: StreamQuality
        get() {
            val raw = prefs.getString("kugou_quality", StreamQuality.STANDARD.level)
            // 旧版本设置页把 320k 存成了 exhigh，酷狗接口只认 higher，读到就顺手迁移。
            val normalized = if (raw == StreamQuality.HIGH.level) StreamQuality.HIGHER.level else raw
            return StreamQuality.entries.firstOrNull { it.level == normalized } ?: StreamQuality.STANDARD
        }
        set(value) { prefs.edit().putString("kugou_quality", value.level).apply() }

    fun defaultQualityForProvider(provider: String): StreamQuality = when (provider) {
        PROVIDER_QQ -> qqQuality
        PROVIDER_KUGOU -> kugouQuality
        else -> neteaseQuality
    }

    fun defaultQualityFor(isQq: Boolean): StreamQuality = if (isQq) qqQuality else neteaseQuality
    /** Maximum stream quality allowed on metered (cellular) networks; null means follow [quality]. */
    var cellularQuality: StreamQuality?
        get() {
            val raw = prefs.getString("cellular_quality", StreamQuality.STANDARD.level)
            if (raw == CELLULAR_QUALITY_FOLLOW) return null
            return StreamQuality.entries.firstOrNull { it.level == raw } ?: StreamQuality.STANDARD
        }
        set(value) {
            prefs.edit().putString("cellular_quality", value?.level ?: CELLULAR_QUALITY_FOLLOW).apply()
        }
    var wifiOnlyMotionCover: Boolean
        get() = prefs.getBoolean("wifi_only_motion_cover", true)
        set(value) { prefs.edit().putBoolean("wifi_only_motion_cover", value).apply() }
    var audioCacheMaxMb: Int
        get() = prefs.getInt("audio_cache_max_mb", DEFAULT_AUDIO_CACHE_MAX_MB).coerceIn(512, 8192)
        set(value) { prefs.edit().putInt("audio_cache_max_mb", value.coerceIn(512, 8192)).apply() }
    /** 播放失败时自动跳到下一首；默认开启，避免单曲故障卡住整个队列。 */
    var autoSkipOnError: Boolean
        get() = prefs.getBoolean("auto_skip_on_error", true)
        set(value) { prefs.edit().putBoolean("auto_skip_on_error", value).apply() }
    /** 自动跳过时是否弹「已自动跳过」提示；只影响提示，不影响跳过行为本身。 */
    var autoSkipToast: Boolean
        get() = prefs.getBoolean("auto_skip_toast", true)
        set(value) { prefs.edit().putBoolean("auto_skip_toast", value).apply() }
    /** 「上一首」在播放超过 3 秒时先回到当前曲开头；关闭后始终切到上一首。 */
    var previousRestartsCurrent: Boolean
        get() = prefs.getBoolean("previous_restarts_current", true)
        set(value) { prefs.edit().putBoolean("previous_restarts_current", value).apply() }
    /** 智能换源：云端曲目播放失败并重试仍失败时，自动搜索其他音源并原位切换。 */
    var smartSourceSwitch: Boolean
        get() = prefs.getBoolean("smart_source_switch", true)
        set(value) { prefs.edit().putBoolean("smart_source_switch", value).apply() }
    /** 长音频（>=10 分钟）切走后再回来时恢复上次进度；短歌不受影响。 */
    var resumeLongTracks: Boolean
        get() = prefs.getBoolean("resume_long_tracks", true)
        set(value) { prefs.edit().putBoolean("resume_long_tracks", value).apply() }

    /** 下一首预加载策略；默认仅 Wi-Fi，避免移动网络下额外消耗流量。 */
    var nextTrackPreload: NextTrackPreloadPolicy
        get() = NextTrackPreloadPolicy.entries.firstOrNull {
            it.name == prefs.getString("next_track_preload", NextTrackPreloadPolicy.WIFI_ONLY.name)
        } ?: NextTrackPreloadPolicy.WIFI_ONLY
        set(value) { prefs.edit().putString("next_track_preload", value.name).apply() }

    fun effectiveQuality(requested: StreamQuality, metered: Boolean): StreamQuality {
        if (!metered) return requested
        val cap = cellularQuality ?: return requested
        return if (requested.ordinal <= cap.ordinal) requested else cap
    }
    var translation: Boolean
        get() = prefs.getBoolean("translation", true)
        set(value) { prefs.edit().putBoolean("translation", value).apply() }
    var translationSource: LyricTranslationSource
        get() = LyricTranslationSource.entries.firstOrNull { it.name == prefs.getString("translation_source", "LLM") }
            ?: LyricTranslationSource.LLM
        set(value) { prefs.edit().putString("translation_source", value.name).apply() }
    var pronunciation: Boolean
        get() = prefs.getBoolean("pronunciation", true)
        set(value) { prefs.edit().putBoolean("pronunciation", value).apply() }
    var speed: Float
        get() = prefs.getFloat("speed", 1f).coerceIn(.5f, 3f)
        set(value) { prefs.edit().putFloat("speed", value.coerceIn(.5f, 3f)).apply() }
    var sleepDeadline: Long
        get() = if (prefs.getInt("sleepBootCount", -2) == bootCount) prefs.getLong("sleepDeadline", 0L) else 0L
        set(value) { prefs.edit().putLong("sleepDeadline", value).putInt("sleepBootCount", bootCount).apply() }
    var sleepMinutes: Int
        get() = prefs.getInt("sleepMinutes", 0)
        set(value) { prefs.edit().putInt("sleepMinutes", value).apply() }
}


data class StreamInfo(val level: String, val codec: String, val bitrate: Int, val sampleRate: Int, val bits: Int = 0, val isTrial: Boolean = false)
data class CloudQuality(val quality: StreamQuality, val audio: AudioDetails)
data class DownloadSource(val url: String, val codec: String, val quality: StreamQuality)
object PlaybackStreams {
    val records = java.util.concurrent.ConcurrentHashMap<Long, StreamInfo>()
    val qqRecords = java.util.concurrent.ConcurrentHashMap<String, StreamInfo>()

    fun forSong(song: btm.m.auraplayer.data.Song): StreamInfo? =
        if (song.provider == btm.m.auraplayer.data.PROVIDER_QQ) {
            val mid = song.uri.substringAfter("aura://qqmusic/", "").substringBefore('?').trim('/')
            if (mid.isNotEmpty()) qqRecords[mid] else null
        } else if (song.cloud) {
            records[song.id]
        } else {
            null
        }
}
