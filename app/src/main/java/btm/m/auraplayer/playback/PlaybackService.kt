package btm.m.auraplayer.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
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
import btm.m.auraplayer.auramix.AuraMixManager
import btm.m.auraplayer.data.LocalAudioArtwork
import btm.m.auraplayer.data.PROVIDER_KUGOU
import btm.m.auraplayer.data.PROVIDER_QQ
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.decodeSongArtists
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

@UnstableApi
class PlaybackService : MediaSessionService() {
    companion object {
        @Volatile
        internal var activeInstance: PlaybackService? = null
            private set
        private const val WIDGET_FALLBACK_CHANNEL_ID = "aura.widget.fallback"
        private const val WIDGET_FALLBACK_NOTIFICATION_ID = 9001
        private const val ACTION_TOGGLE_FLOATING_LYRICS = "btm.m.auraplayer.ACTION_TOGGLE_FLOATING_LYRICS"
        private val FLOATING_LYRICS_COMMAND = SessionCommand(ACTION_TOGGLE_FLOATING_LYRICS, android.os.Bundle.EMPTY)
        private const val MAX_ERROR_RETRIES = 1
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val FAILURE_STREAK_WINDOW_MS = 30_000L
        private const val FAILURE_RESET_DELAY_MS = 12_000L
        private const val MAX_QUALITY_DOWNGRADES = 2
        private const val PRELOAD_WIFI_BYTES = 2L * 1024 * 1024
        private const val PRELOAD_CELLULAR_BYTES = 512L * 1024
        /** 酷狗 CDN 地址内存缓存有效期；过期或播放报错即失效，避免拿到过期链接。 */
        private const val KUGOU_URL_TTL_MS = 180_000L
        /** 进度记忆只针对长音频（播客/听书/长 mix），短歌切走不记。 */
        private const val RESUME_MIN_DURATION_MS = 10L * 60 * 1000
        private const val RESUME_MIN_POSITION_MS = 15_000L
        private const val RESUME_TAIL_GUARD_MS = 30_000L
    }

    private var session: MediaSession? = null
    private var lastAppliedLyricsButtonActive: Boolean? = null
    private var playerInstance: ExoPlayer? = null
    private var transportInstance: btm.m.auraplayer.audio.FadingPlayer? = null
    private var usbAudioSink: btm.m.auraplayer.audio.usb.UsbExclusiveAudioSink? = null
    private var usbReceiver: BroadcastReceiver? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val state by lazy { getSharedPreferences("aura.playback.queue", MODE_PRIVATE) }
    private val playbackPreferences by lazy { PlaybackPreferences(this) }
    private var sleepTimer: PlaybackSleepTimer? = null
    internal val sleepTimerEnd: SleepTimerEnd? get() = sleepTimer?.end
    private var auraMix: AuraMixManager? = null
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
    private val positionStore by lazy { getSharedPreferences("aura.playback.positions", MODE_PRIVATE) }
    private var progressKey: String? = null
    private var progressPosMs = 0L
    private var progressDurMs = 0L
    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val app = application as AuraApplication
        val http = OkHttpDataSource.Factory(btm.m.auraplayer.data.CloudHttpClient.media)
            .setDefaultRequestProperties(mapOf("Referer" to "https://music.163.com/"))
        val audioCache = PlaybackAudioCache.get(this)
        val resolving = ResolvingDataSource.Factory(http) { spec ->
            if (spec.uri.scheme == "aura" && spec.uri.host == "netease") {
                val id = spec.uri.lastPathSegment?.toLongOrNull() ?: throw java.io.IOException("INVALID_SONG")
                val level = spec.uri.getQueryParameter("quality") ?: PlaybackPreferences(this).defaultQualityFor(isQq = false).level
                val resolvedUrl = app.api.resolveBlocking(id, level)
                val cacheKey = playbackAudioCacheKey("netease", "$id", level, app.neteaseAudioCacheScope())
                val resolvedInfo = PlaybackStreams.records[id]
                if (cacheKey != null) {
                    if (resolvedInfo?.isTrial == true) {
                        PlaybackAudioCache.markTrialKey(cacheKey)
                        PlaybackAudioCache.removeStreamInfo(this, cacheKey)
                    } else {
                        PlaybackAudioCache.clearTrialKey(cacheKey)
                        if (resolvedInfo != null) {
                            PlaybackAudioCache.saveStreamInfo(this, cacheKey, resolvedInfo)
                        }
                    }
                }
                spec.withUri(Uri.parse(resolvedUrl))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "qqmusic") {
                val mid = spec.uri.lastPathSegment ?: throw java.io.IOException("INVALID_SONG")
                val level = spec.uri.getQueryParameter("quality") ?: PlaybackPreferences(this).defaultQualityFor(isQq = true).level
                val resolvedUrl = app.qq.resolveBlocking(mid, level)
                val cacheKey = playbackAudioCacheKey("qqmusic", mid, level, app.qqAudioCacheScope())
                val resolvedInfo = PlaybackStreams.qqRecords[mid]
                if (cacheKey != null && resolvedInfo != null) {
                    PlaybackAudioCache.saveStreamInfo(this, cacheKey, resolvedInfo)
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
                    hit?.second ?: app.kugou.songUrlBlocking(hash, albumAudioId, level)?.also {
                        if (!it.trial) kugouUrlCache[cacheId] = now to it
                    }
                } ?: throw java.io.IOException("KUGOU_NO_URL")
                val cacheKey = playbackAudioCacheKey("kugou", hash, level, app.kugouAudioCacheScope())
                if (cacheKey != null) {
                    // 只拿到试听片段时按试听处理：不写整曲缓存，避免下次直接命中这段残缺数据
                    if (stream.trial) {
                        PlaybackAudioCache.markTrialKey(cacheKey)
                        PlaybackAudioCache.removeStreamInfo(this, cacheKey)
                    } else {
                        PlaybackAudioCache.clearTrialKey(cacheKey)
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
            if (uri.scheme == "aura") {
                val host = uri.host.orEmpty()
                val trackId = uri.lastPathSegment
                if (trackId != null && (host == "netease" || host == "qqmusic" || host == "kugou")) {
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
                    if (key != null && PlaybackAudioCache.isTrialKey(key)) {
                        runCatching { audioCache.removeResource(key) }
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
                        uri.buildUpon().clearQuery().appendQueryParameter("quality", effectiveLevel).build()
                    } else {
                        uri
                    }
                    if (key != null) {
                        spec.buildUpon().setUri(effectiveUri).setKey(key).setFlags(playbackAudioCacheFlags(spec.flags)).build()
                    } else {
                        spec.withUri(effectiveUri)
                    }
                } else {
                    spec
                }
            } else {
                spec
            }
        }
        val source = DefaultDataSource.Factory(this, cloudSource)
        preloadSourceFactory = source
        val mediaSourceFactory = DefaultMediaSourceFactory(source, AuraExtractorsFactory())
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setBackBuffer(0, false)
            .build()
        val renderersFactory = btm.m.auraplayer.audio.EffectsRenderersFactory(
            context = this,
            store = app.effects,
            auraSing = app.auraSing,
            onUsbSinkCreated = { usbAudioSink = it },
        )
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), !app.effects.state.value.alwaysPlay)
            setHandleAudioBecomingNoisy(true)
            repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
            setPlaybackSpeed(PlaybackPreferences(this@PlaybackService).speed)
        }
        restoreState(player)
        app.effects.notifyTrackChanged(trackKey(player.currentMediaItem))
        notifyAuraSingTrack(app, player)
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioSessionId: Int) {
                app.effects.audioSessionId = audioSessionId
            }
        })
        player.repeatMode = state.getInt("repeatMode", androidx.media3.common.Player.REPEAT_MODE_ALL)
            .coerceIn(androidx.media3.common.Player.REPEAT_MODE_OFF, androidx.media3.common.Player.REPEAT_MODE_ALL)
        player.shuffleModeEnabled = state.getBoolean("shuffle", false)
        sleepTimer = PlaybackSleepTimer(player)
        auraMix = AuraMixManager(this, player, mediaSourceFactory, app.effects, app.auraMix, serviceScope)
        val scrobbleTracker = NeteaseScrobbleTracker(app).also {
            neteaseScrobble = it
            it.syncInitial(player)
        }
        val profileTracker = ListeningProfileTracker(app).also {
            listeningProfile = it
            it.syncInitial(player)
        }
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
                    app.auraSing.notifyPositionDiscontinuity(newPosition.positionMs.coerceAtLeast(0L))
                }
            }

            override fun onMediaItemTransition(
                mediaItem: MediaItem?,
                reason: Int,
            ) {
                if (reason != androidx.media3.common.Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    consecutiveFailures = 0
                    retryCountForItem = 0
                    retryItemKey = null
                }
                handleProgressMemoryOnTransition(mediaItem, reason)
            }

            override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
                if (events.contains(androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    app.effects.notifyTrackChanged(trackKey(player.currentMediaItem))
                    notifyAuraSingTrack(app, player)
                    scrobbleTracker.onMediaItemTransition(player)
                    profileTracker.onMediaItemTransition(player)
                    scheduleNextTrackPreload(player)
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
                    saveState(player)
                    WidgetUpdateCoordinator.requestUpdate(this@PlaybackService)
                    app.cutoutRingController.notifyPlaybackChanged()
                    app.floatingLyricsController.notifyPlaybackChanged()
                    app.hyperIslandLyricsController.notifyPlaybackChanged()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlayerError(player, error)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_READY) {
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
        playerInstance = player
        transportInstance = transport
        val bitmapLoader = CacheBitmapLoader(AuraMediaBitmapLoader(this, DataSourceBitmapLoader(this)))
        val initialLyricsActive = app.floatingLyricsController.isEffectivelyActive()
        lastAppliedLyricsButtonActive = initialLyricsActive
        val sessionCallback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                val active = app.floatingLyricsController.isEffectivelyActive()
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                    .buildUpon()
                    .add(FLOATING_LYRICS_COMMAND)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setMediaButtonPreferences(buildMediaButtonPreferences(active))
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: android.os.Bundle,
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction == ACTION_TOGGLE_FLOATING_LYRICS) {
                    app.floatingLyricsController.toggleFromMediaControl()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }
        }
        session = MediaSession.Builder(this, transport)
            .setSessionActivity(activity)
            .setBitmapLoader(bitmapLoader)
            .setCallback(sessionCallback)
            .setMediaButtonPreferences(buildMediaButtonPreferences(initialLyricsActive))
            .build()
        // media3 1.9 的通知 Provider 注入点在 MediaSessionService 上（Builder 尚无该 setter）。
        setMediaNotificationProvider(
            IslandShareMediaNotificationProvider(this) { playerInstance?.currentMediaItem },
        )
        app.floatingLyricsController.notifyPlaybackChanged()
        app.hyperIslandLyricsController.notifyPlaybackChanged()
        WidgetUpdateCoordinator.requestUpdate(this)
        // 进度记忆采样：5s 粒度足够（恢复误差 <=5s），只在播放/缓冲时记录，开销可忽略。
        serviceScope.launch {
            while (true) {
                kotlinx.coroutines.delay(5_000L)
                runCatching { snapshotProgress() }
            }
        }
        serviceScope.launch {
            while (true) {
                kotlinx.coroutines.delay(15_000L)
                val p = playerInstance ?: continue
                val playing = p.isPlaying || (transportInstance?.isPlayRequested == true && p.playbackState == androidx.media3.common.Player.STATE_BUFFERING)
                if (playing &&
                    app.desktopWidget.current.showProgress &&
                    app.desktopWidget.current.periodicProgressRefresh &&
                    WidgetUpdateCoordinator.hasActiveWidgets(this@PlaybackService)
                ) {
                    WidgetUpdateCoordinator.requestUpdate(this@PlaybackService)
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
            app.effects.state.collect { settings ->
                if (settings.alwaysPlay != previousAlways) {
                    previousAlways = settings.alwaysPlay
                    player.setAudioAttributes(player.audioAttributes, !settings.alwaysPlay)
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
        serviceScope.launch {
            var lastSavedPosition = -1L
            var elapsedTicks = 0
            while (true) {
                val deadline = playbackPreferences.sleepDeadline
                if (deadline > 0 && android.os.SystemClock.elapsedRealtime() >= deadline) {
                    playbackPreferences.sleepDeadline = 0L
                    transport.pause()
                }
                scrobbleTracker.onTick(player)
                profileTracker.onTick(player)
                elapsedTicks++
                if (elapsedTicks >= 4 && player.isPlaying) {
                    elapsedTicks = 0
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    if (kotlin.math.abs(pos - lastSavedPosition) >= 1500L) {
                        lastSavedPosition = pos
                        state.edit().putLong("position", pos).apply()
                    }
                }
                kotlinx.coroutines.delay(500)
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
        val app = application as? AuraApplication ?: return
        val active = app.floatingLyricsController.isEffectivelyActive()
        if (!force && lastAppliedLyricsButtonActive == active) return
        lastAppliedLyricsButtonActive = active
        serviceScope.launch {
            runCatching {
                activeSession.setMediaButtonPreferences(buildMediaButtonPreferences(active))
            }
        }
    }

    private fun buildMediaButtonPreferences(lyricsActive: Boolean): List<CommandButton> {
        val iconRes = if (lyricsActive) R.drawable.ic_media_lyrics_on else R.drawable.ic_media_lyrics_off
        val label = if (lyricsActive) {
            tr("floating_lyrics_action_turn_off", "关闭悬浮歌词")
        } else {
            tr("floating_lyrics_action_turn_on", "开启悬浮歌词")
        }
        return listOf(
            CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(iconRes)
                .setDisplayName(label)
                .setSessionCommand(FLOATING_LYRICS_COMMAND)
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build(),
        )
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

    internal fun setSleepTimerEnd(target: SleepTimerEnd?) {
        if (target == null) {
            sleepTimer?.cancel()
        } else if (sleepTimer?.start(target) == true) {
            playbackPreferences.sleepDeadline = 0L
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.let(::saveState)
        if (session?.player?.playWhenReady != true) {
            neteaseScrobble?.flushOnStop()
            listeningProfile?.flushOnStop()
            stopSelf()
        }
    }
    override fun onDestroy() {
        runCatching { snapshotProgress(); flushProgressOnStop() }
        neteaseScrobble?.flushOnStop()
        neteaseScrobble = null
        listeningProfile?.flushOnStop()
        listeningProfile = null
        if (activeInstance === this) activeInstance = null
        usbReceiver?.let { runCatching { unregisterReceiver(it) } }
        usbReceiver = null
        audioDeviceCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(cb) }
        }
        audioDeviceCallback = null
        serviceScope.cancel()
        auraMix?.close(); auraMix = null
        (application as AuraApplication).effects.audioSessionId = 0
        playerInstance = null
        transportInstance = null
        session?.run { saveState(player); player.release(); release() }
        session = null
        sleepTimer = null
        lastAppliedLyricsButtonActive = null
        (application as AuraApplication).cutoutRingController.notifyPlaybackChanged()
        (application as AuraApplication).floatingLyricsController.notifyPlaybackChanged()
        (application as AuraApplication).hyperIslandLyricsController.notifyPlaybackChanged()
        WidgetUpdateCoordinator.requestUpdate(this)
        super.onDestroy()
    }

    private fun trackKey(item: MediaItem?): String =
        item?.let { it.mediaId.ifBlank { it.localConfiguration?.uri?.toString().orEmpty() } }.orEmpty()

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

    private fun flushProgressOnStop() {
        val key = progressKey ?: return
        if (!playbackPreferences.resumeLongTracks) return
        if (progressDurMs >= RESUME_MIN_DURATION_MS &&
            progressPosMs > RESUME_MIN_POSITION_MS &&
            progressPosMs < progressDurMs - RESUME_TAIL_GUARD_MS
        ) {
            positionStore.edit().putString(key, "$progressPosMs|$progressDurMs").apply()
        }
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
            // Let the current track finish its initial buffer before competing for bandwidth.
            delay(1_000L)
            if (policy != playbackPreferences.nextTrackPreload) return@launch
            if (policy == NextTrackPreloadPolicy.WIFI_ONLY &&
                btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(this@PlaybackService)
            ) return@launch
            if (!player.playWhenReady && player.playbackState != androidx.media3.common.Player.STATE_BUFFERING) {
                return@launch
            }
            withContext(Dispatchers.IO) {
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
                    } finally {
                        runCatching { source.close() }
                    }
                }
            }
        }
    }

    /** One step down the provider's supported quality ladder; null when already at the floor. */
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
        player.replaceMediaItem(index, item.buildUpon().setUri(rebuilt.build()).build())
        player.seekTo(index, position)
        player.prepare()
        return true
    }

    /**
     * 播放失败分三层处理：
     * 1. 网络/IO 抖动先原地重试一次，播放器本身也有一层 HTTP 重试；
     * 2. 仍失败且开启“自动跳过”时，清掉损坏缓存并切到下一首；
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

        if (item != null && qualityDowngradesForItem < MAX_QUALITY_DOWNGRADES) {
            val lower = lowerQualityFor(item)
            if (lower != null) {
                if (isCorruptingPlaybackError(error)) invalidateFailedCache(item)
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

        if (isRetryablePlaybackError(error) && retryCountForItem < MAX_ERROR_RETRIES) {
            retryCountForItem++
            retryJob?.cancel()
            retryJob = serviceScope.launch {
                delay(700L)
                val current = playerInstance ?: return@launch
                if (trackKey(current.currentMediaItem) != key) return@launch
                if (current.isPlaying) return@launch
                current.prepare()
                if (shouldResume) transportInstance?.play()
            }
            return
        }

        retryJob?.cancel()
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
            player.seekToNextMediaItem()
            player.prepare()
            if (shouldResume) transportInstance?.play()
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

    private fun isRetryablePlaybackError(error: PlaybackException): Boolean = when (error.errorCodeName) {
        "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
        "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
        "ERROR_CODE_IO_UNSPECIFIED",
        "ERROR_CODE_IO_BAD_HTTP_STATUS",
        "ERROR_CODE_TIMEOUT",
        "ERROR_CODE_REMOTE_ERROR",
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
        if (items.isEmpty()) return
        val index = state.getInt("index", 0).coerceIn(items.indices)
        val position = state.getLong("position", 0L).coerceAtLeast(0L)
        player.setMediaItems(items, index, position)
        // Avoid eagerly buffering cloud streams on cold start until the user explicitly resumes playback.
        val restoredScheme = items[index].localConfiguration?.uri?.scheme
        if (!restoredScheme.equals("aura", ignoreCase = true)) {
            player.prepare()
        }
        // Never resume auto-play on cold relaunch after exiting while playing; keep restored track and progress.
        player.playWhenReady = false
    }

    private fun saveState(player: androidx.media3.common.Player) {
        val editor = state.edit().clear().putInt("count", player.mediaItemCount)
            .putInt("index", player.currentMediaItemIndex)
            .putLong("position", player.currentPosition.coerceAtLeast(0L))
            .putBoolean("playing", player.playWhenReady && player.playbackState != androidx.media3.common.Player.STATE_ENDED)
            .putInt("repeatMode", sleepTimer?.repeatModeToSave ?: player.repeatMode)
            .putBoolean("shuffle", player.shuffleModeEnabled)
        repeat(player.mediaItemCount) { index ->
            val item = player.getMediaItemAt(index)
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
            editor.putString("item.$index", JSONObject().apply {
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
            }.toString())
        }
        editor.apply()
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
