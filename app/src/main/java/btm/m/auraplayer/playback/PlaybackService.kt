package btm.m.auraplayer.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.MainActivity
import btm.m.auraplayer.R
import btm.m.auraplayer.auramix.AuraMixDiag
import btm.m.auraplayer.auramix.AuraMixGainController
import btm.m.auraplayer.auramix.AuraMixManager
import btm.m.auraplayer.auramix.HandoffHost
import btm.m.auraplayer.data.LocalAudioArtwork
import btm.m.auraplayer.data.NotificationButtonAction
import btm.m.auraplayer.data.PROVIDER_KUGOU
import btm.m.auraplayer.data.PROVIDER_QQ
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.decodeSongArtists
import btm.m.auraplayer.data.encodeSongArtists
import btm.m.auraplayer.ui.tr
import btm.m.auraplayer.widget.WidgetActionReceiver
import btm.m.auraplayer.widget.WidgetPlaybackSnapshot
import btm.m.auraplayer.widget.WidgetPlaybackState
import btm.m.auraplayer.widget.WidgetUpdateCoordinator
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import okhttp3.OkHttpClient
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlin.math.abs
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

@UnstableApi
class PlaybackService : MediaSessionService() {
    companion object {
        @Volatile
        internal var activeInstance: PlaybackService? = null
            private set
        /** 从已持久化的播放状态里读取上次的漫游会话来源：null=非漫游，""=网易云私人FM，kugou=酷狗私人FM。 */
        internal fun savedRoamingProvider(context: android.content.Context): String? {
            val prefs = context.getSharedPreferences("aura.playback.queue", android.content.Context.MODE_PRIVATE)
            if (!prefs.getBoolean("roaming", false)) return null
            if (prefs.getInt("count", 0) <= 0) return null
            return prefs.getString("roamingProvider", "").orEmpty()
        }
        private const val WIDGET_FALLBACK_CHANNEL_ID = "aura.widget.fallback"
        private const val WIDGET_FALLBACK_NOTIFICATION_ID = 9001
        private const val ACTION_TOGGLE_FLOATING_LYRICS = "btm.m.auraplayer.ACTION_TOGGLE_FLOATING_LYRICS"
        private const val ACTION_NOTIFICATION_FAVORITE = "btm.m.auraplayer.ACTION_NOTIFICATION_FAVORITE"
        private const val ACTION_NOTIFICATION_PLAYBACK_MODE = "btm.m.auraplayer.ACTION_NOTIFICATION_PLAYBACK_MODE"
        private const val ACTION_NOTIFICATION_SLEEP_TIMER = "btm.m.auraplayer.ACTION_NOTIFICATION_SLEEP_TIMER"
        private const val ACTION_NOTIFICATION_SHARE = "btm.m.auraplayer.ACTION_NOTIFICATION_SHARE"
        private val FLOATING_LYRICS_COMMAND = SessionCommand(ACTION_TOGGLE_FLOATING_LYRICS, android.os.Bundle.EMPTY)
        private val FAVORITE_COMMAND = SessionCommand(ACTION_NOTIFICATION_FAVORITE, android.os.Bundle.EMPTY)
        private val PLAYBACK_MODE_COMMAND = SessionCommand(ACTION_NOTIFICATION_PLAYBACK_MODE, android.os.Bundle.EMPTY)
        private val SLEEP_TIMER_COMMAND = SessionCommand(ACTION_NOTIFICATION_SLEEP_TIMER, android.os.Bundle.EMPTY)
        private val SHARE_COMMAND = SessionCommand(ACTION_NOTIFICATION_SHARE, android.os.Bundle.EMPTY)
        private val NOTIFICATION_COMMANDS = listOf(
            FLOATING_LYRICS_COMMAND,
            FAVORITE_COMMAND,
            PLAYBACK_MODE_COMMAND,
            SLEEP_TIMER_COMMAND,
            SHARE_COMMAND,
        )
        private const val MAX_ERROR_RETRIES = 1
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val FAILURE_STREAK_WINDOW_MS = 30_000L
        private const val FAILURE_RESET_DELAY_MS = 12_000L
        private const val MAX_QUALITY_DOWNGRADES = 2
        private const val PRELOAD_WIFI_BYTES = 2L * 1024 * 1024
        private const val PRELOAD_CELLULAR_BYTES = 512L * 1024
        /** 酷狗 CDN 地址内存缓存有效期；过期或播放报错即失效，避免拿到过期链接。 */
        private const val KUGOU_URL_TTL_MS = 180_000L
        /** 酷狗取源确认“无可用地址”后的负缓存时长：期间同一首直接快速失败，不再反复走多档位探测（每次约 0.5s）。 */
        private const val KUGOU_NO_URL_TTL_MS = 45_000L
        /** 云端取源硬超时：超时按 IOException 走报错→重试→换源，避免 loader 无限期阻塞在 0:00。 */
        private const val NETEASE_RESOLVE_TIMEOUT_MS = 8_000L
        private const val QQ_RESOLVE_TIMEOUT_MS = 8_000L
        private const val KUGOU_RESOLVE_TIMEOUT_MS = 9_000L
        /** 任一音源取源超时后的短路窗口（该音源内共享）：避免每次重试/预检/换源探测都再白等满一个超时；
         * 该音源取源成功一次即解除。对网易 / QQ / 酷狗一视同仁。 */
        private const val RESOLVE_BLOCK_WINDOW_MS = 12_000L
        /** Media3 1.9 原生卡死检测超时（默认分别是 10 分钟 / 10 秒 / 10 分钟）。 */
        private const val STUCK_BUFFERING_TIMEOUT_MS = 45_000L
        private const val STUCK_PLAYING_TIMEOUT_MS = 30_000L
        private const val STUCK_SUPPRESSED_TIMEOUT_MS = 45_000L
        /** 看门狗停滞判定阈值：只对“明确不该停”的状态快速响应，正常慢网缓冲靠缓冲量增长豁免。 */
        private const val STALL_PLAYING_MS = 4_000L
        private const val STALL_BUFFERING_MS = 8_000L
        private const val STALL_BUFFERING_NO_GROWTH_MS = 3_500L
        private const val STALL_NOPLAY_MS = 3_000L
        private const val STALL_SUPPRESSED_MS = 8_000L
        private const val STALL_COOLDOWN_MS = 4_000L
        private const val SILENT_VOLUME_GRACE_MS = 1_200L
        /** 智能换源支持的在线音源；顺序即换源优先级（v88：酷狗优先）。 */
        private val SMART_HOSTS = listOf("kugou", "qqmusic", "netease")
        /** 当前曲目剩余不足这个时长时，提前试播/校验下一首能否正常播放（VIP/试听/失效）。 */
        private const val PREFLIGHT_WINDOW_MS = 22_000L
        /** 预检/换源候选“能否真的播出声音”的探测硬超时（解析直链 + 读首块）。 */
        private const val PREFLIGHT_PROBE_TIMEOUT_MS = 3_500L
        /** 智能换源时各音源并行搜索的超时。 */
        private const val SMART_SEARCH_TIMEOUT_MS = 1_500L
        /** 任一音源先返回结果后，最多再等其他音源这么久就开测，避免一个慢音源拖住整次换源。 */
        private const val SMART_SEARCH_SOFT_WAIT_MS = 400L
        /** 首轮搜索没结果时，只有耗时没超过这个预算才用纯歌名再搜一轮（对唱/合唱歌手拼写不一致时补召回）。 */
        private const val SMART_SEARCH_TITLE_RETRY_MAX_ELAPSED_MS = 1_200L
        /** 智能换源时候选可播性验证的超时与最多同时验证的候选数。 */
        private const val SMART_VERIFY_TIMEOUT_MS = PREFLIGHT_PROBE_TIMEOUT_MS + 600L
        private const val SMART_VERIFY_MAX_CANDIDATES = 3
        /** 已有可播候选时，最多再等一小会儿看更高顺位（匹配分更高）的候选是否也可播。 */
        private const val SMART_VERIFY_GRACE_MS = 350L
        /** 单次智能换源总预算：搜索 + 补搜 + 验证全链路封顶，避免坏网络下长时间卡在换源。 */
        private const val SMART_TOTAL_TIMEOUT_MS = 3_200L
        /** 候选与当前歌曲的匹配分数下限（低于它宁可跳过也不切到错误的歌）。 */
        private const val SMART_MIN_MATCH_SCORE = 100
        /** 某一首搜索换源失败后的冷却时间，期间不再重复搜索，直接走重试/跳过。 */
        private const val SMART_NO_CANDIDATE_COOLDOWN_MS = 20_000L
        /** 预检探测流大小：读一小段确认首包可读并顺带写入播放缓存，切歌时直接命中。 */
        private const val PREFLIGHT_PROBE_BYTES = 64 * 1024
        /** v90 当前音源无缝换源：预缓冲新音源的超时、对齐容差与交接淡变时长。
         *  v103 两档超时：旧源已无声/停滞时用 FAST 档快速放弃 helper，尽快回落，缩短静音等待。 */
        private const val SOURCE_SWAP_PREPARE_TIMEOUT_MS = 2_600L
        private const val SOURCE_SWAP_PREPARE_TIMEOUT_FAST_MS = 1_200L
        private const val SOURCE_SWAP_PLAY_TIMEOUT_MS = 1_100L
        private const val SOURCE_SWAP_PLAY_TIMEOUT_FAST_MS = 600L
        private const val SOURCE_SWAP_ALIGN_TOLERANCE_MS = 60L
        private const val SOURCE_SWAP_ALIGN_ACCEPT_ERR_MS = 90L
        private const val SOURCE_SWAP_ALIGN_MAX_SEEKS = 3
        private const val SOURCE_SWAP_START_COMP_MS = 90L
        private const val SOURCE_SWAP_COMP_MAX_MS = 260L
        private const val SOURCE_SWAP_XFADE_MS = 140L
        /** v103 主动换源：只有剩余时间足够长时才在中段预备候选/换源，保证换完还能完整混音
         *  （head 预解码提前 32s + 换源约 3s + 余量 10s ≈ 45s）。 */
        private const val SMART_PROACTIVE_MIN_REMAINING_MS = 45_000L
        /** v103 混音保护区：剩余不足该时长时不再重试 helper 线路，混音相位为 window 时换源直接让路。 */
        private const val MIX_PROTECT_MAX_REMAINING_MS = 28_000L
        /** v103 中段巡检的“源可能正在变差”信号：前方缓冲不足该时长时预备/执行换源。 */
        private const val SMART_BUFFER_LOW_AHEAD_MS = 2_000L
        private const val SMART_OLD_HEALTHY_BUFFER_AHEAD_MS = 5_000L
        /** v103 中段预备的候选有效期：过期后回退到现场搜索。 */
        private const val SMART_PREPARED_TTL_MS = 90_000L
        /** 进度记忆只针对长音频（播客/听书/长 mix），短歌切走不记。 */
        private const val RESUME_MIN_DURATION_MS = 10L * 60 * 1000
        private const val RESUME_MIN_POSITION_MS = 15_000L
        private const val RESUME_TAIL_GUARD_MS = 30_000L
    }

    private var session: MediaSession? = null
    // ===== ColorOS 锁屏逐字歌词（lyricInfo）=====
    /** 当前已发布的 lyricInfo JSON 与所属曲目标识（title|artist）；宿主替换 metadata 丢字段时据此补回 */
    private var colorOsLyricJson: String? = null
    private var colorOsLyricTrack: String = ""
    /** 已用保守音频输出配置重建过（本次进程内保持，直到下次正常重建）。 */
    @Volatile
    private var safeAudioMode = false
    private var lastAppliedButtonsSignature: NotificationButtonsSignature? = null
    private var playerInstance: ExoPlayer? = null
    private var swappablePlayer: SwappablePlayer? = null
    private var playbackMediaSourceFactory: DefaultMediaSourceFactory? = null
    private var isRebuildingPlayback = false
    private var memoryReceiver: BroadcastReceiver? = null
    private var smartSwitchJob: Job? = null
    /** 正在换源的那首曲目（trackKey）；同曲重复报错时不重复发起搜索。 */
    private var smartSwitchTargetKey: String? = null
    /** 自动换源正在替换当前曲目时，忽略它自身触发的 seek/换曲回调，避免误取消恢复任务。 */
    private var sourceSwitchInProgress = false
    /** 程序化自动跳过（预检判坏 / 失败自动跳过）正在切歌时，不把这次切歌当成用户手动选择。 */
    private var autoAdvanceInProgress = false
    /** 尾声预检任务：提前探测下一首是否可播/是否试听。 */
    private var preflightJob: Job? = null
    private var preflightTargetKey: String? = null
    /** 预检已确认可播（且已预热直链/首块）的队列条目，key = mediaId|uri。 */
    private val preflightGoodItems = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 预检已确认当前音源不可播/仅试听且没有可替代音源的队列条目：自然过渡到它时直接跳过。 */
    private val preflightBadItems = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 某首曲目最近一次智能换源搜索无可用候选的冷却截止时间（elapsedRealtime），key = trackKey。 */
    private val smartNoCandidateUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** 换源连续失败熔断：短时间连续换源无结果时暂停搜索，避免反复耗流量与拖慢队列推进。 */
    private val smartSwitchCircuit = btm.m.auraplayer.data.ResilientCircuitBreaker(
        failureThreshold = 5,
        openMs = 30_000L,
        maxOpenMs = 180_000L,
        clock = { android.os.SystemClock.elapsedRealtime() },
    )
    /** 已对哪一首触发过“正在播放试听片段”的换源保护，避免重复触发。 */
    private var trialGuardKey: String? = null
    /** v103 中段预备的换源候选：健康巡检发现风险信号时提前验证好，换源请求到来时零搜索直接切。 */
    private var smartPreparedReplacement: MediaItem? = null
    private var smartPreparedForKey: String? = null
    private var smartPreparedAtMs = 0L
    /** v103 每首歌最多触发一次主动换源，避免反复跳。 */
    private var proactiveSwapDoneForKey: String? = null
    private var smartProbeJob: Job? = null
    private var preflightSkipStreak = 0
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var sleepFadeDeadline = 0L
    private var transportInstance: btm.m.auraplayer.audio.FadingPlayer? = null
    private var bluetoothLyricPlayer: BluetoothLyricPlayer? = null
    private var usbAudioSink: btm.m.auraplayer.audio.usb.UsbExclusiveAudioSink? = null
    /** v86: sink of the helper player being prepared; promoted to [usbAudioSink] on swap. */
    private var helperUsbSink: btm.m.auraplayer.audio.usb.UsbExclusiveAudioSink? = null
    private var usbReceiver: BroadcastReceiver? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val state by lazy { getSharedPreferences("aura.playback.queue", MODE_PRIVATE) }
    /** 队列状态落盘的单一后台线程：JSON 编码与 SharedPreferences 写入不占用主线程，同时保证写入顺序。 */
    private val stateSaveExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AuraStateSave").apply { isDaemon = true }
    }
    private val stateSaveSeq = AtomicLong(0L)
    /** 只在 stateSaveExecutor 线程读写：上一份已编码队列，用于队列未变时仅更新轻量标量键。 */
    private var stateSavedItems: List<MediaItem>? = null
    /** 主线程维护：首次保存或队列长度变化时强制抓取完整队列快照。 */
    private var lastKnownQueueCount = -1
    private data class PlaybackStateSnapshot(
        val itemCount: Int,
        val index: Int,
        val positionMs: Long,
        val playing: Boolean,
        val repeatMode: Int,
        val shuffle: Boolean,
        val roaming: Boolean,
        val roamingProvider: String,
        val items: List<MediaItem>?,
    )
    /** 当前队列是否属于私人FM漫游会话：null=非漫游，""=网易云，kugou=酷狗。随队列状态一起持久化。 */
    @Volatile
    internal var roamingSessionProvider: String? = null
        private set
    private val playbackPreferences by lazy { PlaybackPreferences(this) }
    private var sleepTimer: PlaybackSleepTimer? = null
    internal val sleepTimerEnd: SleepTimerEnd? get() = sleepTimer?.end
    private var auraMix: AuraMixManager? = null
    /** v86: gain controller wired to the processor of the active player (shared app gain initially,
     *  then the helper's own controller after a seamless hand-off swap). */
    private var activeMixGain: AuraMixGainController? = null
    private val playbackWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val handoffHost: HandoffHost = object : HandoffHost {
        override fun createHandoffPlayer(
            items: List<MediaItem>,
            index: Int,
            positionMs: Long,
            gain: AuraMixGainController,
        ): ExoPlayer? = this@PlaybackService.createHandoffHelperPlayer(items, index, positionMs, gain)

        override fun completeHandoff(newPlayer: ExoPlayer, oldPlayer: ExoPlayer, gain: AuraMixGainController): Boolean =
            this@PlaybackService.completeHandoffSwap(newPlayer, oldPlayer, gain)
    }
    private var neteaseScrobble: NeteaseScrobbleTracker? = null
    private var listeningProfile: ListeningProfileTracker? = null
    private var retryJob: Job? = null
    private var failureResetJob: Job? = null
    private var retryItemKey: String? = null
    private var retryCountForItem = 0
    private var qualityItemKey: String? = null
    private var qualityDowngradesForItem = 0
    private var consecutiveFailures = 0
    private var lastFailureAtMs = 0L
    private var preloadSourceFactory: DataSource.Factory? = null
    private var preloadJob: Job? = null
    private var preloadTargetKey: String? = null
    /** 酷狗取源结果内存缓存：CDN 地址几分钟内有效，避免每次 prepare/重试都重新走一遍降档探测。 */
    private val kugouUrlCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, btm.m.auraplayer.data.KugouStream>>()
    /** 酷狗取源确认“无可用地址”的负缓存（key 同 kugouUrlCache，值=截止 elapsedRealtime），避免同一首反复空转多档位探测。 */
    private val kugouNoUrlUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun putKugouUrlCache(key: String, value: Pair<Long, btm.m.auraplayer.data.KugouStream>) {
        kugouUrlCache[key] = value
        if (kugouUrlCache.size > 128) {
            val now = android.os.SystemClock.elapsedRealtime()
            val it = kugouUrlCache.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value.first >= KUGOU_URL_TTL_MS) it.remove()
            }
            while (kugouUrlCache.size > 128) {
                val oldest = kugouUrlCache.keys.firstOrNull() ?: break
                kugouUrlCache.remove(oldest)
            }
        }
    }

    private fun putKugouNoUrlUntil(key: String, until: Long) {
        kugouNoUrlUntil[key] = until
        if (kugouNoUrlUntil.size > 256) trimExpiredLongCache(kugouNoUrlUntil, 256)
    }

    private fun putSmartNoCandidateUntil(key: String, until: Long) {
        smartNoCandidateUntil[key] = until
        if (smartNoCandidateUntil.size > 256) trimExpiredLongCache(smartNoCandidateUntil, 256)
    }

    private fun trimExpiredLongCache(cache: java.util.concurrent.ConcurrentHashMap<String, Long>, limit: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= now) it.remove()
        }
        while (cache.size > limit) {
            val oldest = cache.keys.firstOrNull() ?: break
            cache.remove(oldest)
        }
    }
    /** 各音源取源超时后的熔断截止时间（elapsedRealtime），到期前直接判失败快速换源。 */
    @Volatile
    private var kugouResolveBlockedUntil = 0L
    @Volatile
    private var neteaseResolveBlockedUntil = 0L
    @Volatile
    private var qqResolveBlockedUntil = 0L
    private val positionStore by lazy { getSharedPreferences("aura.playback.positions", MODE_PRIVATE) }
    private var progressKey: String? = null
    private var progressPosMs = 0L
    private var progressDurMs = 0L
    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        // 先读回上次的漫游会话标记，保证随后任何 saveState 都不会把它清掉。
        roamingSessionProvider = if (state.getBoolean("roaming", false) && state.getInt("count", 0) > 0) {
            state.getString("roamingProvider", "").orEmpty()
        } else {
            null
        }
        val app = application as AuraApplication
        val http = OkHttpDataSource.Factory(btm.m.auraplayer.data.CloudHttpClient.media)
            .setDefaultRequestProperties(mapOf("Referer" to "https://music.163.com/"))
        val audioCache = PlaybackAudioCache.get(this)
        val resolving = ResolvingDataSource.Factory(http) { spec ->
            if (spec.uri.scheme == "aura" && spec.uri.host == "netease") {
                val id = spec.uri.lastPathSegment?.toLongOrNull() ?: throw java.io.IOException("INVALID_SONG")
                val level = spec.uri.getQueryParameter("quality") ?: PlaybackPreferences(this).defaultQualityFor(isQq = false).level
                val resolvedUrl = run {
                    if (android.os.SystemClock.elapsedRealtime() < neteaseResolveBlockedUntil) {
                        throw java.io.IOException("RESOLVE_TIMEOUT")
                    }
                    val url = try {
                        CloudResolve.await(NETEASE_RESOLVE_TIMEOUT_MS, "netease#$id@$level") { app.api.resolveBlocking(id, level) }
                    } catch (e: java.io.IOException) {
                        if (e.message == "RESOLVE_TIMEOUT") {
                            neteaseResolveBlockedUntil = android.os.SystemClock.elapsedRealtime() + RESOLVE_BLOCK_WINDOW_MS
                        }
                        throw e
                    }
                    neteaseResolveBlockedUntil = 0L
                    url
                }
                val cacheKey = playbackAudioCacheKey("netease", "$id", level, app.neteaseAudioCacheScope())
                val resolvedInfo = PlaybackStreams.records[id]
                if (cacheKey != null) {
                    if (resolvedInfo?.isTrial == true) {
                        PlaybackAudioCache.markTrialKey(this, cacheKey)
                        PlaybackAudioCache.removeStreamInfo(this, cacheKey)
                    } else {
                        PlaybackAudioCache.clearTrialKey(this, cacheKey)
                        if (resolvedInfo != null) {
                            PlaybackAudioCache.saveStreamInfo(this, cacheKey, resolvedInfo)
                        }
                    }
                }
                spec.withUri(Uri.parse(resolvedUrl))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "qqmusic") {
                val mid = spec.uri.lastPathSegment ?: throw java.io.IOException("INVALID_SONG")
                val level = spec.uri.getQueryParameter("quality") ?: PlaybackPreferences(this).defaultQualityFor(isQq = true).level
                val resolvedUrl = run {
                    if (android.os.SystemClock.elapsedRealtime() < qqResolveBlockedUntil) {
                        throw java.io.IOException("RESOLVE_TIMEOUT")
                    }
                    val url = try {
                        CloudResolve.await(QQ_RESOLVE_TIMEOUT_MS, "qqmusic#$mid@$level") { app.qq.resolveBlocking(mid, level) }
                    } catch (e: java.io.IOException) {
                        if (e.message == "RESOLVE_TIMEOUT") {
                            qqResolveBlockedUntil = android.os.SystemClock.elapsedRealtime() + RESOLVE_BLOCK_WINDOW_MS
                        }
                        throw e
                    }
                    qqResolveBlockedUntil = 0L
                    url
                }
                val cacheKey = playbackAudioCacheKey("qqmusic", mid, level, app.qqAudioCacheScope())
                val resolvedInfo = PlaybackStreams.qqRecords[mid]
                if (cacheKey != null) {
                    PlaybackAudioCache.clearTrialKey(this, cacheKey)
                    if (resolvedInfo != null) {
                        PlaybackAudioCache.saveStreamInfo(this, cacheKey, resolvedInfo)
                    }
                }
                spec.withUri(Uri.parse(resolvedUrl))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "pendingcross") {
                // Aura+ 兜底: ViewModel 异步替换未完成时, loader 线程同步解析一次。
                // pendingcross/<base64(key)> 的目标音源由 ViewModel 侧 pendingProviderMap 静态索引提供。
                val encoded = spec.uri.lastPathSegment ?: throw java.io.IOException("INVALID_PENDING")
                val key = try {
                    String(android.util.Base64.decode(encoded, android.util.Base64.URL_SAFE), Charsets.UTF_8)
                } catch (e: Exception) { throw java.io.IOException("INVALID_PENDING") }
                val target = btm.m.auraplayer.data.PlaybackPendingIndex.targetFor(key)
                    ?: throw java.io.IOException("PENDING_NO_TARGET")
                val original = btm.m.auraplayer.data.PlaybackPendingIndex.songFor(key)
                    ?: throw java.io.IOException("PENDING_NO_SONG")
                if (btm.m.auraplayer.data.CrossSourceResolver.isKnownUnavailable(key, target)) {
                    throw java.io.IOException("PENDING_UNAVAILABLE")
                }
                val app2 = application as AuraApplication
                val mapped = kotlinx.coroutines.runBlocking {
                    runCatching {
                        btm.m.auraplayer.data.CrossSourceResolver.resolve(original, target) { keyword ->
                            when (target) {
                                btm.m.auraplayer.data.PROVIDER_KUGOU -> app2.kugou.searchSongs(keyword, 1, 15).map { k ->
                                    btm.m.auraplayer.data.KugouApiBridge.toSong(k)
                                }
                                btm.m.auraplayer.data.PROVIDER_QQ -> app2.qq.searchCategory(keyword, btm.m.auraplayer.data.SearchCategory.SONG, 0, false)
                                    .items.mapNotNull { it.song }.filter { it.provider == btm.m.auraplayer.data.PROVIDER_QQ }
                                else -> app2.api.searchCategory(keyword, btm.m.auraplayer.data.SearchCategory.SONG, 0, false)
                                    .items.mapNotNull { it.song }
                            }
                        }
                    }.getOrNull()
                } ?: throw java.io.IOException("PENDING_UNRESOLVED")
                if (mapped == original) throw java.io.IOException("PENDING_UNRESOLVED")
                spec.withUri(android.net.Uri.parse(mapped.uri))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "kugou") {
                val hash = spec.uri.lastPathSegment ?: throw java.io.IOException("INVALID_SONG")
                val albumAudioId = spec.uri.getQueryParameter("albumAudioId").orEmpty()
                val level = spec.uri.getQueryParameter("quality")
                    ?: PlaybackPreferences(this).defaultQualityForProvider(PROVIDER_KUGOU).level
                val stream = run {
                    val cacheId = "$hash|$albumAudioId|$level"
                    val now = android.os.SystemClock.elapsedRealtime()
                    val hit = kugouUrlCache[cacheId]?.takeIf { now - it.first < KUGOU_URL_TTL_MS && !it.second.trial }
                    if (hit != null) {
                        hit.second
                    } else {
                        if (now < kugouResolveBlockedUntil || now < (kugouNoUrlUntil[cacheId] ?: 0L)) {
                            // 短时间内已超时/确认过无地址：快速失败，不再空等一轮多档位探测（约 0.5s），让换源/跳过立刻接手
                            PlaybackDiag.log("RESOLVE", "kugou#$hash 熔断/无地址负缓存中，直接失败")
                            throw java.io.IOException("KUGOU_NO_URL")
                        }
                        val resolved = try {
                            CloudResolve.await(KUGOU_RESOLVE_TIMEOUT_MS, "kugou#$hash@$level") {
                                app.kugou.songUrlBlocking(hash, albumAudioId, level)
                            }
                        } catch (e: java.io.IOException) {
                            if (e.message == "RESOLVE_TIMEOUT") {
                                kugouResolveBlockedUntil = android.os.SystemClock.elapsedRealtime() + RESOLVE_BLOCK_WINDOW_MS
                            }
                            throw e
                        }
                        if (resolved != null) {
                            kugouResolveBlockedUntil = 0L
                            kugouNoUrlUntil.remove(cacheId)
                        } else {
                            // 所有档位/接口都拿不到地址（版权/VIP 限制）：记短期负缓存，后续重试/预检探测直接快速失败。
                            putKugouNoUrlUntil(cacheId, android.os.SystemClock.elapsedRealtime() + KUGOU_NO_URL_TTL_MS)
                        }
                        resolved?.also {
                            if (!it.trial) putKugouUrlCache(cacheId, now to it)
                        }
                    }
                } ?: throw java.io.IOException("KUGOU_NO_URL")
                val cacheKey = playbackAudioCacheKey("kugou", hash, level, app.kugouAudioCacheScope())
                if (cacheKey != null) {
                    // 只拿到试听片段时按试听处理：不写整曲缓存，避免下次直接命中这段残缺数据
                    if (stream.trial) {
                        PlaybackAudioCache.markTrialKey(this, cacheKey)
                        PlaybackAudioCache.removeStreamInfo(this, cacheKey)
                    } else {
                        PlaybackAudioCache.clearTrialKey(this, cacheKey)
                    }
                }
                android.util.Log.i(
                    "AuraKugou",
                    "播放地址 host=${Uri.parse(stream.url).host}, level=${stream.level}, trial=${stream.trial}",
                )
                spec.withUri(Uri.parse(stream.url))
            } else spec
        }
        val cacheSource = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(audioCache)
            .setUpstreamDataSourceFactory(resolving)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val cloudSource = ResolvingDataSource.Factory(cacheSource) { spec ->
            val uri = spec.uri
            val target = resolvePlaybackCacheTarget(uri)
            if (target != null) {
                val key = target.cacheKey
                if (key != null) {
                    spec.buildUpon().setUri(target.effectiveUri).setKey(key)
                        .setFlags(playbackAudioCacheFlags(spec.flags)).build()
                } else {
                    spec.withUri(target.effectiveUri)
                }
            } else {
                spec
            }
        }
        val source = DefaultDataSource.Factory(this, cloudSource)
        preloadSourceFactory = source
        val mediaSourceFactory = DefaultMediaSourceFactory(source, AuraExtractorsFactory())
            // 取源确定性失败（KUGOU_NO_URL / UNAVAILABLE_SONG / 取源超时）不再被 media3 默认策略
            // 原地退避重试 3 次（每次重走取源，最坏白等 4~5 秒），立即上报 onPlayerError 交给换源逻辑。
            .setLoadErrorHandlingPolicy(FastFailLoadErrorHandlingPolicy())
        playbackMediaSourceFactory = mediaSourceFactory
        val rawPlayer = createExoPlayer(app, mediaSourceFactory)
        restoreState(rawPlayer)
        notifyEffectsTrackChanged(rawPlayer.currentMediaItem)
        notifyAuraSingTrack(app, rawPlayer)
        attachPlaybackAnalytics(rawPlayer, app)
        rawPlayer.repeatMode = state.getInt("repeatMode", Player.REPEAT_MODE_ALL)
            .coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
        rawPlayer.shuffleModeEnabled = state.getBoolean("shuffle", false)
        val playerSlot = SwappablePlayer(rawPlayer)
        swappablePlayer = playerSlot
        val player = playerSlot.proxy
        playerInstance = rawPlayer
        sleepTimer = PlaybackSleepTimer(player) { playerInstance }
        activeMixGain = app.auraMix.gain
        auraMix = AuraMixManager(this, rawPlayer, preloadSourceFactory, app.auraMix, serviceScope, handoffHost, activeMixGain)
        // 播放中每 5 秒把当前曲目/进度落盘一次，进程被系统回收后可从最近位置恢复。
        serviceScope.launch {
            var lastPersistAt = 0L
            while (isActive) {
                delay(1_000L)
                val p = playerInstance ?: continue
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                if (shouldPersistPlaybackPosition(nowElapsed, lastPersistAt, p.isPlaying)) {
                    lastPersistAt = nowElapsed
                    // 只更新当前索引/进度等轻量标量；整份队列只在切歌/队列变化事件时重写。
                    runCatching { saveState(p, includeQueue = false) }
                }
            }
        }
        val scrobbleTracker = NeteaseScrobbleTracker(app).also {
            neteaseScrobble = it
            it.syncInitial(player)
        }
        val profileTracker = ListeningProfileTracker(app).also {
            listeningProfile = it
            it.syncInitial(player)
        }
        // 后台看门狗、进度清理、蓝牙歌词、小组件与睡眠循环统一由播放事件唤醒，空闲时不再固定高频空转。
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: androidx.media3.common.Player.PositionInfo,
                newPosition: androidx.media3.common.Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == androidx.media3.common.Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    scrobbleTracker.onAutoTransition(player)
                    profileTracker.onAutoTransition(player)
                } else {
                    if (reason == androidx.media3.common.Player.DISCONTINUITY_REASON_SEEK &&
                        !sourceSwitchInProgress && !autoAdvanceInProgress
                    ) {
                        // 用户主动拖动/切段后，旧的报错重试或自动换源位置已过期，立即作废。
                        cancelPendingRecovery()
                        retryCountForItem = 0
                        retryItemKey = null
                    }
                    app.auraSing.notifyPositionDiscontinuity(newPosition.positionMs.coerceAtLeast(0L))
                }
            }

            override fun onMediaItemTransition(
                mediaItem: MediaItem?,
                reason: Int,
            ) {
                PlaybackDiag.log("PLAYER", "track transition reason=$reason key=${trackKey(mediaItem)} uri=${mediaItem?.localConfiguration?.uri}")
                val autoTransition = reason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                val autoAdvance = autoAdvanceInProgress || sourceSwitchInProgress
                val userPicked = reason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && !autoAdvance
                if (!autoTransition) {
                    if (!autoAdvance) {
                        consecutiveFailures = 0
                        retryCountForItem = 0
                        retryItemKey = null
                        cancelPendingRecovery()
                    }
                } else {
                    // 自动过渡：上一首遗留的延迟重试/换源任务立即作废（它们会校验 key 自行退出）。
                    retryJob?.cancel()
                    retryJob = null
                    smartSwitchJob?.cancel()
                    smartSwitchJob = null
                }
                if (userPicked && mediaItem != null) {
                    // 用户手动切到/选中了某一首：清掉它之前的“预检判坏/无候选冷却/试听保护”标记，按用户意愿重新尝试。
                    val pickedKey = queueItemKey(mediaItem)
                    preflightBadItems.remove(pickedKey)
                    preflightTargetKey = null
                    preflightJob?.cancel()
                    preflightJob = null
                    smartNoCandidateUntil.remove(queueItemKey(mediaItem))
                    if (trialGuardKey == trackKey(mediaItem)) trialGuardKey = null
                    // 用户主动选回这首歌：清掉它的酷狗“无地址”负缓存，按用户意愿重新取源一次。
                    clearKugouNoUrlCacheFor(mediaItem)
                }
                if (mediaItem != null &&
                    ((autoTransition && !sourceSwitchInProgress) ||
                        (reason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && autoAdvanceInProgress))
                ) {
                    // 过渡到（或因自动跳过落到）一首已被尾声预检判为“当前音源不可播且无替代源”的歌：
                    // 直接再跳下一首，避免卡在 0:00 / 试听 / 无声。
                    mainHandler.post { maybeSkipPreflightBadItem(mediaItem) }
                }
                handleProgressMemoryOnTransition(mediaItem, reason)
            }

            override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
                if (events.containsAny(
                        androidx.media3.common.Player.EVENT_PLAYBACK_STATE_CHANGED,
                        androidx.media3.common.Player.EVENT_IS_PLAYING_CHANGED,
                        androidx.media3.common.Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    )) {
                    PlaybackDiag.log(
                        "PLAYER",
                        "state=${player.playbackState} pwr=${player.playWhenReady} isPlaying=${player.isPlaying} " +
                            "supp=${player.playbackSuppressionReason} pos=${runCatching { player.currentPosition }.getOrDefault(-1L)}",
                    )
                }
                if (events.containsAny(
                        androidx.media3.common.Player.EVENT_PLAYBACK_STATE_CHANGED,
                        androidx.media3.common.Player.EVENT_IS_PLAYING_CHANGED,
                        androidx.media3.common.Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION,
                        androidx.media3.common.Player.EVENT_MEDIA_METADATA_CHANGED,
                        androidx.media3.common.Player.EVENT_POSITION_DISCONTINUITY,
                        androidx.media3.common.Player.EVENT_TIMELINE_CHANGED,
                    )) {
                    playbackWakeups.tryEmit(Unit)
                }
                if (events.contains(androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    notifyEffectsTrackChanged(player.currentMediaItem)
                    notifyAuraSingTrack(app, player)
                    scrobbleTracker.onMediaItemTransition(player)
                    profileTracker.onMediaItemTransition(player)
                    scheduleNextTrackPreload(player)
                }
                if (events.contains(androidx.media3.common.Player.EVENT_PLAY_WHEN_READY_CHANGED) &&
                    !player.playWhenReady &&
                    transportInstance?.isPlayRequested != true &&
                    !sourceSwitchInProgress &&
                    player.playbackState != androidx.media3.common.Player.STATE_IDLE
                ) {
                    // 用户暂停后不应再被延迟中的重试/换源任务重新拉起播放，也顺手停掉后台预取。
                    cancelPendingRecovery()
                    cancelNextTrackPreload()
                    retryCountForItem = 0
                    retryItemKey = null
                }
                if (events.containsAny(
                        androidx.media3.common.Player.EVENT_PLAYBACK_STATE_CHANGED,
                        androidx.media3.common.Player.EVENT_IS_PLAYING_CHANGED,
                    )) {
                    scrobbleTracker.onPlaybackStateChanged(player)
                    profileTracker.onPlaybackStateChanged(player)
                }
                // Volume ramps must not serialize the entire queue on every animation frame.
                if (events.containsAny(
                        androidx.media3.common.Player.EVENT_TIMELINE_CHANGED,
                        androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION,
                        androidx.media3.common.Player.EVENT_POSITION_DISCONTINUITY,
                        androidx.media3.common.Player.EVENT_PLAYBACK_STATE_CHANGED,
                        androidx.media3.common.Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        androidx.media3.common.Player.EVENT_MEDIA_METADATA_CHANGED,
                        androidx.media3.common.Player.EVENT_REPEAT_MODE_CHANGED,
                        androidx.media3.common.Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    )) {
                    saveState(
                        player,
                        includeQueue = events.containsAny(
                            androidx.media3.common.Player.EVENT_TIMELINE_CHANGED,
                            androidx.media3.common.Player.EVENT_MEDIA_METADATA_CHANGED,
                        ),
                    )
                    WidgetUpdateCoordinator.requestUpdate(this@PlaybackService)
                    app.cutoutRingController.notifyPlaybackChanged()
                    app.floatingLyricsController.notifyPlaybackChanged()
                    app.hyperIslandLyricsController.notifyPlaybackChanged()
                    // 切歌、播放模式变化都可能改变通知按钮图标（喜欢/播放模式/定时关闭）；签名未变时内部直接跳过。
                    syncMediaButtonPreferences()
                }
                if (events.contains(androidx.media3.common.Player.EVENT_MEDIA_METADATA_CHANGED)) {
                    // 换源/音质切换等重建 MediaItem metadata 后，把同曲的 lyricInfo 补回平台会话。
                    maybeRestoreColorOsLyrics()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlayerError(player, error)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_READY) {
                    preflightSkipStreak = 0
                    scheduleFailureReset()
                    scheduleNextTrackPreload(player)
                }
            }
        })
        val activity = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_MEDIA_PLAYER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val transport = btm.m.auraplayer.audio.FadingPlayer(player, app.effects, serviceScope)
        transportInstance = transport
        // 播放停滞看门狗：READY 但位置长时间不动、缓冲长期无进展、请求播放却停在 IDLE、或被音频焦点长期抑制：
        // 按「原地拆管线恢复 → 优先智能换源（无可换源才切保守音频输出重建） → 重试 → 自动跳过」逐级升级；
        // 每次停滞都把当刻播放器/AudioSink/AudioTrack 状态落盘到 PlaybackDiag，便于定位真正卡住的环节。
        serviceScope.launch {
            var lastPos = -1L
            var lastProgressAt = 0L
            var bufferingSince = 0L
            var lastBufferedMs = -1L
            var lastBufferedGrowAt = 0L
            var noPlaySince = 0L
            var suppressedSince = 0L
            var silentSince = 0L
            var lastRecoveryAt = 0L
            // 同一首逐级恢复后仍然卡死，就升级到保守音频输出重建 / 播放异常（换源）。
            var stallKey: String? = null
            var stallRecoveries = 0
            var stallSafeRebuilt = false
            while (true) {
                val probe = playerInstance
                val monitoring = probe != null && probe.currentMediaItem != null &&
                    (probe.playWhenReady || transportInstance?.isPlayRequested == true)
                // 正在播放/缓冲才需要 2.5s 级停滞检测；暂停/空闲时降到 15s，并由播放事件即时唤醒。
                withTimeoutOrNull(if (monitoring) 2_500L else 15_000L) { playbackWakeups.first() }
                val p = playerInstance ?: continue
                val tx = transportInstance
                val requested = p.playWhenReady || tx?.isPlayRequested == true
                if (!requested || p.currentMediaItem == null || p.isCurrentMediaItemLive) {
                    lastPos = -1L
                    lastProgressAt = 0L
                    bufferingSince = 0L
                    lastBufferedMs = -1L
                    lastBufferedGrowAt = 0L
                    noPlaySince = 0L
                    suppressedSince = 0L
                    silentSince = 0L
                    stallKey = null
                    stallRecoveries = 0
                    continue
                }
                val now = android.os.SystemClock.elapsedRealtime()
                val state = p.playbackState
                val pos = runCatching { p.currentPosition }.getOrDefault(0L)
                val bufferedMs = runCatching { (p as? ExoPlayer)?.totalBufferedDuration ?: -1L }.getOrDefault(-1L)
                if (bufferedMs >= 0 && bufferedMs > lastBufferedMs + 100L) {
                    lastBufferedMs = bufferedMs
                    lastBufferedGrowAt = now
                }
                val suppressed = state == androidx.media3.common.Player.STATE_READY && !p.isPlaying &&
                    p.playWhenReady &&
                    p.playbackSuppressionReason != androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE
                if (state == androidx.media3.common.Player.STATE_READY) {
                    // 正在播的是一段试听片段（VIP 歌曲当前音源只给 30s 试听）→ 立刻走智能换源换到可听音源。
                    runCatching { maybeHandleTrialClip(p) }
                    // 接近尾声（剩余 ≤ PREFLIGHT_WINDOW_MS）→ 提前探测下一首能否正常播放，不可播/试听则提前换源或标记跳过。
                    if (p.isPlaying) runCatching { maybePreflightNextTrack(p) }
                    // v103 中段健康巡检：源出现降级/重试/缓冲水位低等风险信号时，提前预备（或直接执行）换源，
                    // 让换源发生在“歌曲中段”而不是等它死掉，换完剩余时间仍够完整混音过渡。
                    if (p.isPlaying) runCatching { maybeProactiveSmartSwitch(p) }
                }
                when {
                    state == androidx.media3.common.Player.STATE_READY && p.isPlaying -> {
                        if (pos != lastPos || lastProgressAt == 0L) {
                            if (stallRecoveries > 0 && pos != lastPos) {
                                PlaybackDiag.log("WATCHDOG", "playback recovered via attempt=$stallRecoveries pos=$pos safe=$safeAudioMode")
                                stallRecoveries = 0
                            }
                            lastPos = pos
                            lastProgressAt = now
                        }
                        bufferingSince = 0L
                        noPlaySince = 0L
                        suppressedSince = 0L
                    }
                    suppressed -> {
                        // 请求播放了却一直被音频焦点等抑制：不能无限静默，长时间不恢复也按停滞处理。
                        if (suppressedSince == 0L) suppressedSince = now
                        bufferingSince = 0L
                        noPlaySince = 0L
                        lastPos = -1L
                        lastProgressAt = 0L
                    }
                    state == androidx.media3.common.Player.STATE_READY &&
                        p.playWhenReady &&
                        p.playbackSuppressionReason == androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE -> {
                        if (noPlaySince == 0L) noPlaySince = now
                        bufferingSince = 0L
                        suppressedSince = 0L
                    }
                    state == androidx.media3.common.Player.STATE_BUFFERING -> {
                        if (bufferingSince == 0L) bufferingSince = now
                        lastPos = -1L
                        lastProgressAt = 0L
                        noPlaySince = 0L
                        suppressedSince = 0L
                    }
                    else -> {
                        if (state == androidx.media3.common.Player.STATE_IDLE && requested) {
                            if (noPlaySince == 0L) noPlaySince = now
                        } else {
                            noPlaySince = 0L
                        }
                        bufferingSince = 0L
                        suppressedSince = 0L
                        lastPos = -1L
                        lastProgressAt = 0L
                    }
                }
                // 静音守护：进度在走（READY + isPlaying）但播放器实际输出音量停在 0/被压低
                // （历史淡入被异常打断、混音淡出未还原等），超过宽限时间强制还原到用户音量，
                // 根治“进度条在走但没有声音”。
                val fadingOrSleeping = tx?.isFading == true || auraMix?.isTransitioning == true
                val userVol = tx?.volume ?: 1f
                if (state == androidx.media3.common.Player.STATE_READY && p.isPlaying && !fadingOrSleeping &&
                    p.volume < 0.002f && userVol > 0.002f
                ) {
                    if (silentSince == 0L) silentSince = now
                    if (now - silentSince >= SILENT_VOLUME_GRACE_MS) {
                        silentSince = 0L
                        val volBefore = p.volume
                        val restored = runCatching { tx?.forceRestoreVolume() == true }.getOrDefault(false)
                        val streamVol = runCatching {
                            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                            audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
                        }.getOrDefault(-1)
                        PlaybackDiag.log(
                            "WATCHDOG",
                            "silent playback pos=$pos playerVol=$volBefore userVol=$userVol streamVol=$streamVol → restored=$restored",
                        )
                        if (!restored && streamVol == 0) {
                            // 系统媒体音量被调到 0：不擅自改系统音量，只落一份现场快照便于排查。
                            runCatching { PlaybackDiag.dump(this@PlaybackService, "silent:streamVol=0", buildPlaybackSnapshot(p)) }
                        }
                    }
                } else {
                    silentSince = 0L
                }
                // 缓冲阶段如果解码缓冲量还在增长（数据仍在进来），不算停滞，避免误伤慢网；
                // 真正“卡在 0:00”时缓冲量是长期不增长的。
                val bufferNotGrowing = lastBufferedGrowAt == 0L || now - lastBufferedGrowAt >= STALL_BUFFERING_NO_GROWTH_MS
                val stalledPlaying = state == androidx.media3.common.Player.STATE_READY &&
                    p.isPlaying && lastProgressAt > 0L && now - lastProgressAt >= STALL_PLAYING_MS
                val stalledBuffering = state == androidx.media3.common.Player.STATE_BUFFERING &&
                    bufferingSince > 0L && now - bufferingSince >= STALL_BUFFERING_MS && bufferNotGrowing
                val stalledNoPlay = noPlaySince > 0L && now - noPlaySince >= STALL_NOPLAY_MS &&
                    (state == androidx.media3.common.Player.STATE_READY || state == androidx.media3.common.Player.STATE_IDLE)
                val stalledSuppressed = suppressedSince > 0L && now - suppressedSince >= STALL_SUPPRESSED_MS
                if ((stalledPlaying || stalledBuffering || stalledNoPlay || stalledSuppressed) &&
                    now - lastRecoveryAt >= STALL_COOLDOWN_MS &&
                    smartSwitchJob?.isActive != true &&
                    !isRebuildingPlayback
                ) {
                    lastRecoveryAt = now
                    lastPos = -1L
                    lastProgressAt = 0L
                    bufferingSince = 0L
                    lastBufferedMs = -1L
                    lastBufferedGrowAt = 0L
                    noPlaySince = 0L
                    suppressedSince = 0L
                    val restorePos = pos.coerceAtLeast(0L)
                    val restoreIndex = p.currentMediaItemIndex
                    val itemKey = trackKey(p.currentMediaItem)
                    if (itemKey != stallKey) {
                        stallKey = itemKey
                        stallRecoveries = 0
                        stallSafeRebuilt = false
                    }
                    stallRecoveries++
                    val reason = listOfNotNull(
                        "playing".takeIf { stalledPlaying },
                        "buffering".takeIf { stalledBuffering },
                        "noplay".takeIf { stalledNoPlay },
                        "suppressed".takeIf { stalledSuppressed },
                    ).joinToString("+").ifBlank { "unknown" }
                    val snapshot = runCatching { buildPlaybackSnapshot(p) }.getOrDefault("-")
                    PlaybackDiag.log("WATCHDOG", "stalled($reason) pos=$restorePos attempt=$stallRecoveries safe=$safeAudioMode $snapshot")
                    runCatching { PlaybackDiag.dump(this@PlaybackService, "stall#$stallRecoveries:$reason", snapshot) }
                    when {
                        stallRecoveries == 1 -> {
                            runCatching {
                                if (stalledSuppressed) {
                                    // 被音频焦点瞬时抑制卡住时，重新申请一次焦点，解除 WAIT_FOR_CALLBACK。
                                    val attrs = p.audioAttributes
                                    p.setAudioAttributes(attrs, false)
                                    p.setAudioAttributes(attrs, true)
                                }
                                // 先解除 media3 1.9.0 静态待释放计数泄漏（被它挂起的 AudioTrack 初始化会在下一次 handleBuffer 自动重试），
                                // 再只拆管线原地恢复；修好后这里就能直接出声，不需要升级到重建/换源。
                                btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
                                p.stop()
                                if (restoreIndex != C.INDEX_UNSET) p.seekTo(restoreIndex, restorePos)
                                p.prepare()
                            }
                            runCatching { if (requested) tx?.play() ?: p.play() }
                        }
                        stallRecoveries == 2 -> {
                            // 仍卡住（典型是起播卡在 0:00 / 卡死后无声）：不再反复重建同一首的管线，直接优先智能换源，
                            // 由 handlePlayerError 先找“已验证可真播”的其他音源顶上；换不了源时在回落链路里切保守音频管线重建。
                            runCatching { handlePlayerError(p, PlaybackException("Playback stalled", null, PlaybackException.ERROR_CODE_TIMEOUT)) }
                        }
                        stallRecoveries == 3 && !stallSafeRebuilt && !safeAudioMode -> {
                            // 换源没把管线换掉（例如没有可替代音源）：退回最保守的音频输出配置重建。
                            stallSafeRebuilt = true
                            safeAudioMode = true
                            PlaybackDiag.log("WATCHDOG", "escalate to safe audio pipeline")
                            runCatching { rebuildPlaybackPipeline(safeAudio = true) }
                        }
                        else -> {
                            // 原地恢复 + 换源 + 保守输出重建后同一首仍卡住：按播放异常走重试 / 跳过。
                            stallRecoveries = 0
                            runCatching { handlePlayerError(p, PlaybackException("Playback stalled", null, PlaybackException.ERROR_CODE_TIMEOUT)) }
                        }
                    }
                }
            }
        }
        val lyricPlayer = BluetoothLyricPlayer(transport)
        bluetoothLyricPlayer = lyricPlayer
        val bitmapLoader = CacheBitmapLoader(AuraMediaBitmapLoader(this, DataSourceBitmapLoader(this)))
        lastAppliedButtonsSignature = currentNotificationButtonSignature()
        val sessionCallback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                    .buildUpon()
                    .apply { NOTIFICATION_COMMANDS.forEach { add(it) } }
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setMediaButtonPreferences(buildMediaButtonPreferences())
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: android.os.Bundle,
            ): ListenableFuture<SessionResult> {
                val handled = when (customCommand.customAction) {
                    ACTION_TOGGLE_FLOATING_LYRICS -> {
                        app.floatingLyricsController.toggleFromMediaControl()
                        true
                    }
                    ACTION_NOTIFICATION_FAVORITE -> {
                        handleNotificationFavorite()
                        true
                    }
                    ACTION_NOTIFICATION_PLAYBACK_MODE -> {
                        handleNotificationPlaybackMode()
                        true
                    }
                    ACTION_NOTIFICATION_SLEEP_TIMER -> {
                        handleNotificationSleepTimer()
                        true
                    }
                    ACTION_NOTIFICATION_SHARE -> {
                        handleNotificationShare()
                        true
                    }
                    else -> false
                }
                if (handled) return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                return super.onCustomCommand(session, controller, customCommand, args)
            }
        }
        session = MediaSession.Builder(this, lyricPlayer)
            .setSessionActivity(activity)
            .setBitmapLoader(bitmapLoader)
            .setCallback(sessionCallback)
            .setMediaButtonPreferences(buildMediaButtonPreferences())
            .build()
        // media3 1.9 的通知 Provider 注入点在 MediaSessionService 上（Builder 尚无该 setter）。
        setMediaNotificationProvider(
            IslandShareMediaNotificationProvider(this) { playerInstance?.currentMediaItem },
        )
        app.floatingLyricsController.notifyPlaybackChanged()
        app.hyperIslandLyricsController.notifyPlaybackChanged()
        maybeRestoreColorOsLyrics()
        WidgetUpdateCoordinator.requestUpdate(this)
        // 蓝牙歌词开关变化时唤醒相关协程，避免关闭时仍每秒空转。
        serviceScope.launch {
            app.nowPlaying.state.map { it.bluetoothLyrics }.distinctUntilChanged().collect {
                playbackWakeups.tryEmit(Unit)
            }
        }
        // 蓝牙/状态栏歌词：只在歌词行、曲目媒体信息或开关状态变化时推送，不再每个轮询周期重复 update。
        serviceScope.launch {
            var lastEnabled: Boolean? = null
            var lastLine = ""
            var lastMediaKey = ""
            while (true) {
                val lyricPlayer = bluetoothLyricPlayer
                val player = playerInstance
                val enabled = app.nowPlaying.state.value.bluetoothLyrics
                when {
                    lyricPlayer == null || player == null -> withTimeoutOrNull(1_000L) { playbackWakeups.first() }
                    !enabled -> {
                        if (lastEnabled != false) lyricPlayer.update(false, "")
                        lastEnabled = false
                        lastLine = ""
                        lastMediaKey = ""
                        // 关闭时无需轮询：播放事件与开关变化（settings collector）都会唤醒。
                        withTimeoutOrNull(60_000L) { playbackWakeups.first() }
                    }
                    else -> {
                        val position = runCatching { player.currentPosition }.getOrDefault(0L)
                        val line = BluetoothLyricsBridge.lineAt(position)
                        val metadata = player.mediaMetadata
                        val mediaKey = buildString {
                            append(player.currentMediaItem?.mediaId.orEmpty())
                            append('\u0000')
                            append(metadata.title?.toString().orEmpty())
                            append('\u0000')
                            append(metadata.artist?.toString().orEmpty())
                            append('\u0000')
                            append(metadata.albumTitle?.toString().orEmpty())
                        }
                        if (lastEnabled != true || line != lastLine || mediaKey != lastMediaKey) {
                            lyricPlayer.update(true, line)
                            lastLine = line
                            lastMediaKey = mediaKey
                        }
                        lastEnabled = true
                        val waitMs = if (!player.isPlaying) {
                            1_000L
                        } else {
                            // 下一句歌词时间点之前无需轮询；切歌/seek/暂停由播放事件唤醒。
                            BluetoothLyricsBridge.nextLineStartAfter(position)
                                ?.let { next -> (next - position).coerceIn(48L, 1_000L) }
                                ?: 1_000L
                        }
                        withTimeoutOrNull(waitMs) { playbackWakeups.first() }
                    }
                }
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        if (app.effects.usbExclusiveEnabled) {
                            val usbDev = btm.m.auraplayer.audio.usb.UsbAudioDevice.getInstance(this@PlaybackService)
                            val audioDev = usbDev.findUsbAudioDevice()
                            if (audioDev != null && !usbDev.hasPermission(audioDev)) {
                                usbDev.requestPermission(audioDev) {
                                    usbAudioSink?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                                }
                            } else {
                                usbAudioSink?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        usbAudioSink?.onUsbDetached(detached) ?: app.effects.refreshUsbStatus()
                    }
                }
            }
        }
        usbReceiver = receiver
        registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            Context.RECEIVER_EXPORTED,
        )
        val memReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action.orEmpty()
                when {
                    action.endsWith("TRIM", ignoreCase = true) -> {
                        runCatching { SingletonImageLoader.get(application).memoryCache?.clear() }
                    }
                    action.endsWith("KILL", ignoreCase = true) -> {
                        runCatching {
                            snapshotProgress()
                            flushProgressOnStop(blocking = true)
                            playerInstance?.let { saveState(it, blocking = true) }
                        }
                    }
                }
            }
        }
        memoryReceiver = memReceiver
        runCatching {
            registerReceiver(
                memReceiver,
                IntentFilter().apply {
                    addAction("miui.intent.action.TRIM")
                    addAction("miui.intent.action.KILL")
                    addAction("itgsa.intent.action.TRIM")
                    addAction("itgsa.intent.action.KILL")
                },
                Context.RECEIVER_EXPORTED,
            )
        }
        val audioManager = getSystemService(AudioManager::class.java)
        val deviceCb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                val hasUsb = addedDevices.any {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (hasUsb && app.effects.usbExclusiveEnabled) {
                    val usbDev = btm.m.auraplayer.audio.usb.UsbAudioDevice.getInstance(this@PlaybackService)
                    val audioDev = usbDev.findUsbAudioDevice()
                    if (audioDev != null && !usbDev.hasPermission(audioDev)) {
                        usbDev.requestPermission(audioDev) {
                            usbAudioSink?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                        }
                    } else {
                        usbAudioSink?.onUsbAttached() ?: app.effects.refreshUsbStatus()
                    }
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                PlaybackDiag.log(
                    "AUDIO",
                    "outputsRemoved=${removedDevices.joinToString(",") { it.type.toString() }} " +
                        btm.m.auraplayer.playback.audioOutputAudit(
                            this@PlaybackService,
                            btm.m.auraplayer.playback.audioFocusPlan(
                                alwaysPlay = app.effects.state.value.alwaysPlay,
                                helper = false,
                            ),
                            helper = false,
                        ),
                )
                val hasUsb = removedDevices.any {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (hasUsb && btm.m.auraplayer.audio.usb.UsbAudioDevice.getInstance(this@PlaybackService).findUsbAudioDevice() == null) {
                    // Only treat as physical removal when UsbManager also reports no USB audio device.
                    usbAudioSink?.onUsbDetached(null) ?: app.effects.refreshUsbStatus()
                }
            }
        }
        audioDeviceCallback = deviceCb
        audioManager?.registerAudioDeviceCallback(deviceCb, android.os.Handler(android.os.Looper.getMainLooper()))
        serviceScope.launch {
            var previousAlways = app.effects.state.value.alwaysPlay
            var previousUsbExclusive = app.effects.state.value.usbExclusive
            var previousUsbBufferMs = app.effects.state.value.usbBufferMs
            var previousUsbLockFixed = app.effects.state.value.usbLockFixedFormat
            var previousUsbVolume = app.effects.state.value.usbVolume
            var previousDecoderMode = app.effects.state.value.decoderMode
            app.effects.state.collect { settings ->
                if (settings.alwaysPlay != previousAlways) {
                    previousAlways = settings.alwaysPlay
                    val current = playerInstance
                    if (current != null) current.setAudioAttributes(current.audioAttributes, !settings.alwaysPlay)
                }
                if (settings.decoderMode != previousDecoderMode) {
                    previousDecoderMode = settings.decoderMode
                    // 解码器模式在 renderer 初始化时生效，原地重建 ExoPlayer 并通过稳定代理无缝接续队列与进度。
                    rebuildPlaybackPipeline()
                }
                if (settings.usbExclusive != previousUsbExclusive) {
                    previousUsbExclusive = settings.usbExclusive
                    usbAudioSink?.onExclusiveToggled(settings.usbExclusive)
                }
                if (settings.usbBufferMs != previousUsbBufferMs || settings.usbLockFixedFormat != previousUsbLockFixed) {
                    previousUsbBufferMs = settings.usbBufferMs
                    previousUsbLockFixed = settings.usbLockFixedFormat
                    usbAudioSink?.onUsbTuningChanged()
                }
                if (settings.usbVolume != previousUsbVolume) {
                    previousUsbVolume = settings.usbVolume
                    usbAudioSink?.onUsbVolumeChanged(settings.usbVolume)
                }
            }
        }
        // 合并后的轻量 housekeeping：睡眠定时/打卡进度、播放进度快照、桌面小组件周期刷新共用一个协程。
        // 播放中仍按 1s 节拍；暂停空闲 5s 一拍，事件（播放状态、切歌、蓝牙歌词开关等）即时唤醒。
        serviceScope.launch {
            var lastSavedPosition = -1L
            var elapsedTicks = 0
            var lastDeadlineActive = playbackPreferences.sleepDeadline > 0L
            var lastSleepMinutes = playbackPreferences.sleepMinutes
            var nextWidgetAt = 0L
            while (true) {
                val now = android.os.SystemClock.elapsedRealtime()
                val deadline = playbackPreferences.sleepDeadline
                val deadlineActive = deadline > 0L
                val sleepMinutes = playbackPreferences.sleepMinutes
                if (deadlineActive != lastDeadlineActive || sleepMinutes != lastSleepMinutes) {
                    lastDeadlineActive = deadlineActive
                    lastSleepMinutes = sleepMinutes
                    // 分钟定时由界面写入 deadline / 档位，这里感知变化后刷新通知里的定时按钮状态。
                    syncMediaButtonPreferences()
                }
                if (deadline <= 0L) {
                    sleepFadeDeadline = 0L
                } else if (now >= deadline) {
                    playbackPreferences.sleepDeadline = 0L
                    sleepFadeDeadline = 0L
                    transport.pause()
                } else if (now >= deadline - 3000L && sleepFadeDeadline != deadline) {
                    // 定时到点前 3 秒平滑淡出，避免入睡前突然静音。
                    sleepFadeDeadline = deadline
                    transport.fadeOutAndPause(deadline - now)
                }
                val p = playerInstance
                if (p != null) {
                    scrobbleTracker.onTick(p)
                    profileTracker.onTick(p)
                    elapsedTicks++
                    if (elapsedTicks >= 2 && p.isPlaying) {
                        elapsedTicks = 0
                        val pos = p.currentPosition.coerceAtLeast(0L)
                        if (kotlin.math.abs(pos - lastSavedPosition) >= 1500L) {
                            lastSavedPosition = pos
                            state.edit().putLong("position", pos).apply()
                        }
                    }
                    if (p.isPlaying || p.playbackState == androidx.media3.common.Player.STATE_BUFFERING) {
                        runCatching { snapshotProgress() }
                    }
                }
                if (nextWidgetAt == 0L || now >= nextWidgetAt) {
                    val widgetPlaying = p != null && (p.isPlaying ||
                        (transportInstance?.isPlayRequested == true &&
                            p.playbackState == androidx.media3.common.Player.STATE_BUFFERING))
                    val widgetActive = widgetPlaying &&
                        app.desktopWidget.current.showProgress &&
                        app.desktopWidget.current.periodicProgressRefresh &&
                        WidgetUpdateCoordinator.hasActiveWidgets(this@PlaybackService)
                    if (widgetActive) WidgetUpdateCoordinator.requestUpdate(this@PlaybackService)
                    // 只有确实在播放且需要周期进度的小组件才保持 15s 刷新，其余时间由事件唤醒或 30s 探活。
                    nextWidgetAt = now + if (widgetActive) 15_000L else 30_000L
                }
                val playing = p?.isPlaying == true
                val hasDeadline = playbackPreferences.sleepDeadline > 0L
                val baseWait = if (playing || hasDeadline) 1_000L else 5_000L
                val nowBeforeWait = android.os.SystemClock.elapsedRealtime()
                val waitMs = minOf(baseWait, (nextWidgetAt - nowBeforeWait).coerceAtLeast(0L)).coerceAtLeast(1L)
                val wokeByEvent = withTimeoutOrNull(waitMs) { playbackWakeups.first() } != null
                // 事件唤醒时与旧独立循环一致：立即重新评估小组件是否需要刷新。
                if (wokeByEvent) nextWidgetAt = 0L
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        val action = intent?.action
        if (action in WidgetActionReceiver.SUPPORTED_ACTIONS) {
            if ((playerInstance?.mediaItemCount ?: 0) <= 0) {
                ensureFallbackForegroundAndStop()
            } else {
                handleWidgetAction(intent, forcePlayOnColdStart = true)
            }
        }
        return result
    }

    internal fun currentWidgetSnapshot(): WidgetPlaybackSnapshot? {
        val player = playerInstance ?: return null
        val playRequested = transportInstance?.isPlayRequested ?: player.playWhenReady
        return WidgetPlaybackState.fromLivePlayer(this, player, playRequested)
    }

    internal fun currentCutoutRingPlayback(): btm.m.auraplayer.ui.CutoutRingPlaybackSnapshot? {
        val player = playerInstance ?: return null
        val item = player.currentMediaItem ?: return null
        val playRequested = transportInstance?.isPlayRequested ?: player.playWhenReady
        return btm.m.auraplayer.ui.CutoutRingPlaybackSnapshot(
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: 0L,
            isPlaying = player.isPlaying || (playRequested && player.playbackState == androidx.media3.common.Player.STATE_BUFFERING),
            playbackSpeed = player.playbackParameters.speed,
            artworkUri = item.mediaMetadata.artworkUri?.toString(),
        )
    }

    internal fun currentFloatingLyricsPlayback(): btm.m.auraplayer.ui.FloatingLyricsPlaybackSnapshot? {
        val player = playerInstance ?: return null
        val item = player.currentMediaItem ?: return null
        val playRequested = transportInstance?.isPlayRequested ?: player.playWhenReady
        return btm.m.auraplayer.ui.FloatingLyricsPlaybackSnapshot(
            song = mediaItemToSong(item),
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: 0L,
            isPlaying = player.isPlaying || (playRequested && player.playbackState == androidx.media3.common.Player.STATE_BUFFERING),
            playbackSpeed = player.playbackParameters.speed,
        )
    }

    internal fun syncMediaButtonPreferences(force: Boolean = false) {
        val activeSession = session ?: return
        val signature = currentNotificationButtonSignature()
        if (!force && lastAppliedButtonsSignature == signature) return
        lastAppliedButtonsSignature = signature
        serviceScope.launch {
            runCatching {
                activeSession.setMediaButtonPreferences(buildMediaButtonPreferences(signature))
            }
        }
    }

    /**
     * 通知左右按钮的完整状态签名：设置项 + 按钮图标依赖的少量状态。
     * 只有签名变化才重设 mediaButtonPreferences，避免切歌/播放状态变化时无谓重建通知。
     */
    private data class NotificationButtonsSignature(
        val leftButton: NotificationButtonAction,
        val rightButton: NotificationButtonAction,
        val lyricsActive: Boolean,
        val favorite: Boolean,
        /** 与播放界面底部按钮同一口径：0=列表循环 1=随机播放 2=单曲循环 3=心动模式 4=漫游模式 */
        val playbackMode: Int,
        /** 0=未开启 1=播完当前曲 2=播完当前专辑 3=播完当前队列 4=分钟定时 */
        val sleepState: Int,
        /** 分钟定时的档位（仅 sleepState==4 时用于标签） */
        val sleepMinutes: Int = 0,
    )

    /** 无界面桥时的兜底：与播放界面一致的三态（列表循环 → 随机 → 单曲）。 */
    private fun fallbackPlaybackMode(player: Player?): Int = when {
        player == null -> 0
        player.repeatMode == Player.REPEAT_MODE_ONE -> 2
        player.shuffleModeEnabled -> 1
        else -> 0
    }

    private fun currentSleepState(): Pair<Int, Int> {
        val end = sleepTimer?.end
        if (end != null) {
            val state = when (end) {
                SleepTimerEnd.TRACK -> 1
                SleepTimerEnd.ALBUM -> 2
                SleepTimerEnd.QUEUE -> 3
            }
            return state to 0
        }
        val deadlineActive = playbackPreferences.sleepDeadline > android.os.SystemClock.elapsedRealtime()
        return if (deadlineActive) 4 to playbackPreferences.sleepMinutes else 0 to 0
    }

    private fun currentNotificationButtonSignature(): NotificationButtonsSignature {
        val app = application as? AuraApplication
        val settings = app?.settings?.value
        val bridge = app?.notificationControlsBridge
        val song = playerInstance?.currentMediaItem?.let { mediaItemToSong(it) }
        val favorite = when {
            song == null || app == null -> false
            bridge != null -> bridge.isFavorite(song)
            else -> song.key in app.history.favorites()
        }
        val (sleepState, sleepMinutes) = currentSleepState()
        return NotificationButtonsSignature(
            leftButton = settings?.notificationLeftButton ?: NotificationButtonAction.NONE,
            rightButton = settings?.notificationRightButton ?: NotificationButtonAction.NONE,
            lyricsActive = app?.floatingLyricsController?.isEffectivelyActive() == true,
            favorite = favorite,
            playbackMode = bridge?.playbackMode() ?: fallbackPlaybackMode(playerInstance),
            sleepState = sleepState,
            sleepMinutes = sleepMinutes,
        )
    }

    private fun buildMediaButtonPreferences(
        signature: NotificationButtonsSignature = currentNotificationButtonSignature(),
    ): List<CommandButton> {
        val buttons = ArrayList<CommandButton>(2)
        addNotificationButton(buttons, signature.leftButton, left = true, signature = signature)
        addNotificationButton(buttons, signature.rightButton, left = false, signature = signature)
        return buttons
    }

    private fun addNotificationButton(
        into: MutableList<CommandButton>,
        action: NotificationButtonAction,
        left: Boolean,
        signature: NotificationButtonsSignature,
    ) {
        if (action == NotificationButtonAction.NONE) return
        val iconConstant: Int
        var customIconRes: Int? = null
        val label: String
        val command: SessionCommand
        when (action) {
            NotificationButtonAction.FAVORITE -> {
                // 与播放界面底部「收藏」星星使用同一组图标与文案
                iconConstant = CommandButton.ICON_UNDEFINED
                customIconRes = if (signature.favorite) R.drawable.ic_player_favorite_on else R.drawable.ic_player_favorite
                label = if (signature.favorite) tr("unfavorite", "取消收藏") else tr("favorite", "收藏")
                command = FAVORITE_COMMAND
            }
            NotificationButtonAction.PLAYBACK_MODE -> {
                // 与播放界面底部模式按钮同一组图标、文案与状态（含心动模式/漫游模式）
                iconConstant = CommandButton.ICON_UNDEFINED
                customIconRes = when (signature.playbackMode) {
                    1 -> R.drawable.ic_player_shuffle
                    2 -> R.drawable.ic_player_repeat_one
                    3 -> R.drawable.ic_player_heartbeat
                    4 -> R.drawable.ic_player_roaming
                    else -> R.drawable.ic_player_repeat
                }
                label = when (signature.playbackMode) {
                    1 -> tr("shuffle_mode", "随机播放")
                    2 -> tr("repeat_one_mode", "单曲循环")
                    3 -> tr("heartbeat_mode", "心动模式")
                    4 -> tr("roaming_mode", "漫游模式")
                    else -> tr("repeat_all_mode", "列表循环")
                }
                command = PLAYBACK_MODE_COMMAND
            }
            NotificationButtonAction.FLOATING_LYRICS -> {
                iconConstant = CommandButton.ICON_UNDEFINED
                customIconRes = if (signature.lyricsActive) R.drawable.ic_media_lyrics_on else R.drawable.ic_media_lyrics_off
                label = if (signature.lyricsActive) {
                    tr("floating_lyrics_action_turn_off", "关闭悬浮歌词")
                } else {
                    tr("floating_lyrics_action_turn_on", "开启悬浮歌词")
                }
                command = FLOATING_LYRICS_COMMAND
            }
            NotificationButtonAction.SLEEP_TIMER -> {
                iconConstant = CommandButton.ICON_UNDEFINED
                customIconRes = if (signature.sleepState > 0) R.drawable.ic_media_timer_on else R.drawable.ic_media_timer
                label = when (signature.sleepState) {
                    1 -> tr("notification_sleep_track", "定时关闭：播完当前曲")
                    2 -> tr("notification_sleep_album", "定时关闭：播完当前专辑")
                    3 -> tr("notification_sleep_queue", "定时关闭：播完当前队列")
                    4 -> if (signature.sleepMinutes > 0) {
                        "${tr("sleep_timer", "定时关闭")} · ${signature.sleepMinutes} ${tr("minutes", "分钟")}"
                    } else {
                        tr("notification_sleep_timed", "定时关闭：已开启")
                    }
                    else -> tr("notification_sleep_off", "定时关闭")
                }
                command = SLEEP_TIMER_COMMAND
            }
            NotificationButtonAction.SHARE -> {
                iconConstant = CommandButton.ICON_SHARE
                label = tr("notification_share", "分享")
                command = SHARE_COMMAND
            }
            NotificationButtonAction.NONE -> return
        }
        val builder = CommandButton.Builder(iconConstant)
        if (customIconRes != null) builder.setCustomIconResId(customIconRes)
        // 自定义槽位必须包含 SLOT_OVERFLOW，DefaultMediaNotificationProvider 才会把它放进通知按钮列表。
        val secondarySlot = if (left) CommandButton.SLOT_BACK_SECONDARY else CommandButton.SLOT_FORWARD_SECONDARY
        into += builder
            .setDisplayName(label)
            .setSessionCommand(command)
            .setSlots(secondarySlot, CommandButton.SLOT_OVERFLOW)
            .build()
    }

    private fun handleNotificationFavorite() {
        val app = application as? AuraApplication ?: return
        val item = playerInstance?.currentMediaItem ?: return
        val song = mediaItemToSong(item)
        val bridge = app.notificationControlsBridge
        if (bridge != null) {
            bridge.toggleFavorite(song)
        } else if (!song.cloud) {
            app.history.toggle(song)
        }
        syncMediaButtonPreferences(force = true)
        WidgetUpdateCoordinator.requestUpdate(this)
    }

    private fun handleNotificationPlaybackMode() {
        val bridge = (application as? AuraApplication)?.notificationControlsBridge
        if (bridge != null) {
            // 与播放界面同一个切换入口（含心动模式 / 漫游模式）。
            bridge.cyclePlaybackMode()
            syncMediaButtonPreferences(force = true)
            WidgetUpdateCoordinator.requestUpdate(this)
            return
        }
        val player = playerInstance ?: return
        // 兜底：与播放界面一致的三态循环（列表循环 → 随机 → 单曲）。
        when (fallbackPlaybackMode(player)) {
            0 -> { player.shuffleModeEnabled = true; player.repeatMode = Player.REPEAT_MODE_ALL }
            1 -> { player.shuffleModeEnabled = false; player.repeatMode = Player.REPEAT_MODE_ONE }
            else -> { player.shuffleModeEnabled = false; player.repeatMode = Player.REPEAT_MODE_ALL }
        }
        saveState(player)
        syncMediaButtonPreferences(force = true)
        WidgetUpdateCoordinator.requestUpdate(this)
    }

    private fun handleNotificationSleepTimer() {
        val minutesActive = playbackPreferences.sleepDeadline > android.os.SystemClock.elapsedRealtime()
        val next: SleepTimerEnd? = when {
            sleepTimer?.end == null && minutesActive -> null
            else -> when (sleepTimer?.end) {
                null -> SleepTimerEnd.TRACK
                SleepTimerEnd.TRACK -> SleepTimerEnd.ALBUM
                SleepTimerEnd.ALBUM -> SleepTimerEnd.QUEUE
                SleepTimerEnd.QUEUE -> null
            }
        }
        if (next == null) {
            sleepTimer?.cancel()
            playbackPreferences.sleepDeadline = 0L
            playbackPreferences.sleepMinutes = 0
        } else {
            setSleepTimerEnd(next)
        }
        syncMediaButtonPreferences(force = true)
    }

    private fun handleNotificationShare() {
        val item = playerInstance?.currentMediaItem ?: return
        val song = mediaItemToSong(item)
        val link = IslandShare.shareLink(item)
        val text = buildString {
            append(song.title)
            if (song.artist.isNotBlank()) append(" - ").append(song.artist)
            if (!link.isNullOrBlank()) append('\n').append(link)
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, song.title)
            .putExtra(Intent.EXTRA_TEXT, text)
        runCatching {
            startActivity(
                Intent.createChooser(send, tr("share_song", "分享歌曲"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun mediaItemToSong(item: MediaItem): Song {
        val md = item.mediaMetadata
        val cloud = item.mediaId.startsWith("cloud:")
        val isQq = item.mediaId.startsWith("cloud:qq:")
        val isKugou = item.mediaId.startsWith("cloud:kugou:")
        val itemUri = item.localConfiguration?.uri
        val cleanUri = when {
            !cloud -> item.mediaId.removePrefix("local:")
            itemUri != null && itemUri.scheme == "aura" && itemUri.host == "kugou" ->
                itemUri.buildUpon().clearQuery().apply {
                    itemUri.getQueryParameter("albumAudioId")?.takeIf { it.isNotBlank() }
                        ?.let { appendQueryParameter("albumAudioId", it) }
                }.build().toString()
            itemUri != null && itemUri.scheme == "aura" -> itemUri.buildUpon().clearQuery().build().toString()
            isQq -> "aura://qqmusic/${item.mediaId.removePrefix("cloud:qq:")}"
            isKugou -> buildString {
                append("aura://kugou/").append(item.mediaId.removePrefix("cloud:kugou:"))
                md.extras?.getString("kugouAlbumAudioId")?.takeIf { it.isNotBlank() }?.let {
                    append("?albumAudioId=").append(android.net.Uri.encode(it))
                }
            }
            else -> "aura://netease/${item.mediaId.removePrefix("cloud:")}"
        }
        val numericId = item.mediaId.removePrefix("cloud:qq:").removePrefix("cloud:kugou:").removePrefix("cloud:").toLongOrNull()
            ?: item.mediaId.hashCode().toLong()
        return Song(
            id = numericId,
            title = md.title?.toString().orEmpty(),
            artist = md.artist?.toString().orEmpty(),
            album = md.albumTitle?.toString().orEmpty(),
            albumId = md.extras?.getLong("albumId") ?: 0L,
            artistId = md.extras?.getLong("artistId") ?: 0L,
            duration = md.durationMs ?: 0L,
            uri = cleanUri,
            artwork = md.artworkUri?.toString().orEmpty(),
            cloud = cloud,
            artists = decodeSongArtists(md.extras?.getString("artists")),
            provider = when { isQq -> PROVIDER_QQ; isKugou -> PROVIDER_KUGOU; else -> "" },
            albumRemoteId = md.extras?.getString("albumRemoteId").orEmpty(),
        )
    }

    internal fun handleWidgetAction(intent: Intent?, forcePlayOnColdStart: Boolean = false) {
        val player = playerInstance ?: return
        val transport = transportInstance ?: return
        when (intent?.action) {
            WidgetActionReceiver.ACTION_PLAY_PAUSE -> {
                if (!forcePlayOnColdStart && transport.isPlayRequested) {
                    transport.pause()
                } else {
                    if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                        player.prepare()
                    }
                    transport.play()
                }
            }
            WidgetActionReceiver.ACTION_NEXT -> {
                if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                    player.prepare()
                }
                transport.seekToNextMediaItem()
                if (forcePlayOnColdStart) transport.play()
            }
            WidgetActionReceiver.ACTION_PREV -> {
                if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                    player.prepare()
                }
                transport.seekToPrevious()
                if (forcePlayOnColdStart) transport.play()
            }
            WidgetActionReceiver.ACTION_PLAY_QUEUE_INDEX -> {
                val index = intent.getIntExtra(WidgetActionReceiver.EXTRA_QUEUE_INDEX, -1)
                if (index in 0 until player.mediaItemCount) {
                    player.seekToDefaultPosition(index)
                    player.prepare()
                    transport.play()
                }
            }
            WidgetActionReceiver.ACTION_TOGGLE_FAVORITE -> {
                val item = player.currentMediaItem
                if (item != null) {
                    val app = application as? AuraApplication
                    app?.history?.toggle(mediaItemToSong(item))
                    syncMediaButtonPreferences()
                }
            }
            WidgetActionReceiver.ACTION_CYCLE_PLAYBACK_MODE -> {
                when {
                    player.shuffleModeEnabled -> {
                        player.shuffleModeEnabled = false
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
                    }
                    player.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE -> {
                        player.shuffleModeEnabled = true
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
                    }
                    else -> {
                        player.shuffleModeEnabled = false
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
                    }
                }
                saveState(player)
            }
        }
        WidgetUpdateCoordinator.requestUpdate(this)
    }

    private fun ensureFallbackForegroundAndStop() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(WIDGET_FALLBACK_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    WIDGET_FALLBACK_CHANNEL_ID,
                    "AliveSmusic Playback",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, WIDGET_FALLBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aura)
            .setContentTitle("AliveSmusic")
            .setSilent(true)
            .build()
        startForeground(WIDGET_FALLBACK_NOTIFICATION_ID, notification)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /**
     * 发布 ColorOS 锁屏逐字歌词（lyricInfo JSON）。只在歌词加载/翻译变化/开关切换时由界面调用，
     * 不随播放进度重复写 metadata。json 为 null 表示清除。
     * @param track 当前曲目身份 "title|artist"，用于宿主重建 metadata 后判断是否同曲补回
     */
    fun updateColorOsLyrics(json: String?, track: String) {
        if (json == null) {
            colorOsLyricJson = null
            colorOsLyricTrack = ""
            session?.let { androidx.media3.session.PlatformLyricsAccess.clear(it) }
            return
        }
        colorOsLyricJson = json
        colorOsLyricTrack = track
        session?.let { androidx.media3.session.PlatformLyricsAccess.publish(it, json) }
    }

    /**
     * 宿主（换源/音质切换/重建播放管线）替换 metadata 会丢掉 lyricInfo：
     * 同曲时补回；曲目已变则作废旧歌词并清掉平台字段，避免把上一首的歌词贴到新歌上。
     */
    private fun maybeRestoreColorOsLyrics() {
        val json = colorOsLyricJson ?: return
        val s = session ?: return
        runCatching {
            if (androidx.media3.session.PlatformLyricsAccess.hasLyricInfo(s)) return
            val md = playerInstance?.currentMediaItem?.mediaMetadata
            val title = md?.title?.toString().orEmpty()
            val artist = md?.artist?.toString().orEmpty()
            if (title.isEmpty() && artist.isEmpty()) return
            val current = "$title|$artist"
            if (current == colorOsLyricTrack) {
                androidx.media3.session.PlatformLyricsAccess.publish(s, json)
            } else {
                colorOsLyricJson = null
                colorOsLyricTrack = ""
                androidx.media3.session.PlatformLyricsAccess.clear(s)
            }
        }
    }

    /** 由 ViewModel 同步私人FM漫游会话归属（null=非漫游），并立即写入持久化状态，供进程重启后恢复。 */
    internal fun setRoamingSession(provider: String?) {
        if (roamingSessionProvider == provider) return
        roamingSessionProvider = provider
        playerInstance?.let { saveState(it) }
    }

    internal fun setSleepTimerEnd(target: SleepTimerEnd?) {
        if (target == null) {
            sleepTimer?.cancel()
        } else if (sleepTimer?.start(target) == true) {
            playbackPreferences.sleepDeadline = 0L
        }
        syncMediaButtonPreferences()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        playerInstance?.let { p ->
            runCatching {
                snapshotProgress()
                saveState(p, blocking = true)
                flushProgressOnStop(blocking = true)
            }
        }
        if (session?.player?.playWhenReady != true) {
            neteaseScrobble?.flushOnStop()
            listeningProfile?.flushOnStop()
            stopSelf()
        }
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching { SingletonImageLoader.get(application).memoryCache?.clear() }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            runCatching {
                snapshotProgress()
                if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                    playerInstance?.let { saveState(it, blocking = true) }
                    flushProgressOnStop(blocking = true)
                }
            }
        }
    }
    override fun onDestroy() {
        runCatching { snapshotProgress(); flushProgressOnStop(blocking = true) }
        neteaseScrobble?.flushOnStop()
        neteaseScrobble = null
        listeningProfile?.flushOnStop()
        listeningProfile = null
        if (activeInstance === this) activeInstance = null
        cancelPendingRecovery()
        cancelNextTrackPreload()
        usbReceiver?.let { runCatching { unregisterReceiver(it) } }
        usbReceiver = null
        memoryReceiver?.let { runCatching { unregisterReceiver(it) } }
        memoryReceiver = null
        audioDeviceCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(cb) }
        }
        audioDeviceCallback = null
        serviceScope.cancel()
        auraMix?.close(); auraMix = null
        activeMixGain = null
        (application as AuraApplication).effects.audioSessionId = 0
        playerInstance = null
        transportInstance = null
        swappablePlayer = null
        playbackMediaSourceFactory = null
        bluetoothLyricPlayer = null
        session?.let { runCatching { androidx.media3.session.PlatformLyricsAccess.clear(it) } }
        session?.run { saveState(player, blocking = true); player.release(); release() }
        runCatching { stateSaveExecutor.shutdown() }
        // 服务销毁释放播放器后立刻复位 media3 1.9.0 的静态待释放计数，避免本进程后续起播被毒化。
        btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
        session = null
        sleepTimer = null
        lastAppliedButtonsSignature = null
        (application as AuraApplication).cutoutRingController.notifyPlaybackChanged()
        (application as AuraApplication).floatingLyricsController.notifyPlaybackChanged()
        (application as AuraApplication).hyperIslandLyricsController.notifyPlaybackChanged()
        WidgetUpdateCoordinator.requestUpdate(this)
        super.onDestroy()
    }

    private fun trackKey(item: MediaItem?): String =
        item?.let { it.mediaId.ifBlank { it.localConfiguration?.uri?.toString().orEmpty() } }.orEmpty()

    /** 把当前曲目（key + 歌名 + 歌手）告知音效状态机：曲风自动匹配 EQ 需要歌名/歌手做关键词匹配。 */
    private fun notifyEffectsTrackChanged(item: MediaItem?) {
        val md = item?.mediaMetadata
        (application as AuraApplication).effects.notifyTrackChanged(
            trackKey(item),
            md?.title?.toString().orEmpty(),
            md?.artist?.toString().orEmpty(),
        )
    }

    /** 长音频进度记忆：切走时记下进度，切回时恢复一次；自然播完则清除。 */
    private fun handleProgressMemoryOnTransition(mediaItem: MediaItem?, reason: Int) {
        val prefs = playbackPreferences
        val oldKey = progressKey
        if (oldKey != null && prefs.resumeLongTracks) {
            if (reason == androidx.media3.common.Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                positionStore.edit().remove(oldKey).apply()
            } else if (progressDurMs >= RESUME_MIN_DURATION_MS &&
                progressPosMs > RESUME_MIN_POSITION_MS &&
                progressPosMs < progressDurMs - RESUME_TAIL_GUARD_MS
            ) {
                positionStore.edit().putString(oldKey, "$progressPosMs|$progressDurMs").apply()
            }
        }
        val newKey = trackKey(mediaItem)
        progressKey = newKey
        progressPosMs = 0L
        progressDurMs = 0L
        if (newKey.isBlank() || !prefs.resumeLongTracks) return
        val saved = positionStore.getString(newKey, null) ?: return
        val parts = saved.split('|')
        val pos = parts.getOrNull(0)?.toLongOrNull() ?: return
        val dur = parts.getOrNull(1)?.toLongOrNull() ?: return
        positionStore.edit().remove(newKey).apply()
        if (dur >= RESUME_MIN_DURATION_MS && pos > RESUME_MIN_POSITION_MS && pos < dur - RESUME_TAIL_GUARD_MS) {
            playerInstance?.seekTo(pos)
        }
    }

    private fun snapshotProgress() {
        val p = playerInstance ?: return
        if (!p.isPlaying && p.playbackState != androidx.media3.common.Player.STATE_BUFFERING) return
        progressKey = trackKey(p.currentMediaItem)
        progressPosMs = p.currentPosition.coerceAtLeast(0L)
        progressDurMs = p.duration.takeIf { it > 0 } ?: 0L
    }

    private fun flushProgressOnStop(blocking: Boolean = false) {
        val key = progressKey ?: return
        if (!playbackPreferences.resumeLongTracks) return
        if (progressDurMs >= RESUME_MIN_DURATION_MS &&
            progressPosMs > RESUME_MIN_POSITION_MS &&
            progressPosMs < progressDurMs - RESUME_TAIL_GUARD_MS
        ) {
            val editor = positionStore.edit().putString(key, "$progressPosMs|$progressDurMs")
            if (blocking) editor.commit() else editor.apply()
        }
    }

    /** 取消尚未执行的报错重试与自动换源任务；已经进入的播放操作不受影响。 */
    private fun cancelPendingRecovery() {
        retryJob?.cancel()
        retryJob = null
        smartSwitchJob?.cancel()
        smartSwitchJob = null
    }

    /** 释放下一首预取与尾声预检任务；报错恢复或用户暂停时避免后台请求争抢带宽。 */
    private fun cancelNextTrackPreload() {
        preloadJob?.cancel()
        preloadJob = null
        preloadTargetKey = null
        preflightJob?.cancel()
        preflightJob = null
        preflightTargetKey = null
    }

    /**
     * Prefetch a small leading range of the next online track into the same disk cache used by playback.
     * The cached range is reused when ExoPlayer transitions; failures stay silent and never affect playback.
     */
    private fun scheduleNextTrackPreload(player: androidx.media3.common.Player) {
        val policy = playbackPreferences.nextTrackPreload
        if (policy == NextTrackPreloadPolicy.OFF || !player.hasNextMediaItem()) {
            preloadJob?.cancel()
            preloadTargetKey = null
            return
        }
        if (policy == NextTrackPreloadPolicy.WIFI_ONLY &&
            btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(this)
        ) {
            preloadJob?.cancel()
            preloadTargetKey = null
            return
        }
        val nextIndex = player.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET || nextIndex == player.currentMediaItemIndex) return
        val next = player.getMediaItemAt(nextIndex)
        val uri = next.localConfiguration?.uri ?: return
        if (uri.scheme != "aura") return
        val target = "${next.mediaId}|$uri"
        if (target == preloadTargetKey && preloadJob?.isActive == true) return
        val factory = preloadSourceFactory ?: return
        preloadJob?.cancel()
        preloadTargetKey = target
        val byteLimit = if (policy == NextTrackPreloadPolicy.WIFI_AND_CELLULAR) {
            PRELOAD_WIFI_BYTES
        } else {
            PRELOAD_CELLULAR_BYTES
        }
        preloadJob = serviceScope.launch {
            // 等当前曲目度过起播/拖动后的缓冲期再预取下一首，避免抢占带宽把当前播放拖进重缓冲。
            delay(1_600L)
            if (policy != playbackPreferences.nextTrackPreload) return@launch
            if (policy == NextTrackPreloadPolicy.WIFI_ONLY &&
                btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(this@PlaybackService)
            ) return@launch
            if (!player.playWhenReady ||
                player.playbackState == androidx.media3.common.Player.STATE_BUFFERING ||
                player.playbackState == androidx.media3.common.Player.STATE_IDLE
            ) {
                return@launch
            }
            val currentKeyAtSchedule = trackKey(player.currentMediaItem)
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val source = factory.createDataSource()
                    try {
                        source.open(DataSpec.Builder().setUri(uri).setLength(byteLimit).build())
                        val buffer = ByteArray(64 * 1024)
                        var readTotal = 0L
                        while (readTotal < byteLimit) {
                            val read = source.read(buffer, 0, buffer.size)
                            if (read == C.RESULT_END_OF_INPUT) break
                            if (read <= 0) break
                            readTotal += read
                        }
                        if (readTotal <= 0L) throw java.io.IOException("PRELOAD_EMPTY")
                    } finally {
                        runCatching { source.close() }
                    }
                }.exceptionOrNull()
            }
            if (failure != null && (failure.message == "PRELOAD_EMPTY" || isDeterministicSourceFailure(failure))) {
                // 下一首预取时就已经确认当前音源拿不到可播地址（如酷狗版权/VIP 无直链）：
                // 不必等到当前曲目尾声，立刻提前预检并换到可播音源，轮到它时直接出声。
                PlaybackDiag.log("PRELOAD", "next preload failed(${failure.message}) → force preflight")
                mainHandler.post {
                    // 用当前生效的动态代理，避免管线重建后旧 player 实例已失效。
                    val livePlayer = swappablePlayer?.proxy ?: return@post
                    if (trackKey(livePlayer.currentMediaItem) == currentKeyAtSchedule) {
                        maybePreflightNextTrack(livePlayer, force = true)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 尾声预检 & 智能换源（可播性验证）
    // ------------------------------------------------------------------

    private enum class ItemPlayability { PLAYABLE, TRIAL, FAILED }

    private data class PlaybackCacheTarget(
        val host: String,
        val trackId: String,
        val effectiveLevel: String,
        val cacheKey: String?,
        val effectiveUri: Uri,
    )

    private fun queueItemKey(item: MediaItem?): String =
        if (item == null) "" else "${item.mediaId}|${item.localConfiguration?.uri ?: ""}"

    /**
     * 计算 aura 在线音源的实际播放音质、缓存 key 与规范化 URI（计量网络降档、手动覆盖、已缓存音质回退）。
     * cloudSource 的数据源链路与尾声预检/换源候选的探测共用同一份计算，保证两边命中的缓存 key 完全一致。
     */
    private fun resolvePlaybackCacheTarget(uri: Uri): PlaybackCacheTarget? {
        if (uri.scheme != "aura") return null
        val host = uri.host.orEmpty()
        val trackId = uri.lastPathSegment ?: return null
        if (host != "netease" && host != "qqmusic" && host != "kugou") return null
        val app = application as AuraApplication
        val prefs = PlaybackPreferences(this)
        val requestedLevel = uri.getQueryParameter("quality")
            ?: prefs.defaultQualityForProvider(
                when (host) {
                    "qqmusic" -> PROVIDER_QQ
                    "kugou" -> PROVIDER_KUGOU
                    else -> ""
                },
            ).level
        val manualOverride = uri.getQueryParameter("manual") == "1"
        val requestedQuality = StreamQuality.entries.firstOrNull { it.level == requestedLevel } ?: StreamQuality.STANDARD
        val metered = !manualOverride && btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(this)
        val targetQuality = prefs.effectiveQuality(requestedQuality, metered)
        val scope = when (host) {
            "netease" -> app.neteaseAudioCacheScope()
            "qqmusic" -> app.qqAudioCacheScope()
            else -> app.kugouAudioCacheScope()
        }
        val effectiveLevel = if (metered && targetQuality != requestedQuality) {
            val cached = when (host) {
                "netease" -> trackId.toLongOrNull()?.let { songId ->
                    PlaybackAudioCache.findCachedQuality(this, songId, requestedQuality, targetQuality)
                }
                "qqmusic" -> PlaybackAudioCache.findCachedQqQuality(this, trackId, requestedQuality, targetQuality)
                else -> null
            }
            (cached ?: targetQuality).level
        } else {
            targetQuality.level
        }
        val key = playbackAudioCacheKey(host, trackId, effectiveLevel, scope)
        if (key != null && PlaybackAudioCache.isTrialKey(this, key)) {
            runCatching { PlaybackAudioCache.get(this).removeResource(key) }
        }
        if (key != null && PlaybackAudioCache.isFullyCached(this, key)) {
            val restored = PlaybackAudioCache.readStreamInfo(this, key)
                ?: StreamInfo(level = effectiveLevel, codec = "", bitrate = 0, sampleRate = 0)
            when (host) {
                "netease" -> trackId.toLongOrNull()?.let { songId -> PlaybackStreams.records[songId] = restored }
                "qqmusic" -> PlaybackStreams.qqRecords[trackId] = restored
                else -> Unit
            }
        }
        val effectiveUri = if (effectiveLevel != uri.getQueryParameter("quality") || manualOverride) {
            val builder = uri.buildUpon().clearQuery().appendQueryParameter("quality", effectiveLevel)
            if (host == "kugou") {
                uri.getQueryParameter("albumAudioId")?.takeIf(String::isNotBlank)?.let {
                    builder.appendQueryParameter("albumAudioId", it)
                }
            }
            builder.build()
        } else {
            uri
        }
        return PlaybackCacheTarget(host, trackId, effectiveLevel, key, effectiveUri)
    }

    private fun streamBitrateFor(host: String, trackId: String): Int = when (host) {
        "netease" -> trackId.toLongOrNull()?.let { PlaybackStreams.records[it]?.bitrate } ?: 0
        "qqmusic" -> PlaybackStreams.qqRecords[trackId]?.bitrate ?: 0
        else -> 0
    }

    /**
     * 真实探测一个队列条目当前能否播出声音（同步阻塞，须在 IO/CloudResolve 线程调用）：
     * 走与正式播放完全一致的取源链路（解析直链、试听标记、计量降档、写入磁盘缓存），
     * 再读取首块数据确认 CDN 真的返回了可解码字节。
     * 返回值：PLAYABLE 正常可播；TRIAL 只拿到试听片段（VIP 片段）；FAILED 取源/播放地址失败。
     */
    private fun probeItemPlayability(item: MediaItem): ItemPlayability {
        val uri = item.localConfiguration?.uri ?: return ItemPlayability.FAILED
        if (uri.scheme != "aura") return ItemPlayability.PLAYABLE
        val target = resolvePlaybackCacheTarget(uri) ?: return ItemPlayability.PLAYABLE
        val key = target.cacheKey
        val expectedMs = item.mediaMetadata.durationMs ?: 0L
        // v91: a previously detected trial clip must stay TRIAL even when the tiny clip is fully cached
        // (the head warm-up can fill the entire 30 s preview file). Check before the full-cache shortcut.
        if (key != null && PlaybackAudioCache.isTrialKey(this, key)) {
            PlaybackDiag.log("PREFLIGHT", "probe ${target.host}#${target.trackId} persisted trial key → TRIAL")
            return ItemPlayability.TRIAL
        }
        val savedInfo = key?.let { PlaybackAudioCache.readStreamInfo(this, it) }
        if (savedInfo?.isTrial == true) {
            PlaybackAudioCache.markTrialKey(this, key)
            PlaybackDiag.log("PREFLIGHT", "probe ${target.host}#${target.trackId} stream info trial=true → TRIAL")
            return ItemPlayability.TRIAL
        }
        // A fully cached item normally plays instantly, but the v83 head warm-up happily downloads the
        // whole 480 KB anonymous NetEase preview into cache. Verify its size against the metadata
        // duration before trusting the cache; a normal full song passes this by a wide margin.
        if (key != null && PlaybackAudioCache.isFullyCached(this, key)) {
            val cachedLength = PlaybackAudioCache.cachedLength(this, key)
            val cachedBitrate = streamBitrateFor(target.host, target.trackId).takeIf { it > 0 }
                ?: savedInfo?.bitrate ?: 0
            val cachedReason = looksLikeTrialAudioLength(cachedLength, expectedMs, cachedBitrate)
            if (cachedReason != null) {
                PlaybackAudioCache.markTrialKey(this, key)
                PlaybackDiag.log(
                    "PREFLIGHT",
                    "probe ${target.host}#${target.trackId} 已整首缓存但命中试听判定($cachedReason) → TRIAL",
                )
                return ItemPlayability.TRIAL
            }
            return ItemPlayability.PLAYABLE
        }
        val factory = preloadSourceFactory ?: return ItemPlayability.FAILED
        val outcome = try {
            CloudResolve.await(PREFLIGHT_PROBE_TIMEOUT_MS, "probe:${target.host}#${target.trackId}@${target.effectiveLevel}") {
                val source = factory.createDataSource()
                try {
                    val length = source.open(DataSpec.Builder().setUri(uri).build())
                    val buffer = ByteArray(PREFLIGHT_PROBE_BYTES)
                    var readTotal = 0
                    while (readTotal < buffer.size) {
                        val read = source.read(buffer, 0, buffer.size - readTotal)
                        if (read <= 0) break
                        readTotal += read
                    }
                    length to readTotal
                } finally {
                    runCatching { source.close() }
                }
            }
        } catch (e: java.io.IOException) {
            PlaybackDiag.log("PREFLIGHT", "probe ${target.host}#${target.trackId} failed: ${e.message}")
            return ItemPlayability.FAILED
        } catch (e: RuntimeException) {
            PlaybackDiag.log("PREFLIGHT", "probe ${target.host}#${target.trackId} crashed: ${e.javaClass.simpleName}: ${e.message}")
            return ItemPlayability.FAILED
        }
        val (length, readTotal) = outcome
        if (readTotal <= 0) {
            PlaybackDiag.log("PREFLIGHT", "probe ${target.host}#${target.trackId} empty body (read=0)")
            return ItemPlayability.FAILED
        }
        if (key != null && PlaybackAudioCache.isTrialKey(this, key)) return ItemPlayability.TRIAL
        // 试听片段兜底判定：正常音源都有显式试听标记；无标记时用文件大小换算时长/隐含码率比对。
        val bitrate = streamBitrateFor(target.host, target.trackId).takeIf { it > 0 }
            ?: (if (key != null) PlaybackAudioCache.readStreamInfo(this, key)?.bitrate else 0) ?: 0
        val trialReason = looksLikeTrialAudioLength(length, expectedMs, bitrate)
        if (trialReason != null) {
            if (key != null) PlaybackAudioCache.markTrialKey(this, key)
            PlaybackDiag.log(
                "PREFLIGHT",
                "probe ${target.host}#${target.trackId} 命中试听判定($trialReason) → TRIAL",
            )
            return ItemPlayability.TRIAL
        }
        return ItemPlayability.PLAYABLE
    }

    /**
     * 提前探测下一首能否正常播放（VIP 不可播 / 仅试听 / 地址失效）：
     * 默认在当前曲目接近尾声（剩余 ≤ [PREFLIGHT_WINDOW_MS]）时触发；
     * [force] = true 表示下一首预取时已确认当前音源拿不到可播地址（如酷狗无直链），无需等尾声，立刻预检换源。
     */
    private fun maybePreflightNextTrack(player: androidx.media3.common.Player, force: Boolean = false) {
        if (!playbackPreferences.smartSourceSwitch) return
        if (player.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) return
        if (!player.hasNextMediaItem()) return
        if (!force) {
            val duration = runCatching { player.duration }.getOrDefault(C.TIME_UNSET)
            if (duration == C.TIME_UNSET || duration <= 0L) return
            val pos = runCatching { player.currentPosition }.getOrDefault(0L)
            val remaining = duration - pos
            if (remaining <= 0L || remaining > PREFLIGHT_WINDOW_MS) return
        }
        val nextIndex = player.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET || nextIndex == player.currentMediaItemIndex) return
        if (nextIndex < 0 || nextIndex >= player.mediaItemCount) return
        val next = player.getMediaItemAt(nextIndex)
        val uri = next.localConfiguration?.uri ?: return
        if (uri.scheme != "aura" || next.mediaId.startsWith("local:")) return
        val host = uri.host.orEmpty()
        if (host !in SMART_HOSTS) return
        val itemKey = queueItemKey(next)
        if (itemKey in preflightGoodItems) return
        if (itemKey in preflightBadItems) return
        if (preflightJob?.isActive == true) {
            if (preflightTargetKey == itemKey) return
            preflightJob?.cancel()
            preflightJob = null
        }
        startNextTrackPreflight(player, nextIndex, next, itemKey)
    }

    private fun startNextTrackPreflight(
        player: androidx.media3.common.Player,
        nextIndex: Int,
        next: MediaItem,
        itemKey: String,
    ) {
        val currentKey = trackKey(player.currentMediaItem)
        if (currentKey.isBlank()) return
        preflightTargetKey = itemKey
        // 同一首正在后台预取时先停掉，避免两路 DataSource 同时写同一个缓存键。
        if (preloadTargetKey == itemKey && preloadJob?.isActive == true) {
            preloadJob?.cancel()
            preloadJob = null
        }
        preflightJob = serviceScope.launch {
            val app = application as AuraApplication
            val verdict = withContext(Dispatchers.IO) { probeItemPlayability(next) }
            val title = next.mediaMetadata.title?.toString().orEmpty()
            PlaybackDiag.log("PREFLIGHT", "next[$nextIndex]='$title' verdict=$verdict key=$itemKey")
            if (verdict == ItemPlayability.PLAYABLE) {
                if (preflightGoodItems.size > 128) preflightGoodItems.clear()
                preflightGoodItems.add(itemKey)
                return@launch
            }
            // 下一首在当前音源不可播或只有试听片段 → 趁当前歌曲还没放完，提前换到可播放的音源。
            val now = android.os.SystemClock.elapsedRealtime()
            val cooldown = smartNoCandidateUntil[itemKey] ?: 0L
            if (now >= cooldown) {
                val replacement = findSmartReplacement(app, next)
                val current = playerInstance ?: return@launch
                if (trackKey(current.currentMediaItem) != currentKey) return@launch
                if (replacement != null) {
                    val liveIdx = current.nextMediaItemIndex
                    if (liveIdx == C.INDEX_UNSET || liveIdx == current.currentMediaItemIndex ||
                        liveIdx < 0 || liveIdx >= current.mediaItemCount ||
                        queueItemKey(current.getMediaItemAt(liveIdx)) != itemKey
                    ) return@launch
                    if (sourceSwitchInProgress) {
                        PlaybackDiag.log("PREFLIGHT", "defer replacing next[$liveIdx] '$title': source switch active")
                        return@launch
                    }
                    if (auraMix?.canReplaceNextItemNow() == false) {
                        // 混音已进入交接尾段（门控/换播放器阶段）：此刻替换下一首会破坏已写入音频的
                        // 交接包络。先不替换也不标坏，等切到下一首后若确实不可播由当前曲目换源接手。
                        PlaybackDiag.log(
                            "PREFLIGHT",
                            "defer replacing next[$liveIdx] '$title': handoff tail active",
                        )
                        return@launch
                    }
                    auraMix?.onNextItemReplaced()
                    sourceSwitchInProgress = true
                    try {
                        current.replaceMediaItem(liveIdx, replacement)
                    } finally {
                        sourceSwitchInProgress = false
                    }
                    if (preflightGoodItems.size > 128) preflightGoodItems.clear()
                    preflightGoodItems.add(queueItemKey(replacement))
                    preflightBadItems.remove(itemKey)
                    smartNoCandidateUntil.remove(itemKey)
                    PlaybackDiag.log(
                        "PREFLIGHT",
                        "replaced next[$liveIdx] '$title' → host=${replacement.localConfiguration?.uri?.host} (was $verdict)",
                    )
                    return@launch
                }
                putSmartNoCandidateUntil(itemKey, android.os.SystemClock.elapsedRealtime() + SMART_NO_CANDIDATE_COOLDOWN_MS)
            }
            // 当前歌曲结束前没能换到可播音源 → 标记这一首：自然过渡到它时直接跳过，不再卡在 0:00 / 试听。
            if (preflightBadItems.size > 128) preflightBadItems.clear()
            preflightBadItems.add(itemKey)
            PlaybackDiag.log("PREFLIGHT", "next '$title' unplayable & no verified replacement → skip on transition")
        }
    }

    /** 自然过渡（或自动跳过）到一首已被预检判为“不可播且无替代源”的歌：直接再跳下一首。 */
    private fun maybeSkipPreflightBadItem(mediaItem: MediaItem) {
        val itemKey = queueItemKey(mediaItem)
        if (itemKey !in preflightBadItems) return
        if (!playbackPreferences.smartSourceSwitch) return
        val current = playerInstance ?: return
        if (queueItemKey(current.currentMediaItem) != itemKey) return
        if (current.mediaItemCount <= 1) return
        preflightSkipStreak++
        if (preflightSkipStreak > current.mediaItemCount) {
            preflightSkipStreak = 0
            PlaybackDiag.log("PREFLIGHT", "queue exhausted: all items unplayable key=$itemKey")
            current.pause()
            PlaybackFailureNotifier.emit(
                PlaybackFailureEvent(
                    tr("playback_queue_unplayable", "队列中的歌曲当前均无法播放，已停止播放"),
                    fatal = true,
                ),
            )
            return
        }
        val title = mediaItem.mediaMetadata.title?.toString().orEmpty()
        PlaybackDiag.log("PREFLIGHT", "auto-skip preflight-bad '$title' streak=$preflightSkipStreak")
        val shouldResume = current.playWhenReady || transportInstance?.isPlayRequested == true
        autoAdvanceInProgress = true
        try {
            current.seekToNextMediaItem()
            current.prepare()
        } finally {
            autoAdvanceInProgress = false
        }
        if (shouldResume) transportInstance?.play() ?: current.play()
    }

    /** 正在播放的其实是试听片段（当前音源只给了 VIP 试听）→ 立刻换到能完整播放的音源。 */
    private suspend fun maybeHandleTrialClip(player: androidx.media3.common.Player) {
        if (!playbackPreferences.smartSourceSwitch) return
        val item = player.currentMediaItem ?: return
        val key = trackKey(item)
        if (key.isBlank() || trialGuardKey == key) return
        val uri = item.localConfiguration?.uri ?: return
        if (uri.scheme != "aura") return
        // 缓存 key 计算会读磁盘缓存元数据，放到 IO 线程，避免在主线程每 2.5s 做一次 DB 查询影响流畅度。
        val trialKeyInfo = withContext(Dispatchers.IO) {
            val target = resolvePlaybackCacheTarget(uri) ?: return@withContext null
            val cacheKey = target.cacheKey
            cacheKey to (cacheKey != null && PlaybackAudioCache.isTrialKey(this@PlaybackService, cacheKey))
        }
        val cacheKey = trialKeyInfo?.first
        val flaggedTrial = trialKeyInfo?.second == true
        // 无显式试听标记的音源（如 QQ 音乐）兜底：播放器解出的真实时长远短于曲目元数据时长 → 判为试听片段。
        val isTrial = flaggedTrial || looksLikeTrialClipByDuration(player, item)
        if (!isTrial) return
        // v91: remember the trial verdict on disk so preflight/probe will not trust this clip again
        // just because the tiny file got fully cached by the head warm-up.
        if (cacheKey != null) PlaybackAudioCache.markTrialKey(this, cacheKey)
        trialGuardKey = key
        val host = uri.host.orEmpty()
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
            ?: tr("unknown_song", "未知歌曲")
        PlaybackDiag.log("TRIAL", "current item is trial clip host=$host key=$key → smart switch")
        val itemKey = queueItemKey(item)
        val tried = smartTriedHosts(item)
        val remainingHosts = SMART_HOSTS.filter { it != host && it !in tried }
        val cooldown = smartNoCandidateUntil[itemKey] ?: 0L
        if (remainingHosts.isEmpty() || android.os.SystemClock.elapsedRealtime() < cooldown) {
            skipTrialOnlyItem(player, item, title)
            return
        }
        requestSmartSwitch(
            item = item,
            title = title,
            key = key,
            fallbackPosition = 0L,
            reasonLabel = "trial",
        ) {
            val current = playerInstance ?: return@requestSmartSwitch
            if (trackKey(current.currentMediaItem) != key) return@requestSmartSwitch
            skipTrialOnlyItem(current, item, title)
        }
    }

    /**
     * 没有显式试听标记时，用“实际可播时长远短于元数据时长”识别试听片段。
     * 阈值刻意保守（实际 ≤62s、元数据 ≥150s、不足 40%），避免误伤本身很短的歌曲/interlude。
     */
    private fun looksLikeTrialClipByDuration(player: androidx.media3.common.Player, item: MediaItem): Boolean {
        val actual = runCatching { player.duration }.getOrDefault(C.TIME_UNSET)
        val expected = item.mediaMetadata.durationMs ?: 0L
        if (actual == C.TIME_UNSET || actual <= 0L) return false
        return actual <= 62_000L && expected >= 150_000L && actual * 100L < expected * 40L
    }

    /** 只有试听片段且找不到可替代音源：按「自动跳过」设置跳过，否则暂停并提示。 */
    private fun skipTrialOnlyItem(player: androidx.media3.common.Player, item: MediaItem, title: String) {
        val shouldResume = player.playWhenReady || transportInstance?.isPlayRequested == true
        consecutiveFailures++
        val canSkip = playbackPreferences.autoSkipOnError &&
            player.mediaItemCount > 1 &&
            consecutiveFailures < MAX_CONSECUTIVE_FAILURES
        if (canSkip) {
            if (playbackPreferences.autoSkipToast) {
                PlaybackFailureNotifier.emit(
                    PlaybackFailureEvent(
                        tr("playback_trial_skipped", "《%s》仅能试听，已自动跳过").format(title),
                        fatal = false,
                    ),
                )
            }
            autoAdvanceInProgress = true
            try {
                player.seekToNextMediaItem()
                player.prepare()
            } finally {
                autoAdvanceInProgress = false
            }
            if (shouldResume) transportInstance?.play() ?: player.play()
        } else {
            player.pause()
            PlaybackFailureNotifier.emit(
                PlaybackFailureEvent(
                    tr("playback_trial_only", "《%s》当前音源仅能试听，且没有找到可播放的其他音源").format(title),
                    fatal = true,
                ),
            )
        }
    }
    private fun lowerQualityFor(item: MediaItem): StreamQuality? {
        val uri = item.localConfiguration?.uri ?: return null
        if (uri.scheme != "aura") return null
        val host = uri.host.orEmpty()
        val currentLevel = uri.getQueryParameter("quality") ?: StreamQuality.STANDARD.level
        val ladder = if (host == "kugou") {
            listOf(StreamQuality.STANDARD, StreamQuality.HIGHER, StreamQuality.LOSSLESS)
        } else {
            StreamQuality.entries
        }
        val index = ladder.indexOfFirst { it.level == currentLevel }
        if (index >= 0) return ladder.getOrNull(index - 1)
        // 旧版本存下来的 quality（high / exhigh 等）不在当前阶梯里，原先直接返回 null，
        // 等于这类条目一次降档重试都没有，只能跳过；这里退到最低档再试一次。
        return ladder.firstOrNull()?.takeIf { it.level != currentLevel }
    }

    private fun downgradeCurrentItem(player: androidx.media3.common.Player, item: MediaItem, lower: StreamQuality): Boolean {
        val uri = item.localConfiguration?.uri ?: return false
        val rebuilt = uri.buildUpon().clearQuery()
        uri.queryParameterNames.forEach { name ->
            if (name != "quality") rebuilt.appendQueryParameter(name, uri.getQueryParameter(name))
        }
        rebuilt.appendQueryParameter("quality", lower.level)
        val index = player.currentMediaItemIndex
        if (index == C.INDEX_UNSET) return false
        val position = player.currentPosition.coerceAtLeast(0L)
        val replaced = item.buildUpon().setUri(rebuilt.build()).build()
        auraMix?.onCurrentSourceReplaced(replaced)
        sourceSwitchInProgress = true
        try {
            player.replaceMediaItem(index, replaced)
            player.seekTo(index, position)
            player.prepare()
        } finally {
            sourceSwitchInProgress = false
        }
        return true
    }

    private fun createLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        // 2s/12s 的激进缓冲在切歌或拖动后会频繁见底，尤其无损/FLAC 的峰值码率更高；
        // 保留较快的起播阈值（0.9s），把续播/重缓冲水位提高到 12s/30s，并保留 5s 回退缓冲。
        // 同时显式抬高字节预算：media3 音频默认约 12.5MB（200×64KB），无损/FLAC 只够 1 分多钟，
        // 只看时间不看字节时会因为“字节已满”提前停止续载，切歌/弱网时先卡在缓冲。时间 30s/60s + 32MB 双管齐下。
        .setBufferDurationsMs(12_000, 30_000, 900, 1_800)
        .setTargetBufferBytes(32 * 1024 * 1024)
        .setPrioritizeTimeOverSizeThresholds(true)
        .setBackBuffer(5_000, true)
        .build()

    private fun createExoPlayer(
        app: AuraApplication,
        sourceFactory: DefaultMediaSourceFactory,
        safeAudio: Boolean = false,
        helperGain: AuraMixGainController? = null,
    ): ExoPlayer {
        val helper = helperGain != null
        // media3 1.9.0：此前任意一次 ExoPlayer.release() 都可能让静态 pendingReleaseCount 只增不减，
        // 之后任何一次 AudioTrack 初始化失败都会被永久挂起（0:00、无声、不抛错、换源无效，见 Media3SinkReleaseGuard）。
        // 新播放器实例（含 v86 helper）一律从清零后的计数起步。
        btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
        if (!helper && !safeAudio) btm.m.auraplayer.playback.PlaybackDiag.resetSinkStats()
        val renderersFactory = btm.m.auraplayer.audio.EffectsRenderersFactory(
            context = this,
            store = app.effects,
            auraSing = app.auraSing,
            auraMixGain = helperGain ?: app.auraMix.gain,
            onUsbSinkCreated = { if (helper) helperUsbSink = it else usbAudioSink = it },
            safeMode = safeAudio,
        )
        PlaybackDiag.log(
            "PLAYER",
            if (helper) "createHandoffPlayer"
            else "createExoPlayer safe=$safeAudio prevSink=${PlaybackDiag.sinkSummary()}",
        )
        return ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(sourceFactory)
            .setLoadControl(createLoadControl())
            // Media3 1.9 原生卡死检测：缓冲/播放进度/抑制态长时间没有进展时，自动以 ERROR_CODE_TIMEOUT
            // 抛给 handlePlayerError，走重试 → 智能换源链路，不再静默停在 0:00（默认要等 10 分钟）。
            .setStuckBufferingDetectionTimeoutMs(STUCK_BUFFERING_TIMEOUT_MS.toInt())
            .setStuckPlayingDetectionTimeoutMs(STUCK_PLAYING_TIMEOUT_MS.toInt())
            .setStuckSuppressedDetectionTimeoutMs(STUCK_SUPPRESSED_TIMEOUT_MS.toInt())
            .build().apply {
                val focusPlan = btm.m.auraplayer.playback.audioFocusPlan(
                    alwaysPlay = app.effects.state.value.alwaysPlay,
                    helper = helper,
                )
                setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                    // v86 helper: never request audio focus (releasing it later could pause the main player)
                    focusPlan.requestFocus,
                )
                if (focusPlan.handleBecomingNoisy) setHandleAudioBecomingNoisy(true)
                PlaybackDiag.log(
                    "AUDIO",
                    btm.m.auraplayer.playback.audioOutputAudit(this@PlaybackService, focusPlan, helper),
                )
                // 音频播放使用本地唤醒锁（与 media3 新版默认一致）；WAKE_MODE_NETWORK 会尝试持有
                // WifiLock 且强依赖网络状态，弱网/代理环境反而可能拿不到有效锁。
                setWakeMode(C.WAKE_MODE_LOCAL)
                repeatMode = Player.REPEAT_MODE_ALL
                setPlaybackSpeed(PlaybackPreferences(this@PlaybackService).speed)
            }
    }

    private fun attachPlaybackAnalytics(player: ExoPlayer, app: AuraApplication) {
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioSessionIdChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioSessionId: Int,
            ) {
                app.effects.audioSessionId = audioSessionId
            }
        })
    }

    /**
     * 原地重建底层 ExoPlayer（解码模式切换等需要重建 renderer 的场景）：
     * 稳定代理会让 MediaSession、音量淡入和通知不断连，新实例继承队列、进度、倍速与循环状态。
     */
    /** 供停滞落盘/日志使用的一行播放器状态快照（含当前轨道格式与 AudioSink/AudioTrack 统计）。 */
    private fun buildPlaybackSnapshot(p: Player): String {
        val exo = p as? ExoPlayer
        val tracks = runCatching {
            p.currentTracks.groups.joinToString(";") { g ->
                val f = runCatching { g.getTrackFormat(0) }.getOrNull()
                "t${g.type}:${if (g.isSelected) "sel" else "off"}:${f?.sampleMimeType}/${f?.pcmEncoding}@${f?.sampleRate}/${f?.channelCount}ch"
            }
        }.getOrDefault("-")
        val streamVol = runCatching {
            (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
        }.getOrDefault(-1)
        return "state=${p.playbackState} pwr=${p.playWhenReady} isPlaying=${p.isPlaying} " +
            "vol=${p.volume} userVol=${transportInstance?.volume} streamVol=$streamVol " +
            "supp=${p.playbackSuppressionReason} err=${exo?.playerError?.errorCodeName ?: "-"} " +
            "pos=${runCatching { p.currentPosition }.getOrDefault(-1L)} dur=${runCatching { p.duration }.getOrDefault(-1L)} " +
            "buffered=${runCatching { exo?.totalBufferedDuration ?: -1L }.getOrDefault(-1L)} " +
            "loading=${runCatching { exo?.isLoading }.getOrNull()} " +
            "speed=${p.playbackParameters.speed} trackCount=${p.mediaItemCount} idx=${p.currentMediaItemIndex} " +
            "tracks=[$tracks] sink={${PlaybackDiag.sinkSummary()}}"
    }

    /** v86: creates the muted helper player used for the zero-gap hand-off (main thread). */
    private fun createHandoffHelperPlayer(
        items: List<MediaItem>,
        index: Int,
        positionMs: Long,
        gain: AuraMixGainController,
        autoPlay: Boolean = true,
    ): ExoPlayer? {
        val app = application as AuraApplication
        val factory = playbackMediaSourceFactory ?: return null
        if (safeAudioMode) return null
        if (app.effects.usbExclusiveEnabled) return null
        if (items.isEmpty() || index !in items.indices) return null
        helperUsbSink = null
        var created: ExoPlayer? = null
        return try {
            val helper = createExoPlayer(app, factory, false, gain).also { created = it }
            helper.setMediaItems(items, index, positionMs.coerceAtLeast(0L))
            val active = playerInstance
            if (active != null) {
                helper.repeatMode = active.repeatMode
                helper.shuffleModeEnabled = active.shuffleModeEnabled
                runCatching { helper.setPlaybackParameters(active.playbackParameters) }
            }
            helper.volume = 0f
            helper.prepare()
            // v90: current-source swap prepares the helper silently first, aligns it behind the
            // live player, then starts it muted. Playback handoff still starts playing immediately.
            if (autoPlay) helper.playWhenReady = true
            helper
        } catch (e: Exception) {
            runCatching { created?.release() }
            helperUsbSink = null
            android.util.Log.w("PlaybackService", "createHandoffHelperPlayer failed", e)
            PlaybackDiag.log(
                "PLAYER",
                "createHandoffHelperPlayer failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)}",
            )
            null
        }
    }

    /** v90: waits for the muted source-swap helper to finish initial buffering / a correction seek. */
    private suspend fun waitForSourceSwapReady(helper: ExoPlayer, timeoutMs: Long): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (helper.playerError != null) return false
            val state = runCatching { helper.playbackState }.getOrDefault(Player.STATE_IDLE)
            if (state == Player.STATE_READY) return true
            if (state == Player.STATE_ENDED) return false
            delay(20)
        }
        return false
    }

    private suspend fun waitForSourceSwapPlaying(helper: ExoPlayer, timeoutMs: Long): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (helper.playerError != null) return false
            val state = runCatching { helper.playbackState }.getOrDefault(Player.STATE_IDLE)
            if (state == Player.STATE_READY && helper.isPlaying) return true
            if (state == Player.STATE_ENDED) return false
            delay(20)
        }
        return false
    }

    /**
     * v90: seamless current-source replacement. Keeps the old source audible while the same queue
     * with [replacement] at [index] is prebuffered in a muted helper from [startPos]; aligns the
     * helper to the live position while muted, runs a short complementary volume crossfade, then
     * promotes the helper through [completeHandoffSwap] (stable proxy / MediaSession resync / old
     * player release). Returns false without disturbing the active player when the helper cannot
     * be prepared or aligned, so callers can safely fall back to an in-place replace.
     */
    private suspend fun trySeamlessSourceSwap(
        current: ExoPlayer,
        index: Int,
        replacement: MediaItem,
        startPos: Long,
        reasonLabel: String,
        fastTier: Boolean = false,
    ): Boolean {
        if (playerInstance !== current || isRebuildingPlayback) return false
        val app = application as AuraApplication
        val userVolume = (transportInstance?.volume ?: runCatching { current.volume }.getOrDefault(1f))
            .coerceIn(0f, 1f)
        val items = (0 until current.mediaItemCount).map { current.getMediaItemAt(it) }.toMutableList()
        if (index !in items.indices) return false
        items[index] = replacement
        val config = app.auraMix.state.value
        val helperCtl = AuraMixGainController()
        // Silent pre-roll must not drive visualizer / AuraSing / smart-style state.
        helperCtl.sideChannelsEnabled = false
        helperCtl.setLoudness(config.loudnessMatch, config.targetLufs)
        // v103 预取让路：换源预备期间暂停下一首预取，把带宽让给 helper；结束后恢复。
        runCatching { preloadJob?.cancel() }
        val prepareTimeoutMs =
            if (fastTier) SOURCE_SWAP_PREPARE_TIMEOUT_FAST_MS else SOURCE_SWAP_PREPARE_TIMEOUT_MS
        val playTimeoutMs = if (fastTier) SOURCE_SWAP_PLAY_TIMEOUT_FAST_MS else SOURCE_SWAP_PLAY_TIMEOUT_MS
        AuraMixDiag.log(
            "source swap helper create: index=$index pos=${startPos}ms items=${items.size} " +
                "reason=$reasonLabel tier=${if (fastTier) "fast" else "normal"} prepareTimeout=${prepareTimeoutMs}ms",
        )
        val helper = createHandoffHelperPlayer(items, index, startPos, helperCtl, autoPlay = false)
        if (helper == null) {
            AuraMixDiag.log("source swap helper create failed → in-place fallback")
            return false
        }
        var swapped = false
        try {
            if (!waitForSourceSwapReady(helper, prepareTimeoutMs)) {
                AuraMixDiag.log(
                    "source swap helper not ready state=${helper.playbackState} " +
                        "err=${helper.playerError?.errorCodeName} → in-place fallback",
                )
                return false
            }
            helper.volume = 0f
            var comp = SOURCE_SWAP_START_COMP_MS
            var aligned = false
            var lastErr = 0L
            for (attempt in 1..SOURCE_SWAP_ALIGN_MAX_SEEKS) {
                if (playerInstance !== current ||
                    (!current.playWhenReady && transportInstance?.isPlayRequested != true)
                ) {
                    AuraMixDiag.log("source swap helper aborted: user paused or player changed")
                    return false
                }
                val live = current.currentPosition.coerceAtLeast(0L)
                val target = (live + comp).coerceAtLeast(0L)
                helper.seekTo(index, target)
                if (!helper.playWhenReady) helper.playWhenReady = true
                delay(35)
                if (!waitForSourceSwapPlaying(helper, playTimeoutMs)) {
                    AuraMixDiag.log(
                        "source swap helper playing timeout attempt=$attempt state=${helper.playbackState} " +
                            "err=${helper.playerError?.errorCodeName}",
                    )
                    break
                }
                val livePos = current.currentPosition.coerceAtLeast(0L)
                val helperPos = helper.currentPosition.coerceAtLeast(0L)
                val err = helperPos - livePos
                lastErr = err
                AuraMixDiag.log(
                    "source swap helper align #$attempt: live=${livePos}ms helper=${helperPos}ms " +
                        "err=${err}ms target=${target}ms comp=${comp}ms",
                )
                if (abs(err) <= SOURCE_SWAP_ALIGN_TOLERANCE_MS) {
                    aligned = true
                    break
                }
                comp = (comp - err).coerceIn(0L, SOURCE_SWAP_COMP_MAX_MS)
            }
            if (!aligned && abs(lastErr) <= SOURCE_SWAP_ALIGN_ACCEPT_ERR_MS) {
                aligned = true
                AuraMixDiag.log(
                    "source swap helper accept after $SOURCE_SWAP_ALIGN_MAX_SEEKS seeks err=${lastErr}ms " +
                        "(<= $SOURCE_SWAP_ALIGN_ACCEPT_ERR_MS ms)",
                )
            }
            if (!aligned) {
                AuraMixDiag.log("source swap helper align failed err=${lastErr}ms → in-place fallback")
                return false
            }
            if (playerInstance !== current ||
                (!current.playWhenReady && transportInstance?.isPlayRequested != true)
            ) return false
            // Keep helper control gain at 1; only ramp the ExoPlayer user volume over ~140 ms.
            val rampStart = android.os.SystemClock.elapsedRealtime()
            while (true) {
                val frac = ((android.os.SystemClock.elapsedRealtime() - rampStart).toFloat() / SOURCE_SWAP_XFADE_MS)
                    .coerceIn(0f, 1f)
                val eased = frac * frac * (3f - 2f * frac)
                runCatching { current.volume = userVolume * (1f - eased) }
                runCatching { helper.volume = userVolume * eased }
                if (frac >= 1f) break
                delay(16)
            }
            runCatching { current.volume = 0f }
            runCatching { helper.volume = userVolume }
            val promoted = completeHandoffSwap(helper, current, helperCtl, "source-swap")
            if (promoted) {
                swapped = true
                AuraMixDiag.log(
                    "source swap helper promoted at pos=${helper.currentPosition}ms " +
                        "host=${replacement.localConfiguration?.uri?.host}",
                )
            } else {
                AuraMixDiag.log("source swap promote rejected → in-place fallback")
            }
            return promoted
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AuraMixDiag.log(
                "source swap helper failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)}",
            )
            return false
        } finally {
            if (!swapped) {
                runCatching { helper.volume = 0f }
                runCatching { helper.playWhenReady = false }
                runCatching { helper.release() }
                helperUsbSink = null
                btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
                runCatching { current.volume = userVolume }
                // v103 预取让路结束：helper 没换成，恢复下一首预取。
                playerInstance?.let { runCatching { scheduleNextTrackPreload(it) } }
            }
        }
    }

    /**
     * v86: promotes the already-audible helper player to be the active player. The old player is
     * gated to silence by the audio thread and its volume is zeroed before any state changes, so
     * closing its mix manager cannot leak audio. The stable proxy keeps MediaSession/UI wrappers
     * intact; the helper already plays track B at the exact crossfaded position — no seek, no
     * flush, no rebuffer gap.
     */
    /**
     * 用当前生效（已代理切换）的播放器重建 MediaSession 缓存的 PlayerInfo，并推给所有已连接的
     * MediaController（界面、通知栏、蓝牙/系统媒体面板）。
     * 原因：MediaSession 只按单个回调增量维护 playbackState / isPlaying / playWhenReady / tracks /
     * metadata 等字段；双播放器交接或重建直接切代理目标时，新播放器“切换前就已处于”的状态不会再
     * 触发回调，导致界面进度冻结、播放键状态错乱。
     */
    private fun resyncMediaSessionPlayer(reason: String) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { resyncMediaSessionPlayer(reason) }
            return
        }
        val s = session ?: return
        val lyric = bluetoothLyricPlayer ?: return
        // v105: setPlayer 只重建服务端 PlayerInfo，不会让已连接的 MediaController 收到新的
        // PlayerInfo；旧新包装器又共享同一个 Swappable 代理，元数据/时长 diff 恒等，系统媒体
        // 会话收不到 onMediaItemTransition / onMediaMetadataChanged，通知栏便停在上一首或旧时长。
        // 因此 setPlayer 之后必须经稳定包装层补发当前曲目、时间线、元数据与播放态。
        val transitionReason = if (reason == "handoff") {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        } else {
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
        }
        runCatching {
            s.setPlayer(androidx.media3.common.ForwardingPlayer(lyric))
            lyric.announceCurrentState(transitionReason)
        }.onSuccess {
            val p = playerInstance
            PlaybackDiag.log(
                "PLAYER",
                "session resynced($reason) index=${p?.currentMediaItemIndex} " +
                    "key=${trackKey(p?.currentMediaItem)} dur=${p?.duration} " +
                    "pos=${p?.currentPosition} playing=${p?.isPlaying}",
            )
        }.onFailure {
            android.util.Log.w("PlaybackService", "session resync failed", it)
            PlaybackDiag.log(
                "PLAYER",
                "session resync failed($reason): ${it.javaClass.simpleName}: ${it.message.orEmpty().take(80)}",
            )
        }
    }

    private fun completeHandoffSwap(
        newPlayer: ExoPlayer,
        oldPlayer: ExoPlayer,
        gain: AuraMixGainController,
        reason: String = "handoff",
    ): Boolean {
        if (playerInstance !== oldPlayer) return false
        val slot = swappablePlayer ?: return false
        if (isRebuildingPlayback) return false
        val app = application as AuraApplication
        val tx = transportInstance
        val previousVolume = runCatching { oldPlayer.volume }.getOrDefault(1f)
        val userVolume = (tx?.volume ?: previousVolume).coerceIn(0f, 1f)
        isRebuildingPlayback = true
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            runCatching { oldPlayer.volume = 0f }
            // Point of no return: swap the proxy target. If this somehow fails, restore the old
            // player's volume and let the mix manager fall back to the legacy path.
            try {
                slot.swap(newPlayer)
            } catch (e: Exception) {
                runCatching { oldPlayer.volume = previousVolume }
                android.util.Log.w("PlaybackService", "handoff proxy swap failed", e)
                PlaybackDiag.log(
                    "PLAYER",
                    "completeHandoffSwap proxy swap failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)}",
                )
                return false
            }
            playerInstance = newPlayer
            activeMixGain = gain
            gain.sideChannelsEnabled = true
            helperUsbSink?.let { usbAudioSink = it }
            helperUsbSink = null
            runCatching { newPlayer.volume = userVolume }
            runCatching { tx?.setVolume(userVolume) }
            // 音频焦点与拔耳机自动暂停属于“真正出声的那个播放器”。helper 创建时未申请焦点，
            // 这里先让旧播放器放弃焦点、新播放器接管，再释放旧播放器，避免切完后失去焦点/耳机监听。
            val inheritedAttrs = runCatching { oldPlayer.audioAttributes }.getOrNull()
            runCatching { if (inheritedAttrs != null) oldPlayer.setAudioAttributes(inheritedAttrs, false) }
            runCatching {
                val focusPlan = btm.m.auraplayer.playback.audioFocusPlan(
                    alwaysPlay = app.effects.state.value.alwaysPlay,
                    helper = false,
                )
                newPlayer.setAudioAttributes(
                    inheritedAttrs ?: newPlayer.audioAttributes,
                    focusPlan.requestFocus,
                )
                if (focusPlan.handleBecomingNoisy) newPlayer.setHandleAudioBecomingNoisy(true)
                PlaybackDiag.log(
                    "AUDIO",
                    "handoff " + btm.m.auraplayer.playback.audioOutputAudit(this@PlaybackService, focusPlan, helper = false),
                )
            }.onFailure {
                PlaybackDiag.log(
                    "PLAYER",
                    "handoff audio focus transfer failed: ${it.javaClass.simpleName}: ${it.message.orEmpty().take(80)}",
                )
            }
            attachPlaybackAnalytics(newPlayer, app)
            val oldMix = auraMix
            val inheritedFeatures = runCatching { oldMix?.snapshotFeatures() }.getOrNull()
            auraMix = null
            runCatching { oldMix?.close() }
            runCatching { oldPlayer.playWhenReady = false }
            runCatching {
                auraMix = AuraMixManager(
                    this, newPlayer, preloadSourceFactory, app.auraMix, serviceScope, handoffHost, gain,
                    initialFeatures = inheritedFeatures,
                )
            }.onFailure {
                android.util.Log.w("PlaybackService", "handoff mix manager create failed", it)
                PlaybackDiag.log(
                    "PLAYER",
                    "handoff mix manager create failed: ${it.javaClass.simpleName}: ${it.message.orEmpty().take(80)}",
                )
            }
            // 让 MediaSession 以新播放器为源重建完整 PlayerInfo（播放态/进度/曲目/音轨等）并推给
            // 界面与系统媒体控件。之前靠切换 repeatMode 只刷新了时间线/位置，播放状态仍是旧缓存。
            resyncMediaSessionPlayer(reason)
            runCatching { notifyEffectsTrackChanged(newPlayer.currentMediaItem) }
            runCatching { notifyAuraSingTrack(app, newPlayer) }
            runCatching { neteaseScrobble?.onAutoTransition(newPlayer) }
            runCatching { listeningProfile?.onAutoTransition(newPlayer) }
            runCatching { scheduleNextTrackPreload(newPlayer) }
            playbackWakeups.tryEmit(Unit)
            runCatching { saveState(newPlayer) }
            PlaybackDiag.log(
                "PLAYER",
                "$reason swap done in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms " +
                    "index=${newPlayer.currentMediaItemIndex} pos=${newPlayer.currentPosition} " +
                    "items=${newPlayer.mediaItemCount}",
            )
            // Release the old player on the next main-loop turn (independent of serviceScope so it
            // still runs if the service is destroyed right after the swap).
            mainHandler.post {
                runCatching { oldPlayer.release() }
                btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
                PlaybackDiag.log("PLAYER", "handoff old player released")
            }
            return true
        } finally {
            isRebuildingPlayback = false
        }
    }

    private fun rebuildPlaybackPipeline(safeAudio: Boolean = false) {
        if (isRebuildingPlayback) return
        val old = playerInstance ?: return
        val slot = swappablePlayer ?: return
        val factory = playbackMediaSourceFactory ?: return
        val app = application as AuraApplication
        val items = (0 until old.mediaItemCount).map { old.getMediaItemAt(it) }
        val index = old.currentMediaItemIndex
        val position = old.currentPosition.coerceAtLeast(0L)
        val playWhenReady = transportInstance?.isPlayRequested ?: old.playWhenReady
        val wasPrepared = old.playbackState != Player.STATE_IDLE
        val params = old.playbackParameters
        val repeat = old.repeatMode
        val shuffle = old.shuffleModeEnabled
        val attrs = old.audioAttributes
        val volume = transportInstance?.volume ?: old.volume
        isRebuildingPlayback = true
        PlaybackDiag.log("PLAYER", "rebuildPlaybackPipeline safe=$safeAudio prevSink=${PlaybackDiag.sinkSummary()}")
        serviceScope.launch {
            try {
                val newPlayer = createExoPlayer(app, factory, safeAudio)
                if (items.isNotEmpty()) {
                    newPlayer.setMediaItems(items, index.coerceIn(items.indices), position)
                }
                newPlayer.repeatMode = repeat
                newPlayer.shuffleModeEnabled = shuffle
                newPlayer.setPlaybackParameters(params)
                newPlayer.setAudioAttributes(attrs, !app.effects.state.value.alwaysPlay)
                attachPlaybackAnalytics(newPlayer, app)
                auraMix?.close()
                auraMix = null
                slot.swap(newPlayer)
                playerInstance = newPlayer
                if (items.isNotEmpty() && wasPrepared) {
                    newPlayer.prepare()
                    newPlayer.playWhenReady = playWhenReady
                }
                runCatching { transportInstance?.setVolume(volume) }
                activeMixGain = app.auraMix.gain
                auraMix = AuraMixManager(this@PlaybackService, newPlayer, preloadSourceFactory, app.auraMix, serviceScope, handoffHost, activeMixGain)
                runCatching { old.release() }
                // old 释放时 flush() 加的静态待释放计数，onReleased 会随播放线程退出而丢失，这里立刻复位。
                btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
                notifyEffectsTrackChanged(newPlayer.currentMediaItem)
                notifyAuraSingTrack(app, newPlayer)
                resyncMediaSessionPlayer("rebuild")
                saveState(newPlayer)
                PlaybackDiag.log("PLAYER", "rebuildPlaybackPipeline done safe=$safeAudio")
            } catch (e: Exception) {
                android.util.Log.w("PlaybackService", "Playback pipeline rebuild failed", e)
                PlaybackDiag.log("PLAYER", "rebuildPlaybackPipeline failed: $e")
            } finally {
                isRebuildingPlayback = false
            }
        }
    }

    private fun smartTriedHosts(item: MediaItem): Set<String> =
        item.mediaMetadata.extras?.getString("smartSwitchTried").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun clearKugouNoUrlCacheFor(item: MediaItem) {
        val uri = item.localConfiguration?.uri ?: return
        if (uri.scheme != "aura" || uri.host != "kugou") return
        val hash = uri.lastPathSegment ?: return
        kugouNoUrlUntil.keys.removeAll { it.startsWith("$hash|") }
    }

    private fun normalizeSmartText(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{Punct}，。、·（）()【】\\[\\]《》\"'’‘“”~～!?！？-]"), "")

    private fun smartMatchScore(originalTitle: String, originalArtist: String, originalDurationMs: Long, candidate: Song): Int {
        val ot = normalizeSmartText(originalTitle)
        val ct = normalizeSmartText(candidate.title)
        if (ot.isBlank() || ct.isBlank()) return Int.MIN_VALUE
        var score = 0
        when {
            ot == ct -> score += 100
            ct.contains(ot) || ot.contains(ct) -> score += 65
            else -> return Int.MIN_VALUE
        }
        val normOrigArtist = normalizeSmartText(originalArtist)
        val normCandArtist = normalizeSmartText(candidate.artist)
        if (normOrigArtist.isNotBlank()) {
            val artistTokens = originalArtist.lowercase(Locale.ROOT)
                .split('/', '&', ',', '、', ' ', '·').map { it.trim() }.filter { it.length >= 2 }
            when {
                normOrigArtist == normCandArtist -> score += 55
                tokensMatch(artistTokens, normCandArtist) -> score += 35
                else -> score -= 25
            }
        }
        if (originalDurationMs > 0L && candidate.duration > 0L) {
            val diff = abs(originalDurationMs - candidate.duration)
            score += when {
                diff <= 2_500L -> 30
                diff <= 8_000L -> 18
                diff <= 15_000L -> 8
                diff > 25_000L -> -25
                else -> 0
            }
        }
        if (candidate.uri.isNotBlank()) score += 5
        return score
    }

    private fun tokensMatch(tokens: List<String>, normalizedCandidateArtist: String): Boolean =
        tokens.any { normalizeSmartText(it).let { token -> token.length >= 2 && token in normalizedCandidateArtist } }

    private suspend fun searchSmartCandidates(app: AuraApplication, host: String, query: String): List<Song> =
        when (host) {
            "netease" -> app.api.search(query)
            "qqmusic" -> app.qq.search(query, 0, 10).items
            "kugou" -> app.kugou.searchSongs(query, 1, 10).map { it.toSong() }
            else -> emptyList()
        }

    private fun buildSmartReplacement(original: MediaItem, targetHost: String, song: Song, triedHosts: Set<String>): MediaItem? {
        val baseUri = Uri.parse(song.uri)
        if (baseUri.scheme != "aura" || baseUri.host != targetHost) return null
        val prefs = PlaybackPreferences(this)
        val quality = when (targetHost) {
            "qqmusic" -> prefs.defaultQualityFor(isQq = true).level
            "kugou" -> prefs.defaultQualityForProvider(PROVIDER_KUGOU).level
            else -> prefs.defaultQualityFor(isQq = false).level
        }
        val newUri = baseUri.buildUpon().appendQueryParameter("quality", quality).build()
        val originalMeta = original.mediaMetadata
        // 换源后的元数据必须以新音源候选为准：artists / artistId / albumId / albumRemoteId 全部换成新音源的，
        // 否则「更多 → 艺术家 / 专辑」会拿旧音源的 id 去新音源请求（对唱/合唱歌曲多位歌手时直接跳错或跳不动），
        // 歌曲信息展示也可能残留旧音源的歌手拼写。
        val extras = android.os.Bundle().apply {
            originalMeta.extras?.getLong("sourceId")?.takeIf { it > 0L }?.let { putLong("sourceId", it) }
            putLong("albumId", song.albumId)
            putLong("artistId", song.artistId)
            // 始终写入（空串也写），清掉旧音源的歌手列表。
            putString("artists", encodeSongArtists(song.artists))
            putString("artwork", song.artwork.ifBlank { originalMeta.artworkUri?.toString().orEmpty() })
            if (song.albumRemoteId.isNotEmpty()) putString("albumRemoteId", song.albumRemoteId)
            if (targetHost == "kugou") {
                runCatching { Uri.parse(song.uri).getQueryParameter("albumAudioId") }
                    .getOrNull()?.takeIf { it.isNotBlank() }?.let { putString("kugouAlbumAudioId", it) }
            }
            putString("smartSwitchTried", (triedHosts + targetHost).joinToString(","))
        }
        val metadataBuilder = originalMeta.buildUpon()
            .setTitle(song.title.takeIf { it.isNotBlank() } ?: originalMeta.title)
            .setArtist(song.artist.takeIf { it.isNotBlank() } ?: originalMeta.artist)
            .setAlbumTitle(song.album.takeIf { it.isNotBlank() } ?: originalMeta.albumTitle)
            .setArtworkUri(song.artwork.takeIf { it.isNotBlank() }?.let(Uri::parse) ?: originalMeta.artworkUri)
            .setExtras(extras)
        val mergedDuration = song.duration.takeIf { it > 0L } ?: originalMeta.durationMs
        if (mergedDuration != null && mergedDuration > 0L) metadataBuilder.setDurationMs(mergedDuration)
        return original.buildUpon()
            .setMediaId(song.key)
            .setUri(newUri)
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    private data class SmartCandidate(val score: Int, val host: String, val song: Song)

    /**
     * 找到“真的能播”的替代音源：并行搜索各音源 → 按匹配分排序取前几个候选 → 并行探测每个候选
     * 能否正常解析并读出音频（排除 VIP 不可播、仅试听片段）→ 返回按分数最优且验证通过的那一个。
     */
    private suspend fun findSmartReplacement(app: AuraApplication, original: MediaItem): MediaItem? {
        if (!smartSwitchCircuit.allow()) {
            PlaybackDiag.log("SMART", "circuit open, skip smart switch for ${smartSwitchCircuit.remainingBlockedMs()}ms")
            return null
        }
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val replacement = kotlinx.coroutines.withTimeoutOrNull(SMART_TOTAL_TIMEOUT_MS) {
            findSmartReplacementInternal(app, original)
        }
        if (replacement != null) {
            smartSwitchCircuit.recordSuccess()
        } else {
            smartSwitchCircuit.recordFailure()
            if (android.os.SystemClock.elapsedRealtime() - startedAt >= SMART_TOTAL_TIMEOUT_MS) {
                PlaybackDiag.log("SMART", "total budget ${SMART_TOTAL_TIMEOUT_MS}ms exhausted")
            }
        }
        return replacement
    }

    private suspend fun findSmartReplacementInternal(app: AuraApplication, original: MediaItem): MediaItem? = coroutineScope {
        val md = original.mediaMetadata
        val title = md.title?.toString().orEmpty()
        val artist = md.artist?.toString().orEmpty()
        val currentHost = original.localConfiguration?.uri?.host.orEmpty()
        if (title.isBlank() || currentHost !in SMART_HOSTS) return@coroutineScope null
        val tried = smartTriedHosts(original) + currentHost
        val targets = SMART_HOSTS.filter { it !in tried }
        if (targets.isEmpty()) return@coroutineScope null
        val primaryArtist = artist.substringBefore("/").substringBefore("、").trim()
        val query = listOf(title, primaryArtist).filter { it.isNotBlank() }.joinToString(" ")
        val startedAt = android.os.SystemClock.elapsedRealtime()
        // 各音源并行搜索：谁先返回先收谁；拿到第一份结果后最多再等 SMART_SEARCH_SOFT_WAIT_MS，
        // 不再为了等一个卡住的慢音源把整次换源拖满 1.5s。
        suspend fun searchAll(q: String): List<SmartCandidate> {
            val searchResults = coroutineScope {
                val ch = kotlinx.coroutines.channels.Channel<Pair<String, List<Song>>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                val jobs = targets.map { host ->
                    launch {
                        val songs = withTimeoutOrNull(SMART_SEARCH_TIMEOUT_MS) {
                            runCatching { searchSmartCandidates(app, host, q) }.getOrNull()
                        } ?: emptyList()
                        ch.trySend(host to songs)
                    }
                }
                val out = mutableListOf<Pair<String, List<Song>>>()
                var firstResultAt = 0L
                while (out.size < targets.size) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val remaining = if (firstResultAt == 0L) {
                        SMART_SEARCH_TIMEOUT_MS
                    } else {
                        (firstResultAt + SMART_SEARCH_SOFT_WAIT_MS - now).coerceAtLeast(0L)
                    }
                    val item = withTimeoutOrNull(remaining) { ch.receive() } ?: break
                    out.add(item)
                    if (firstResultAt == 0L) firstResultAt = android.os.SystemClock.elapsedRealtime()
                }
                jobs.forEach { it.cancel() }
                out
            }
            val list = mutableListOf<SmartCandidate>()
            for ((host, songs) in searchResults) {
                for (candidate in songs) {
                    val score = smartMatchScore(title, artist, md.durationMs ?: 0L, candidate)
                    if (score >= SMART_MIN_MATCH_SCORE) list.add(SmartCandidate(score, host, candidate))
                }
            }
            return list
        }
        var ranked = searchAll(query)
        if (ranked.isEmpty() && query != title && title.isNotBlank() &&
            // 第一轮很快就搜完（不是整体超时）才做歌名兜底重搜：给换源总耗时封顶，不为冷门歌白等两轮超时。
            android.os.SystemClock.elapsedRealtime() - startedAt < SMART_SEARCH_TITLE_RETRY_MAX_ELAPSED_MS
        ) {
            // 兜底再搜一次纯歌名：对唱/合唱曲目在各家音源的歌手拼写常不一致（feat./别名/多歌手顺序），
            // 带歌手名搜不到时用歌名再找一轮，能换源就不让歌单跳过。
            PlaybackDiag.log("SMART", "no candidates for '$query' → retry with title only '$title'")
            ranked = searchAll(title)
        }
        if (ranked.isEmpty()) return@coroutineScope null
        // v88: 换源优先级以酷狗为先：先按 SMART_HOSTS 顺序取每个音源的最高分候选
        // （酷狗最优候选恒为第 0 位），名额没用完再按同样顺序补各音源的次优候选。
        // 候选内部仍按匹配分从高到低；低于匹配门槛的候选在此前已被过滤。
        val deduped = ranked.distinctBy { "${it.host}:${it.song.uri}" }
        val byHost = SMART_HOSTS.map { host ->
            deduped.filter { it.host == host }.sortedByDescending { it.score }
        }
        val top = buildList {
            for (list in byHost) if (list.isNotEmpty()) add(list[0])
            var pick = 1
            while (size < SMART_VERIFY_MAX_CANDIDATES && byHost.any { pick < it.size }) {
                for (list in byHost) {
                    if (size >= SMART_VERIFY_MAX_CANDIDATES) break
                    if (pick < list.size) add(list[pick])
                }
                pick++
            }
        }.take(SMART_VERIFY_MAX_CANDIDATES)
        PlaybackDiag.log(
            "SMART",
            "ranked top=[${top.joinToString { "${it.host}:${it.score}" }}] priority=${SMART_HOSTS.joinToString(">")}",
        )
        // 先验证候选真的能播（解析 + 读首块 + 试听判定）再切，避免切过去又失败/试听再折腾一轮，换源一次到位。
        // 验证并行走：谁先验证通过谁顶上（高顺位候选再多等一小段宽限），换源耗时约等于最快一次探测（几百毫秒）。
        val probeScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        val probeChannel = kotlinx.coroutines.channels.Channel<Pair<Int, ItemPlayability>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val probeItems = HashMap<Int, MediaItem>()
        top.forEachIndexed { rank, candidate ->
            val item = buildSmartReplacement(original, candidate.host, candidate.song, tried) ?: return@forEachIndexed
            probeItems[rank] = item
            probeScope.launch { probeChannel.trySend(rank to probeItemPlayability(item)) }
        }
        var bestRank: Int? = null
        var pending = probeItems.size
        val deadline = android.os.SystemClock.elapsedRealtime() + SMART_VERIFY_TIMEOUT_MS
        try {
            while (pending > 0) {
                val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                val wait = if (bestRank == null) remaining else minOf(remaining, SMART_VERIFY_GRACE_MS)
                val result = withTimeoutOrNull(wait) { probeChannel.receive() } ?: break
                pending--
                val (rank, playability) = result
                if (playability == ItemPlayability.PLAYABLE && (bestRank == null || rank < bestRank!!)) {
                    bestRank = rank
                    if (rank == 0) break
                }
            }
        } finally {
            probeChannel.close()
            probeScope.cancel()
        }
        val picked = bestRank?.let { probeItems[it] }
        if (picked != null) {
            PlaybackDiag.log(
                "SMART",
                "verified replacement host=${picked.localConfiguration?.uri?.host} rank=$bestRank in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms",
            )
        }
        picked
    }

    private fun handleFinalPlaybackFailure(
        player: Player,
        item: MediaItem?,
        title: String,
        error: PlaybackException,
        shouldResume: Boolean,
    ) {
        if (item != null && isCorruptingPlaybackError(error)) invalidateFailedCache(item)
        consecutiveFailures++
        val canSkip = playbackPreferences.autoSkipOnError &&
            player.mediaItemCount > 1 &&
            consecutiveFailures < MAX_CONSECUTIVE_FAILURES
        if (canSkip) {
            // 关掉「跳过时提示」后队列照常往后走，只是不再弹这条 Toast；硬失败提示仍然保留。
            if (playbackPreferences.autoSkipToast) {
                PlaybackFailureNotifier.emit(
                    PlaybackFailureEvent(
                        tr("playback_skipped", "《%s》无法播放，已自动跳过").format(title),
                        fatal = false,
                    ),
                )
            }
            autoAdvanceInProgress = true
            try {
                player.seekToNextMediaItem()
                player.prepare()
            } finally {
                autoAdvanceInProgress = false
            }
            if (shouldResume) transportInstance?.play() ?: player.play()
        } else {
            player.pause()
            PlaybackFailureNotifier.emit(
                PlaybackFailureEvent(
                    tr("playback_error_detail", "《%s》播放失败：%s")
                        .format(title, playbackErrorReason(error)),
                    fatal = true,
                ),
            )
        }
    }

/**
     * 智能换源：并行搜索其他音源 → 并行探测候选是否真的可播（解析直链 + 读首块 + 试听判定）→
     * 切到第一个“验证可播”的候选（保持队列位置与原进度）。找不到可播候选时触发 [onNoReplacement]。
     *
     * v90: 当前音源替换不再强制回到 0:00。优先用静音 helper 播放器预缓冲新音源、对齐到当前进度后
     * 短交叉淡变并把稳定代理切到 helper（和下一首零空洞交接同一套机制），旧播放器随后静默释放；
     * 只有 helper 不可用/超时/对齐失败时才回落到原位 replaceMediaItem，并且严格保持原播放位置。
     */
    private fun requestSmartSwitch(
        item: MediaItem,
        title: String,
        key: String,
        fallbackPosition: Long,
        reasonLabel: String,
        onNoReplacement: () -> Unit,
    ) {
        if (sourceSwitchInProgress) {
            // v90: helper pre-buffer keeps sourceSwitchInProgress true for up to ~2s. Ignore a
            // duplicate request (e.g. trial watchdog) instead of firing onNoReplacement → skip.
            PlaybackDiag.log("SMART", "ignore switch request($reasonLabel): source switch active key=$key")
            return
        }
        if (smartSwitchJob?.isActive == true && smartSwitchTargetKey == key) return
        smartSwitchJob?.cancel()
        smartSwitchTargetKey = key
        smartSwitchJob = serviceScope.launch {
            val app = application as AuraApplication
            // v103 混音保护区：过渡已进窗口（淡化/桥段/交接渲染中）时旧歌正在自然结束，
            // 换源毫无意义且会打断过渡 → 直接让路，不触发 onNoReplacement（下一首有自己的源）。
            if ((auraMix?.mixPhase() ?: "idle") == "window") {
                PlaybackDiag.log(
                    "SMART",
                    "skip switch($reasonLabel) key=$key: mix transition in window (mix yields source swap none)",
                )
                return@launch
            }
            // v103 中段预备的候选优先：巡检已验证可播的 replacement 直接用，零搜索延迟。
            val preparedNow = android.os.SystemClock.elapsedRealtime()
            val prepared = smartPreparedReplacement?.takeIf {
                smartPreparedForKey == key && preparedNow - smartPreparedAtMs < SMART_PREPARED_TTL_MS
            }
            smartPreparedReplacement = null
            smartPreparedForKey = null
            val replacement = prepared ?: findSmartReplacement(app, item)
            val current = playerInstance ?: return@launch
            if (trackKey(current.currentMediaItem) != key) return@launch
            if (replacement != null) {
                val idx = current.currentMediaItemIndex
                if (idx != C.INDEX_UNSET) {
                    // 结果返回后重新读取播放意图；用户期间暂停时只换源不自动开播。
                    val shouldPlayNow = current.playWhenReady || transportInstance?.isPlayRequested == true
                    val livePos = runCatching { current.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
                    // 当前进度优先；只有错误恢复且当前位置已归零时才用报错瞬间记录的位置。
                    val pos = if (livePos > 0L || current.playbackState == Player.STATE_READY) {
                        livePos
                    } else {
                        runCatching { fallbackPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                    }
                    sourceSwitchInProgress = true
                    var seamless = false
                    val mixBefore = auraMix
                    val exo = current as? ExoPlayer
                    // v103: helper 线路不再被混音的 armed 状态阻塞——换源优先，armed 淡出由
                    // onSourceSwapPending 瞬时拆掉（gain 直接复位，无爆音），换完按剩余时间重排混音。
                    // 只有旧源还在健康出声时用正常档超时；旧源已停滞/无声时用 FAST 档尽快放弃 helper 回落。
                    val aheadMs = runCatching { current.bufferedPosition - current.currentPosition }
                        .getOrDefault(Long.MAX_VALUE)
                    val oldHealthy = current.isPlaying && aheadMs >= SMART_OLD_HEALTHY_BUFFER_AHEAD_MS
                    val canSeamless = shouldPlayNow && exo != null &&
                        current.playbackState == Player.STATE_READY && current.isPlaying &&
                        !isRebuildingPlayback && !safeAudioMode &&
                        !app.effects.usbExclusiveEnabled
                    try {
                        if (canSeamless) {
                            // v91: old player keeps playing untouched; freeze AuraMix so it neither
                            // arms a fade nor launches head predecode while the helper prebuffers.
                            mixBefore?.onSourceSwapPending()
                            seamless = trySeamlessSourceSwap(
                                exo, idx, replacement, pos, reasonLabel,
                                fastTier = !oldHealthy,
                            )
                        }
                        if (!seamless) {
                            // Fallback: resume (or rebuild) the original manager before mutating the
                            // live player in place, so v88 replan/re-glue still applies.
                            if (canSeamless && auraMix === mixBefore) mixBefore?.onSourceSwapAborted()
                            auraMix?.onCurrentSourceReplaced(replacement)
                            val inPlaceStart = android.os.SystemClock.elapsedRealtime()
                            PlaybackDiag.log(
                                "SMART",
                                "in-place switch($reasonLabel) key=$key pos=$pos " +
                                    "host=${replacement.localConfiguration?.uri?.host}",
                            )
                            current.replaceMediaItem(idx, replacement)
                            current.seekTo(idx, pos)
                            val stillPlaying = current.playWhenReady || transportInstance?.isPlayRequested == true
                            if (stillPlaying) {
                                current.prepare()
                                transportInstance?.play() ?: current.play()
                            }
                            PlaybackDiag.log(
                                "SMART",
                                "in-place switch issued in ${android.os.SystemClock.elapsedRealtime() - inPlaceStart}ms " +
                                    "(audio gap until READY; fastTier=${!oldHealthy})",
                            )
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        if (canSeamless && auraMix === mixBefore) mixBefore?.onSourceSwapAborted()
                        throw e
                    } catch (e: Exception) {
                        if (canSeamless && auraMix === mixBefore) mixBefore?.onSourceSwapAborted()
                        PlaybackDiag.log(
                            "SMART",
                            "switch($reasonLabel) crashed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(100)}",
                        )
                        throw e
                    } finally {
                        if (!seamless && canSeamless && auraMix === mixBefore) {
                            mixBefore?.onSourceSwapAborted()
                        }
                        // 本首已经换过源：中段巡检不再对同一首重复触发。
                        proactiveSwapDoneForKey = key
                        sourceSwitchInProgress = false
                    }
                    retryCountForItem = 0
                    retryItemKey = null
                    qualityDowngradesForItem = 0
                    qualityItemKey = null
                    consecutiveFailures = 0
                    smartNoCandidateUntil.remove(queueItemKey(item))
                    trialGuardKey = null
                    PlaybackDiag.log(
                        "SMART",
                        "switched($reasonLabel) mode=${if (seamless) "helper" else "in-place"} " +
                            "key=$key → host=${replacement.localConfiguration?.uri?.host} pos=$pos",
                    )
                    // 换源成功保持静默：不弹 Toast，用户无感听到正确音源即可。
                    return@launch
                }
            }
            putSmartNoCandidateUntil(
                queueItemKey(item),
                android.os.SystemClock.elapsedRealtime() + SMART_NO_CANDIDATE_COOLDOWN_MS,
            )
            PlaybackDiag.log("SMART", "no verified replacement($reasonLabel) key=$key")
            onNoReplacement()
        }
    }

    /**
     * v103 中段健康巡检：智能换源的“准备与判断”提前到歌曲中段，与尾段的混音过渡在时间轴上错开。
     * 触发条件（全部满足才动）：
     *  - 开启智能换源、正在播放、非本地曲目/安全模式/USB 独占；
     *  - 剩余 > 45s（换完还有时间做完整混音：head 预解码 32s + 换源 3s + 余量）；
     *  - 本首还没主动换过源、没有进行中的换源/预检、无候选冷却未生效；
     *  - 命中风险信号：本源已降档/重试过，或前方缓冲不足 2s（源正在变差的前兆）。
     * 动作：后台搜索并验证一个候选 → 验证通过后立即走 helper 线路换源（此时旧源还在正常出声，
     * 140ms 交叉淡化无感）；搜索失败只记冷却，不影响播放（onNoReplacement 为空操作）。
     */
    private fun maybeProactiveSmartSwitch(player: androidx.media3.common.Player) {
        if (!playbackPreferences.smartSourceSwitch) return
        if (safeAudioMode || (application as AuraApplication).effects.usbExclusiveEnabled) return
        if (sourceSwitchInProgress || smartSwitchJob?.isActive == true || smartProbeJob?.isActive == true) return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri
        if (uri?.scheme != "aura") return
        if (item.mediaId.startsWith("local:")) return
        val key = trackKey(item)
        if (key.isBlank() || proactiveSwapDoneForKey == key) return
        if (key == smartSwitchTargetKey) return
        val duration = runCatching { player.duration }.getOrDefault(androidx.media3.common.C.TIME_UNSET)
        if (duration == androidx.media3.common.C.TIME_UNSET || duration <= 0L) return
        val pos = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val remaining = duration - pos
        if (remaining < SMART_PROACTIVE_MIN_REMAINING_MS) return
        val itemKey = queueItemKey(item)
        val cooldown = smartNoCandidateUntil[itemKey] ?: 0L
        if (android.os.SystemClock.elapsedRealtime() < cooldown) return
        val aheadMs = runCatching { player.bufferedPosition - player.currentPosition }
            .getOrDefault(Long.MAX_VALUE).coerceAtLeast(0L)
        val degraded = qualityDowngradesForItem > 0 || retryCountForItem > 0
        if (!degraded && aheadMs >= SMART_BUFFER_LOW_AHEAD_MS) return
        val host = uri.host.orEmpty()
        val tried = smartTriedHosts(item)
        if (SMART_HOSTS.filter { it != host && it !in tried }.isEmpty()) return
        proactiveSwapDoneForKey = key
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
            ?: tr("unknown_song", "未知歌曲")
        PlaybackDiag.log(
            "SMART",
            "proactive probe(${
                if (degraded) "degraded" else "buffer-low ${aheadMs}ms"
            }) key=$key host=$host remaining=${remaining}ms → prepare candidate",
        )
        smartProbeJob = serviceScope.launch {
            val replacement = findSmartReplacement(application as AuraApplication, item)
            if (replacement == null) {
                putSmartNoCandidateUntil(
                    itemKey,
                    android.os.SystemClock.elapsedRealtime() + SMART_NO_CANDIDATE_COOLDOWN_MS,
                )
                PlaybackDiag.log("SMART", "proactive probe found nothing key=$key → cooldown")
                return@launch
            }
            val current = playerInstance ?: return@launch
            if (trackKey(current.currentMediaItem) != key) return@launch
            smartPreparedReplacement = replacement
            smartPreparedForKey = key
            smartPreparedAtMs = android.os.SystemClock.elapsedRealtime()
            PlaybackDiag.log(
                "SMART",
                "proactive candidate verified key=$key host=${replacement.localConfiguration?.uri?.host} → switch now",
            )
            // 候选已验证：中段直接换（主动换源失败只冷却，绝不跳歌/走错误回落链路）。
            requestSmartSwitch(
                item = item,
                title = title,
                key = key,
                fallbackPosition = 0L,
                reasonLabel = "proactive",
            ) { }
        }
    }


    /**
     * 播放失败的回落链路（智能换源没成功 / 不适用时）：
     * 1. 停滞类失败（卡 0:00 / 卡死）而智能换源无候选：更像底层播放管线异常，直接切保守音频输出重建一次；
     * 2. 网络/IO 抖动原地重试一次，HTTP 状态异常/解码异常先降档；
     * 3. 仍失败且开启“自动跳过”时清掉损坏缓存并切到下一首；
     * 4. 连续失败达到上限或队列只有一首时停下，交给界面提示。
     */
    private fun fallbackPlaybackRecovery(
        player: androidx.media3.common.Player,
        item: MediaItem?,
        title: String,
        error: PlaybackException,
        key: String,
        shouldResume: Boolean,
    ) {
        val httpStatusFailure = error.errorCodeName == "ERROR_CODE_IO_BAD_HTTP_STATUS"
        val stuckFailure = error.errorCodeName == "ERROR_CODE_TIMEOUT"
        // 取源链路已明确判定的“确定性失败”（无版权/VIP 无地址/取源超时熔断）：原地重试同一音源必然同样失败，
        // 跳过 800ms 重试直接自动跳过下一首，避免歌单里连续不可播歌曲时每首都白等好几秒。
        val deterministicSourceFailure =
            isDeterministicSourceFailure(error.cause) || isDeterministicSourceFailure(error)
        // 网络超时/断连先原档重试，避免一次抖动就永久降档；HTTP 状态异常、解码异常或
        // 同档已经重试过一次时才降档。
        val qualityFailure = httpStatusFailure || isCorruptingPlaybackError(error) || (retryCountForItem >= 1 && !stuckFailure)
        if (item != null && !isAudioTrackPlaybackError(error) && qualityFailure &&
            qualityDowngradesForItem < MAX_QUALITY_DOWNGRADES
        ) {
            val lower = lowerQualityFor(item)
            if (lower != null) {
                // 403/416/损坏包通常意味着 CDN 签名过期或缓存里是坏数据，降档前先清直链与音频缓存。
                if (isCorruptingPlaybackError(error) || httpStatusFailure || stuckFailure) invalidateFailedCache(item)
                if (downgradeCurrentItem(player, item, lower)) {
                    qualityDowngradesForItem++
                    retryCountForItem = 0
                    PlaybackFailureNotifier.emit(
                        PlaybackFailureEvent(
                            tr("playback_quality_downgraded", "《%s》播放异常，已自动降低音质重试").format(title),
                            fatal = false,
                        ),
                    )
                    if (shouldResume) transportInstance?.play()
                    return
                }
            }
        }

        if (stuckFailure && !safeAudioMode && item != null) {
            // 卡死且智能换源没找到可播替代源：同一直链反复拆管重来意义不大，先退回最保守的音频输出配置重建一次。
            safeAudioMode = true
            retryCountForItem++
            PlaybackDiag.log("RECOVER", "stuck & no verified smart replacement → rebuild safe pipeline key=$key")
            rebuildPlaybackPipeline(safeAudio = true)
            return
        }

        if (isAudioTrackPlaybackError(error) && !safeAudioMode && item != null) {
            // AudioTrack 初始化/写入失败是音频输出侧问题，与音源无关（也不能去换源/降档）：
            // 先切最保守的音频输出配置重建整条管线一次。
            safeAudioMode = true
            retryCountForItem++
            PlaybackDiag.log("RECOVER", "audio track error(${error.errorCodeName}) → rebuild safe pipeline key=$key")
            rebuildPlaybackPipeline(safeAudio = true)
            return
        }

        if (isRetryablePlaybackError(error) && retryCountForItem < MAX_ERROR_RETRIES && !deterministicSourceFailure) {
            retryCountForItem++
            if (item != null && (httpStatusFailure || stuckFailure)) {
                // 403/416 常来自缓存里过期的 Range/响应头；停滞则可能是直链/缓存片段失效，
                // 重试前先清掉该曲直链与缓存条目。
                invalidateFailedCache(item)
            }
            val retryDelayMs = 800L * (1L shl (retryCountForItem - 1).coerceIn(0, 2))
            retryJob?.cancel()
            retryJob = serviceScope.launch {
                delay(retryDelayMs)
                val current = playerInstance ?: return@launch
                if (trackKey(current.currentMediaItem) != key) return@launch
                if (current.isPlaying) return@launch
                // 读取执行当刻的播放意图：延迟期间用户若已暂停，旧任务不能再 prepare/play。
                val shouldPlayNow = current.playWhenReady || transportInstance?.isPlayRequested == true
                if (!shouldPlayNow) return@launch
                // 播放停滞/超时触发的重试：播放器停在 READY 或 BUFFERING 时 prepare() 是空操作
                // （卡住的 loader/输出没被释放），先 stop() 把管线拆掉再从头 prepare。
                if (current.playbackState == androidx.media3.common.Player.STATE_READY ||
                    current.playbackState == androidx.media3.common.Player.STATE_BUFFERING
                ) {
                    runCatching { current.stop() }
                }
                // 音频轨初始化失败重试前复位 media3 1.9.0 泄漏计数，确保这次重试真的能建出 AudioTrack。
                btm.m.auraplayer.audio.Media3SinkReleaseGuard.heal()
                current.prepare()
                transportInstance?.play() ?: current.play()
            }
            return
        }

        retryJob?.cancel()
        handleFinalPlaybackFailure(player, item, title, error, shouldResume)
    }

    /**
     * 播放失败处理（换源优先）：
     * 1. 在线音源且还有其他没试过的音源 → 立刻并行搜索并验证候选真的可播（非试听）后原位切换，
     *    不再先原地重试/降档/看门狗长等；换源没成功才回落到 [fallbackPlaybackRecovery]；
     * 2. 回落链路：停滞先切保守音频输出重建 → 降档/原地重试一次 → 自动跳过；
     * 3. 连续失败达到上限或队列只有一首时停下，交给界面提示。
     */
    private fun handlePlayerError(player: androidx.media3.common.Player, error: PlaybackException) {
        val item = player.currentMediaItem
        val key = trackKey(item)
        val title = item?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() }
            ?: tr("unknown_song", "未知歌曲")
        if (key != retryItemKey) {
            retryItemKey = key
            retryCountForItem = 0
        }
        if (key != qualityItemKey) {
            qualityItemKey = key
            qualityDowngradesForItem = 0
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFailureAtMs > FAILURE_STREAK_WINDOW_MS) consecutiveFailures = 0
        lastFailureAtMs = now
        val shouldResume = player.playWhenReady || transportInstance?.isPlayRequested == true
        // 报错恢复期间先停掉下一首预取/预检，避免重试、换源和后台探测同时抢带宽。
        cancelNextTrackPreload()

        val httpStatusFailure = error.errorCodeName == "ERROR_CODE_IO_BAD_HTTP_STATUS"
        // 播放停滞：Media3 原生卡死检测，或看门狗升级上报的 ERROR_CODE_TIMEOUT。
        val stuckFailure = error.errorCodeName == "ERROR_CODE_TIMEOUT"
        android.util.Log.w(
            "PlaybackService",
            "handlePlayerError code=${error.errorCodeName} stuck=$stuckFailure retry=$retryCountForItem key=$key",
        )
        val errSnapshot = runCatching { buildPlaybackSnapshot(player) }.getOrDefault("-")
        PlaybackDiag.log(
            "ERROR",
            "code=${error.errorCodeName} stuck=$stuckFailure retry=$retryCountForItem key=$key msg=${error.message} cause=${error.cause} $errSnapshot",
        )
        if (!stuckFailure) {
            runCatching { PlaybackDiag.dump(this, "error:${error.errorCodeName}", errSnapshot) }
        }

        val fallbackPosition = runCatching { player.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val uri = item?.localConfiguration?.uri
        val currentHost = uri?.host.orEmpty()
        val itemKey = queueItemKey(item)
        val tried = if (item != null) smartTriedHosts(item) else emptySet()
        val remainingHosts = SMART_HOSTS.filter { it != currentHost && it !in tried }
        val inCooldown = (smartNoCandidateUntil[itemKey] ?: 0L) > android.os.SystemClock.elapsedRealtime()
        if (playbackPreferences.smartSourceSwitch && item != null && uri?.scheme == "aura" &&
            !item.mediaId.startsWith("local:") && remainingHosts.isNotEmpty() && !inCooldown &&
            // 音频输出侧失败（AudioTrack 初始化/写入）换源也没用，交给回落链路重建安全音频输出。
            !isAudioTrackPlaybackError(error)
        ) {
            // 同一首已经在换源中：等它出结果，不重复发起。
            if (smartSwitchJob?.isActive == true && smartSwitchTargetKey == key) return
            // 403/损坏/停滞类失败很可能来自过期直链或坏缓存：换源前先清掉，回落重试时也不会再撞坏缓存。
            if (httpStatusFailure || stuckFailure || isCorruptingPlaybackError(error)) invalidateFailedCache(item)
            requestSmartSwitch(
                item = item,
                title = title,
                key = key,
                fallbackPosition = fallbackPosition,
                reasonLabel = error.errorCodeName,
            ) {
                val current = playerInstance ?: return@requestSmartSwitch
                if (trackKey(current.currentMediaItem) != key) return@requestSmartSwitch
                fallbackPlaybackRecovery(
                    current,
                    item,
                    title,
                    error,
                    key,
                    current.playWhenReady || transportInstance?.isPlayRequested == true,
                )
            }
            return
        }
        fallbackPlaybackRecovery(player, item, title, error, key, shouldResume)
    }

    private fun scheduleFailureReset() {
        failureResetJob?.cancel()
        failureResetJob = serviceScope.launch {
            delay(FAILURE_RESET_DELAY_MS)
            val current = playerInstance ?: return@launch
            if (current.playbackState == androidx.media3.common.Player.STATE_READY && current.isPlaying) {
                consecutiveFailures = 0
                retryCountForItem = 0
                qualityDowngradesForItem = 0
                retryItemKey = null
            }
        }
    }

    private fun isAudioTrackPlaybackError(error: PlaybackException): Boolean = when (error.errorCodeName) {
        "ERROR_CODE_AUDIO_TRACK_INIT_FAILED",
        "ERROR_CODE_AUDIO_TRACK_WRITE_FAILED",
        "ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED",
        "ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED",
        -> true
        else -> false
    }

    private fun isRetryablePlaybackError(error: PlaybackException): Boolean = when (error.errorCodeName) {
        "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
        "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
        "ERROR_CODE_IO_UNSPECIFIED",
        "ERROR_CODE_IO_BAD_HTTP_STATUS",
        "ERROR_CODE_TIMEOUT",
        "ERROR_CODE_REMOTE_ERROR",
        "ERROR_CODE_AUDIO_TRACK_INIT_FAILED",
        "ERROR_CODE_AUDIO_TRACK_WRITE_FAILED",
        "ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED",
        "ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED",
        -> true
        else -> false
    }

    private fun isCorruptingPlaybackError(error: PlaybackException): Boolean = when (error.errorCodeName) {
        "ERROR_CODE_PARSING_CONTAINER_MALFORMED",
        "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
        "ERROR_CODE_PARSING_MANIFEST_MALFORMED",
        "ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED",
        "ERROR_CODE_DECODER_INIT_FAILED",
        "ERROR_CODE_DECODER_QUERY_FAILED",
        "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
        "ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES",
        "ERROR_CODE_DECODING_FAILED",
        "ERROR_CODE_DECODING_RESOURCES_RECLAIMED",
        -> true
        else -> false
    }

    private fun playbackErrorReason(error: PlaybackException): String = when (error.errorCodeName) {
        "ERROR_CODE_IO_FILE_NOT_FOUND" -> tr("playback_reason_file_missing", "文件不存在或已被移动")
        "ERROR_CODE_IO_NO_PERMISSION" -> tr("playback_reason_no_permission", "没有读取该文件的权限")
        "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
        "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
        -> tr("playback_reason_network", "网络连接失败或超时")
        "ERROR_CODE_IO_BAD_HTTP_STATUS" -> tr("playback_reason_http", "歌曲地址无效、已过期或没有播放权限")
        "ERROR_CODE_PARSING_CONTAINER_MALFORMED",
        "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
        "ERROR_CODE_PARSING_MANIFEST_MALFORMED",
        "ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED",
        -> tr("playback_reason_corrupt", "文件已损坏或格式不支持")
        "ERROR_CODE_DECODER_INIT_FAILED",
        "ERROR_CODE_DECODER_QUERY_FAILED",
        "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
        "ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES",
        "ERROR_CODE_DECODING_FAILED",
        "ERROR_CODE_DECODING_RESOURCES_RECLAIMED",
        -> tr("playback_reason_decode", "音频解码失败，文件可能已损坏")
        else -> tr("playback_reason_unknown", "文件、网络或歌曲播放权限异常")
    }

    private fun invalidateFailedCache(item: MediaItem) {
        val uri = item.localConfiguration?.uri ?: return
        if (uri.scheme != "aura") return
        val host = uri.host.orEmpty()
        val trackId = uri.lastPathSegment ?: return
        val app = application as? AuraApplication ?: return
        if (host == "kugou") {
            // 播放报错说明这条 CDN 地址可能已过期/被拒：清掉该 hash 的全部取源缓存与音频缓存，
            // 下次重试重新走取源链路，而不是命中坏链接。
            kugouUrlCache.keys.removeAll { it.startsWith("$trackId|") }
            kugouNoUrlUntil.keys.removeAll { it.startsWith("$trackId|") }
            val level = uri.getQueryParameter("quality")
                ?: playbackPreferences.defaultQualityForProvider(PROVIDER_KUGOU).level
            val key = playbackAudioCacheKey("kugou", trackId, level, app.kugouAudioCacheScope())
            if (key != null) {
                runCatching { PlaybackAudioCache.get(this).removeResource(key) }
                PlaybackAudioCache.removeStreamInfo(this, key)
            }
            return
        }
        if (host !in setOf("netease", "qqmusic")) return
        val level = uri.getQueryParameter("quality")
            ?: playbackPreferences.defaultQualityForProvider(
                if (host == "qqmusic") PROVIDER_QQ else "",
            ).level
        // 直链缓存（8 分钟）也必须一起失效，否则 403 后重试仍会拿到同一张过期签名。
        if (host == "qqmusic") {
            app.qq.invalidateResolvedUrl(trackId, level)
        } else {
            trackId.toLongOrNull()?.let { app.api.invalidateResolvedUrl(it, level) }
        }
        val scope = if (host == "qqmusic") app.qqAudioCacheScope() else app.neteaseAudioCacheScope()
        val key = playbackAudioCacheKey(host, trackId, level, scope) ?: return
        runCatching { PlaybackAudioCache.get(this).removeResource(key) }
        PlaybackAudioCache.removeStreamInfo(this, key)
    }

    private fun notifyAuraSingTrack(app: AuraApplication, player: androidx.media3.common.Player) {
        val item = player.currentMediaItem
        val key = trackKey(item)
        val uri = item?.localConfiguration?.uri?.toString().orEmpty()
        val md = item?.mediaMetadata
        app.auraSing.notifyTrackChanged(
            songKey = key,
            uriString = uri,
            title = md?.title?.toString().orEmpty(),
            artist = md?.artist?.toString().orEmpty(),
            album = md?.albumTitle?.toString().orEmpty(),
            positionMs = player.currentPosition.coerceAtLeast(0L),
        )
    }

    private fun restoreState(player: androidx.media3.exoplayer.ExoPlayer) {
        val count = state.getInt("count", 0)
        if (count <= 0) return
        val items = buildList<MediaItem> {
            repeat(count) { index ->
                val raw = state.getString("item.$index", null) ?: return@repeat
                runCatching {
                    val item = JSONObject(raw)
                    val uri = item.optString("uri").takeIf(String::isNotBlank) ?: return@runCatching
                    add(MediaItem.Builder().setMediaId(item.optString("id"))
                        .setUri(uri)
                        .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder()
                            .setTitle(item.optString("title"))
                            .setArtist(item.optString("artist"))
                            .setAlbumTitle(item.optString("album"))
                            .setExtras(android.os.Bundle().apply {
                                putLong("albumId", item.optLong("albumId")); putLong("artistId", item.optLong("artistId"))
                                putLong("sourceId", item.optLong("sourceId"))
                                putString("artists", item.optString("artists", "[]"))
                                item.optString("albumRemoteId").takeIf(String::isNotEmpty)?.let { putString("albumRemoteId", it) }
                            })
                            .setDurationMs(item.optLong("duration", 0L))
                            .setArtworkUri(item.optString("artwork").takeIf(String::isNotBlank)?.let(Uri::parse))
                            .build())
                        .build())
                }
            }
        }
        if (items.isEmpty()) {
            state.edit().remove("count").putInt("index", 0).putLong("position", 0L).apply()
            return
        }
        val index = sanitizeRestoreIndex(state.getInt("index", 0), items.size)
        val savedPosition = state.getLong("position", 0L)
        val durationMs = items[index].mediaMetadata.durationMs ?: 0L
        val position = sanitizeRestorePosition(savedPosition, durationMs)
        player.setMediaItems(items, index, position)
        // Avoid eagerly buffering cloud streams on cold start until the user explicitly resumes playback.
        val restoredScheme = items[index].localConfiguration?.uri?.scheme
        if (!restoredScheme.equals("aura", ignoreCase = true)) {
            player.prepare()
        }
        // Never resume auto-play on cold relaunch after exiting while playing; keep restored track and progress.
        player.playWhenReady = false
    }

    private fun saveState(
        player: androidx.media3.common.Player,
        blocking: Boolean = false,
        includeQueue: Boolean = true,
    ) {
        // 主线程只抓取轻量快照；MediaItem 列表仅在首次或队列长度变化时抓取。
        val count = player.mediaItemCount
        val captureQueue = includeQueue || lastKnownQueueCount != count
        lastKnownQueueCount = count
        val items = if (captureQueue) List(count) { player.getMediaItemAt(it) } else null
        val snapshot = PlaybackStateSnapshot(
            itemCount = count,
            index = player.currentMediaItemIndex,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            playing = player.playWhenReady && player.playbackState != androidx.media3.common.Player.STATE_ENDED,
            repeatMode = sleepTimer?.repeatModeToSave ?: player.repeatMode,
            shuffle = player.shuffleModeEnabled,
            roaming = roamingSessionProvider != null,
            roamingProvider = roamingSessionProvider ?: "",
            items = items,
        )
        val seq = stateSaveSeq.incrementAndGet()
        val task = Runnable {
            // 后台任务排队期间若已有更新的非阻塞保存，丢弃当前过期快照。
            if (!blocking && seq != stateSaveSeq.get()) return@Runnable
            runCatching { writeStateSnapshot(snapshot, blocking) }.onFailure {
                android.util.Log.w("PlaybackService", "saveState failed", it)
            }
        }
        runCatching {
            if (blocking) stateSaveExecutor.submit(task).get()
            else stateSaveExecutor.execute(task)
        }.onFailure {
            android.util.Log.w("PlaybackService", "saveState schedule failed", it)
        }
    }

    /** 仅在 stateSaveExecutor 线程执行：队列未变时只写标量键，避免每次事件重写整队列 JSON。 */
    private fun writeStateSnapshot(snapshot: PlaybackStateSnapshot, blocking: Boolean) {
        val editor = state.edit()
        val items = snapshot.items
        if (items != null && stateSavedItems != items) {
            // 队列确实变化：整份重写，保持原有 item.0..item.N 格式不变。
            editor.clear()
            editor.putInt("count", snapshot.itemCount)
            for (index in items.indices) {
                editor.putString("item.$index", encodeSavedItem(items[index]))
            }
            stateSavedItems = items
        } else if (items != null) {
            // 同一份队列：只更新 count，不重编码。
            editor.putInt("count", snapshot.itemCount)
        }
        editor.putInt("index", snapshot.index)
            .putLong("position", snapshot.positionMs)
            .putBoolean("playing", snapshot.playing)
            .putInt("repeatMode", snapshot.repeatMode)
            .putBoolean("shuffle", snapshot.shuffle)
            .putBoolean("roaming", snapshot.roaming)
            .putString("roamingProvider", snapshot.roamingProvider)
        if (blocking) editor.commit() else editor.apply()
    }

    private fun encodeSavedItem(item: MediaItem): String {
        val md = item.mediaMetadata
        val rawUri = item.localConfiguration?.uri
        val savedUri = if (rawUri != null && rawUri.scheme == "aura" && rawUri.getQueryParameter("manual") != null) {
            val q = rawUri.getQueryParameter("quality")
            rawUri.buildUpon().clearQuery().apply {
                if (!q.isNullOrBlank()) appendQueryParameter("quality", q)
            }.build().toString()
        } else {
            rawUri?.toString().orEmpty()
        }
        return JSONObject().apply {
            put("id", item.mediaId)
            put("uri", savedUri)
            put("title", md.title?.toString().orEmpty())
            put("artist", md.artist?.toString().orEmpty())
            put("album", md.albumTitle?.toString().orEmpty())
            put("albumId", md.extras?.getLong("albumId") ?: 0L)
            put("artistId", md.extras?.getLong("artistId") ?: 0L)
            put("sourceId", md.extras?.getLong("sourceId") ?: 0L)
            put("artists", md.extras?.getString("artists") ?: "[]")
            md.extras?.getString("albumRemoteId")?.let { put("albumRemoteId", it) }
            put("duration", md.durationMs ?: 0L)
            put("artwork", md.artworkUri?.toString().orEmpty())
        }.toString()
    }

    private inner class AuraMediaBitmapLoader(
        private val context: android.content.Context,
        private val fallback: DataSourceBitmapLoader,
    ) : BitmapLoader {
        override fun supportsMimeType(mimeType: String): Boolean = fallback.supportsMimeType(mimeType)

        override fun decodeBitmap(data: ByteArray): ListenableFuture<android.graphics.Bitmap> =
            fallback.decodeBitmap(data)

        override fun loadBitmap(uri: Uri): ListenableFuture<android.graphics.Bitmap> {
            val scheme = uri.scheme?.lowercase()
            if (scheme == LocalAudioArtwork.SCHEME || scheme == "http" || scheme == "https") {
                val future = SettableFuture.create<android.graphics.Bitmap>()
                serviceScope.launch(Dispatchers.IO) {
                    val targetSize = if (scheme == LocalAudioArtwork.SCHEME) 1024 else 640
                    val bitmap = runCatching {
                        val result = SingletonImageLoader.get(context).execute(
                            ImageRequest.Builder(context)
                                .data(uri.toString())
                                .size(targetSize)
                                .allowHardware(false)
                                .build(),
                        ) as? SuccessResult
                        result?.image?.toBitmap()
                    }.getOrNull()
                    if (bitmap != null) {
                        future.set(bitmap)
                    } else {
                        val fallbackUri = if (scheme == LocalAudioArtwork.SCHEME) {
                            LocalAudioArtwork.parse(uri.toString())?.albumArtUri
                                ?.takeIf { it.isNotBlank() }
                                ?.let(Uri::parse)
                        } else {
                            uri
                        }
                        if (fallbackUri != null) {
                            runCatching { fallback.loadBitmap(fallbackUri).get() }
                                .onSuccess(future::set)
                                .onFailure(future::setException)
                        } else {
                            future.setException(java.io.IOException("ARTWORK_UNAVAILABLE"))
                        }
                    }
                }
                return future
            }
            return fallback.loadBitmap(uri)
        }
    }
}
