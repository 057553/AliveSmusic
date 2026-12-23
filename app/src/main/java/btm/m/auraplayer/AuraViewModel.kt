package btm.m.auraplayer

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.compose.runtime.*
import btm.m.auraplayer.data.*
import btm.m.auraplayer.lyrics.LlmTranslationConfig
import btm.m.auraplayer.lyrics.LlmTranslator
import btm.m.auraplayer.lyrics.loadOnlineLyricForCredits
import btm.m.auraplayer.playback.PlaybackService
import btm.m.auraplayer.playback.SleepTimerEnd
import btm.m.auraplayer.ui.tr
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import coil3.SingletonImageLoader
import coil3.request.ImageRequest

internal const val HEARTBEAT_PLAYBACK_MODE = 3
internal const val ROAMING_PLAYBACK_MODE = 4

class AuraViewModel(application: Application) : AndroidViewModel(application) {
    private data class HeartbeatQueue(
        val items: List<MediaItem>, val index: Int, val positionMs: Long, val content: CloudPlaylistContent?,
    )

    private companion object {
        var originalHeartbeatQueue: HeartbeatQueue? = null
        var roamingModeActive: Boolean = false
        /** 当前漫游队列来源：空=网易云私人FM，kugou=酷狗概念版私人FM。 */
        var roamingProvider: String = ""
        var lastExitedRoamingAtMs: Long = 0L
        const val ROAMING_PROVIDER_KUGOU = "kugou"
        const val KUGOU_REFRESH_TTL_MS = 5 * 60 * 1000L
        const val VIP_TTL_MS = 15 * 60 * 1000L
        const val KUGOU_GUESS_PAGE = 20
        /** 私人FM 会话内在线推荐去重窗口上限：超过后允许很早以前听过的歌再次出现。 */
        const val ROAMING_SEEN_MAX = 300
        /** 队列剩余不足这么多首时提前续歌，避免播到末尾断粮。 */
        const val ROAMING_LOW_WATER = 4
        /** 队列超过该长度时裁剪当前曲之前的已播历史，避免长时间播放无限膨胀。 */
        const val ROAMING_TRIM_THRESHOLD = 64
        const val ROAMING_TRIM_KEEP_BEHIND = 16
        /** 一批全部没拿到新歌（接口空/全重复）后的冷却时间，避免暂停/回推事件里反复打请求。 */
        const val ROAMING_EMPTY_COOLDOWN_MS = 8_000L
    }

    val app = application as AuraApplication
    val settings get() = app.settings
    val history get() = app.history
    val lyricBookmarks get() = app.lyricBookmarks
    val songSort = SongSortSettings(application)
    val playlistSort = PlaylistSortSettings(application)
    var sortedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var roamingPreviewSong by mutableStateOf<Song?>(null); private set
    /** 首页「私人FM」卡片跟随状态：null=未在漫游，""=网易云私人FM，"kugou"=酷狗概念版私人FM。 */
    var roamingActiveProvider by mutableStateOf<String?>(null); private set
    /** 首页「今日精选」卡片：当前播放队列来自哪张卡（null=不是从今日精选卡片发起的播放）。 */
    internal var spotlightPlayingKey by mutableStateOf<String?>(null); private set
    private var pendingSpotlightKey: String? = null
    private var pendingSpotlightAtMs = 0L
    private var roamingBatch: List<Song> = emptyList()
    /** 私人FM 本轮会话已经推荐过的在线曲目（FIFO 去重窗口，允许很久以后再次出现）。 */
    private val roamingSeenOrder = ArrayDeque<String>()
    private val roamingSeenSet = HashSet<String>()
    /** 私人FM 续歌最近一次“整批无新歌”的时间，冷却期内不再打接口。 */
    private var roamingLastEmptyAtMs = 0L
    /** 酷狗私人FM 多源轮换游标。 */
    private var roamingSourceCursor = 0
    /** 酷狗“同歌手灵感台”/网易云“相似歌曲”兜底用的种子曲。 */
    private var roamingLastSeedSong: Song? = null
    /** 网易云「我喜欢的音乐」缓存，供私人FM/心动模式穿插使用。 */
    private var neteaseLikedCache: List<Song> = emptyList()
    private var roamingRefreshJob: Job? = null
    private var roamingLoadMoreJob: Job? = null
    private var sortJob: Job? = null
    fun sortSongs(order: SongSort) { songSort.update(order); updateSortedSongs() }
    fun playlistSortOrder(collectionKey: String): SongSort = playlistSort.orderFor(collectionKey)
    fun setPlaylistSortOrder(collectionKey: String, order: SongSort) { playlistSort.update(collectionKey, order) }
    private fun updateSortedSongs() {
        sortJob?.cancel()
        val source = songs
        val order = songSort.order
        sortJob = viewModelScope.launch { sortedSongs = withContext(Dispatchers.Default) { order.apply(source) } }
    }
    var songs by mutableStateOf<List<Song>>(emptyList()); private set
    private val blockedSongsStore = BlockedSongsStore(application)
    var blockedSongs by mutableStateOf(blockedSongsStore.load()); private set
    var manualImportCount by mutableIntStateOf(ManualImportStore(application).count()); private set
    var scanning by mutableStateOf(false); private set
    var hasPermission by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var account by mutableStateOf<CloudAccount?>(null); private set
    // 列表行只依赖这两个派生状态：其它设置项变化时不会让整屏歌曲行重组。
    private val neteaseVipBadgeState = derivedStateOf { app.settings.value.neteaseShowVipBadge }
    private val qqVipBadgeState = derivedStateOf { app.settings.value.qqShowVipBadge }
    private val kugouVipBadgeState = derivedStateOf { app.settings.value.kugouShowVipBadge }
    val neteaseVipBadgeVisible: Boolean get() = neteaseVipBadgeState.value
    val qqVipBadgeVisible: Boolean get() = qqVipBadgeState.value
    internal fun showVipBadge(song: Song): Boolean = song.cloud && song.vip && when (song.provider) {
        // 三个音源各有自己的开关，酷狗不能借用网易云的。
        PROVIDER_QQ -> qqVipBadgeVisible
        btm.m.auraplayer.data.PROVIDER_KUGOU -> kugouVipBadgeState.value
        else -> neteaseVipBadgeVisible
    }
    var neteaseSessionExpired by mutableStateOf(false); private set
    var qqSessionExpired by mutableStateOf(false); private set
    var cloudVipInfo by mutableStateOf(CloudVipInfo()); private set
    var savedAccounts by mutableStateOf<List<StoredCloudAccount>>(emptyList()); private set
    var cloudPlaylists by mutableStateOf<List<CloudPlaylist>>(emptyList()); private set
    var cloudPlaylistsLoading by mutableStateOf(false); private set
    var cloudPlaylistsFailed by mutableStateOf(false); private set
    var cloudPlaylistsHasMore by mutableStateOf(false); private set
    var cloudPurchasedAlbums by mutableStateOf<List<CloudPurchasedAlbum>>(emptyList()); private set
    var cloudPurchasedAlbumsLoading by mutableStateOf(false); private set
    var cloudPurchasedAlbumsFailed by mutableStateOf(false); private set
    var cloudPurchasedAlbumsHasMore by mutableStateOf(false); private set
    var cloudPurchasedAlbumsTotal by mutableIntStateOf(0); private set
    var cloudPurchasedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var cloudPurchasedSongsLoading by mutableStateOf(false); private set
    var cloudPurchasedSongsFailed by mutableStateOf(false); private set
    var cloudPurchasedSongsHasMore by mutableStateOf(false); private set
    var cloudPurchasedSongsTotal by mutableIntStateOf(0); private set
    var cloudFollowsPreview by mutableStateOf<List<CloudFollow>>(emptyList()); private set
    var cloudFollowsTotal by mutableIntStateOf(0); private set
    internal var cloudDriveArtwork by mutableStateOf<String?>(null); private set
    private var cloudDriveArtworkJob: Job? = null
    private var cloudPurchasedAlbumsOffset = 0
    private var cloudPurchasedSongsOffset = 0
    private var cloudPurchasedAlbumsJob: Job? = null
    private var cloudPurchasedSongsJob: Job? = null
    private var cloudHubExtrasJob: Job? = null
    private var cloudHubExtrasUserId: Long? = null
    var cloudHomeItems by mutableStateOf<List<CloudHomeItem>>(emptyList()); private set
    var cloudDiscoverAlbums by mutableStateOf<List<CloudHomeItem>>(emptyList()); private set
    var cloudDiscoverAlbumsRefreshing by mutableStateOf(false); private set
    var cloudHomeCharts by mutableStateOf<List<NeteaseChartItem>>(NeteaseChartCatalog.defaultHomeItems()); private set
    var cloudChartsByGroup by mutableStateOf<Map<NeteaseChartGroup, List<NeteaseChartItem>>>(NeteaseChartCatalog.defaultGroupedItems()); private set
    var cloudChartsLoading by mutableStateOf(false); private set
    var cloudChartsFailed by mutableStateOf(false); private set
    var cloudRecommendedPlaylists by mutableStateOf<List<CloudHomeItem>>(emptyList()); private set
    var cloudFollowedAlbums by mutableStateOf<List<CloudHomeItem>>(emptyList()); private set
    var cloudHomeLoading by mutableStateOf(false); private set
    var cloudHomeFailed by mutableStateOf(false); private set
    var cloudRecentSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var cloudRankPreviewSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var cloudDailySongs by mutableStateOf<List<Song>>(emptyList()); private set
    var cloudPublicBanners by mutableStateOf<List<CloudHomeItem>>(emptyList()); private set
    var heartbeatLoading by mutableStateOf(false); private set
    var listeningRankWeek by mutableStateOf(false); private set
    private var cloudHomeJob: Job? = null
    private var cloudChartsJob: Job? = null
    private var cloudChartsHydrated = false
    private var cloudHomePlayJob: Job? = null
    private var dailySongsJob: Deferred<List<Song>?>? = null
    private var dailySongsUserId: Long? = null
    private var cloudHomeUserId: Long? = null
    private var cloudHomeLoadedAtMs: Long = 0L
    private var cloudRecommendedSinglesCache: List<Song> = emptyList()
    private var cloudRecommendedSinglesUserId: Long? = null
    private var rankPreviewJob: Job? = null
    private var heartbeatJob: Job? = null
    private var tasteProfile: NeteaseTasteProfile? = null
    private var tasteProfileJob: Deferred<NeteaseTasteProfile?>? = null
    private var tasteProfileKey: Pair<Int, Long>? = null
    private var tasteProfileStoreRevision: Int = -1
    private var discoverAlbumsJob: Job? = null
    private var cloudPlaylistOffset = 0
    private var cloudPlaylistRetryReset = false
    private var cloudPlaylistRetryRefresh = false
    private var cloudPlaylistJob: Job? = null
    var cloudCollection by mutableStateOf<CloudPlaylistContent?>(null); private set
    private val cloudContents = linkedMapOf<Long, CloudPlaylistContent>()
    private var cloudQueue: CloudPlaylistContent? = null
    private var shufflePrefetchJob: Job? = null
    var cloudBusy by mutableStateOf(false); private set
    var loginMessage by mutableStateOf(""); private set
    var smsRemaining by mutableIntStateOf(0); private set
    var current by mutableStateOf<Song?>(null); private set
    var playing by mutableStateOf(false); private set
    var playbackRequested by mutableStateOf(false); private set
    val playbackPreferences = btm.m.auraplayer.playback.PlaybackPreferences(application)
    var neteaseQuality by mutableStateOf(playbackPreferences.neteaseQuality); private set
    var qqQuality by mutableStateOf(playbackPreferences.qqQuality); private set
    var kugouQuality by mutableStateOf(playbackPreferences.kugouQuality); private set
    val quality: btm.m.auraplayer.playback.StreamQuality
        get() = when {
            current?.isQq == true -> qqQuality
            current?.isKugou == true -> kugouQuality
            else -> neteaseQuality
        }
    var cellularQuality by mutableStateOf(playbackPreferences.cellularQuality); private set
    var wifiOnlyMotionCover by mutableStateOf(playbackPreferences.wifiOnlyMotionCover); private set
    var audioCacheMaxMb by mutableIntStateOf(playbackPreferences.audioCacheMaxMb); private set
    var autoSkipOnError by mutableStateOf(playbackPreferences.autoSkipOnError); private set
    var autoSkipToast by mutableStateOf(playbackPreferences.autoSkipToast); private set
    var resumeLongTracks by mutableStateOf(playbackPreferences.resumeLongTracks); private set
    var nextTrackPreload by mutableStateOf(playbackPreferences.nextTrackPreload); private set
    var showTranslation by mutableStateOf(playbackPreferences.translation); private set
    var showPronunciation by mutableStateOf(playbackPreferences.pronunciation); private set
    var lyricTranslationSource by mutableStateOf(playbackPreferences.translationSource); private set
    var hasDualTranslationSources by mutableStateOf(false); private set
    private var resolvedLyricsVariant: btm.m.auraplayer.lyrics.ResolvedLyrics? = null
    private val lyricPreferences = btm.m.auraplayer.lyrics.LyricPreferences(application)
    var lyricSize by mutableStateOf(lyricPreferences.size); private set
    fun changeLyricSize(value: btm.m.auraplayer.lyrics.LyricSize) {
        lyricSize = value; lyricPreferences.size = value
    }
    var position by mutableLongStateOf(0L); private set
    /** 当前曲目已缓冲到的毫秒位置，只给进度条缓冲段用；随 100ms 轮询同步，仅在数值变化时写入。 */
    var bufferedPosition by mutableLongStateOf(0L); private set
    var duration by mutableLongStateOf(0L); private set
    /** 播放页是否展开且处于前台；不可见时进度轮询放宽到 1s，避免后台空转。 */
    @Volatile internal var playerPageVisible: Boolean = false
    /** 模拟 AOD 期间页面画面静止，进度轮询同样放宽到 1s。 */
    @Volatile internal var playerAodPolling: Boolean = false
    var queue by mutableStateOf<List<Song>>(emptyList()); private set
    var queueIndex by mutableIntStateOf(-1); private set
    /** 最近实际播放过的歌曲（最新在前，最多 30 首），供队列到头时上一首回退。 */
    var queueHistory by mutableStateOf<List<Song>>(emptyList()); private set
    private fun recordQueueHistory(song: Song?) {
        if (song == null) return
        val next = ArrayList<Song>(minOf(30, queueHistory.size + 1))
        next.add(song)
        for (old in queueHistory) {
            if (next.size >= 30) break
            if (old.key != song.key) next.add(old)
        }
        queueHistory = next
    }
    var playbackMode by mutableIntStateOf(0); private set
    var availableQualities by mutableStateOf<List<btm.m.auraplayer.playback.StreamQuality>>(emptyList()); private set
    var qualityLoading by mutableStateOf(false); private set
    var qualityError by mutableStateOf(false); private set
    var qualityDetails by mutableStateOf<List<btm.m.auraplayer.playback.CloudQuality>>(emptyList()); private set
    var playbackSpeed by mutableFloatStateOf(playbackPreferences.speed); private set
    var sleepRemaining by mutableLongStateOf(0L); private set
    internal var sleepTimerEnd by mutableStateOf<SleepTimerEnd?>(null); private set
    var downloadBusy by mutableStateOf(false); private set
    var downloadedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    private val downloadsPreferences = btm.m.auraplayer.download.MusicDownloads.completedPreferences(application)
    private val downloadsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refreshDownloadedSongs() }
    private var downloadedRefreshJob: Job? = null
    var streamInfo by mutableStateOf<btm.m.auraplayer.playback.StreamInfo?>(null); private set
    private var qualityJob: Job? = null
    private var qualitySongKey: String? = null
    var localAudioDetails by mutableStateOf<btm.m.auraplayer.playback.AudioDetails?>(null); private set
    private var localAudioBase: btm.m.auraplayer.playback.AudioDetails? = null
    private var audioJob: Job? = null
    var audioFormat by mutableStateOf<androidx.media3.common.Format?>(null); private set
    var lyrics by mutableStateOf<List<btm.m.auraplayer.lyrics.LyricLine>>(emptyList()); private set
    /** 迷你栏显示的当前歌词原文一行（不含翻译）。 */
    var currentLyricLine by mutableStateOf(""); private set
    data class LyricShareDraft(
        val song: Song,
        val lines: List<btm.m.auraplayer.lyrics.LyricLine>,
        val startInPosterStudio: Boolean = true,
        val note: String = "",
    )
    var lyricShareInitialIndex by mutableIntStateOf(-1); private set
    var lyricShareDraft by mutableStateOf<LyricShareDraft?>(null); private set
    fun prepareLyricShare(index: Int) {
        lyricShareDraft = null
        lyricShareInitialIndex = index
    }
    fun prepareLyricShareFromBookmark(bookmark: LyricBookmark) {
        val resolvedSong = resolveSongForBookmark(bookmark)
        lyricShareInitialIndex = -1
        lyricShareDraft = LyricShareDraft(
            song = resolvedSong,
            lines = bookmark.toLyricLines(),
            startInPosterStudio = true,
            note = bookmark.note.trim(),
        )
    }
    fun clearLyricShareDraft() { lyricShareDraft = null }
    fun resolveSongForBookmark(bookmark: LyricBookmark): Song =
        songs.firstOrNull { it.key == bookmark.songKey }
            ?: knownSongs[bookmark.songKey]
            ?: bookmark.toSong()
    fun playSongAtPosition(song: Song, positionMs: Long): Boolean {
        val player = controller ?: run {
            error = tr("player_connecting", "播放服务正在连接，请稍后重试")
            return false
        }
        val targetPosition = positionMs.coerceAtLeast(0L)
        if (current?.key == song.key) {
            val clamped = if (duration > 0L) targetPosition.coerceIn(0L, duration) else targetPosition
            player.seekTo(clamped)
            position = clamped
            if (!player.isPlaying) {
                player.prepare()
                player.play()
            }
            return true
        }
        cancelHeartbeat()
        shufflePrefetchJob?.cancel()
        shufflePrefetchJob = null
        originalHeartbeatQueue = null
        markRoaming(false, "")
        lastExitedRoamingAtMs = 0L
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        if (playbackMode == HEARTBEAT_PLAYBACK_MODE || playbackMode == ROAMING_PLAYBACK_MODE) playbackMode = 0
        cloudQueue = null
        val queueSongs = if (!song.cloud && sortedSongs.any { it.key == song.key }) sortedSongs else listOf(song)
        val startIndex = queueSongs.indexOfFirst { it.key == song.key }.coerceAtLeast(0)
        activeSongKey = queueSongs[startIndex].key
        pendingPlayKey = activeSongKey
        registerSongs(queueSongs)
        val items = queueSongs.map { mediaItem(it, 0L) }
        playbackMode = when {
            player.repeatMode == Player.REPEAT_MODE_ONE -> 2
            player.shuffleModeEnabled -> 1
            else -> 0
        }
        player.setMediaItems(items, startIndex, targetPosition)
        position = targetPosition
        player.prepare()
        player.play()
        return true
    }
    var lyricsLoading by mutableStateOf(false); private set
    var lyricsMatchSource by mutableStateOf(btm.m.auraplayer.lyrics.LyricsMatchSource.AUTO); private set
    private val lyricRepository get() = app.lyricsRepository
    private var lyricJob: Job? = null
    private var lyricKey: String? = null
    var buffering by mutableStateOf(false); private set
    var collection by mutableStateOf<MusicCollection?>(null); private set
    private val collectionDestinations = mutableStateMapOf<Long, CollectionDestination>()
    private var collectionSerial = 0L
    var activeCollectionId by mutableLongStateOf(0L); private set
    // AuraRoot registers a synchronous handler so opening a playlist pushes its route
    // in the same click frame (no LaunchedEffect round-trip or lost tap during close).
    var onCollectionOpened: ((Long) -> Unit)? = null
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    val collectionDestinationIds get() = collectionDestinations.keys.toSet()
    fun collectionDestination(id: Long) = collectionDestinations[id]
    var directory by mutableStateOf<MusicDirectory?>(null); private set
    var searchQuery by mutableStateOf(""); private set
    var searchResults by mutableStateOf<List<Song>>(emptyList()); private set
    var searching by mutableStateOf(false); private set
    var searchHasMore by mutableStateOf(false); private set
    private var cloudSearchOffset = 0
    private var searchJob: Job? = null
    private var cloudJob: Job? = null
    private var scanJob: Job? = null
    var searchCloud by mutableStateOf(false); private set
    var searchCategory by mutableStateOf(SearchCategory.ALL); private set
    var searchHits by mutableStateOf<List<MusicSearchHit>>(emptyList()); private set
    var searchHistory by mutableStateOf<List<String>>(emptyList()); private set
    private val queries = MutableStateFlow(MusicSearchRequest())
    private var searchRevision = 0
    var cloudLikedIds by mutableStateOf<Set<Long>>(emptySet()); private set
    var cloudLikesReady by mutableStateOf(false); private set
    private var likesJob: Job? = null
    private val liking = mutableSetOf<Long>()
    var followedArtistStates by mutableStateOf<Map<Long, Boolean>>(emptyMap()); private set
    private val followingArtists = mutableSetOf<Long>()
    var subscribedAlbums by mutableStateOf<List<CatalogAlbum>>(emptyList()); private set
    var subscribedAlbumStates by mutableStateOf<Map<String, Boolean>>(emptyMap()); private set
    private val subscribingAlbums = mutableSetOf<String>()
    var subscribedAlbumsLoading by mutableStateOf(false); private set
    var subscribedAlbumsFailed by mutableStateOf(false); private set
    var subscribedAlbumsHasMore by mutableStateOf(false); private set
    private var subscribedAlbumOffset = 0
    private var subscribedAlbumJob: Job? = null
    private val albumTracksCache = object : LinkedHashMap<Pair<String, Long>, List<Song>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Long>, List<Song>>?) = size > 256
    }
    private val attemptedAlbumTrackIds = mutableSetOf<Pair<String, Long>>()
    private var cloudGeneration = 0
    val cloudEnabled get() = !settings.value.cloudDisabled
    internal val showLocalCloudUpload get() = cloudEnabled && settings.value.neteaseShowCloudUpload
    internal var neteaseCloudUploadProgress by mutableStateOf<Pair<Int, Int>?>(null); private set
    private var neteaseCloudUploadJob: Job? = null
    var qqAccount by mutableStateOf<CloudAccount?>(null); private set
    var qqVipInfo by mutableStateOf(CloudVipInfo()); private set
    var savedQqAccounts by mutableStateOf<List<StoredCloudAccount>>(emptyList()); private set
    var qqPlaylists by mutableStateOf<List<CloudPlaylist>>(emptyList()); private set
    var qqSubscribedAlbums by mutableStateOf<List<CatalogAlbum>>(emptyList()); private set
    var qqPurchasedAlbums by mutableStateOf<List<CloudPurchasedAlbum>>(emptyList()); private set
    var qqPurchasedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var qqRecommended by mutableStateOf<List<CloudPlaylist>>(emptyList()); private set
    var qqLoading by mutableStateOf(false); private set
    var qqBusy by mutableStateOf(false); private set
    var qqFailed by mutableStateOf(false); private set
    var qqMessage by mutableStateOf(""); private set
    internal var qqCharts by mutableStateOf<List<QqChartGroup>>(emptyList()); private set
    var qqChartsLoading by mutableStateOf(false); private set
    var qqChartsFailed by mutableStateOf(false); private set
    var qqDiscoverAlbums by mutableStateOf<List<CatalogAlbum>>(emptyList()); private set
    var qqDiscoverAlbumsLoading by mutableStateOf(false); private set
    var qqDiscoverAlbumsFailed by mutableStateOf(false); private set
    private var qqJob: Job? = null
    private var qqAccountJob: Job? = null
    private var qqChartsJob: Job? = null
    private var qqDiscoverAlbumsJob: Job? = null
    private var qqGeneration = 0
    internal var qqDailySongs by mutableStateOf<List<Song>>(emptyList()); private set
    internal var qqNewSongs by mutableStateOf<List<Song>>(emptyList()); private set
    internal var qqCollectedPlaylist by mutableStateOf<QqCollectedPlaylist?>(null); private set
    internal var qqSpotlightLoading by mutableStateOf(false); private set
    private var qqSpotlightLoaded = false
    private var qqSpotlightJob: Job? = null
    private var qqHomePlayJob: Job? = null

    // ---- 酷狗概念版云端 ----
    var kugouAccount by mutableStateOf<CloudAccount?>(null); private set
    var kugouVipInfo by mutableStateOf(CloudVipInfo()); private set
    var kugouPlaylists by mutableStateOf<List<CloudPlaylist>>(emptyList()); private set
    /** Newly created playlists that the server list has not caught up with yet. */
    private var pendingKugouPlaylists: List<CloudPlaylist> = emptyList()
    /** Locally deleted ids; keep them filtered if a stale list response arrives. */
    private val hiddenKugouPlaylistIds = mutableSetOf<String>()
    var kugouSubscribedAlbums by mutableStateOf<List<CatalogAlbum>>(emptyList()); private set
    var kugouPurchasedAlbums by mutableStateOf<List<CloudPurchasedAlbum>>(emptyList()); private set
    var kugouPurchasedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var kugouRecommended by mutableStateOf<List<CloudPlaylist>>(emptyList()); private set
    var kugouLoading by mutableStateOf(false); private set
    var kugouFailed by mutableStateOf(false); private set
    var kugouMessage by mutableStateOf(""); private set
    /** 最近一次「收藏到歌单」失败的补充原因（上游 error_code/msg），供弹层显示。 */
    var kugouAddError by mutableStateOf(""); private set
    internal var kugouCharts by mutableStateOf<List<KugouChart>>(emptyList()); private set
    var kugouChartsLoading by mutableStateOf(false); private set
    var kugouChartsFailed by mutableStateOf(false); private set
    internal var kugouDailySongs by mutableStateOf<List<Song>>(emptyList()); private set
    internal var kugouNewSongs by mutableStateOf<List<Song>>(emptyList()); private set
    internal var kugouGuessSongs by mutableStateOf<List<Song>>(emptyList()); private set
    internal var kugouGuessLoading by mutableStateOf(false); private set
    internal var kugouGuessFailed by mutableStateOf(false); private set
    private var kugouGuessJob: Job? = null
    /** 酷狗私人FM 玻璃卡的预览曲（首页展示用，不自动播放）。 */
    internal var kugouFmPreviewSong by mutableStateOf<Song?>(null); private set
    private var kugouFmPreviewJob: Job? = null
    // 「换一批」时在本地池里轮换：接口本身不带种子，反复请求只会拿到同一批。
    private var kugouGuessPool: List<Song> = emptyList()
    private var kugouGuessCursor: Int = 0
    var kugouHomeLoading by mutableStateOf(false); private set
    /** 酷狗「我喜欢」的 hash 集合；红心状态以它为准。 */
    var kugouLikedHashes by mutableStateOf<Set<String>>(emptySet()); private set
    var kugouLikedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var kugouLikedLoading by mutableStateOf(false); private set
    private var kugouLikedJob: Job? = null
    private var kugouLikedListId: String = ""
    /** hash → 「我喜欢」歌单记录 fileid，取消喜欢时必需。 */
    private val kugouLikedFileIds = mutableMapOf<String, Long>()
    private val kugouLiking = mutableSetOf<String>()

    /** 自己的歌单只能走 listid 接口，这里记住数值 id → listid 的映射。 */
    private val kugouOwnListIds = mutableMapOf<Long, String>()
    /** 收藏来的歌单（别人建的）：global_collection_id → 自己的 listid，取消收藏要用。 */
    private val kugouCollectedListIds = mutableStateMapOf<String, String>()
    /** 正在进行的强制刷新：酷狗列表还在加载时避免了刷新被直接丢弃。 */
    private var pendingKugouRefresh = false
    private var kugouJob: Job? = null
    private var kugouChartsJob: Job? = null
    private var kugouHomeJob: Job? = null
    private var kugouHomePlayJob: Job? = null
    private var kugouGeneration = 0
    private var lastKugouRefreshMs = 0L
    private var lastVipRefreshMs = 0L

    fun refreshKugou(force: Boolean = false) {
        if (!cloudEnabled) return
        if (kugouLoading) { if (force) pendingKugouRefresh = true; return }
        if (!force && System.currentTimeMillis() - lastKugouRefreshMs < KUGOU_REFRESH_TTL_MS) return
        val generation = kugouGeneration
        val loggedIn = app.kugouCookie.isNotBlank()
        kugouLoading = true; kugouFailed = false
        kugouJob = viewModelScope.launch {
            try {
                // 写操作（收藏/取消收藏/新建）后必须绕过本地服务 120s 缓存，否则刷新会拿回旧列表。
                val mine = async { if (loggedIn) runCatching { app.kugou.userPlaylists(1, 60, noCache = force) }.getOrNull() else emptyList() }
                val rec = async { runCatching { app.kugou.recommendedPlaylists(1, 30) }.getOrNull() }
                val vip = async { if (loggedIn) runCatching { app.kugou.vipInfo() }.getOrNull() else CloudVipInfo() }
                val user = async { if (loggedIn) runCatching { app.kugou.account() }.getOrNull() else null }
                val boughtAlbums = async { if (loggedIn) runCatching { app.kugou.purchasedAlbums() }.getOrNull() else emptyList() }
                val boughtSongs = async { if (loggedIn) runCatching { app.kugou.purchasedSongs() }.getOrNull() else emptyList() }
                val mineList = mine.await(); val recList = rec.await()
                val vipInfo = vip.await(); val userInfo = user.await()
                val boughtAlbumList = boughtAlbums.await(); val boughtSongList = boughtSongs.await()
                ensureActive()
                if (generation != kugouGeneration) return@launch
                if (mineList == null && recList == null) {
                    kugouFailed = true
                    kugouMessage = tr("kugou_request_failed", "酷狗请求失败，请检查网络后重试")
                } else {
                    val all = mineList.orEmpty()
                    kugouOwnListIds.clear()
                    val collectedIds = HashMap<String, String>()
                    all.filter { (it.isOwn || it.isLiked) && it.listId.isNotBlank() }
                        .forEach { kugouOwnListIds[it.toCloudPlaylist().id] = it.listId }
                    // 别人的歌单（type=1）：记下 global_collection_id → 自己 listid，供取消收藏用。
                    all.filterNot { it.isOwn || it.isLiked || it.isCollectedAlbum }
                        .filter { it.globalCollectionId.isNotBlank() && it.listId.isNotBlank() }
                        .forEach { collectedIds[it.globalCollectionId] = it.listId }
                    kugouCollectedListIds.clear()
                    kugouCollectedListIds.putAll(collectedIds)
                    val loaded = all.filterNot { it.isCollectedAlbum }.map { it.toCloudPlaylist() }
                        .filterNot { playlist ->
                            hiddenKugouPlaylistIds.contains(playlist.remoteId) ||
                                hiddenKugouPlaylistIds.contains(kugouOwnListIds[playlist.id].orEmpty())
                        }
                    pendingKugouPlaylists = pendingKugouPlaylists.filter { pending ->
                        // A create response without listid leaves remoteId blank;
                        // match that row by name once the server list arrives.
                        val duplicate = if (pending.remoteId.isBlank()) {
                            loaded.any { it.provider == PROVIDER_KUGOU && it.name == pending.name }
                        } else {
                            loaded.any { it.remoteId == pending.remoteId }
                        }
                        !duplicate && !hiddenKugouPlaylistIds.contains(pending.remoteId)
                    }
                    kugouPlaylists = pendingKugouPlaylists + loaded
                    (all.firstOrNull { it.isDef == 2 } ?: all.firstOrNull { it.isLiked })
                        ?.listId?.takeIf { it.isNotBlank() }?.let { kugouLikedListId = it }
                    kugouSubscribedAlbums = all.mapNotNull { it.toCatalogAlbum() }
                    kugouRecommended = recList.orEmpty().map { it.toCloudPlaylist() }
                    vipInfo?.let { kugouVipInfo = it }
                    userInfo?.let { kugouAccount = it }
                    kugouPurchasedAlbums = boughtAlbumList.orEmpty().map { it.toPurchasedAlbum() }
                    kugouPurchasedSongs = boughtSongList.orEmpty().map { it.toSong() }
                    lastKugouRefreshMs = System.currentTimeMillis()
                    refreshKugouLiked()
                    refreshKugouSign()
                    autoKugouSign()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (generation == kugouGeneration) kugouFailed = true }
            finally {
                if (generation == kugouGeneration) {
                    kugouLoading = false
                    if (pendingKugouRefresh) { pendingKugouRefresh = false; refreshKugou(force = true) }
                }
            }
        }
    }

    /** 只刷会员状态：签到/日卡升级后立刻同步，不用等整页刷新；15 分钟内复用缓存。 */
    fun refreshKugouVip(force: Boolean = false) {
        if (!cloudEnabled || app.kugouCookie.isBlank()) return
        if (!force && System.currentTimeMillis() - lastVipRefreshMs < VIP_TTL_MS) return
        viewModelScope.launch {
            val info = runCatching { app.kugou.vipInfo() }.getOrNull() ?: return@launch
            lastVipRefreshMs = System.currentTimeMillis()
            kugouVipInfo = info
        }
    }

    /** 拉取「我喜欢」全量：红心状态、喜欢列表都以酷狗云端为准。 */
    fun refreshKugouLiked(force: Boolean = false) {
        if (!cloudEnabled || kugouLikedLoading) return
        val loggedIn = app.kugouCookie.isNotBlank()
        if (!loggedIn) {
            kugouLikedHashes = emptySet(); kugouLikedSongs = emptyList(); kugouLikedListId = ""; return
        }
        if (!force && kugouLikedSongs.isNotEmpty()) return
        val generation = kugouGeneration
        kugouLikedLoading = true
        kugouLikedJob = viewModelScope.launch {
            try {
                val playlist = app.kugou.likedPlaylist()
                // 「我喜欢」在部分账号下不回 listid：回落到固定位 listid=2，
                // 否则这里会直接把喜欢列表清空（表现为「我喜欢的音乐」歌曲全没了）。
                val listId = playlist?.listId?.takeIf { it.isNotBlank() } ?: KUGOU_LIKED_FALLBACK_LIST_ID
                kugouLikedListId = listId
                val songs = ArrayList<Song>()
                val fileIds = HashMap<String, Long>()
                for (page in 1..10) {
                    val loaded = app.kugou.ownPlaylistSongs(listId, page, 200)
                    if (loaded.items.isEmpty()) break
                    songs += loaded.items.map { it.toSong() }
                    loaded.items.forEach { item ->
                        if (item.fileId > 0L) fileIds[item.hash] = item.fileId
                    }
                    if (!loaded.hasMore) break
                }
                ensureActive()
                if (generation != kugouGeneration) return@launch
                kugouLikedSongs = songs.reversed()
                kugouLikedHashes = songs.mapTo(mutableSetOf()) { it.kugouHash }
                notifyNotificationControlsChanged()
                kugouLikedFileIds.clear()
                kugouLikedFileIds.putAll(fileIds)
                flushPendingLikes()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 保持旧状态，避免红心闪断 */ }
            // 只有当前这一个任务才能复位 loading。以前按 generation 判断：
            // 登录/登出触发 clearKugouState() 会 generation++ 并取消旧任务，旧任务
            // finally 不复位 → kugouLikedLoading 永远为 true → 之后所有刷新都被挡在门外，
            // 「我喜欢的音乐」一直是空的。
            finally { if (kugouLikedJob === coroutineContext[Job]) kugouLikedLoading = false }
        }
    }

    // ---- 签到 ----
    var kugouSignedDays by mutableStateOf<Set<Int>>(emptySet()); private set
    var kugouSigning by mutableStateOf(false); private set
    var kugouSignMessage by mutableStateOf(""); private set
    private var kugouSignLoadedMonth: Int = -1

    /** 本月已签到的日（概念版 svip 记录 + 本地兜底）。 */
    fun refreshKugouSign(force: Boolean = false) {
        if (!cloudEnabled || app.kugouCookie.isBlank()) return
        val month = java.time.LocalDate.now().monthValue
        if (!force && kugouSignLoadedMonth == month && kugouSignedDays.isNotEmpty()) return
        viewModelScope.launch {
            val remote = runCatching { app.kugou.signedDaysOfMonth() }.getOrDefault(emptySet())
            ensureActive()
            kugouSignLoadedMonth = month
            kugouSignedDays = remote + localKugouSignedDays()
        }
    }

    private fun localKugouSignedDays(): Set<Int> {
        val today = java.time.LocalDate.now()
        val prefs = app.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE)
        val raw = prefs.getString("kugouSignedDays", "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.split(',').mapNotNull { token ->
            runCatching { java.time.LocalDate.parse(token) }.getOrNull()
                ?.takeIf { it.year == today.year && it.month == today.month }
                ?.dayOfMonth
        }.toSet()
    }

    private fun markLocalKugouSigned(date: java.time.LocalDate) {
        val prefs = app.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE)
        val existing = prefs.getString("kugouSignedDays", "").orEmpty()
            .split(',').filter { it.isNotBlank() }.toMutableSet()
        existing += date.toString()
        prefs.edit().putString("kugouSignedDays", existing.joinToString(",")).apply()
    }

    /** 自动签到：每天首次进入时静默领取畅听 VIP 并升级概念版。 */
    fun autoKugouSign() {
        if (!cloudEnabled || app.kugouCookie.isBlank()) return
        val today = java.time.LocalDate.now()
        val prefs = app.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE)
        if (prefs.getString("kugouAutoSignDay", "") == today.toString()) return
        prefs.edit().putString("kugouAutoSignDay", today.toString()).apply()
        viewModelScope.launch {
            runCatching {
                app.kugou.claimDayVip(today.toString())
                app.kugou.upgradeDayVip()
            }
            markLocalKugouSigned(today)
            refreshKugouSign(force = true)
        }
    }

    /** 手动签到：两步都走，失败给出提示。 */
    fun kugouSignIn() {
        if (kugouSigning || app.kugouCookie.isBlank()) { error = tr("kugou_login_required", "请先登录酷狗概念版"); return }
        kugouSigning = true
        kugouSignMessage = ""
        val today = java.time.LocalDate.now()
        viewModelScope.launch {
            try {
                val claim = app.kugou.claimDayVip(today.toString())
                val upgrade = app.kugou.upgradeDayVip()
                val verifyCode = claim?.optInt("error_code", 0) ?: 0
                val failed = claim == null && upgrade == null
                if (verifyCode == 20028) {
                    kugouSignMessage = tr("kugou_sign_verify", "签到需要安全验证，请先在酷狗 App 完成一次签到")
                } else if (failed) kugouSignMessage = tr("kugou_sign_failed", "签到失败，请稍后重试")
                else {
                    markLocalKugouSigned(today)
                    kugouSignedDays = kugouSignedDays + today.dayOfMonth
                    kugouSignMessage = tr("kugou_sign_done", "签到成功，已领取今日会员")
                }
                refreshKugouSign(force = true)
                refreshKugou(force = true)
                refreshKugouVip(force = true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { kugouSignMessage = tr("kugou_sign_failed", "签到失败，请稍后重试") }
            finally { kugouSigning = false }
        }
    }

    // ---- 歌单管理 / 导入 ----
    var kugouPlaylistBusy by mutableStateOf(false); private set
    var kugouImportBusy by mutableStateOf(false); private set

    fun kugouCreatePlaylist(name: String, onResult: (Boolean) -> Unit) {
        kugouCreatePlaylistInternal(name, null, onResult)
    }

    /** Create a playlist and put the current song into it once the server returns the list id. */
    fun kugouCreatePlaylistAndAddSong(name: String, song: Song, onResult: (Boolean) -> Unit) {
        kugouCreatePlaylistInternal(name, song, onResult)
    }

    private fun kugouCreatePlaylistInternal(name: String, songToAdd: Song?, onResult: (Boolean) -> Unit) {
        if (kugouPlaylistBusy) return
        val clean = name.trim()
        if (clean.isBlank()) { onResult(false); return }
        // Insert the row before the network request. The old flow waited for the
        // create API (and then another refresh) before the list could show anything.
        val tempId = -System.currentTimeMillis().coerceAtLeast(1L)
        val placeholder = CloudPlaylist(
            id = tempId,
            name = clean,
            count = 0,
            artwork = "",
            creatorId = kugouAccount?.userId ?: 0L,
            provider = PROVIDER_KUGOU,
            remoteId = "",
        )
        pendingKugouPlaylists = listOf(placeholder) + pendingKugouPlaylists
        kugouPlaylists = listOf(placeholder) + kugouPlaylists
        kugouPlaylistBusy = true
        // Close the dialog immediately; the row is already on screen.
        onResult(true)
        viewModelScope.launch {
            val listId = runCatching { app.kugou.createPlaylist(clean) }.getOrNull()
            if (listId == null) {
                pendingKugouPlaylists = pendingKugouPlaylists.filterNot { it.id == tempId }
                kugouPlaylists = kugouPlaylists.filterNot { it.id == tempId }
                kugouMessage = tr("kugou_playlist_create_failed", "新建歌单失败，请确认登录状态后重试")
                kugouPlaylistBusy = false
                onResult(false)
                return@launch
            }
            // Some accounts create successfully but the endpoint omits listid.
            // Keep the optimistic row and resolve it by name after the refresh
            // instead of deleting it and making the row flash out of existence.
            if (listId.isBlank()) {
                kugouMessage = tr("kugou_playlist_created", "歌单已创建")
                kugouPlaylistBusy = false
                kotlinx.coroutines.delay(1000)
                refreshKugou(force = true)
                refreshKugouLiked(force = true)
                if (songToAdd != null) {
                    val resolved = runCatching {
                        app.kugou.userPlaylists(1, 60).firstOrNull { it.isOwn && it.name == clean }
                    }.getOrNull()
                    val resolvedListId = resolved?.listId.orEmpty()
                    if (resolvedListId.isNotBlank()) {
                        runCatching { app.kugou.addLikedTrack(resolvedListId, kugouSongWithDetails(songToAdd)) }
                        refreshKugou(force = true)
                    }
                }
                return@launch
            }
            val stableId = listId.toLongOrNull() ?: listId.hashCode().toLong()
            val created = placeholder.copy(
                id = stableId,
                remoteId = listId,
                count = if (songToAdd != null) 1 else placeholder.count,
            )
            kugouOwnListIds[stableId] = listId
            hiddenKugouPlaylistIds.remove(listId)
            pendingKugouPlaylists = pendingKugouPlaylists.map { if (it.id == tempId) created else it }
            kugouPlaylists = kugouPlaylists.map { if (it.id == tempId) created else it }
            kugouMessage = tr("kugou_playlist_created", "歌单已创建")
            kugouPlaylistBusy = false
            if (songToAdd != null) {
                val added = runCatching { app.kugou.addLikedTrack(listId, kugouSongWithDetails(songToAdd)) }.getOrDefault(false)
                if (!added) kugouMessage = tr("kugou_playlist_add_failed", "歌单已创建，但歌曲添加失败")
            }
            // Let the local row render first; a server refresh that arrives immediately
            // can still return the pre-create list on some accounts.
            kotlinx.coroutines.delay(1200)
            refreshKugou(force = true)
            refreshKugouLiked(force = true)
        }
    }

    /** True for a self-created Kugou playlist, including the optimistic row. */
    fun isKugouOwnPlaylist(playlist: CloudPlaylist): Boolean =
        playlist.provider == PROVIDER_KUGOU && (
            // 乐观插入的占位行 remoteId 为空；不能用 id < 0 判断：非纯数字的
            // global_collection_id 经 hashCode 后约一半是负数，会把收藏来的歌单误判成自建。
            playlist.remoteId.isBlank() || kugouOwnListIds.containsKey(playlist.id)
        )

    /** Add a Kugou song to one of the user's own Kugou playlists. */
    fun kugouAddSongToPlaylist(playlist: CloudPlaylist, song: Song, complete: (Boolean) -> Unit = {}) {
        if (!song.isKugou || playlist.provider != PROVIDER_KUGOU) { complete(false); return }
        kugouAddError = ""
        viewModelScope.launch {
            // 自己的歌单只能走 listid 接口。映射可能因刷新丢失，或者 remoteId 是
            // global_collection_id（非纯数字），这里逐级兜底，必要时重新拉取用户歌单。
            var listId = resolveKugouListId(playlist)
            if (listId.isBlank()) listId = resolveKugouListIdFromServer(playlist)
            if (listId.isBlank()) {
                kugouAddError = tr("kugou_playlist_not_writable", "该歌单不是自建歌单，无法添加歌曲")
                kugouMessage = tr("kugou_playlist_add_failed", "添加到歌单失败")
                complete(false)
                return@launch
            }
            val payload = kugouSongWithDetails(song)
            val ok = runCatching { app.kugou.addLikedTrack(listId, payload) }.getOrDefault(false)
            if (ok) {
                kugouPlaylists = kugouPlaylists.map { if (it.id == playlist.id) it.copy(count = it.count + 1) else it }
                pendingKugouPlaylists = pendingKugouPlaylists.map { if (it.id == playlist.id) it.copy(count = it.count + 1) else it }
            } else {
                kugouAddError = app.kugou.lastAddError
                kugouMessage = tr("kugou_playlist_add_failed", "添加到歌单失败")
            }
            complete(ok)
        }
    }

    /** 批量把酷狗歌曲加入用户自建的酷狗歌单（多选「收藏到歌单」按当前音源走酷狗接口）。 */
    fun kugouAddSongsToPlaylist(playlist: CloudPlaylist, tracks: List<Song>, complete: (Boolean) -> Unit = {}) {
        val kugouSongs = tracks.filter { it.isKugou }.distinctBy { it.key }
        if (kugouSongs.isEmpty() || playlist.provider != PROVIDER_KUGOU) { complete(false); return }
        kugouAddError = ""
        viewModelScope.launch {
            var listId = resolveKugouListId(playlist)
            if (listId.isBlank()) listId = resolveKugouListIdFromServer(playlist)
            if (listId.isBlank()) {
                kugouAddError = tr("kugou_playlist_not_writable", "该歌单不是自建歌单，无法添加歌曲")
                kugouMessage = tr("kugou_playlist_add_failed", "添加到歌单失败")
                complete(false)
                return@launch
            }
            var added = 0
            var failedDetail = ""
            for (song in kugouSongs) {
                val payload = runCatching { kugouSongWithDetails(song) }.getOrDefault(song)
                val ok = runCatching { app.kugou.addLikedTrack(listId, payload) }.getOrDefault(false)
                if (ok) added++ else {
                    failedDetail = app.kugou.lastAddError
                    break
                }
            }
            if (added > 0) {
                kugouPlaylists = kugouPlaylists.map { if (it.id == playlist.id) it.copy(count = it.count + added) else it }
                pendingKugouPlaylists = pendingKugouPlaylists.map { if (it.id == playlist.id) it.copy(count = it.count + added) else it }
            }
            if (added == kugouSongs.size) {
                complete(true)
            } else {
                kugouAddError = failedDetail
                kugouMessage = tr("kugou_playlist_add_failed", "添加到歌单失败")
                complete(false)
            }
        }
    }

    private fun resolveKugouListId(playlist: CloudPlaylist): String {
        kugouOwnListIds[playlist.id].orEmpty().takeIf { it.isNotBlank() }?.let { return it }
        val remote = playlist.remoteId
        // listid 一定是纯数字；global_collection_id（形如 xxx_userid_listid）不能直接当 listid 用。
        return if (remote.isNotBlank() && remote.all(Char::isDigit)) remote else ""
    }

    private suspend fun resolveKugouListIdFromServer(playlist: CloudPlaylist): String {
        val all = runCatching { app.kugou.userPlaylists(1, 60) }.getOrNull().orEmpty()
        // 只有自建（或「我喜欢」）歌单才能 add_song；收藏来的歌单（type=1）上游必定拒绝。
        val writable = all.filter { (it.isOwn || it.isLiked) && it.listId.isNotBlank() }
        writable.forEach { kugouOwnListIds[it.toCloudPlaylist().id] = it.listId }
        val match = writable.firstOrNull { it.globalCollectionId == playlist.remoteId }
            ?: writable.firstOrNull { it.toCloudPlaylist().id == playlist.id }
            ?: writable.firstOrNull { it.name == playlist.name }
        return match?.listId.orEmpty()
    }

    /** 部分列表（如「我喜欢的」）只回 hash，缺 album_audio_id 时添歌会被上游拒绝，先补一次详情。 */
    private suspend fun kugouSongWithDetails(song: Song): Song {
        val hash = song.kugouHash
        if (hash.isBlank()) return song
        // album_audio_id（MixSongID）拼在 uri 的查询参数里，不是独立字段。
        val audioId = song.kugouAlbumAudioId
        val albumId = song.albumRemoteId
        if (audioId.isNotBlank() && audioId != "0" && albumId.isNotBlank() && albumId != "0") return song
        val detail = runCatching { app.kugou.songsDetails(listOf(hash))[hash] }.getOrNull() ?: return song
        var filled = song.filledFrom(detail.toSong())
        // filledFrom 只补 albumRemoteId，不会动 uri；把详情里的 album_audio_id 写回 uri，
        // 否则 trackAddData 第 4 段永远是 0，上游会拒绝添加。
        val filledAudioId = audioId.takeIf { it.isNotBlank() && it != "0" } ?: detail.albumAudioId
        if (filledAudioId.isNotBlank() && filledAudioId != audioId) {
            val ref = runCatching { android.net.Uri.parse(song.uri).getQueryParameter("lyricRef") }.getOrNull()
                .orEmpty().ifBlank { detail.lyricRef }
            filled = filled.copy(uri = buildString {
                append("aura://kugou/").append(hash)
                append("?albumAudioId=").append(java.net.URLEncoder.encode(filledAudioId, "UTF-8"))
                if (ref.isNotEmpty()) append("&lyricRef=").append(java.net.URLEncoder.encode(ref, "UTF-8"))
            })
        }
        val filledAlbumId = if (albumId.isBlank() || albumId == "0") detail.albumId else albumId
        if (filledAlbumId.isNotBlank() && filledAlbumId != filled.albumRemoteId) {
            filled = filled.copy(albumRemoteId = filledAlbumId)
        }
        return filled
    }

    /** 管理接口（改名/删除/取消收藏）只认 listid，不是 global_collection_id。 */
    fun kugouManageListId(playlist: CloudPlaylist): String =
        kugouOwnListIds[playlist.id]
            ?: kugouCollectedListIds[playlist.remoteId].orEmpty().ifBlank { null }
            ?: playlist.remoteId

    fun kugouRenamePlaylist(remoteId: String, name: String, onResult: (Boolean) -> Unit) {
        if (kugouPlaylistBusy || remoteId.isBlank() || name.isBlank()) return
        kugouPlaylistBusy = true
        viewModelScope.launch {
            val ok = runCatching { app.kugou.renamePlaylist(remoteId, name) }.getOrDefault(false)
            if (ok) refreshKugou(force = true) else kugouMessage = tr("kugou_playlist_rename_failed", "重命名失败")
            kugouPlaylistBusy = false
            onResult(ok)
        }
    }

    fun kugouDeletePlaylist(remoteId: String, collected: Boolean = false, onResult: (Boolean) -> Unit) {
        if (kugouPlaylistBusy || remoteId.isBlank()) return
        val before = kugouPlaylists
        val matches = before.filter {
            it.remoteId == remoteId || kugouManageListId(it) == remoteId
        }
        hiddenKugouPlaylistIds.add(remoteId)
        matches.forEach { playlist ->
            hiddenKugouPlaylistIds.add(playlist.remoteId)
            kugouOwnListIds[playlist.id]?.let(hiddenKugouPlaylistIds::add)
        }
        kugouPlaylists = before.filterNot { it in matches }
        kugouPlaylistBusy = true
        // Remove the row immediately and close the confirmation sheet; a server
        // failure restores the old list below.
        onResult(true)
        viewModelScope.launch {
            val ok = runCatching { app.kugou.deletePlaylist(remoteId, collected) }.getOrDefault(false)
            if (ok) {
                kugouMessage = if (collected) tr("kugou_uncollect_done", "已取消收藏")
                    else tr("kugou_playlist_deleted", "歌单已删除")
                kugouPlaylistBusy = false
                kotlinx.coroutines.delay(900)
                refreshKugou(force = true)
            } else {
                hiddenKugouPlaylistIds.remove(remoteId)
                matches.forEach { playlist ->
                    hiddenKugouPlaylistIds.remove(playlist.remoteId)
                    kugouOwnListIds[playlist.id]?.let(hiddenKugouPlaylistIds::remove)
                }
                kugouPlaylists = (before + kugouPlaylists).distinctBy { it.id }
                kugouMessage = if (collected) tr("kugou_uncollect_failed", "取消收藏失败")
                    else tr("kugou_playlist_delete_failed", "删除歌单失败")
                kugouPlaylistBusy = false
                onResult(false)
            }
        }
    }

    // ---- 收藏别人的歌单 ----

    /** 这个歌单是否已经在我账号里（收藏过）。读 [kugouPlaylists] 保证 UI 能重组。 */
    fun isKugouCollected(globalCollectionId: String): Boolean {
        if (globalCollectionId.isBlank()) return false
        if (globalCollectionId in kugouCollectedListIds) return true
        return kugouPlaylists.any { it.remoteId == globalCollectionId && !isKugouOwned(it) }
    }

    fun isKugouOwned(playlist: CloudPlaylist): Boolean {
        if (playlist.specialType == 5) return true
        if (playlist.provider != PROVIDER_KUGOU) return false
        if (kugouOwnListIds.containsKey(playlist.id)) return true
        // 刚新建、远程 listid 还没回填的占位行。
        if (playlist.remoteId.isBlank()) return true
        // 明确在「收藏来的歌单」映射里：收藏歌单（type=1）不能改名/删除。
        if (playlist.remoteId in kugouCollectedListIds) return false
        // 只有列表外的公开歌单（搜索/推荐/外链）才退回按创建者判断；
        // /user/playlist 里收藏歌单的 creatorId 也会等于自己，不能用于列表内歌单。
        val owner = kugouAccount?.userId ?: 0L
        return owner > 0L && playlist.creatorId == owner
    }

    /** 收藏 / 取消收藏别人的歌单，成功后刷新我的歌单。 */
    fun toggleKugouCollect(playlist: CloudPlaylist, onResult: (Boolean) -> Unit = {}) {
        if (kugouPlaylistBusy) return
        if (app.kugouCookie.isBlank()) { error = tr("kugou_login_required", "请先登录酷狗概念版"); onResult(false); return }
        val gcid = playlist.remoteId
        if (gcid.isBlank()) { onResult(false); return }
        kugouPlaylistBusy = true
        viewModelScope.launch {
            // 以 UI 判定为准，避免刷新竞态期间把「已收藏」误当成未收藏再次调用收藏接口。
            val collected = isKugouCollected(gcid)
            val targetListId = kugouCollectedListIds[gcid].orEmpty()
            if (collected && targetListId.isBlank()) {
                kugouPlaylistBusy = false
                refreshKugou(force = true)
                error = tr("kugou_uncollect_failed", "取消收藏失败，请稍后重试")
                onResult(false)
                return@launch
            }
            var newListId: String? = null
            val ok = runCatching {
                if (collected) {
                    if (targetListId.isBlank()) false else app.kugou.deletePlaylist(targetListId, collected = true)
                } else {
                    app.kugou.collectPlaylist(playlist.name, gcid).also { newListId = it } != null
                }
            }.getOrDefault(false)
            if (ok) {
                if (collected) {
                    kugouCollectedListIds.remove(gcid)
                    kugouPlaylists = kugouPlaylists.filterNot { it.provider == PROVIDER_KUGOU && it.remoteId == gcid }
                } else {
                    kugouCollectedListIds[gcid] = newListId.orEmpty()
                    if (kugouPlaylists.none { it.provider == PROVIDER_KUGOU && it.remoteId == gcid }) {
                        kugouPlaylists = kugouPlaylists + playlist.copy(
                            remoteId = gcid,
                            provider = PROVIDER_KUGOU,
                        )
                    }
                }
                kugouMessage = if (collected) tr("kugou_uncollected", "已取消收藏") else tr("kugou_collected", "已收藏到我的歌单")
                refreshKugou(force = true)
            } else {
                val failed = if (collected) tr("kugou_uncollect_failed", "取消收藏失败")
                else tr("kugou_collect_failed", "收藏失败，请稍后重试")
                kugouMessage = failed
                error = failed
            }
            kugouPlaylistBusy = false
            onResult(ok)
        }
    }

    fun importKugouPlaylist(url: String, onResult: (Boolean) -> Unit) {
        if (kugouImportBusy) return
        val link = url.trim()
        if (link.isBlank()) { onResult(false); return }
        kugouImportBusy = true
        kugouMessage = ""
        viewModelScope.launch {
            var ok = false
            try {
                val taskId = app.kugou.importPlaylist(link)
                if (taskId.isNullOrBlank()) {
                    kugouMessage = tr("kugou_import_failed", "导入失败，请检查歌单链接是否有效")
                    return@launch
                }
                kugouMessage = tr("kugou_import_processing", "正在导入歌单…")
                // QQ / 网易云 / 酷狗 links all go through Kugou's import task. The old code
                // returned after submitting, so users saw no result and assumed it failed.
                repeat(50) {
                    delay(1200)
                    val entry = runCatching { app.kugou.importTaskEntry(taskId) }.getOrNull()
                    val status = entry?.optInt("status", entry.optInt("task_status", -1)) ?: -1
                    if (status == 3) {
                        ok = true
                        kugouMessage = tr("kugou_import_success", "导入成功，歌单已加入酷狗")
                        refreshKugou(force = true)
                        refreshKugouLiked(force = true)
                        return@launch
                    }
                    if (status >= 10) {
                        kugouMessage = tr("kugou_import_failed_status", "导入失败（状态码 %s），请确认链接公开可访问").format(status)
                        return@launch
                    }
                }
                kugouMessage = tr("kugou_import_timeout", "导入仍在处理中，请稍后下拉刷新歌单")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                kugouMessage = tr("kugou_import_failed", "导入失败，请检查歌单链接是否有效")
            } finally {
                kugouImportBusy = false
                onResult(ok)
            }
        }
    }

    // ---- 搜索联想 ----
    var kugouSuggestions by mutableStateOf<List<String>>(emptyList()); private set
    private var kugouSuggestJob: Job? = null

    fun updateKugouSuggestions(query: String) {
        kugouSuggestJob?.cancel()
        val keyword = query.trim()
        kugouSuggestions = emptyList()
        if (keyword.length < 1) return
        kugouSuggestJob = viewModelScope.launch {
            delay(220)
            val list = runCatching { app.kugou.searchSuggest(keyword) }.getOrDefault(emptyList())
            ensureActive()
            kugouSuggestions = list
        }
    }

    /**
     * 星标 = 酷狗「我喜欢」。对齐 md3Music 的语义：本地先落地、后台同步，
     * 同步失败只提示不回滚 —— 否则网络抖动或接口判定偏差会让星标瞬间弹回，
     * 用户看到的就是「点了没反应」。
     */
    private fun setKugouLiked(song: Song, liked: Boolean) {
        val hash = song.kugouHash
        if (hash.isBlank()) { kugouMessage = tr("kugou_like_failed", "同步到酷狗失败，请稍后重试"); return }
        if (app.kugouCookie.isBlank()) { error = tr("kugou_login_required", "请先登录酷狗概念版"); return }
        if (!kugouLiking.add(hash)) return
        kugouLikedHashes = if (liked) kugouLikedHashes + hash else kugouLikedHashes - hash
        notifyNotificationControlsChanged()
        kugouLikedSongs = if (liked) listOf(song) + kugouLikedSongs.filterNot { it.kugouHash == hash }
        else kugouLikedSongs.filterNot { it.kugouHash == hash }
        // 重新收藏会生成新的歌单记录，旧 fileid 随之作废（沿用会静默删不掉）。
        kugouLikedFileIds.remove(hash)
        val prefs = app.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE)
        val generation = kugouGeneration
        viewModelScope.launch {
            try {
                val listId = kugouLikedListId.ifBlank { app.kugou.likedPlaylist()?.listId.orEmpty() }
                    // listid=2 是酷狗「我喜欢」的固定位，反查失败时仍然能写进去。
                    .ifBlank { KUGOU_LIKED_FALLBACK_LIST_ID }
                val ok = if (liked) app.kugou.addLikedTrack(listId, kugouSongWithDetails(song))
                else app.kugou.removeLikedTrack(listId, hash)
                if (generation != kugouGeneration) return@launch
                kugouLikedListId = listId
                if (!ok) {
                    KugouSyncQueue.enqueue(prefs, hash, liked, song)
                    kugouMessage = tr("kugou_like_failed", "同步到酷狗失败，请稍后重试")
                    return@launch
                }
                KugouSyncQueue.markSynced(prefs, hash)
                // 喜欢歌单内容已变化，同步计数与已打开的详情页
                kugouPlaylists = kugouPlaylists.map {
                    if (it.provider == PROVIDER_KUGOU && it.specialType == 5) {
                        it.copy(count = (it.count + if (liked) 1 else -1).coerceAtLeast(0))
                    } else it
                }
                cloudContents.values.filter { it.playlist.provider == PROVIDER_KUGOU && it.playlist.specialType == 5 }
                    .forEach { content ->
                        content.songs = if (liked) (listOf(song) + content.songs).distinctBy { it.key }
                        else content.songs.filterNot { it.kugouHash == hash }
                        content.total = content.songs.size
                    }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (generation == kugouGeneration) {
                    KugouSyncQueue.enqueue(prefs, hash, liked, song)
                    kugouMessage = tr("kugou_like_failed", "同步到酷狗失败，请稍后重试")
                }
            } finally { kugouLiking.remove(hash) }
        }
    }

    /** 重试本地未同步成功的喜欢/取消喜欢；远程已一致的操作直接清队列。 */
    private fun flushPendingLikes() {
        val pending = KugouSyncQueue.pending(app.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE))
        if (pending.isEmpty()) return
        val prefs = app.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE)
        viewModelScope.launch {
            val listId = kugouLikedListId.ifBlank {
                app.kugou.likedPlaylist()?.listId.orEmpty().ifBlank { KUGOU_LIKED_FALLBACK_LIST_ID }
            }
            pending.forEach { op ->
                ensureActive()
                val alreadyLiked = op.hash in kugouLikedHashes
                val success = runCatching {
                    when {
                        op.liked && !alreadyLiked && op.song != null -> app.kugou.addLikedTrack(listId, op.song)
                        !op.liked && alreadyLiked -> app.kugou.removeLikedTrack(listId, op.hash)
                        else -> true
                    }
                }.getOrDefault(false)
                if (success) KugouSyncQueue.markSynced(prefs, op.hash)
            }
        }
    }

    fun refreshKugouCharts(force: Boolean = false) {
        if (!cloudEnabled || kugouChartsLoading || (!force && kugouCharts.isNotEmpty())) return
        kugouChartsLoading = true
        kugouChartsFailed = false
        kugouChartsJob = viewModelScope.launch {
            try {
                val charts = app.kugou.charts()
                // 榜单接口不带歌时补拉前三首，首页卡片才有歌曲预览。
                val filled = charts.map { chart ->
                    if (chart.tracks.isNotEmpty() || chart.id.isBlank()) chart
                    else {
                        val preview = runCatching {
                            app.kugou.chartSongs(chart.id, 1, 3).items.map {
                                NeteaseChartTrackPreview(it.title, it.artist)
                            }
                        }.getOrDefault(emptyList())
                        if (preview.isEmpty()) chart else chart.copy(tracks = preview)
                    }
                }
                kugouCharts = filled
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { kugouChartsFailed = true }
            finally { if (isActive) kugouChartsLoading = false }
        }
    }

    /** 心动：个性化推荐歌曲，失败时保留旧列表并置失败标记。 */
    fun refreshKugouGuess(force: Boolean = false) {
        if (!cloudEnabled) return
        if (!force && kugouGuessSongs.isNotEmpty()) return
        if (kugouGuessLoading) return
        kugouGuessLoading = true
        kugouGuessFailed = false
        kugouGuessJob = viewModelScope.launch {
            try {
                val fresh = runCatching { app.kugou.guessSongs().map { it.toSong() } }.getOrNull()
                if (!fresh.isNullOrEmpty()) {
                    registerSongs(fresh)
                    kugouGuessPool = (kugouGuessPool + fresh).distinctBy { it.key }
                }
                // 池子太小轮不起来，补一批新歌速递当候选，保证每次换一批都有变化。
                if (kugouGuessPool.size < KUGOU_GUESS_PAGE * 2) {
                    val extra = runCatching { app.kugou.newSongs(1, 30).items.map { it.toSong() } }.getOrNull()
                    if (!extra.isNullOrEmpty()) {
                        registerSongs(extra)
                        kugouGuessPool = (kugouGuessPool + extra).distinctBy { it.key }
                    }
                }
                // 「我喜欢的音乐」穿插进心动池：每几首在线推荐夹一首喜欢的歌，翻页时也能轮到。
                val likedPool = kugouLikedPool()
                if (likedPool.isNotEmpty()) {
                    kugouGuessPool = interleaveLiked(kugouGuessPool, likedPool, every = 3)
                    registerSongs(kugouGuessPool)
                }
                if (kugouGuessPool.isEmpty()) {
                    kugouGuessFailed = true
                } else {
                    kugouGuessCursor = (kugouGuessCursor + KUGOU_GUESS_PAGE) % kugouGuessPool.size
                    val window = (0 until minOf(KUGOU_GUESS_PAGE, kugouGuessPool.size))
                        .map { kugouGuessPool[(kugouGuessCursor + it) % kugouGuessPool.size] }
                    kugouGuessSongs = window
                    kugouGuessFailed = false
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { kugouGuessFailed = kugouGuessPool.isEmpty() }
            finally { if (isActive) kugouGuessLoading = false }
        }
    }

    /** 每日推荐（需登录）与新歌速递。 */
    fun refreshKugouHome(force: Boolean = false) {
        if (!cloudEnabled || kugouHomeLoading) return
        val hidden = settings.value.homeLayout(btm.m.auraplayer.data.HomeSectionTarget.KUGOU).hidden
        val needDaily = "daily_radar" !in hidden
        val needFresh = "singles" !in hidden
        if (!needDaily && !needFresh) return
        val loggedIn = app.kugouCookie.isNotBlank()
        val dailyLoaded = !needDaily || !loggedIn || kugouDailySongs.isNotEmpty()
        val freshLoaded = !needFresh || kugouNewSongs.isNotEmpty()
        if (!force && dailyLoaded && freshLoaded) return
        kugouHomeLoading = true
        kugouHomeJob = viewModelScope.launch {
            try {
                val daily = async { if (loggedIn && needDaily) runCatching { app.kugou.dailySongs().map { it.toSong() } }.getOrNull() else null }
                val fresh = async { if (needFresh) runCatching { app.kugou.newSongs(1, 30).items.map { it.toSong() } }.getOrNull() else null }
                val dailyList = daily.await(); val freshList = fresh.await()
                ensureActive()
                if (dailyList != null) kugouDailySongs = dailyList
                if (freshList != null) kugouNewSongs = freshList
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
            finally { if (isActive) kugouHomeLoading = false }
        }
    }

    private fun kugouChartContent(chart: KugouChart) = CloudPlaylistContent(
        CloudPlaylist(KugouIds.numeric(chart.id), chart.name, chart.count, chart.artwork,
            provider = PROVIDER_KUGOU, remoteId = chart.id),
        "kugou_chart", chart.id,
    )

    private fun kugouHomeContent(source: String, title: String, artwork: String) = CloudPlaylistContent(
        CloudPlaylist(KugouIds.numeric(source), title, 0, artwork, provider = PROVIDER_KUGOU, remoteId = source),
        source, source,
    )

    internal fun openKugouChart(chart: KugouChart) {
        if (!cloudEnabled) return
        val content = kugouChartContent(chart)
        pushCollection(MusicCollection("cloud:kugou:chart:${chart.id}", chart.name, "", emptyList(), chart.artwork), content)
        loadCloudSongs(content)
    }

    internal fun playKugouChart(chart: KugouChart) = playKugouHomeCollection(kugouChartContent(chart))

    internal fun playKugouHomePlaylist(playlist: CloudPlaylist) = playKugouHomeCollection(CloudPlaylistContent(playlist))

    internal fun openKugouDaily() {
        if (!cloudEnabled) return
        val title = tr("daily_recommend", "每日推荐")
        val content = kugouHomeContent("kugou_daily", title, kugouDailySongs.firstOrNull()?.artwork.orEmpty())
        pushCollection(MusicCollection("cloud:kugou:daily", title, "", emptyList(), content.playlist.artwork), content)
        loadCloudSongs(content)
    }

    internal fun playKugouDaily() = playKugouHomeCollection(
        kugouHomeContent("kugou_daily", tr("daily_recommend", "每日推荐"), kugouDailySongs.firstOrNull()?.artwork.orEmpty()),
    )

    internal fun openKugouNew() {
        if (!cloudEnabled) return
        val title = tr("new_songs", "新歌速递")
        val content = kugouHomeContent("kugou_new", title, kugouNewSongs.firstOrNull()?.artwork.orEmpty())
        pushCollection(MusicCollection("cloud:kugou:new", title, "", emptyList(), content.playlist.artwork), content)
        loadCloudSongs(content)
    }

    internal fun playKugouNew() = playKugouHomeCollection(
        kugouHomeContent("kugou_new", tr("new_songs", "新歌速递"), kugouNewSongs.firstOrNull()?.artwork.orEmpty()),
    )

    private fun playKugouHomeCollection(content: CloudPlaylistContent) {
        if (!cloudEnabled) return
        kugouHomePlayJob?.cancel()
        loadCloudSongs(content, onLoaded = { tracks -> playCollection(tracks, 0, content) })
        kugouHomePlayJob = content.job
    }

    private fun clearKugouState() {
        kugouJob?.cancel(); kugouLikedJob?.cancel(); kugouChartsJob?.cancel(); kugouHomeJob?.cancel(); kugouHomePlayJob?.cancel()
        kugouGuessJob?.cancel(); kugouFmPreviewJob?.cancel(); kugouFmPreviewJob = null
        kugouGeneration++
        kugouLoading = false; kugouFailed = false; kugouMessage = ""; pendingKugouRefresh = false
        kugouAccount = null; kugouVipInfo = CloudVipInfo()
        kugouPlaylists = emptyList(); pendingKugouPlaylists = emptyList(); kugouPlaylistBusy = false
        kugouSubscribedAlbums = emptyList()
        kugouPurchasedAlbums = emptyList(); kugouPurchasedSongs = emptyList()
        kugouRecommended = emptyList(); kugouDailySongs = emptyList(); kugouNewSongs = emptyList()
        kugouCharts = emptyList(); kugouChartsLoading = false; kugouChartsFailed = false
        kugouGuessSongs = emptyList(); kugouGuessPool = emptyList(); kugouGuessCursor = 0
        kugouGuessLoading = false; kugouGuessFailed = false; kugouFmPreviewSong = null
        kugouOwnListIds.clear()
        // 换号登录/登出时必须把「我喜欢」也一起清掉并复位 loading，
        // 否则旧账号的红心/歌曲串到新账号，或 loading 卡死导致新账号永远拉不到喜欢列表。
        kugouLikedLoading = false
        kugouLikedSongs = emptyList(); kugouLikedHashes = emptySet(); kugouLikedListId = ""
        kugouLikedFileIds.clear(); kugouCollectedListIds.clear()
    }

    internal fun refreshQqSpotlight(force: Boolean = false) {
        if (!cloudEnabled || qqSpotlightLoading || (!force && qqSpotlightLoaded)) return
        val api = qqApiSnapshot()
        val hasSession = app.qqCookie.isNotBlank() || api.usingCustomEndpoint && qqAccount != null
        qqSpotlightLoading = true
        qqSpotlightJob = viewModelScope.launch {
            try {
                val daily = async {
                    if (hasSession) cloudSection { api.dailySongs() } else emptyList()
                }
                val collected = async { cloudSection { api.mostCollectedPlaylist() } }
                val new = async { cloudSection { api.newSongs() } }
                daily.await()?.let { qqDailySongs = it }
                qqCollectedPlaylist = collected.await() ?: qqCollectedPlaylist
                new.await()?.let { qqNewSongs = it }
                qqSpotlightLoaded = qqNewSongs.isNotEmpty() && qqCollectedPlaylist != null &&
                    (!hasSession || qqDailySongs.isNotEmpty())
            } finally {
                if (isActive) qqSpotlightLoading = false
            }
        }
    }

    internal suspend fun loadQqRecommendedSingles(refresh: Int, previous: Set<String>): List<Song> = coroutineScope {
        val api = qqApiSnapshot()
        val playlists = if (refresh == 0) qqRecommended else qqRecommended.shuffled()
        val radar = async {
            if (api.usingCustomEndpoint) emptyList()
            else cloudSection { api.radarSongs(refresh + 1) }.orEmpty()
        }
        val candidates = playlists.take(3).map { playlist ->
            async {
                cloudSection { api.playlistSongs(playlist.id, refresh = refresh > 0).items }
                    .orEmpty().let { if (refresh == 0) it else it.shuffled() }.take(25)
            }
        }
        (radar.await() + candidates.awaitAll().flatten()).distinctBy { it.key }.sortedBy { it.key in previous }
    }

    /** 心动（QQ）：先确保推荐歌单已拉取，再按批次返回雷达 + 推荐歌单混排的单曲。 */
    internal suspend fun loadQqHeartbeatSongs(batch: Int, previous: Set<String>): List<Song> {
        if (qqRecommended.isEmpty() && !qqLoading) {
            refreshQq()
            qqJob?.join()
        }
        return loadQqRecommendedSingles(batch, previous)
    }

    internal fun openQqSpotlightSongs(key: String, title: String, tracks: List<Song>, artwork: String) {
        if (!cloudEnabled || tracks.isEmpty()) return
        val playlist = CloudPlaylist(0, title, tracks.size, artwork, provider = PROVIDER_QQ)
        val content = CloudPlaylistContent(playlist, "qq_spotlight").apply {
            songs = tracks
            hasMore = false
        }
        pushCollection(MusicCollection("cloud:qq:" + key, title, "", tracks, artwork), content)
    }

    fun refreshQqCharts(force: Boolean = false) {
        if (!cloudEnabled || qqChartsLoading || (!force && qqCharts.isNotEmpty())) return
        qqChartsLoading = true
        qqChartsFailed = false
        qqChartsJob = viewModelScope.launch {
            try {
                qqCharts = app.qq.charts(refresh = force)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { qqChartsFailed = true }
            finally { if (isActive) qqChartsLoading = false }
        }
    }

    fun refreshQqDiscoverAlbums(force: Boolean = false) {
        if (!cloudEnabled || qqDiscoverAlbumsLoading || (!force && qqDiscoverAlbums.isNotEmpty())) return
        qqDiscoverAlbumsLoading = true
        qqDiscoverAlbumsFailed = false
        qqDiscoverAlbumsJob = viewModelScope.launch {
            try {
                qqDiscoverAlbums = app.qq.discoverAlbums(refresh = force)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { qqDiscoverAlbumsFailed = true }
            finally { if (isActive) qqDiscoverAlbumsLoading = false }
        }
    }

    private fun clearQqDiscovery() {
        qqChartsJob?.cancel()
        qqDiscoverAlbumsJob?.cancel()
        qqSpotlightJob?.cancel()
        qqHomePlayJob?.cancel()
        qqDailySongs = emptyList()
        qqNewSongs = emptyList()
        qqCollectedPlaylist = null
        qqSpotlightLoading = false
        qqSpotlightLoaded = false
        qqCharts = emptyList(); qqChartsLoading = false; qqChartsFailed = false
        qqDiscoverAlbums = emptyList(); qqDiscoverAlbumsLoading = false; qqDiscoverAlbumsFailed = false
        qqVipInfo = CloudVipInfo(); qqSubscribedAlbums = emptyList(); qqPurchasedAlbums = emptyList(); qqPurchasedSongs = emptyList()
    }
    fun refreshQq() {
        if (!cloudEnabled || qqLoading) return
        val generation = qqGeneration
        val api = qqApiSnapshot()
        qqLoading = true; qqFailed = false
        qqJob = viewModelScope.launch {
            try {
                val hasUser = qqAccount != null || app.qq.userUin().isNotBlank() || app.qqCookie.isNotBlank()
                val mine = async { if (hasUser) runCatching { api.playlists().items }.getOrNull() else emptyList() }
                val rec = async { runCatching { api.recommendedPlaylists() }.getOrNull() }
                val vip = async { if (hasUser) runCatching { api.vipInfo() }.getOrNull() else CloudVipInfo() }
                val subAlbums = async { if (hasUser) runCatching { api.subscribedAlbums().items }.getOrNull() else emptyList() }
                val boughtAlbums = async { if (hasUser) runCatching { api.purchasedAlbums().items }.getOrNull() else emptyList() }
                val boughtSongs = async { if (hasUser) runCatching { api.purchasedSongs().items }.getOrNull() else emptyList() }
                val mineList = mine.await(); val recList = rec.await()
                val vipInfo = vip.await(); val subAlbumList = subAlbums.await()
                val boughtList = boughtAlbums.await(); val boughtSongList = boughtSongs.await()
                ensureActive()
                if (generation != qqGeneration) return@launch
                if (mineList == null && recList == null) { qqFailed = true; qqMessage = tr("qq_request_failed", "QQ音乐请求失败，请检查网络或服务地址") }
                else {
                    qqPlaylists = mineList.orEmpty()
                    qqRecommended = recList.orEmpty()
                    if (vipInfo != null) qqVipInfo = vipInfo
                    if (subAlbumList != null) qqSubscribedAlbums = subAlbumList
                    if (boughtList != null) qqPurchasedAlbums = boughtList
                    if (boughtSongList != null) qqPurchasedSongs = boughtSongList
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (generation == qqGeneration) qqFailed = true }
            finally { if (generation == qqGeneration) qqLoading = false }
        }
    }
    fun completeQqOfficialLogin(sessionCookie: String, onSuccess: () -> Unit = {}) {
        if (!cloudEnabled || qqBusy) return
        qqAccountJob?.cancel(); qqJob?.cancel(); qqLoading = false
        val generation = ++qqGeneration
        qqBusy = true
        qqAccountJob = viewModelScope.launch {
            try {
                val user = QqMusicApi({ "" }, { "" }, { sessionCookie }).account()
                ensureActive()
                if (generation != qqGeneration) return@launch
                clearQqAccountContent()
                if (app.qqEndpoint.isNotBlank()) app.useQqOfficialService()
                app.saveQqAccount(user, sessionCookie)
                syncSavedQqAccounts()
                qqAccount = user
                qqSessionExpired = false
                qqMessage = tr("login_success", "登录成功")
                refreshQq()
                onSuccess()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation != qqGeneration) return@launch
                qqMessage = if (e is CloudApiException && e.status == 301) tr("session_expired", "登录已过期，请重新登录")
                else tr("qq_login_failed", "QQ音乐登录验证失败，请重试")
            } finally { if (generation == qqGeneration) qqBusy = false }
        }
    }
    fun logoutQq() {
        resetQqAccountWork()
        app.clearQqSession()
        syncSavedQqAccounts()
        WebViewCookies.clear("qq")
        qqAccount = null; qqPlaylists = emptyList()
        qqMessage = ""
    }
    fun useQqOfficialService() {
        val changed = app.qqEndpoint.isNotBlank()
        if (changed) resetQqAccountWork()
        app.useQqOfficialService()
        syncSavedQqAccounts()
        if (changed) { qqAccount = null; qqPlaylists = emptyList() }
        qqMessage = tr("qq_official_mode", "已切换为QQ音乐官方连接")
        refreshQq()
    }
    fun configureQq(endpoint: String, uin: String, cookie: String): Boolean = runCatching {
        val normalized = endpoint.trim().takeIf { it.isNotEmpty() }?.let { NeteaseApi.normalizeEndpoint(it) }.orEmpty()
        resetQqAccountWork()
        app.saveQq(normalized, uin, cookie)
        syncSavedQqAccounts()
        qqAccount = null
        qqMessage = tr("api_saved", "服务地址已保存")
        if (cookie.isNotBlank() || uin.isNotBlank()) validateQqAccount()
        refreshQq()
    }.onFailure { qqMessage = tr("invalid_api", "请输入 HTTPS 地址；自建局域网服务可使用 HTTP") }.isSuccess

    private fun syncSavedQqAccounts() { savedQqAccounts = app.savedQqAccounts() }

    private fun qqApiSnapshot(): QqMusicApi {
        val endpoint = app.qqEndpoint; val uin = app.qqUin; val cookie = app.qqCookie
        return QqMusicApi({ endpoint }, { uin }, { cookie })
    }

    private fun validateQqAccount() {
        if (!cloudEnabled) return
        qqAccountJob?.cancel()
        val generation = qqGeneration
        val cookie = app.qqCookie
        val api = qqApiSnapshot()
        qqAccountJob = viewModelScope.launch {
            try {
                val user = api.account()
                ensureActive()
                if (generation != qqGeneration) return@launch
                if (cookie.isNotBlank()) app.saveQqAccount(user, cookie)
                syncSavedQqAccounts()
                qqAccount = user
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == qqGeneration && e is CloudApiException && e.status == 301) {
                    resetQqAccountWork()
                    app.clearQqSession()
                    syncSavedQqAccounts()
                    qqAccount = null
                    qqMessage = tr("session_expired", "登录已过期，请重新登录")
                }
            }
        }
    }

    fun switchQqCloudAccount(userId: Long) {
        if (!cloudEnabled || savedQqAccounts.none { it.userId == userId } ||
            qqAccount?.userId == userId && app.qqCookie.isNotBlank()) return
        resetQqAccountWork()
        qqAccount = app.switchQqAccount(userId)?.toAccount()
        syncSavedQqAccounts()
        qqMessage = ""
        // 切换已保存账号只换 API 会话，不该动 WebView 里的 Cookie（那会把网易云的登录态一起清掉）。
        refreshQq()
        validateQqAccount()
    }

    fun deleteQqCloudAccount(userId: Long) {
        val wasActive = app.activeStoredQqAccount()?.userId == userId
        if (wasActive) resetQqAccountWork()
        val next = app.removeQqAccount(userId)
        syncSavedQqAccounts()
        if (wasActive) {
            qqAccount = next?.toAccount()
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            qqMessage = if (next == null) tr("logged_out", "已退出登录") else ""
            refreshQq()
            if (next != null) validateQqAccount()
        }
    }

    private fun resetQqAccountWork() {
        qqGeneration++
        qqAccountJob?.cancel(); qqJob?.cancel()
        qqBusy = false; qqLoading = false; qqFailed = false
        clearQqAccountContent()
    }

    private fun clearQqAccountContent() {
        clearQqDiscovery()
        qqPlaylists = emptyList(); qqRecommended = emptyList()
        val ids = collectionDestinations.filterValues { it.cloud?.playlist?.provider == PROVIDER_QQ }.keys.toSet()
        ids.forEach { id ->
            collectionDestinations.remove(id)?.cloud?.let {
                it.job?.cancel(); it.albumsJob?.cancel(); it.albumTracksJob?.cancel()
            }
        }
        albumTracksCache.keys.removeAll { it.first == PROVIDER_QQ }
        attemptedAlbumTrackIds.removeAll { it.first == PROVIDER_QQ }
        subscribedAlbumStates = subscribedAlbumStates.filterKeys { !it.startsWith("cloud:album:qq:") }
        cloudContents.filterValues { it.playlist.provider == PROVIDER_QQ }.keys.toList().forEach { cloudContents.remove(it)?.job?.cancel() }
        if (cloudQueue?.playlist?.provider == PROVIDER_QQ) { cloudQueue?.job?.cancel(); cloudQueue = null; shufflePrefetchJob?.cancel(); shufflePrefetchJob = null }
        if (activeCollectionId in ids) {
            val previous = collectionDestinations.maxByOrNull { it.key }?.value
            collection = previous?.collection; cloudCollection = previous?.cloud; activeCollectionId = previous?.id ?: 0L
        }
        controller?.let { player ->
            if (player.currentMediaItem?.mediaId?.startsWith("cloud:qq:") == true) player.pause()
            for (index in player.mediaItemCount - 1 downTo 0) {
                if (player.getMediaItemAt(index).mediaId.startsWith("cloud:qq:")) player.removeMediaItem(index)
            }
        }
        if (searchCloud && settings.value.cloudSearchSource == "qq") submitSearch()
    }
    /** Pure local mode: stop every cloud job, drop cloud queue entries and forget in-memory cloud state. */
    private fun shutdownCloud() {
        leaveHeartbeat()
        cloudGeneration++
        cloudJob?.cancel(); qqGeneration++; qqAccountJob?.cancel(); qqJob?.cancel(); qqLoading = false; qqBusy = false
        clearQqDiscovery()
        queries.value.takeIf { it.cloud }?.let { searchCloud = false; submitSearch() }
        controller?.let { player ->
            val keep = (0 until player.mediaItemCount).filter { !songFor(player.getMediaItemAt(it)).cloud }
            if (keep.size != player.mediaItemCount) {
                if (current?.cloud == true) player.stop()
                for (index in (0 until player.mediaItemCount).reversed()) if (index !in keep) player.removeMediaItem(index)
            }
        }
        resetCloudPaging()
        cloudPlaylists = emptyList(); qqPlaylists = emptyList(); qqRecommended = emptyList(); cloudBusy = false
    }
    private var controller: MediaController? = null
    private var pendingSeekTarget: Long? = null
    private var pendingSeekAtMs: Long = 0L

    // MediaController 的 seekTo 是异步命令；在服务端确认新位置前，防止 100ms 轮询用旧位置覆盖乐观进度造成回弹。
    private fun shouldHoldOptimisticSeek(player: Player): Boolean {
        val target = pendingSeekTarget ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - pendingSeekAtMs
        val pos = runCatching { player.currentPosition }.getOrDefault(target)
        val nearTarget = kotlin.math.abs(pos - target) <= 900L
        val buffering = runCatching { player.playbackState == Player.STATE_BUFFERING }.getOrDefault(false)
        // 在线流拖动后需要重新解析/填充缓冲，可能超过 800ms；缓冲期间继续显示目标位置，
        // 直到播放器回报目标附近或超时，避免进度条被旧位置拉回去看起来像“拖动无效”。
        if (nearTarget || elapsed > 6_000L || (!buffering && elapsed > 1_500L)) {
            pendingSeekTarget = null
            return false
        }
        return true
    }
    private val knownSongs = object : LinkedHashMap<String, Song>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>): Boolean = size > 1200
    }

    /** 云端列表常常只带半套字段；用已有记录补齐，避免把正在播放的歌刷成「未知歌曲」。 */
    private fun Song.filledFrom(previous: Song): Song = copy(
        title = title.ifBlank { previous.title },
        artist = artist.ifBlank { previous.artist },
        album = album.ifBlank { previous.album },
        artwork = artwork.ifBlank { previous.artwork },
        duration = duration.takeIf { it > 0 } ?: previous.duration,
        albumId = albumId.takeIf { it > 0 } ?: previous.albumId,
        artistId = artistId.takeIf { it > 0 } ?: previous.artistId,
        albumRemoteId = albumRemoteId.ifBlank { previous.albumRemoteId },
        artists = artists.ifEmpty { previous.artists },
        provider = provider.ifBlank { previous.provider },
    )

    private fun registerSongs(list: Iterable<Song>) {
        list.forEach { song ->
            val previous = knownSongs[song.key]
            knownSongs[song.key] = if (previous == null) song else song.filledFrom(previous)
        }
    }
    private val artistArtworkCache = mutableStateMapOf<Long, String>()
    private fun rememberArtistArtwork(artistId: Long, artwork: String) {
        if (artistId <= 0L || artwork.isBlank()) return
        artistArtworkCache[artistId] = artwork
        if (artistArtworkCache.size > 256) {
            val overflow = artistArtworkCache.size - 256
            artistArtworkCache.keys.take(overflow).forEach { artistArtworkCache.remove(it) }
        }
    }
    private val songArtistCache = mutableMapOf<String, List<SongArtist>>()
    private val cloudCreditsSongSeeds = object : LinkedHashMap<String, Song>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>): Boolean = size > 256
    }
    private val songCreditsCache = object : LinkedHashMap<String, SongCreditsData>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SongCreditsData>): Boolean = size > 128
    }
    private val prefetchedArtists = mutableSetOf<Long>()
    private var lastCurrentKey: String? = null
    // 最近一次真正开始播放的曲目 key：MediaController 的 currentMediaItem 回推有一拍延迟，
    // 用它立即判断「正在播放的是不是这张歌单里的歌」，避免后台随机追页在错误时机启动。
    private var activeSongKey: String? = null
    // play() 刚发出的起始曲目 key；在播放器事件回推确认之前，忽略可能迟到的旧曲目事件，避免误判。
    private var pendingPlayKey: String? = null
    // 随机播放时「下一首播放」插入的曲目需要临时关闭随机，否则会被随机到别处/跳过；曲目开始后恢复。
    private var pendingPlayNextId: String? = null
    private var pendingPlayNextIndex: Int = -1
    private var pendingRestoreShuffle: Boolean = false
    private var pendingRestoreRepeatOne: Boolean = false
    private var future = buildControllerFuture()
    private var reconnectJob: kotlinx.coroutines.Job? = null

    private fun buildControllerFuture(): com.google.common.util.concurrent.ListenableFuture<MediaController> =
        MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    // 媒体会话断开（服务被回收/重建）后旧 controller 发出的 play()/setMediaItems() 会被静默丢弃，
                    // 界面可能停在“已请求播放但进度永远 0:00”。标记断开并自动重连。
                    if (controller !== this@AuraViewModel.controller) return
                    this@AuraViewModel.controller = null
                    btm.m.auraplayer.playback.PlaybackDiag.log("VM", "MediaController disconnected, reconnecting")
                    scheduleControllerReconnect()
                }
            })
            .buildAsync()

    private fun attachControllerFuture(target: com.google.common.util.concurrent.ListenableFuture<MediaController>) {
        target.addListener({
            runCatching { target.get() }.onSuccess { mc ->
                if (controller != null && controller !== mc) {
                    runCatching { mc.release() }
                    return@onSuccess
                }
                controller = mc
                mc.addListener(listener)
                restoreRoamingSessionIfNeeded(mc)
                listener.onEvents(mc, Player.Events(androidx.media3.common.FlagSet.Builder().build()))
            }.onFailure {
                if (controller == null) error = tr("player_connect_error", "无法连接播放服务")
            }
        }, ContextCompat.getMainExecutor(app))
    }

    private fun scheduleControllerReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = viewModelScope.launch {
            var attempts = 0
            while (isActive && controller == null && attempts < 12) {
                attempts++
                delay(if (attempts == 1) 300L else 1_000L)
                val next = buildControllerFuture()
                future = next
                attachControllerFuture(next)
                delay(150L)
                if (controller != null) break
                if (attempts < 12) runCatching { MediaController.releaseFuture(next) }
            }
        }
    }

    /**
     * 进程被回收/服务重建后，队列与暂停进度由 PlaybackService.restoreState 恢复，
     * 但 ViewModel 里的漫游激活态会丢。这里按服务持久化的漫游标记把 FM 会话重新挂上，
     * 避免首页 FM 卡片误判为「未在漫游」而走 onStart() 重建队列、从第一首 0 秒重新开始。
     */
    private fun restoreRoamingSessionIfNeeded(player: Player) {
        if (roamingModeActive || roamingActiveProvider != null) return
        if (player.mediaItemCount <= 0 || player.currentMediaItem == null) return
        val provider = btm.m.auraplayer.playback.PlaybackService.activeInstance?.roamingSessionProvider
            ?: btm.m.auraplayer.playback.PlaybackService.savedRoamingProvider(app)
            ?: return
        markRoaming(true, provider)
        lastExitedRoamingAtMs = 0L
    }

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            current = player.currentMediaItem?.let(::songFor)
            if (current?.key != lastCurrentKey) {
                lastCurrentKey = current?.key
                if (pendingPlayKey == current?.key) pendingPlayKey = null
                if (pendingPlayKey == null) activeSongKey = current?.key
                pendingSeekTarget = null
                qualityJob?.cancel()
                qualitySongKey = null
                qualityLoading = false
                qualityError = false
                availableQualities = emptyList()
                qualityDetails = emptyList()
                streamInfo = current?.let(btm.m.auraplayer.playback.PlaybackStreams::forSong)
            }
            // 队列只在「时间线真的变了」时重建。播放中媒体会话每秒都会回推一次状态，
            // 之前每次都把整条队列重新 map 一遍，长队列下每秒一次的主线程分配就是滑动的顿点。
            val timelineChanged = events.containsAny(
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_MEDIA_ITEM_TRANSITION,
            ) || queue.size != player.mediaItemCount
            if (timelineChanged) {
                queue = (0 until player.mediaItemCount).map { songFor(player.getMediaItemAt(it)) }
            }
            queueIndex = player.currentMediaItemIndex
            val previousPlaybackMode = playbackMode
            playbackMode = when {
                originalHeartbeatQueue != null -> HEARTBEAT_PLAYBACK_MODE
                roamingModeActive -> ROAMING_PLAYBACK_MODE
                player.repeatMode == Player.REPEAT_MODE_ONE -> 2
                player.shuffleModeEnabled -> 1
                else -> 0
            }
            if (playbackMode != previousPlaybackMode) notifyNotificationControlsChanged()
            duration = player.duration.takeIf { it > 0 } ?: current?.duration ?: 0
            if (!shouldHoldOptimisticSeek(player)) {
                position = player.currentPosition.coerceAtLeast(0)
            }
            runCatching { player.bufferedPosition }.getOrNull()?.coerceAtLeast(0L)?.let { if (it != bufferedPosition) bufferedPosition = it }
            // currentTracks 每次都会分配一份新的 Tracks，只在轨道变化时读。
            if (events.containsAny(
                    Player.EVENT_TRACKS_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                ) || audioFormat == null
            ) {
                audioFormat = player.currentTracks.groups.firstOrNull { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.isSelected }
                    ?.let { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }
                if (current?.cloud == false) localAudioDetails = (localAudioBase ?: btm.m.auraplayer.playback.AudioDetails()).withFormat(audioFormat)
            }
            loadLyrics(current)
            // 播放键跟着「意图」走：pause() 之后音频源要几十到几百毫秒才真正停下，
            // 只读 isPlaying 会让暂停键有可感知的延迟。playWhenReady 是同步的。
            playing = player.playWhenReady &&
                player.playbackState != Player.STATE_ENDED &&
                player.playbackState != Player.STATE_IDLE
            playbackRequested = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            buffering = player.playbackState == Player.STATE_BUFFERING
            playbackSpeed = player.playbackParameters.speed
            cloudQueue?.takeIf { originalHeartbeatQueue == null && !roamingModeActive && !it.failed && player.currentMediaItemIndex >= player.mediaItemCount - 5 }
                ?.let { loadCloudSongs(it) }
            if (roamingModeActive && player.mediaItemCount > 0 &&
                player.currentMediaItemIndex >= player.mediaItemCount - ROAMING_LOW_WATER
            ) {
                loadMoreRoamingSongs(player)
            }
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            knownSongs[mediaItem?.mediaId]?.let { history.record(it); recordQueueHistory(it) }
            if (bufferedPosition != 0L) bufferedPosition = 0L
            if ((pendingRestoreShuffle || pendingRestoreRepeatOne) && controller != null) {
                val reachedPending = mediaItem?.mediaId == pendingPlayNextId ||
                    (pendingPlayNextIndex >= 0 && controller!!.currentMediaItemIndex >= pendingPlayNextIndex) ||
                    reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                if (reachedPending) {
                    if (pendingRestoreShuffle) controller?.shuffleModeEnabled = true
                    if (pendingRestoreRepeatOne) controller?.repeatMode = Player.REPEAT_MODE_ONE
                    pendingRestoreShuffle = false
                    pendingRestoreRepeatOne = false
                    pendingPlayNextId = null
                    pendingPlayNextIndex = -1
                }
            }
        }
        override fun onPlayerError(e: PlaybackException) {
            // PlaybackService 统一负责重试、自动跳过与严重错误提示，避免界面先弹一次错误。
        }
    }
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { refreshLibrary(debounce = true) }
    }
    /** 通知栏自定义按钮（收藏/播放模式）到界面逻辑的桥；只做转发，不额外持有状态。 */
    private val notificationControlsBridge = object : NotificationControlsBridge {
        override fun isFavorite(song: Song): Boolean = this@AuraViewModel.isFavorite(song)
        override fun toggleFavorite(song: Song) = this@AuraViewModel.toggleFavorite(song)
        override fun playbackMode(): Int = this@AuraViewModel.playbackMode
        override fun cyclePlaybackMode() = this@AuraViewModel.cyclePlaybackMode()
    }
    private fun notifyNotificationControlsChanged() {
        btm.m.auraplayer.playback.PlaybackService.activeInstance?.syncMediaButtonPreferences()
    }
    init {
        app.notificationControlsBridge = notificationControlsBridge
        app.contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
        attachControllerFuture(future)
        viewModelScope.launch {
            btm.m.auraplayer.playback.PlaybackFailureNotifier.events.collect { event ->
                if (event.fatal) {
                    error = event.message
                } else {
                    Toast.makeText(app, event.message, Toast.LENGTH_SHORT).show()
                }
            }
        }
        viewModelScope.launch {
            while (isActive) {
                val player = controller
                if (player != null) {
                    val colorOsLyricsEnabled = app.nowPlaying.state.value.colorOsLyrics
                    if (colorOsLyricsEnabled != lastColorOsLyricsEnabled) {
                        lastColorOsLyricsEnabled = colorOsLyricsEnabled
                        current?.let { publishColorOsLyrics(it) }
                    }
                    streamInfo = current?.let(btm.m.auraplayer.playback.PlaybackStreams::forSong)
                    if (!shouldHoldOptimisticSeek(player)) {
                        position = player.currentPosition.coerceAtLeast(0)
                    }
                    runCatching { player.bufferedPosition }.getOrNull()?.coerceAtLeast(0L)?.let { if (it != bufferedPosition) bufferedPosition = it }
                    duration = player.duration.takeIf { it > 0 } ?: current?.duration ?: 0
                    // 二分定位当前歌词行，避免 100ms 级轮询对整份歌词线性扫描。
                    var lo = 0
                    var hi = lyrics.size - 1
                    var lyricIndex = -1
                    while (lo <= hi) {
                        val mid = (lo + hi) ushr 1
                        if (lyrics[mid].start <= position) {
                            lyricIndex = mid
                            lo = mid + 1
                        } else {
                            hi = mid - 1
                        }
                    }
                    currentLyricLine = if (lyricIndex >= 0) lyrics[lyricIndex].text.trim() else ""
                    val previousSleepRemaining = sleepRemaining
                    val previousSleepEnd = sleepTimerEnd
                    sleepRemaining = (playbackPreferences.sleepDeadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    sleepTimerEnd = PlaybackService.activeInstance?.sleepTimerEnd
                    if ((sleepRemaining > 0L) != (previousSleepRemaining > 0L) || sleepTimerEnd != previousSleepEnd) {
                        notifyNotificationControlsChanged()
                    }
                    val playbackActive = player.isPlaying ||
                        player.playbackState == androidx.media3.common.Player.STATE_BUFFERING
                    val quietPolling = !playerPageVisible || playerAodPolling
                    delay(
                        when {
                            // 播放页不可见（或模拟 AOD）只做低频状态同步；暂停且不可见时进一步降频。
                            quietPolling && playbackActive -> 1_000L
                            quietPolling -> 3_000L
                            playbackActive -> 100L
                            else -> 500L
                        },
                    )
                } else {
                    delay(1_000L)
                }
            }
        }
        restoreAccount()
        // 本地曲库扫描与已下载列表放到首帧后启动，避免冷启动第一帧被大量列表构建/IO 阻塞。
        viewModelScope.launch {
            delay(260L)
            refreshLibrary()
            refreshDownloadedSongs()
        }
        viewModelScope.launch {
            delay(2500)
            validateSessions()
        }
        downloadsPreferences.registerOnSharedPreferenceChangeListener(downloadsListener)
        viewModelScope.launch {
            app.llmTranslation.revision.drop(1).collect {
                lyricRepository.clear()
                btm.m.auraplayer.lyrics.LlmTranslator.clearMemoryCache()
                current?.let { activeSong ->
                    lyricKey = null
                    loadLyrics(activeSong)
                }
            }
        }
        searchHistory = history.searchHistory().take(settings.value.search.historyLimit)
        syncSearchStateToSettings(forceDefaults = true)
        viewModelScope.launch {
            @OptIn(FlowPreview::class)
            queries.debounce { settings.value.search.debounceMs.toLong() }.collectLatest { request ->
                searchJob?.cancel()
                searching = request.query.isNotBlank()
                try {
                    if (request.query.isBlank()) { searchHits = emptyList(); searchResults = emptyList(); searchHasMore = false }
                    else {
                        val page = if (request.cloud) cloudSearch(request.query, request.category, 0, request.source) else localSearch(request)
                        ensureActive()
                        if (request != queries.value) return@collectLatest
                        searchHits = page.items; searchHasMore = page.hasMore; cloudSearchOffset = page.nextOffset
                        searchResults = page.items.filter { it.kind == SearchCategory.SONG || it.kind == SearchCategory.LYRICS }.mapNotNull { it.song }
                        registerSongs(searchResults)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = tr("cloud_search_failed", "云端搜索失败，请重试") }
                finally { if (queries.value == request) searching = false }
            }
        }
    }
    fun dismissError() { error = null }
    fun localSong(uri: String): Song = songs.firstOrNull { it.uri == uri }
        ?: queue.firstOrNull { !it.cloud && it.uri == uri }
        ?: current?.takeIf { !it.cloud && it.uri == uri }
        ?: Song(0, "", "", "", uri = uri)

    fun localTagsSaved(song: Song, tags: btm.m.auraplayer.tags.AudioTagDocument) {
        val freshVersion = System.currentTimeMillis()
        val updatedArtwork = if (!song.cloud) {
            LocalAudioArtwork.bumpVersion(song.artwork, song.uri, freshVersion)
        } else {
            song.artwork
        }
        val updated = song.copy(title = tags[btm.m.auraplayer.tags.AudioTagField.TITLE],
            artist = tags[btm.m.auraplayer.tags.AudioTagField.ARTIST], album = tags[btm.m.auraplayer.tags.AudioTagField.ALBUM],
            composer = tags[btm.m.auraplayer.tags.AudioTagField.COMPOSER], albumArtist = tags[btm.m.auraplayer.tags.AudioTagField.ALBUM_ARTIST],
            year = tags[btm.m.auraplayer.tags.AudioTagField.YEAR].take(4).toIntOrNull() ?: 0,
            track = tags[btm.m.auraplayer.tags.AudioTagField.TRACK].toIntOrNull() ?: 0,
            artwork = updatedArtwork,
            modified = freshVersion / 1000L,
            artists = emptyList())
        knownSongs[song.key] = updated
        songs = songs.map { if (it.key == song.key) updated else it }
        queue = queue.map { if (it.key == song.key) updated else it }
        searchResults = searchResults.map { if (it.key == song.key) updated else it }
        songArtistCache.remove(song.key)
        lyricRepository.invalidate(song.key)
        if (current?.key == song.key) { current = updated; lyricKey = null; loadLyrics(updated) }
        controller?.let { player ->
            val playingNow = player.isPlaying
            val positionNow = player.currentPosition.coerceAtLeast(0)
            val currentWasEdited = player.currentMediaItem?.mediaId == song.key
            val currentIndex = player.currentMediaItemIndex
            // Tag sizes can change the byte offsets of the current audio stream. Reopen it
            // after writing, retaining its position and playback intent.
            if (currentWasEdited) player.stop()
            for (index in 0 until player.mediaItemCount) if (player.getMediaItemAt(index).mediaId == song.key) {
                player.replaceMediaItem(index, mediaItem(updated))
            }
            if (currentWasEdited) {
                player.prepare()
                player.seekTo(currentIndex, positionNow)
                if (playingNow) player.play()
            }
        }
        updateSortedSongs()
        refreshLibrary()
    }
    fun updateSettings(transform: (Appearance) -> Appearance) {
        val before = settings.value
        settings.update(transform)
        val after = settings.value
        if (before.notificationLeftButton != after.notificationLeftButton ||
            before.notificationRightButton != after.notificationRightButton) {
            btm.m.auraplayer.playback.PlaybackService.activeInstance?.syncMediaButtonPreferences()
        }
        if (before.heartbeatEnabled && !after.heartbeatEnabled) leaveHeartbeat()
        if (!before.cloudDisabled && after.cloudDisabled) shutdownCloud()
        else if (before.cloudDisabled && !after.cloudDisabled) { restoreAccount(); refreshQq() }
        val providerChanged = searchCloud && before.cloudSearchSource != after.cloudSearchSource
        if (before.search != after.search || before.cloudDisabled != after.cloudDisabled || providerChanged) {
            if (searchHistory.size > after.search.historyLimit) {
                val trimmed = searchHistory.take(after.search.historyLimit)
                searchHistory = trimmed
                history.saveSearchHistory(trimmed)
            }
            val defaultsChanged = before.search.defaultScope != after.search.defaultScope ||
                before.search.defaultCategory != after.search.defaultCategory
            val scopeOrCategoryChanged = syncSearchStateToSettings(
                forceDefaults = defaultsChanged && !after.search.rememberFilters,
            )
            val localMatchChanged = !searchCloud && (
                before.search.localFields != after.search.localFields ||
                    before.search.multiKeyword != after.search.multiKeyword ||
                    before.search.ignoreCase != after.search.ignoreCase ||
                    before.search.prioritizeTitleMatch != after.search.prioritizeTitleMatch
                )
            val lyricSearchChanged = before.search.searchLyrics != after.search.searchLyrics
            if ((scopeOrCategoryChanged || localMatchChanged || providerChanged || lyricSearchChanged) &&
                searchQuery.isNotBlank()
            ) submitSearch()
        }
        if (before.whitelist != after.whitelist || before.blacklist != after.blacklist || before.filenameBlockRules != after.filenameBlockRules ||
            before.durationFilter != after.durationFilter || before.minimumSeconds != after.minimumSeconds) refreshLibrary(debounce = true)
    }
    /**
     * Single entry point for switching the active cloud provider from the account
     * switcher on "My". The cloud tab, search provider and listening archive all
     * follow this source so the UI never mixes NetEase / QQ / Kugou data.
     */
    fun selectMusicSource(source: String) {
        val normalized = when (source) {
            "netease", "qq", "kugou" -> source
            else -> return
        }
        val listeningSource = when (normalized) {
            "netease" -> ListeningSource.NETEASE
            "qq" -> ListeningSource.QQ
            else -> ListeningSource.KUGOU
        }
        updateSettings { current ->
            current.copy(
                cloudSource = normalized,
                cloudSearchSource = normalized,
                homeContent = normalized,
                kugouOnly = normalized == "kugou",
                cloudDisabled = false,
                homeSidebar = current.homeSidebar.copy(sources = setOf(listeningSource)),
            )
        }
        when (normalized) {
            "netease" -> {
                refreshCloud()
                refreshCloudHubExtras(force = false)
            }
            "qq" -> refreshQq()
            "kugou" -> {
                refreshKugou()
                refreshKugouLiked()
            }
        }
    }

    fun refreshLibrary(debounce: Boolean = false, onComplete: ((Int) -> Unit)? = null) {
        hasPermission = ContextCompat.checkSelfPermission(app, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            if (debounce) delay(300)
            scanning = true
            try {
                val blockedUris = withContext(Dispatchers.IO) { blockedSongsStore.blockedUris() }
                val scanned = if (hasPermission) MediaLibrary(app).scan(settings.value, blockedUris) else emptyList()
                val manual = withContext(Dispatchers.IO) { ManualImportStore(app).load() }
                manualImportCount = manual.size
                val merged = mergeSongLists(scanned, manual).filterNot { it.uri in blockedUris }
                songs = merged
                updateSortedSongs()
                if (error == tr("scan_error", "读取音乐失败，请重新扫描")) error = null
                registerSongs(merged)
                onComplete?.invoke(merged.size)
            } catch (e: CancellationException) { throw e }
            catch (_: SecurityException) {
                hasPermission = false
                val blockedUris = withContext(Dispatchers.IO) { blockedSongsStore.blockedUris() }
                val manual = withContext(Dispatchers.IO) { ManualImportStore(app).load() }.filterNot { it.uri in blockedUris }
                manualImportCount = manual.size
                songs = manual
                updateSortedSongs()
                registerSongs(manual)
                onComplete?.invoke(manual.size)
            }
            catch (e: Exception) { android.util.Log.e("AuraMediaLibrary", "MediaStore scan failed", e); error = tr("scan_error", "读取音乐失败，请重新扫描") }
            finally { scanning = false }
        }
    }

    fun importManualSongs(drafts: List<ManualAudioDraft>, onComplete: (Int) -> Unit = {}) {
        if (drafts.isEmpty()) {
            onComplete(0)
            return
        }
        viewModelScope.launch {
            val (addedCount, manualSongs, blockedUris) = withContext(Dispatchers.IO) {
                val store = ManualImportStore(app)
                val count = store.addAll(drafts)
                Triple(count, store.load(), blockedSongsStore.blockedUris())
            }
            manualImportCount = manualSongs.size
            val merged = mergeSongLists(songs, manualSongs).filterNot { it.uri in blockedUris }
            songs = merged
            updateSortedSongs()
            registerSongs(merged)
            onComplete(addedCount)
        }
    }

    fun scanFolder(treeUri: android.net.Uri, onComplete: (Int) -> Unit = {}) {
        hasPermission = ContextCompat.checkSelfPermission(app, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            scanning = true
            try {
                val blockedUris = withContext(Dispatchers.IO) { blockedSongsStore.blockedUris() }
                val result = MediaLibrary(app).scanTree(treeUri, settings.value, blockedUris)
                val manual = withContext(Dispatchers.IO) { ManualImportStore(app).load() }
                manualImportCount = manual.size
                val folderUris = result.folderSongs.mapTo(hashSetOf()) { it.uri }
                val retained = songs.filterNot { existing ->
                    if (existing.cloud || existing.uri in folderUris || existing.uri in blockedUris) return@filterNot true
                    if (result.volume.isNotBlank() && result.relativePrefix.isNotBlank()) {
                        val sameVolume = existing.volume.equals(result.volume, ignoreCase = true)
                        val normPath = LibraryFilter.normalize(existing.relativePath)
                        sameVolume && normPath.startsWith(result.relativePrefix, ignoreCase = true)
                    } else if (result.volume.isNotBlank() && result.relativePrefix.isEmpty()) {
                        existing.volume.equals(result.volume, ignoreCase = true)
                    } else {
                        false
                    }
                }
                val merged = mergeSongLists(retained + result.folderSongs, manual).filterNot { it.uri in blockedUris }
                songs = merged
                updateSortedSongs()
                if (error == tr("scan_error", "读取音乐失败，请重新扫描")) error = null
                registerSongs(merged)
                onComplete(result.folderSongs.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("AuraMediaLibrary", "Partial folder scan failed", e)
                error = tr("scan_error", "读取音乐失败，请重新扫描")
            } finally {
                scanning = false
            }
        }
    }

    fun blockSong(song: Song) {
        blockSongs(listOf(song))
    }

    fun blockSongs(tracks: List<Song>) {
        val targets = tracks.filter { !it.cloud && it.uri.isNotBlank() }.distinctBy { it.uri }
        if (targets.isEmpty()) return
        val targetUris = targets.mapTo(hashSetOf()) { it.uri }
        val targetKeys = targets.mapTo(hashSetOf()) { it.key }
        songs = songs.filterNot { it.uri in targetUris }
        updateSortedSongs()
        searchResults = searchResults.filterNot { !it.cloud && it.uri in targetUris }
        searchHits = searchHits.filterNot { !it.cloud && it.song?.uri in targetUris }
        controller?.let { player ->
            if (player.currentMediaItem?.mediaId in targetKeys) player.pause()
            for (index in player.mediaItemCount - 1 downTo 0) {
                if (player.getMediaItemAt(index).mediaId in targetKeys) player.removeMediaItem(index)
            }
        }
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                var latest: List<BlockedSong>? = null
                for (song in targets) {
                    val fileName = blockedSongsStore.resolveFileName(song)
                    latest = blockedSongsStore.add(song, fileName)
                }
                latest
            }
            if (updated != null) blockedSongs = updated
        }
    }

    fun unblockSong(uri: String) {
        if (uri.isBlank()) return
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                blockedSongsStore.remove(uri)
            }
            blockedSongs = updated
            refreshLibrary(debounce = false)
        }
    }

    fun resolveBlockedSongFileName(uri: String) {
        if (uri.isBlank()) return
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                val resolved = blockedSongsStore.resolveFileNameFromUri(uri)
                if (resolved.isNotBlank()) blockedSongsStore.updateFileName(uri, resolved) else null
            }
            if (updated != null) blockedSongs = updated
        }
    }

    private fun mergeSongLists(primary: List<Song>, secondary: List<Song>): List<Song> {
        val byUri = linkedMapOf<String, Song>()
        for (song in primary) byUri[song.uri] = song
        for (song in secondary) byUri.putIfAbsent(song.uri, song)
        val collator = java.text.Collator.getInstance()
        return byUri.values.sortedWith { first, second -> collator.compare(first.title, second.title) }
    }
    /** 列表单击：按设置决定是只播这首，还是把整张列表入队。 */
    fun playFromListTap(tracks: List<Song>, index: Int) {
        if (tracks.isEmpty()) return
        val onlyOne = app.nowPlaying.state.value.singleTapPlaysOnlySong
        if (onlyOne) play(listOf(tracks[index.coerceIn(0, tracks.lastIndex)]), 0) else play(tracks, index)
    }

    /** 歌单/专辑详情页的歌曲行单击：同样走「只播这一首」设置，但保留整单的云续载上下文。 */
    fun playCollectionFromTap(
        tracks: List<Song>,
        index: Int,
        content: CloudPlaylistContent? = cloudCollection,
    ) {
        if (tracks.isEmpty()) return
        if (app.nowPlaying.state.value.singleTapPlaysOnlySong) {
            // 只播一首时不能挂 cloudQueue，否则播到末尾会触发整单续载，又变回整张歌单。
            play(listOf(tracks[index.coerceIn(0, tracks.lastIndex)]), 0)
        } else {
            playCollection(tracks, index, content)
        }
    }

    fun play(queue: List<Song>, start: Int = 0, shuffle: Boolean = false, sourceId: Long = 0L) {
        if (queue.isEmpty()) return
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        spotlightPlayingKey = consumeSpotlightKey()
        cancelHeartbeat()
        originalHeartbeatQueue = null
        markRoaming(false, "")
        lastExitedRoamingAtMs = 0L
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        if (playbackMode == HEARTBEAT_PLAYBACK_MODE || playbackMode == ROAMING_PLAYBACK_MODE) playbackMode = 0
        cloudQueue = null
        // 换队列就停掉旧的随机追页；playCollection 会在安装好新队列后按条件重新启动。
        shufflePrefetchJob?.cancel()
        shufflePrefetchJob = null
        registerSongs(auraQueue)
        val items = auraQueue.map { mediaItem(it, sourceId) }
        val startIndex = if (shuffle) items.indices.random() else start.coerceIn(0, items.lastIndex)
        activeSongKey = queue[startIndex].key
        recordQueueHistory(queue[startIndex])
        pendingPlayKey = activeSongKey
        if (shuffle) {
            player.repeatMode = Player.REPEAT_MODE_ALL
            player.shuffleModeEnabled = true
            playbackMode = 1
        } else {
            playbackMode = when {
                player.repeatMode == Player.REPEAT_MODE_ONE -> 2
                player.shuffleModeEnabled -> 1
                else -> 0
            }
        }
        player.setMediaItems(items, startIndex, 0)
        player.prepare()
        player.play()
    }
    private fun mediaItem(song: Song): MediaItem = mediaItem(song, 0L, false, null)
                    /** Aura+: 按「播放音源」设置把队列云端歌曲映射到目标平台; 失败或未匹配则保留原音源。仅映射前 16 首, 避免长队列阻塞。 */
    private fun applyPlaybackSource(queue: List<Song>): List<Song> {
        val target = settings.value.playbackSource
        if (target.isEmpty()) return queue
        if (queue.none { it.cloud }) return queue
        queue.take(16).forEach { song ->
            val currentProvider = when {
                song.provider == PROVIDER_QQ -> PROVIDER_QQ
                song.provider == PROVIDER_KUGOU -> PROVIDER_KUGOU
                else -> if (song.cloud) "netease" else ""
            }
            if (song.cloud && currentProvider != target) mapSongToPlaybackSourceAsync(song, target, 0L)
        }
        return queue
    }

    /**
     * Aura+ v2: 异步跨源解析。入队时先保持原音源并把 URI 换成 aura://pendingcross/<原key>,
     * 在 IO 协程里做跨源匹配; 匹配成功后把队列里对应 item 热替换为目标平台真实 URI(保留播放进度);
     * 匹配失败则恢复原 URI。播放器解析层(service 侧)对 pendingcross 做一次性兜底同步解析。
     */
    private fun mapSongToPlaybackSourceAsync(song: Song, target: String, sourceId: Long) {
        val player = controller ?: return
        var index = -1
        for (i in 0 until player.mediaItemCount) {
            if (player.getMediaItemAt(i).mediaId == song.key) { index = i; break }
        }
        if (index < 0) return
        val originalUri = song.uri
        btm.m.auraplayer.data.PlaybackPendingIndex.register(song, target)
        val pendingUri = "aura://pendingcross/" + android.util.Base64.encodeToString(
            song.key.toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        ).trim()
        val pendingItem = mediaItem(
            song.copy(uri = pendingUri),
            sourceId,
            qualityOverride = btm.m.auraplayer.playback.StreamQuality.STANDARD,
        )
        runCatching { player.replaceMediaItem(index, pendingItem) }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val mapped = runCatching {
                btm.m.auraplayer.data.CrossSourceResolver.resolve(song, target) { keyword ->
                    when (target) {
                        PROVIDER_KUGOU -> app.kugou.searchSongs(keyword, 1, 15).map { k ->
                            Song(
                                id = 0,
                                title = k.title,
                                artist = k.artist,
                                album = k.album,
                                duration = k.durationMs,
                                uri = "aura://kugou/" + k.hash + "?albumAudioId=" + k.albumAudioId +
                                    (if (k.lyricRef.isNotEmpty()) "&lyricRef=" + k.lyricRef else ""),
                                artwork = k.artwork,
                                cloud = true,
                                provider = PROVIDER_KUGOU,
                                vip = k.vip,
                                albumRemoteId = k.albumAudioId,
                            )
                        }
                        PROVIDER_QQ -> qqApiSnapshot().searchCategory(keyword, SearchCategory.SONG, 0, false)
                            .items.mapNotNull { it.song }.filter { it.provider == PROVIDER_QQ }
                        else -> app.api.searchCategory(keyword, SearchCategory.SONG, 0, false)
                            .items.mapNotNull { it.song }
                    }
                }
            }.getOrNull()
            val currentPlayer = controller ?: return@launch
            var currentIndex = -1
            for (i in 0 until currentPlayer.mediaItemCount) {
                if (currentPlayer.getMediaItemAt(i).mediaId == song.key) { currentIndex = i; break }
            }
            if (currentIndex < 0) return@launch
            var finalSong = mapped ?: song.copy(uri = originalUri)
            if (mapped == null) {
                btm.m.auraplayer.data.CrossSourceResolver.markUnavailable(song.key, target)
            } else {
                // Aura+ v6: 映射成功≠可播。先在 IO 线程探测目标平台真实取链, 失败则保留原音源。
                val probeOk = runCatching {
                    val base = android.net.Uri.parse(finalSong.uri)
                    val hash = base.lastPathSegment.orEmpty()
                    val aid = base.getQueryParameter("albumAudioId").orEmpty()
                    val mid = base.lastPathSegment.orEmpty()
                    when (target) {
                        PROVIDER_KUGOU -> app.kugou.songUrlBlocking(hash, aid, btm.m.auraplayer.playback.StreamQuality.STANDARD.level) != null
                        PROVIDER_QQ -> app.qq.resolveBlocking(mid, btm.m.auraplayer.playback.StreamQuality.STANDARD.level) != null
                        else -> app.api.resolveBlocking(finalSong.id, btm.m.auraplayer.playback.StreamQuality.STANDARD.level) != null
                    }
                }.getOrDefault(false)
                if (!probeOk) {
                    btm.m.auraplayer.data.CrossSourceResolver.markUnavailable(song.key, target)
                    finalSong = song.copy(uri = originalUri)
                }
            }
            val finalItem = mediaItem(finalSong, sourceId)
            runCatching { currentPlayer.replaceMediaItem(currentIndex, finalItem) }
        }
    }

    private fun mediaItem(
        song: Song,
        sourceId: Long = 0L,
        manualQuality: Boolean = false,
        qualityOverride: btm.m.auraplayer.playback.StreamQuality? = null,
    ): MediaItem {
        val targetQuality = qualityOverride ?: when {
            song.isQq -> qqQuality
            song.isKugou -> kugouQuality
            else -> neteaseQuality
        }
        val uri = if (song.cloud) {
            val base = android.net.Uri.parse(song.uri)
            base.buildUpon().clearQuery().apply {
                for (name in base.queryParameterNames) {
                    if (name != "quality" && name != "manual") {
                        base.getQueryParameters(name).forEach { value -> appendQueryParameter(name, value) }
                    }
                }
                appendQueryParameter("quality", targetQuality.level)
                if (manualQuality) appendQueryParameter("manual", "1")
            }.build().toString()
        } else song.uri
        return MediaItem.Builder().setMediaId(song.key).setUri(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(song.title).setArtist(song.artist).setAlbumTitle(song.album)
            .setExtras(android.os.Bundle().apply {
                putLong("albumId", song.albumId); putLong("artistId", song.artistId)
                putLong("sourceId", if (sourceId > 0L) sourceId else song.albumId)
                putString("artists", encodeSongArtists(song.artists))
                putString("artwork", song.artwork)
                if (song.albumRemoteId.isNotEmpty()) putString("albumRemoteId", song.albumRemoteId)
                if (song.isKugou) {
                    runCatching { android.net.Uri.parse(song.uri).getQueryParameter("albumAudioId") }
                        .getOrNull()?.takeIf { it.isNotBlank() }
                        ?.let { putString("kugouAlbumAudioId", it) }
                }
            })
            .setDurationMs(song.duration).setArtworkUri(song.artwork.takeIf { it.isNotBlank() }?.let(android.net.Uri::parse)).build()).build()
    }

    /** Retro home suggestions queue immediately after the current song. */
    fun playNext(tracks: List<Song>) {
        if (tracks.isEmpty()) return
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        registerSongs(tracks)
        if (player.mediaItemCount == 0) { play(tracks); return }
        val next = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        player.addMediaItems(next, tracks.map(::mediaItem))
        if (!player.isPlaying) {
            player.seekToDefaultPosition(next)
            player.prepare()
            player.play()
        }
    }
    private fun songFor(item: MediaItem): Song {
        val cached = knownSongs[item.mediaId]
        if (cached != null && cached.title.isNotBlank()) return cached
        // 缓存里是残缺记录（云端列表只给了 hash），按 mediaItem 重新解析并补齐旧字段。
        knownSongs.remove(item.mediaId)
        val built = buildSongFor(item)
        val merged = if (cached != null) built.filledFrom(cached) else built
        knownSongs[item.mediaId] = merged
        return merged
    }

    private fun buildSongFor(item: MediaItem): Song = run {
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
        Song(numericId,
            md.title?.toString().orEmpty(), md.artist?.toString().orEmpty(), md.albumTitle?.toString().orEmpty(),
            albumId = md.extras?.getLong("albumId") ?: 0L, artistId = md.extras?.getLong("artistId") ?: 0L,
            duration = item.mediaMetadata.durationMs ?: 0,
            uri = cleanUri,
            artwork = md.artworkUri?.toString().orEmpty(), cloud = cloud,
            artists = decodeSongArtists(md.extras?.getString("artists")),
            provider = when { isQq -> PROVIDER_QQ; isKugou -> PROVIDER_KUGOU; else -> "" }, albumRemoteId = md.extras?.getString("albumRemoteId").orEmpty())
    }
    private fun loadLyrics(song: Song?) {
        if (lyricKey == song?.key) return
        audioJob?.cancel(); localAudioBase = null; localAudioDetails = null
        if (song != null && !song.cloud) audioJob = viewModelScope.launch {
            val detail = withContext(Dispatchers.IO) { btm.m.auraplayer.playback.AudioDetails.inspect(app, song) }
            if (current?.key == song.key) { localAudioBase = detail; localAudioDetails = detail.withFormat(audioFormat) }
        }
        lyricKey = song?.key; lyricJob?.cancel(); lyrics = emptyList(); currentLyricLine = ""; resolvedLyricsVariant = null; hasDualTranslationSources = false; lyricsLoading = song != null
        lyricsMatchSource = lyricRepository.manualSource(song?.key)
        btm.m.auraplayer.playback.BluetoothLyricsBridge.clear()
        // 切歌先清掉上一首的 ColorOS 锁屏歌词，等新歌词解析后再发布，避免串歌词。
        PlaybackService.activeInstance?.updateColorOsLyrics(null, "")
        if (song == null) return
        lyricJob = viewModelScope.launch {
            try {
                lyricRepository.resolveLyrics(song).collect { resolved ->
                    resolvedLyricsVariant = resolved
                    hasDualTranslationSources = resolved.hasDualTranslationSources
                    lyrics = resolved.select(lyricTranslationSource)
                    publishBluetoothLyrics(song.key)
                    publishColorOsLyrics(song)
                    if (lyrics.isNotEmpty()) lyricsLoading = false
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("AuraLyrics", "Lyrics lookup failed", e) }
            finally { if (lyricKey == song.key) lyricsLoading = false }
        }
    }
    private var colorOsLyricsGeneration = 0
    private var lastColorOsLyricsEnabled: Boolean? = null

    /**
     * 把当前歌词时间轴发布为 ColorOS 锁屏 lyricInfo（完整时间轴一次发布，不随播放进度更新）。
     * 开关关闭/无歌词/超限时清除平台字段；其它系统对多余 metadata 字段无感知。
     */
    private fun publishColorOsLyrics(song: Song) {
        val service = PlaybackService.activeInstance
        if (!app.nowPlaying.state.value.colorOsLyrics || lyrics.isEmpty()) {
            service?.updateColorOsLyrics(null, "")
            return
        }
        val json = runCatching {
            btm.m.auraplayer.lyrics.ColorOsLyricPayload.build(
                lyrics, song.title, song.artist, song.key, song.album, ++colorOsLyricsGeneration,
            )
        }.getOrNull()
        if (json == null) service?.updateColorOsLyrics(null, "")
        else service?.updateColorOsLyrics(json, "${song.title}|${song.artist}")
    }

    /** 把当前歌词时间轴同步给播放服务的蓝牙歌词通道（后台播放时也能按进度逐句更新）。 */
    private fun publishBluetoothLyrics(songKey: String) {
        btm.m.auraplayer.playback.BluetoothLyricsBridge.setLines(
            songKey,
            lyrics.mapNotNull { line ->
                val text = line.text.trim()
                if (text.isEmpty()) null else line.start.toLong() to text
            },
        )
    }
    fun changeLyricsMatchSource(source: btm.m.auraplayer.lyrics.LyricsMatchSource) {
        val song = current ?: return
        lyricRepository.setManualSource(song.key, source)
        lyricsMatchSource = source
        lyricKey = null
        loadLyrics(song)
    }

    fun lyricsOptions(translation: Boolean, pronunciation: Boolean) {
        showTranslation = translation; showPronunciation = pronunciation
        playbackPreferences.translation = translation; playbackPreferences.pronunciation = pronunciation
    }
    fun changeLyricTranslationSource(source: btm.m.auraplayer.playback.LyricTranslationSource) {
        lyricTranslationSource = source
        playbackPreferences.translationSource = source
        resolvedLyricsVariant?.let { lyrics = it.select(source) }
        publishBluetoothLyrics(lyricKey.orEmpty())
        current?.let { publishColorOsLyrics(it) }
        app.floatingLyricsController.notifyTranslationSourceChanged()
        app.hyperIslandLyricsController.notifyTranslationSourceChanged()
    }
    internal suspend fun generateCurrentLlmTranslation(
        song: Song,
        config: LlmTranslationConfig,
        additionalStylePrompt: String,
    ): Boolean {
        if (current?.key != song.key || lyricKey != song.key) return false
        val resolved = resolvedLyricsVariant ?: return false
        val translated = LlmTranslator.translate(
            songKey = song.key,
            songTitle = song.title,
            artist = song.artist,
            albumTitle = song.album,
            lines = resolved.primaryLines,
            config = config,
            apiKey = app.llmTranslation.apiKeyFor(config.provider),
            cacheRoot = app.cacheDir,
            forceRefresh = true,
            additionalStylePrompt = additionalStylePrompt,
        ) ?: return false
        val updated = resolved.copy(llmLines = translated)
        if (current?.key == song.key && lyricKey == song.key) {
            lyricJob?.cancel()
            resolvedLyricsVariant = updated
            hasDualTranslationSources = updated.hasDualTranslationSources
            lyrics = updated.select(lyricTranslationSource)
            publishBluetoothLyrics(song.key)
            publishColorOsLyrics(song)
            lyricsLoading = false
        }
        app.floatingLyricsController.updateResolvedLyrics(song.key, updated)
        app.hyperIslandLyricsController.updateResolvedLyrics(song.key, updated)
        lyricRepository.updateResolvedLyrics(song.key, updated)
        return true
    }

    fun notifyLlmTranslationCacheChanged(songKey: String? = null) {
        LlmTranslator.clearMemoryCache()
        if (songKey == null) lyricRepository.clear() else lyricRepository.invalidate(songKey)
        current?.let { activeSong ->
            if (songKey == null || activeSong.key == songKey) {
                lyricKey = null
                loadLyrics(activeSong)
            }
        }
    }
    fun seekTo(value: Long) {
        val player = controller ?: return
        val safeDuration = duration.takeIf { it > 0L }
        // 云源在起播/解析阶段 duration 可能暂时为 0；此时不能把目标位置钳成 0，
        // 否则用户拖动进度条会被直接送回开头。
        val target = if (safeDuration != null) value.coerceIn(0L, safeDuration) else value.coerceAtLeast(0L)
        pendingSeekTarget = target
        pendingSeekAtMs = android.os.SystemClock.elapsedRealtime()
        player.seekTo(target)
        position = target
    }
    fun queueTo(index: Int) { controller?.let { pendingSeekTarget = null; if (index in 0 until it.mediaItemCount) { it.seekToDefaultPosition(index); it.play() } } }
    fun removeQueue(index: Int) { controller?.let { if (index in 0 until it.mediaItemCount) it.removeMediaItem(index) } }
    fun moveQueue(from: Int, to: Int) { controller?.let {
        if (from in 0 until it.mediaItemCount && to in 0 until it.mediaItemCount && from != to) it.moveMediaItem(from, to)
    } }
    fun cyclePlaybackMode() {
        val player = controller ?: return
        when {
            originalHeartbeatQueue != null -> leaveHeartbeat()
            heartbeatLoading -> cancelHeartbeat().also { setListRepeat(player) }
            roamingModeActive -> {
                markRoaming(false)
                lastExitedRoamingAtMs = android.os.SystemClock.elapsedRealtime()
                playbackMode = 0
                setListRepeat(player)
            }
            playbackMode == 0 -> { player.repeatMode = Player.REPEAT_MODE_ALL; player.shuffleModeEnabled = true }
            playbackMode == 1 -> { player.shuffleModeEnabled = false; player.repeatMode = Player.REPEAT_MODE_ONE }
            lastExitedRoamingAtMs > 0L && android.os.SystemClock.elapsedRealtime() - lastExitedRoamingAtMs <= 10_000L -> {
                lastExitedRoamingAtMs = 0L
                markRoaming(true)
                playbackMode = ROAMING_PLAYBACK_MODE
                setListRepeat(player)
            }
            cloudEnabled && settings.value.heartbeatEnabled && account != null && current?.netease == true -> {
                lastExitedRoamingAtMs = 0L
                enterHeartbeat(player)
            }
            else -> {
                lastExitedRoamingAtMs = 0L
                setListRepeat(player)
            }
        }
        notifyNotificationControlsChanged()
    }

    private fun setListRepeat(player: Player) {
        player.shuffleModeEnabled = false
        player.repeatMode = Player.REPEAT_MODE_ALL
    }
    fun refreshQualities() {
        val song = current?.takeIf { it.cloud } ?: return
        qualityJob?.cancel()
        val sameSong = qualitySongKey == song.key
        qualityJob = viewModelScope.launch {
            qualityLoading = true; qualityError = false
            if (!sameSong) {
                availableQualities = emptyList()
                qualityDetails = emptyList()
            }
            qualitySongKey = song.key
            val streamFallback = streamInfo?.let { stream ->
                btm.m.auraplayer.playback.StreamQuality.entries.firstOrNull { it.level == stream.level }?.let {
                    listOf(btm.m.auraplayer.playback.CloudQuality(it, btm.m.auraplayer.playback.AudioDetails(
                        codec = stream.codec, sampleRate = stream.sampleRate, bits = stream.bits, bitrate = stream.bitrate)))
                }
            }.orEmpty()
            try {
                val fetched = when {
                    song.isQq -> app.qq.qualityDetails(song.qqMid())
                    song.isKugou -> {
                        val uri = android.net.Uri.parse(song.uri)
                        val hash = uri.lastPathSegment.orEmpty()
                        val aid = uri.getQueryParameter("albumAudioId").orEmpty()
                        if (hash.isBlank()) emptyList() else app.kugou.qualityDetails(hash, aid)
                    }
                    else -> app.api.qualityDetails(song.id)
                }
                // The stream endpoint can already have resolved a usable level while
                // detail returns no catalogue (this is common for guest/DRM tracks).
                val levels = if (fetched.isNotEmpty()) fetched else streamFallback
                if (current?.key == song.key) { qualityDetails = levels; availableQualities = levels.map { it.quality } }
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (current?.key == song.key) {
                    qualityError = true
                    if (qualityDetails.isEmpty() && streamFallback.isNotEmpty()) {
                        qualityDetails = streamFallback
                        availableQualities = streamFallback.map { it.quality }
                    }
                }
            }
            finally { if (current?.key == song.key) qualityLoading = false }
        }
    }
    fun selectQuality(value: btm.m.auraplayer.playback.StreamQuality) {
        val player = controller
        val activeSong = current
        val activeIsQq = activeSong?.isQq == true
        val activeProvider = activeSong?.provider.orEmpty()
        val activeDefault = when {
            activeSong?.isKugou == true -> kugouQuality
            activeIsQq -> qqQuality
            else -> neteaseQuality
        }
        val currentUriQuality = player?.currentMediaItem?.localConfiguration?.uri?.getQueryParameter("quality")
        val actualLevel = streamInfo?.level
        val metered = btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(app)
        val cappedByCellular = metered && cellularQuality != null && value.ordinal > cellularQuality!!.ordinal
        val needsReload = activeDefault != value ||
            (activeSong?.cloud == true && (currentUriQuality != value.level || (actualLevel != null && actualLevel != value.level))) ||
            cappedByCellular
        if (!needsReload) return
        when {
            activeSong?.isKugou == true -> {
                kugouQuality = value
                playbackPreferences.kugouQuality = value
            }
            activeIsQq -> {
                qqQuality = value
                playbackPreferences.qqQuality = value
            }
            else -> {
                neteaseQuality = value
                playbackPreferences.neteaseQuality = value
            }
        }
        if (player == null) return
        activeSong?.let { active ->
            when {
                active.isQq -> btm.m.auraplayer.playback.PlaybackStreams.qqRecords.remove(active.qqMid())
                active.isKugou -> Unit // 酷狗不维护 StreamInfo 缓存记录
                active.netease -> btm.m.auraplayer.playback.PlaybackStreams.records.remove(active.id)
            }
            streamInfo = null
        }
        val index = player.currentMediaItemIndex
        val pos = player.currentPosition
        val resume = player.playWhenReady
        // Replace cloud URIs so ExoPlayer resolves the newly requested level, preserving queue/time.
        val items = (0 until player.mediaItemCount).map { i ->
            val itemSong = songFor(player.getMediaItemAt(i))
            mediaItem(
                itemSong,
                manualQuality = itemSong.provider == activeProvider,
                qualityOverride = if (itemSong.provider == activeProvider) value else null,
            )
        }
        if (items.isNotEmpty()) { player.setMediaItems(items, index.coerceIn(items.indices), pos); player.prepare(); player.playWhenReady = resume }
    }
    fun changeNeteaseQuality(value: btm.m.auraplayer.playback.StreamQuality) {
        if (neteaseQuality == value) return
        neteaseQuality = value
        playbackPreferences.neteaseQuality = value
        applyDefaultQualityToQueue(targetIsQq = false, value = value)
    }
    // ---------------------------------------------------------------
    // 酷狗概念版账号
    // ---------------------------------------------------------------

    var kugouLoggedIn by mutableStateOf(app.kugouCookie.isNotBlank()); private set
    var kugouNickname by mutableStateOf(app.kugouNickname); private set
    var kugouQrImage by mutableStateOf(""); private set
    var kugouQrUrl by mutableStateOf(""); private set
    var kugouLoginMode by mutableStateOf("kugou"); private set
    var kugouLoginMessage by mutableStateOf(""); private set
    var kugouCaptchaSending by mutableStateOf(false); private set
    var kugouPhoneLogging by mutableStateOf(false); private set
    var kugouPhoneCountdown by mutableIntStateOf(0); private set
    var kugouPendingAccounts by mutableStateOf<List<btm.m.auraplayer.data.KugouLoginAccount>>(emptyList()); private set
    private var kugouPhoneMobile = ""
    private var kugouPhoneCode = ""
    private var kugouPhoneCountdownJob: kotlinx.coroutines.Job? = null
    private var kugouLoginJob: kotlinx.coroutines.Job? = null
    private var kugouThirdPartySession: org.json.JSONObject? = null
    private var kugouQrPrefetch: btm.m.auraplayer.data.KugouQrSession? = null
    private var kugouQrPrefetchJob: Job? = null

    /** Fetch the next QR before the user taps login, so the sheet opens on a ready code. */
    fun prewarmKugouQr() {
        if (kugouLoggedIn || kugouQrPrefetch != null || kugouLoginJob?.isActive == true) return
        if (kugouQrPrefetchJob?.isActive == true) return
        kugouQrPrefetchJob = viewModelScope.launch {
            val session = runCatching { app.kugou.qrCreate() }.getOrNull() ?: return@launch
            if (kugouLoginJob?.isActive != true) kugouQrPrefetch = session
        }
    }

    fun startKugouLogin(mode: String = "kugou") {
        if (kugouLoginJob?.isActive == true) return
        kugouLoginMode = mode
        kugouQrImage = ""
        kugouQrUrl = ""
        kugouThirdPartySession = null
        kugouPendingAccounts = emptyList()
        if (mode == "phone") {
            kugouLoginMessage = "请输入手机号并获取验证码"
            return
        }
        kugouLoginMessage = "正在获取二维码…"
        kugouLoginJob = viewModelScope.launch {
            when (mode) {
                "qq" -> {
                    val session = runCatching { app.kugou.qqQrCreate() }.getOrNull()
                    if (session == null) { kugouLoginMessage = "QQ 二维码获取失败，请稍后重试"; return@launch }
                    kugouQrImage = session.imageBase64
                    kugouQrUrl = session.imageUrl
                    kugouThirdPartySession = session.raw
                    kugouLoginMessage = "请使用手机 QQ 扫码登录"
                    var scanned = false
                    repeat(90) { attempt ->
                        kotlinx.coroutines.delay(if (attempt == 0) 250L else if (scanned) 500L else 1000L)
                        val result = runCatching { app.kugou.qqQrCheck(session.raw) }.getOrNull()
                            ?: btm.m.auraplayer.data.KugouLoginResult(false, "网络错误")
                        if (result.ok) { finishKugouLogin(result); return@launch }
                        scanned = scanned || result.message.contains("已扫码") || result.message.contains("确认")
                        kugouLoginMessage = result.message
                    }
                    kugouQrImage = ""; kugouQrUrl = ""
                    kugouLoginMessage = "二维码已过期，请重新获取"
                }
                "wx" -> {
                    val session = runCatching { app.kugou.wxQrCreate() }.getOrNull()
                    if (session == null) { kugouLoginMessage = "微信二维码获取失败，请稍后重试"; return@launch }
                    kugouQrImage = session.imageBase64
                    kugouQrUrl = session.imageUrl
                    val uuid = session.raw.optString("uuid")
                    kugouLoginMessage = "请使用微信扫码登录"
                    var scanned = false
                    repeat(90) { attempt ->
                        kotlinx.coroutines.delay(if (attempt == 0) 250L else if (scanned) 500L else 1000L)
                        val result = runCatching { app.kugou.wxQrCheck(uuid) }.getOrNull()
                            ?: btm.m.auraplayer.data.KugouLoginResult(false, "网络错误")
                        if (result.ok) { finishKugouLogin(result); return@launch }
                        scanned = scanned || result.message.contains("已扫码") || result.message.contains("确认")
                        kugouLoginMessage = result.message
                    }
                    kugouQrImage = ""; kugouQrUrl = ""
                    kugouLoginMessage = "二维码已过期，请重新获取"
                }
                else -> {
                    // Consume the prewarmed code synchronously; otherwise fall back to the
                    // regular two-step key/create request.
                    val session = kugouQrPrefetch.also { kugouQrPrefetch = null } ?: app.kugou.qrCreate()
                    if (session == null) {
                        kugouLoginMessage = "二维码获取失败，请稍后重试"
                        return@launch
                    }
                    kugouQrImage = session.imageBase64
                    kugouQrUrl = session.url
                    kugouLoginMessage = "请使用酷狗概念版 App 扫码登录"
                    var scanned = false
                    repeat(90) { attempt ->
                        kotlinx.coroutines.delay(if (attempt == 0) 250L else if (scanned) 500L else 1000L)
                        val result = app.kugou.qrCheck(session.key)
                        if (result.ok) { finishKugouLogin(result); return@launch }
                        scanned = scanned || result.message.contains("已扫码") || result.message.contains("确认")
                        kugouLoginMessage = result.message
                    }
                    kugouQrImage = ""
                    kugouLoginMessage = "二维码已过期，请重新获取"
                }
            }
        }
    }

    // ---- 酷狗手机号验证码登录（对齐 md3Music） ----

    fun sendKugouLoginCaptcha(mobile: String) {
        if (kugouCaptchaSending || kugouPhoneCountdown > 0) return
        val phone = mobile.trim()
        if (phone.length != 11) { kugouLoginMessage = "请输入11位手机号"; return }
        kugouCaptchaSending = true
        kugouLoginMessage = "正在发送验证码…"
        viewModelScope.launch {
            val pair = runCatching { app.kugou.sendLoginCaptcha(phone) }
                .getOrDefault(false to "发送失败，请检查网络后重试")
            kugouCaptchaSending = false
            kugouLoginMessage = pair.second
            if (pair.first) startKugouCaptchaCountdown()
        }
    }

    private fun startKugouCaptchaCountdown() {
        kugouPhoneCountdownJob?.cancel()
        kugouPhoneCountdown = 60
        kugouPhoneCountdownJob = viewModelScope.launch {
            while (kugouPhoneCountdown > 0) {
                kotlinx.coroutines.delay(1000)
                kugouPhoneCountdown--
            }
        }
    }

    fun loginKugouByPhone(mobile: String, code: String) {
        loginKugouByPhoneInternal(mobile.trim(), code.trim(), "")
    }

    private fun loginKugouByPhoneInternal(mobile: String, code: String, userid: String) {
        if (kugouPhoneLogging) return
        if (mobile.length != 11) { kugouLoginMessage = "请输入11位手机号"; return }
        if (code.isBlank()) { kugouLoginMessage = "请输入验证码"; return }
        kugouPhoneLogging = true
        kugouLoginMessage = "正在登录…"
        viewModelScope.launch {
            val res = runCatching { app.kugou.loginByCellphone(mobile, code, userid) }.getOrNull()
            kugouPhoneLogging = false
            when (res?.status) {
                btm.m.auraplayer.data.KugouPhoneLoginStatus.SUCCESS -> {
                    kugouPendingAccounts = emptyList()
                    res.login?.let { finishKugouLogin(it) }
                }
                btm.m.auraplayer.data.KugouPhoneLoginStatus.NEED_ACCOUNT -> {
                    kugouPhoneMobile = mobile
                    kugouPhoneCode = code
                    kugouPendingAccounts = res.accounts
                    kugouLoginMessage = res.message.ifBlank { "该手机号绑定了多个账号，请选择要登录的账号" }
                }
                else -> kugouLoginMessage = res?.message?.ifBlank { "登录失败，请稍后重试" } ?: "登录失败，请检查网络后重试"
            }
        }
    }

    fun chooseKugouPhoneAccount(account: btm.m.auraplayer.data.KugouLoginAccount) {
        if (kugouPhoneLogging || kugouPhoneMobile.isBlank()) return
        kugouPhoneLogging = true
        kugouLoginMessage = "正在登录…"
        viewModelScope.launch {
            val res = runCatching { app.kugou.loginByCellphone(kugouPhoneMobile, kugouPhoneCode, account.userid) }.getOrNull()
            kugouPhoneLogging = false
            if (res?.status == btm.m.auraplayer.data.KugouPhoneLoginStatus.SUCCESS && res.login != null) {
                kugouPendingAccounts = emptyList()
                finishKugouLogin(res.login)
            } else {
                kugouLoginMessage = res?.message?.ifBlank { "登录失败，请稍后重试" } ?: "登录失败，请检查网络后重试"
            }
        }
    }

    private fun finishKugouLogin(result: btm.m.auraplayer.data.KugouLoginResult) {
        app.saveKugouSession(result.cookie)
        app.saveKugouProfile(result.nickname, result.avatar)
        kugouLoggedIn = true
        kugouNickname = result.nickname
        kugouQrImage = ""; kugouQrUrl = ""
        kugouLoginMessage = ""
        kugouQrPrefetch = null
        kugouPendingAccounts = emptyList()
        kugouPhoneCountdownJob?.cancel(); kugouPhoneCountdown = 0
        kugouPhoneMobile = ""; kugouPhoneCode = ""
        clearKugouState()
        // Show the account immediately; the full library refresh runs behind it.
        if (result.userId > 0L || result.nickname.isNotBlank()) {
            kugouAccount = btm.m.auraplayer.data.CloudAccount(result.userId, result.nickname, result.avatar)
        }
        // Only a Kugou-selected install should switch its home after Kugou login;
        // a NetEase user must stay on the provider they chose.
        if (settings.value.cloudDisabled) {
            updateSettings { it.copy(cloudDisabled = false, homeContent = "kugou", cloudSource = "kugou", kugouOnly = true) }
        } else if (settings.value.homeContent == "local" && settings.value.cloudSource == "kugou") {
            updateSettings { it.copy(homeContent = "kugou") }
        }
        refreshKugou(force = true)
        refreshKugouLiked(force = true)
    }

    fun cancelKugouLogin() {
        kugouLoginJob?.cancel()
        kugouLoginJob = null
        kugouQrImage = ""
        kugouQrUrl = ""
        kugouLoginMessage = ""
        kugouPendingAccounts = emptyList()
        kugouPhoneCountdownJob?.cancel()
        kugouPhoneCountdown = 0
        kugouPhoneMobile = ""; kugouPhoneCode = ""
    }

    fun logoutKugou() {
        kugouLoginJob?.cancel()
        kugouLoginJob = null
        kugouPhoneCountdownJob?.cancel()
        kugouPhoneCountdown = 0
        kugouPendingAccounts = emptyList()
        kugouQrPrefetchJob?.cancel()
        kugouQrPrefetchJob = null
        kugouQrPrefetch = null
        app.clearKugouSession()
        kugouLoggedIn = false
        kugouNickname = ""
        kugouQrImage = ""
        kugouLoginMessage = ""
        kugouLikedHashes = emptySet(); kugouLikedSongs = emptyList(); kugouLikedListId = ""; kugouLikedFileIds.clear()
        clearKugouState()
    }

    fun changeQqQuality(value: btm.m.auraplayer.playback.StreamQuality) {
        if (qqQuality == value) return
        qqQuality = value
        playbackPreferences.qqQuality = value
        applyDefaultQualityToQueue(targetIsQq = true, value = value)
    }
    fun changeKugouQuality(value: btm.m.auraplayer.playback.StreamQuality) {
        if (kugouQuality == value) return
        kugouQuality = value
        playbackPreferences.kugouQuality = value
        // 酷狗音源在解析播放地址时读取音质，这里不主动重载，避免打断正在播放的歌曲
    }
    private fun applyDefaultQualityToQueue(targetIsQq: Boolean, value: btm.m.auraplayer.playback.StreamQuality) {
        val player = controller ?: return
        if (player.mediaItemCount == 0) return
        val index = player.currentMediaItemIndex
        val currentSong = player.currentMediaItem?.let(::songFor)
        val currentMatches = currentSong?.cloud == true && currentSong.isQq == targetIsQq
        if (currentMatches) {
            currentSong?.let { active ->
                if (active.isQq) btm.m.auraplayer.playback.PlaybackStreams.qqRecords.remove(active.qqMid())
                else if (active.netease) btm.m.auraplayer.playback.PlaybackStreams.records.remove(active.id)
                streamInfo = null
            }
            val pos = player.currentPosition
            val resume = player.playWhenReady
            val items = (0 until player.mediaItemCount).map { i -> mediaItem(songFor(player.getMediaItemAt(i))) }
            player.setMediaItems(items, index.coerceIn(items.indices), pos)
            player.prepare()
            player.playWhenReady = resume
        } else {
            for (i in 0 until player.mediaItemCount) {
                val itemSong = songFor(player.getMediaItemAt(i))
                if (itemSong.cloud && itemSong.isQq == targetIsQq) {
                    player.replaceMediaItem(i, mediaItem(itemSong, qualityOverride = value))
                }
            }
        }
    }
    fun changeCellularQuality(value: btm.m.auraplayer.playback.StreamQuality?) {
        cellularQuality = value
        playbackPreferences.cellularQuality = value
    }
    fun changeWifiOnlyMotionCover(enabled: Boolean) {
        wifiOnlyMotionCover = enabled
        playbackPreferences.wifiOnlyMotionCover = enabled
    }
    fun changeAudioCacheMaxMb(mb: Int) {
        val clamped = mb.coerceIn(512, 8192)
        audioCacheMaxMb = clamped
        playbackPreferences.audioCacheMaxMb = clamped
        viewModelScope.launch(Dispatchers.IO) {
            btm.m.auraplayer.playback.PlaybackAudioCache.trimToLimit(app, clamped * 1024L * 1024L)
        }
    }
    fun changeAutoSkipOnError(enabled: Boolean) {
        autoSkipOnError = enabled
        playbackPreferences.autoSkipOnError = enabled
    }
    fun changeAutoSkipToast(enabled: Boolean) {
        autoSkipToast = enabled
        playbackPreferences.autoSkipToast = enabled
    }
    fun changeResumeLongTracks(enabled: Boolean) {
        resumeLongTracks = enabled
        playbackPreferences.resumeLongTracks = enabled
    }
    fun changeNextTrackPreload(policy: btm.m.auraplayer.playback.NextTrackPreloadPolicy) {
        nextTrackPreload = policy
        playbackPreferences.nextTrackPreload = policy
    }
    fun togglePlayback() {
        val player = controller ?: return
        // 图标读的是 playbackRequested，必须和 playing 一起乐观置位，
        // 否则要等 Media3 派发 onEvents 才变，暂停键看起来有延迟。
        if (player.playWhenReady) {
            playing = false
            playbackRequested = false
            player.pause()
        } else {
            playing = true
            playbackRequested = true
            if (roamingModeActive && player.playbackState == Player.STATE_ENDED) {
                // 漫游队列播到末尾（STATE_ENDED）时直接 play() 会被 Media3 把当前曲拉回 0 重播；
                // 改为先续一批新歌并接到末尾之后继续，续不到才从头循环本批。
                resumeRoamingAfterEnded(player)
            } else {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
        }
    }

    fun pausePlayback() {
        val player = controller ?: return
        if (player.playWhenReady || player.isPlaying) {
            playing = false
            playbackRequested = false
            player.pause()
        }
    }
    fun next() { pendingSeekTarget = null; controller?.seekToNextMediaItem() }
    fun previous() {
        pendingSeekTarget = null
        val player = controller ?: return
        val candidate = btm.m.auraplayer.playback.pickHistoryCandidate(
            history = queueHistory,
            queueKeys = queue.mapTo(HashSet(queue.size.coerceAtLeast(1))) { it.key },
            currentKey = current?.key,
        )
        when (btm.m.auraplayer.playback.previousTrackAction(
            positionMs = player.currentPosition,
            hasPreviousQueueItem = player.hasPreviousMediaItem(),
            hasHistoryCandidate = candidate != null,
            restartCurrentOnPrevious = playbackPreferences.previousRestartsCurrent,
        )) {
            btm.m.auraplayer.playback.PreviousTrackAction.RESTART_CURRENT -> player.seekTo(0)
            btm.m.auraplayer.playback.PreviousTrackAction.PREVIOUS_ITEM -> player.seekToPreviousMediaItem()
            btm.m.auraplayer.playback.PreviousTrackAction.HISTORY -> {
                val song = candidate ?: return
                knownSongs[song.key] = song
                player.addMediaItem(0, mediaItem(song))
                player.seekTo(0, 0)
            }
        }
    }
    fun enqueueNext(song: Song) {
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        if (player.mediaItemCount == 0) { play(listOf(song)); return }
        knownSongs[song.key] = song
        val insertIndex = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        val shuffleWasEnabled = player.shuffleModeEnabled
        val repeatOneWasEnabled = player.repeatMode == Player.REPEAT_MODE_ONE
        if (shuffleWasEnabled) {
            // 随机播放时插入到当前曲后并不能保证下一首就是它，先切回顺序播放，等它开始播放后恢复随机。
            player.shuffleModeEnabled = false
        }
        if (repeatOneWasEnabled) {
            // 单曲循环会一直重播当前曲，直接跳过插入的下一首；临时改为列表循环，曲目切到后恢复。
            player.repeatMode = Player.REPEAT_MODE_ALL
        }
        if (shuffleWasEnabled || repeatOneWasEnabled) {
            pendingPlayNextId = song.key
            pendingPlayNextIndex = insertIndex
            pendingRestoreShuffle = shuffleWasEnabled
            pendingRestoreRepeatOne = repeatOneWasEnabled
        }
        player.addMediaItem(insertIndex, mediaItem(song))
    }
    fun enqueue(song: Song) {
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        knownSongs[song.key] = song
        player.addMediaItem(mediaItem(song))
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }
    fun enqueueAll(tracks: List<Song>): Boolean {
        if (tracks.isEmpty()) return false
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return false }
        registerSongs(tracks)
        player.addMediaItems(tracks.map(::mediaItem))
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        return true
    }
    fun refreshDownloadedSongs() {
        downloadedRefreshJob?.cancel()
        downloadedRefreshJob = viewModelScope.launch {
            val list = withContext(Dispatchers.IO) {
                btm.m.auraplayer.download.MusicDownloads.downloadedSongs(app)
            }
            downloadedSongs = list
        }
    }
    fun changePlaybackSpeed(value: Float) {
        if (value !in listOf(.5f, .75f, 1f, 1.5f, 2f, 3f)) return
        controller?.setPlaybackSpeed(value)
        playbackPreferences.speed = value; playbackSpeed = value
    }
    fun setSleepTimer(minutes: Int) {
        PlaybackService.activeInstance?.setSleepTimerEnd(null)
        sleepTimerEnd = null
        playbackPreferences.sleepMinutes = minutes
        playbackPreferences.sleepDeadline = if (minutes > 0) android.os.SystemClock.elapsedRealtime() + minutes * 60_000L else 0L
        sleepRemaining = if (minutes > 0) minutes * 60_000L else 0L
        notifyNotificationControlsChanged()
    }
    internal fun setSleepTimerEnd(target: SleepTimerEnd) {
        val service = PlaybackService.activeInstance ?: return
        service.setSleepTimerEnd(target)
        sleepTimerEnd = service.sleepTimerEnd
        sleepRemaining = (playbackPreferences.sleepDeadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        notifyNotificationControlsChanged()
    }
    fun download(song: Song, quality: btm.m.auraplayer.playback.StreamQuality, complete: (Boolean) -> Unit) {
        if (!song.netease || downloadBusy) { if (!song.netease) complete(false); return }
        downloadBusy = true
        viewModelScope.launch {
            try {
                val source = app.api.downloadSource(song.id, quality)
                withContext(Dispatchers.IO) { btm.m.auraplayer.download.MusicDownloads.enqueue(app, song, source) }
                complete(true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { complete(false) }
            finally { downloadBusy = false }
        }
    }
    fun downloadSongs(
        tracks: List<Song>,
        quality: btm.m.auraplayer.playback.StreamQuality,
        complete: (succeeded: Int, failed: Int) -> Unit,
    ) {
        val targets = tracks.filter { it.netease }.distinctBy { it.key }
        if (targets.isEmpty() || downloadBusy) {
            complete(0, if (targets.isEmpty()) tracks.size else 0)
            return
        }
        downloadBusy = true
        viewModelScope.launch {
            var succeeded = 0
            var failed = 0
            try {
                for (song in targets) {
                    try {
                        val source = app.api.downloadSource(song.id, quality)
                        withContext(Dispatchers.IO) { btm.m.auraplayer.download.MusicDownloads.enqueue(app, song, source) }
                        succeeded++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
                complete(succeeded, failed)
            } finally {
                downloadBusy = false
            }
        }
    }
    fun openSongAlbum(song: Song) {
        if (!song.cloud || albumInfoTrusted(song)) { openSongCatalog(song, false); return }
        // 旧数据/早期换源遗留：专辑 id 可能属于另一个音源（例如把网易云 albumId 当酷狗 albumId 用），
        // 先回当前音源查真实专辑信息再打开，避免打开成别的歌手的专辑。
        viewModelScope.launch {
            val repaired = repairSongAlbum(song)
            if (repaired != null) openSongCatalog(repaired, false)
            else error = tr("album_unavailable", "专辑信息暂不可用，请稍后重试")
        }
    }

    fun openSongArtist(song: Song) {
        if (!song.cloud) { openSongCatalog(song, true); return }
        val credit = song.artists.firstOrNull { it.id == song.artistId } ?: song.artists.firstOrNull()
        openCloudArtist(song, credit)
    }

    fun openSongArtist(song: Song, artist: SongArtist) {
        if (song.netease && artist.artwork.isNotBlank()) rememberArtistArtwork(artist.id, artist.artwork)
        if (!song.cloud) {
            openSongCatalog(song.copy(artist = artist.name, artistId = artist.id, artists = listOf(artist)), true)
            return
        }
        openCloudArtist(song, artist)
    }

    private fun albumInfoTrusted(song: Song): Boolean = when {
        song.albumId <= 0L -> false
        song.isKugou || song.isQq -> song.albumRemoteId.isNotBlank()
        // 网易云专辑页只认数字 albumId（网易云的 albumRemoteId 恒为空）；带着别家 albumRemoteId 的是换源旧数据。
        else -> song.albumRemoteId.isBlank()
    }

    private fun openCloudArtist(song: Song, credit: SongArtist?) {
        val provider = song.provider
        val chosen = credit ?: song.artists.firstOrNull { it.id == song.artistId } ?: song.artists.firstOrNull()
        if (chosen != null && chosen.fitsCloudProvider(provider)) {
            openSongCatalog(song.copy(artist = chosen.name, artistId = chosen.id, artists = listOf(chosen)), true)
            return
        }
        // 网易云首页歌手卡片 / 搜索歌手结果：调用方直接给了网易云数字歌手 id、没有歌手列表，直接打开。
        if (!song.isQq && !song.isKugou && chosen == null && song.artistId > 0L) {
            openSongCatalog(song, true)
            return
        }
        // 歌手信息缺失或来自别的音源（换源遗留）：绝不把别的音源的歌手 id 当成当前音源的 id 去请求
        // （网易云陶喆 artistId=5196 在酷狗恰好是歌手「罗敏庄」的 singerid），
        // 先按当前音源的歌曲身份回源解析真实歌手信息，再打开歌手页。
        viewModelScope.launch {
            val targetName = chosen?.name?.trim().orEmpty().ifBlank { song.artist.trim() }
            val resolvedList = resolveCloudArtists(song, targetName)
            val resolved = resolvedList.firstOrNull { it.fitsCloudProvider(provider) }
            if (resolved != null) {
                cacheRepairedArtists(song, resolvedList)
                if (song.netease && resolved.artwork.isNotBlank()) rememberArtistArtwork(resolved.id, resolved.artwork)
                openSongCatalog(song.copy(artist = resolved.name, artistId = resolved.id, artists = listOf(resolved)), true)
            } else {
                error = tr("artist_unavailable", "歌手信息暂不可用，请稍后重试")
            }
        }
    }

    /**
     * 回当前音源解析歌曲的真实歌手信息（含本音源歌手 id）：
     * 酷狗走 /audio 详情 → 歌手搜索（精确同名）兜底；QQ 走 track_info.singer；网易云走 song/detail。
     */
    private suspend fun resolveCloudArtists(song: Song, preferredName: String = ""): List<SongArtist> {
        val target = preferredName.trim()
        return when {
            song.isKugou -> withContext(Dispatchers.IO) {
                val hash = song.uri.substringAfterLast('/').substringBefore('?')
                val detailArtists = if (hash.isBlank()) emptyList() else runCatching {
                    app.kugou.songsDetails(listOf(hash))[hash]?.artists.orEmpty().filter { it.remoteId.isNotBlank() }
                }.getOrDefault(emptyList())
                if (detailArtists.isNotEmpty() && (target.isBlank() || detailArtists.any { it.name.trim().equals(target, true) })) {
                    return@withContext detailArtists
                }
                // 歌曲自带歌手里没有要点的那位（例如「制作团队」里的词曲/制作人），或详情没给歌手：按名字精确搜酷狗歌手。
                val keyword = target.ifBlank { song.artist.substringBefore(" / ").substringBefore("、").trim() }
                if (keyword.isBlank() || keyword == "未知歌手") emptyList() else runCatching {
                    app.kugou.searchArtists(keyword, 1, 5).items
                        .firstOrNull { it.name.trim().equals(keyword, ignoreCase = true) && it.id.isNotBlank() }
                        ?.let { listOf(SongArtist(kugouArtistNumericId(it.id), it.name.trim(), it.avatar, it.id)) }
                }.getOrNull().orEmpty()
            }
            song.isQq -> withContext(Dispatchers.IO) {
                val mid = song.uri.substringAfterLast('/').substringBefore('?')
                val artists = if (mid.isBlank()) emptyList() else runCatching { app.qq.songArtists(mid) }.getOrNull().orEmpty()
                artists.filter { it.remoteId.isNotBlank() && (target.isBlank() || it.name.trim().equals(target, true)) }
            }
            song.cloud -> withContext(Dispatchers.IO) {
                val artists = runCatching { app.api.songArtists(song.id) }.getOrNull().orEmpty()
                artists.filter { it.id > 0L && (target.isBlank() || it.name.trim().equals(target, true)) }
            }
            else -> emptyList()
        }
    }

    /** 把回源解析出的真实歌手信息写回缓存，后续再点同一首的艺术家行就不用再回源。 */
    private fun cacheRepairedArtists(song: Song, artists: List<SongArtist>) {
        val valid = artists.filter { it.id > 0L }
        if (valid.isEmpty()) return
        knownSongs[song.key] = song.copy(artistId = valid.first().id, artists = valid)
        if (song.cloud && !song.isQq && !song.isKugou) songArtistCache[song.key] = valid
    }

    private suspend fun repairSongAlbum(song: Song): Song? = withContext(Dispatchers.IO) {
        val fresh = when {
            song.isKugou -> {
                val hash = song.uri.substringAfterLast('/').substringBefore('?')
                if (hash.isBlank()) null else runCatching { app.kugou.songsDetails(listOf(hash))[hash]?.toSong() }.getOrNull()
            }
            song.isQq -> {
                val mid = song.uri.substringAfterLast('/').substringBefore('?')
                if (mid.isBlank()) null else runCatching { app.qq.songDetail(mid) }.getOrNull()
            }
            song.cloud -> runCatching { app.api.songDetail(song.id) }.getOrNull()
            else -> null
        } ?: return@withContext null
        val albumId = fresh.albumId
        val albumRemote = fresh.albumRemoteId
        val trusted = if (song.isKugou || song.isQq) albumId > 0L && albumRemote.isNotBlank() else albumId > 0L && albumRemote.isBlank()
        if (!trusted) null else song.copy(
            album = fresh.album.ifBlank { song.album },
            albumId = albumId,
            albumRemoteId = albumRemote,
            artwork = song.artwork.ifBlank { fresh.artwork },
        )
    }
    fun rememberSongForCredits(song: Song) {
        // 来源无关地按稳定 key 记录种子：酷狗 hash 的 Long 值可能为负，不能再按 id > 0 过滤。
        if (song.cloud) cloudCreditsSongSeeds[song.key] = song
    }
    fun findCloudSongForCredits(songKey: String): Song? {
        if (songKey.isBlank()) return null
        cloudCreditsSongSeeds[songKey]?.let { return it }
        val legacyId = songKey.toLongOrNull()
        fun List<Song>.match(): Song? = firstOrNull { song ->
            song.cloud && (song.key == songKey || (legacyId != null && legacyId > 0L && song.netease && song.id == legacyId))
        }
        return current?.takeIf { it.cloud && it.key == songKey }
            ?: knownSongs[songKey]
            ?: queue.match()
            ?: collection?.songs?.match()
            ?: cloudCollection?.songs?.match()
            ?: cloudRecentSongs.match()
            ?: cloudRankPreviewSongs.match()
            ?: songs.match()
    }
    suspend fun loadSongCredits(songKey: String, forceRefresh: Boolean = false): SongCreditsData {
        if (!forceRefresh) songCreditsCache[songKey]?.let { return it }
        val seed = findCloudSongForCredits(songKey)
        val data = when {
            seed?.isKugou == true -> {
                fun hasCredits(value: SongCreditsData) = value.songwriting.isNotEmpty() || value.production.isNotEmpty()
                val primary = try {
                    withTimeoutOrNull(4500L) { app.kugou.lyricText(seed)?.takeIf { it.isNotBlank() } }.orEmpty()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { "" }
                val parsed = parseLyricCredits(seed, primary)
                if (hasCredits(parsed)) parsed else {
                    val alternate = try {
                        withTimeoutOrNull(4500L) { loadOnlineLyricForCredits(seed)?.takeIf { it.isNotBlank() } }.orEmpty()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { "" }
                    parseLyricCredits(seed, alternate).takeIf(::hasCredits) ?: parsed
                }
            }
            seed?.isQq == true -> {
                val lyric = try {
                    withTimeoutOrNull(6000L) { loadOnlineLyricForCredits(seed)?.takeIf { it.isNotBlank() } }.orEmpty()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { "" }
                parseLyricCredits(seed, lyric)
            }
            seed?.cloud == true -> app.api.songCredits(seed.id, seed)
            songKey.startsWith("cloud:kugou:") || songKey.startsWith("cloud:qq:") -> {
                // 种子已不在内存（例如恢复页面）时也不要回落到网易云接口，直接展示空词曲信息。
                val kugou = songKey.startsWith("cloud:kugou:")
                val fallback = Song(
                    id = 0L, title = "", artist = "", album = "", uri = "",
                    cloud = true, provider = if (kugou) PROVIDER_KUGOU else PROVIDER_QQ,
                )
                parseLyricCredits(fallback, "")
            }
            else -> app.api.songCredits(songKey.toLongOrNull() ?: 0L, seed)
        }
        songCreditsCache[songKey] = data
        return data
    }
    private fun parseLyricCredits(song: Song, lyric: String): SongCreditsData {
        val lyricJson = org.json.JSONObject().put("lrc", org.json.JSONObject().put("lyric", lyric))
        return SongCreditsParser.parse(song.id, lyricJson, null, song)
    }
    suspend fun resolveSongArtists(song: Song): List<SongArtist> = coroutineScope {
        // QQ / 酷狗没有可直接用的歌手详情接口，但歌曲自带歌手信息必须带本音源的歌手 id（remoteId）；
        // 缺失或明显是别的音源遗留的（换源前的旧数据）时，回当前音源解析真实歌手信息再展示。
        if (song.isQq || song.isKugou) {
            val credited = song.creditedArtists()
            if (credited.isNotEmpty() && credited.all { it.fitsCloudProvider(song.provider) }) return@coroutineScope credited
            val repaired = resolveCloudArtists(song, credited.firstOrNull()?.name.orEmpty())
            if (repaired.isNotEmpty()) cacheRepairedArtists(song, repaired)
            return@coroutineScope repaired.ifEmpty { credited }
        }
        val extras = song.artists
        val extrasTrusted = extras.isNotEmpty() && extras.all { it.id > 0L && it.remoteId.isBlank() }
        val credits = if (song.cloud) {
            val cached = songArtistCache[song.key]?.takeIf { list -> list.isNotEmpty() && list.all { it.id > 0L } }
            val fromApi = if (cached == null && !extrasTrusted) {
                try { app.api.songArtists(song.id) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList() }
            } else emptyList()
            (cached ?: extras.takeIf { extrasTrusted } ?: fromApi.ifEmpty { song.creditedArtists() })
                .also { if (it.isNotEmpty() && it.all { artist -> artist.id > 0 && artist.remoteId.isBlank() }) songArtistCache[song.key] = it }
        } else song.creditedArtists()
        credits.map { artist -> async {
            if (!song.cloud) {
                val local = songs.firstOrNull { it.artist.equals(artist.name, ignoreCase = true) }
                artist.copy(id = local?.artistId ?: artist.id, artwork = local?.artwork.orEmpty())
            } else {
                val cached = artistArtworkCache[artist.id]
                val artwork = cached ?: artist.artwork.takeIf(String::isNotBlank) ?: if (artist.id > 0) try {
                    app.api.artistArtwork(artist.id)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { "" } else ""
                if (artwork.isNotBlank()) {
                    rememberArtistArtwork(artist.id, artwork)
                    val powerSave = (app.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager)?.isPowerSaveMode == true
                    val allowPrefetch = !powerSave &&
                        !btm.m.auraplayer.data.NetworkTrafficPolicy.isMetered(app)
                    // 仅在非计费网络、非省电模式时预取歌手头像，避免占用移动流量和低电量时的解码资源。
                    if (allowPrefetch && prefetchedArtists.add(artist.id)) SingletonImageLoader.get(app).enqueue(
                        ImageRequest.Builder(app)
                            .data(artwork)
                            .size(512)
                            .build(),
                    )
                }
                artist.copy(artwork = artwork)
            }
        } }.awaitAll()
    }
    private fun openSongCatalog(song: Song, artist: Boolean) {
        val id = if (artist) song.artistId else song.albumId
        val credit = if (artist && (song.isQq || song.isKugou)) song.artists.firstOrNull { it.id == id } else null
        val title = if (artist) credit?.name ?: song.artist else song.album
        val source = if (artist) "artist" else "album"
        val providerTag = when {
            song.isQq -> "qq:"
            song.isKugou -> "kugou:"
            else -> ""
        }
        val nextKey = "${if (song.cloud) "cloud:" else ""}$source:$providerTag$id"
        if (collection?.key == nextKey || song.cloud && (!cloudEnabled || id <= 0)) return
        if (!song.cloud) {
            val tracks = songs.filter { if (artist) if (id > 0) it.artistId == id else it.creditedArtists().any { credit -> credit.name.equals(title, true) }
                else if (id > 0) it.albumId == id else it.album == title }
            pushCollection(MusicCollection(nextKey, title, song.artist, tracks, song.artwork), null)
        } else if (id > 0) {
            val artwork = when {
                !artist -> song.artwork
                song.isQq || song.isKugou -> credit?.artwork.orEmpty()
                else -> artistArtworkCache[id].orEmpty()
            }
            val remoteId = when {
                !artist -> song.albumRemoteId
                song.isKugou -> credit?.remoteId?.takeIf(String::isNotBlank) ?: song.artistId.toString()
                else -> credit?.remoteId.orEmpty()
            }
            val content = CloudPlaylistContent(
                CloudPlaylist(id, title, 0, artwork, provider = song.provider, remoteId = remoteId), source, remoteId,
            )
            pushCollection(MusicCollection(nextKey, title, song.artist, emptyList(), artwork), content)
            loadCloudSongs(content)
        }
    }
    private fun pushCollection(value: MusicCollection, content: CloudPlaylistContent?) {
        val id = ++collectionSerial
        collectionDestinations[id] = CollectionDestination(id, value, content)
        collection = value; cloudCollection = content; activeCollectionId = id
        val opened = onCollectionOpened ?: return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) opened(id)
        else mainHandler.post { onCollectionOpened?.invoke(id) }
    }
    fun openCollection(value: MusicCollection) { pushCollection(value, null) }
    fun closeCollection(id: Long) {
        val removed = collectionDestinations.remove(id)
        val cloud = removed?.cloud
        if (cloud != null && collectionDestinations.values.none { it.cloud === cloud }) {
            cloud.albumsJob?.cancel()
            cloud.albumTracksJob?.cancel()
            if (cloud !== cloudQueue && cloud.source != "playlist") cloud.job?.cancel()
        }
        val previous = collectionDestinations.maxByOrNull { it.key }?.value
        collection = previous?.collection; cloudCollection = previous?.cloud; activeCollectionId = previous?.id ?: 0L
    }
    fun openDirectory(value: MusicDirectory) { directory = value }
    fun closeDirectory() { directory = null }
    private fun contentKey(playlist: CloudPlaylist) = when (playlist.provider) {
        PROVIDER_QQ -> -playlist.id
        // 酷狗 ID 可能是字符串，单独占一段正数空间，避免与网易云/QQ 的 key 冲突
        PROVIDER_KUGOU -> 4_000_000_000_000_000L + ("kugou:" + playlist.remoteId.ifBlank { playlist.id.toString() }).hashCode().toLong().and(0xFFFFFFFFL)
        else -> playlist.id
    }
    private fun collectionKeyOf(playlist: CloudPlaylist) = when (playlist.provider) {
        PROVIDER_QQ -> "cloud:qq:${playlist.id}"
        PROVIDER_KUGOU -> "cloud:kugou:${playlist.remoteId.ifBlank { playlist.id }}"
        else -> "cloud:${playlist.id}"
    }
    fun openCloudPlaylist(playlist: CloudPlaylist) {
        if (!cloudEnabled) return
        val contentKey = contentKey(playlist)
        cloudContents[contentKey]?.let { old ->
            if (!old.loading && (old.playlist.count != playlist.count ||
                    old.loadedAt > 0 && System.currentTimeMillis() - old.loadedAt > CloudMetadataCache.FRESH_MS)) {
                cloudContents.remove(contentKey)
            }
        }
        val content = cloudContents.getOrPut(contentKey) { CloudPlaylistContent(playlist) }
        // Keep only a few visited playlists in RAM. Their pages remain in the disk cache.
        while (cloudContents.size > 8) {
            val old = cloudContents.entries.firstOrNull { it.value !== content && it.value !== cloudQueue } ?: break
            old.value.job?.cancel(); cloudContents.remove(old.key)
        }
        pushCollection(MusicCollection(collectionKeyOf(playlist), playlist.name, "", content.songs, playlist.artwork), content)
        if (content.songs.isEmpty() && !content.loading) {
            // 上次失败或拿到空页的缓存对象也要能重新拉取，不能永久停在 0 首。
            if (content.failed || !content.hasMore) {
                content.failed = false; content.hasMore = true; content.offset = 0
            }
            // 首屏请求不在这里立刻发出：一镜展开期间写 songs/loading 状态会触发整页重组，
            // 但展开期画面来自离屏录制纹理，这次重组既看不见又抢主线程。交给 CollectionPage 落地后触发。
        }
    }

    fun openCloudHomeItem(item: CloudHomeItem) {
        if (item.actionId <= 0L) return
        when (item.actionType.ifBlank { item.kind }) {
            "playlist" -> openCloudPlaylist(CloudPlaylist(item.actionId, item.title, 0, item.artwork))
            "album" -> openSongAlbum(Song(item.actionId, "", "", item.title, albumId = item.actionId, uri = "", artwork = item.artwork, cloud = true))
            "artist" -> openSongArtist(Song(item.actionId, "", item.title, "", artistId = item.actionId, uri = "", artwork = item.artwork, cloud = true))
            "song" -> viewModelScope.launch { runCatching { app.api.songDetail(item.actionId) }.getOrNull()?.let { play(listOf(it)) } }
        }
    }
    fun playCloudHomeItem(item: CloudHomeItem) {
        if (!cloudEnabled) return
        when (item.actionType.ifBlank { item.kind }) {
            "playlist" -> {
                val playlist = CloudPlaylist(item.actionId, item.title, 0, item.artwork)
                val key = contentKey(playlist)
                val cached = cloudContents[key]?.takeIf {
                    it.songs.isNotEmpty() && !(it.loadedAt > 0 && System.currentTimeMillis() - it.loadedAt > CloudMetadataCache.FRESH_MS)
                }
                if (cached != null) {
                    playCollection(cached.songs, 0, cached)
                    return
                }
                val content = CloudPlaylistContent(playlist)
                cloudContents[key] = content
                val generation = cloudGeneration
                cloudHomePlayJob?.cancel()
                cloudHomePlayJob = viewModelScope.launch {
                    try {
                        val page = app.api.playlistSongs(playlist.id)
                        ensureActive()
                        if (generation != cloudGeneration) return@launch
                        content.songs = page.items
                        content.offset = page.nextOffset
                        content.loadedAt = System.currentTimeMillis()
                        content.hasMore = page.hasMore
                        page.total?.let { content.total = it }
                        if (page.total == null) content.total = maxOf(content.total, content.songs.size)
                        registerSongs(page.items)
                        if (page.items.isNotEmpty()) playCollection(page.items, 0, content)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { if (generation == cloudGeneration) cloudFailure(e) }
                }
            }
            "album" -> {
                val generation = cloudGeneration
                cloudHomePlayJob?.cancel()
                cloudHomePlayJob = viewModelScope.launch {
                    try {
                        val catalog = app.api.albumPage(item.actionId)
                        ensureActive()
                        if (generation == cloudGeneration && catalog.page.items.isNotEmpty()) play(catalog.page.items, 0)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { if (generation == cloudGeneration) cloudFailure(e) }
                }
            }
            "song" -> {
                val generation = cloudGeneration
                cloudHomePlayJob?.cancel()
                cloudHomePlayJob = viewModelScope.launch {
                    runCatching { app.api.songDetail(item.actionId) }.getOrNull()?.let {
                        if (generation == cloudGeneration) play(listOf(it))
                    }
                }
            }
        }
    }
    fun openCloudChart(chart: NeteaseChartItem, title: String) {
        if (!cloudEnabled) return
        val resolvedTitle = title.ifBlank { chart.spec.defaultTitle }
        when (chart.spec.source) {
            NeteaseChartSource.PLAYLIST -> {
                openCloudPlaylist(CloudPlaylist(chart.spec.id, resolvedTitle, 0, chart.artwork))
            }
            NeteaseChartSource.STYLE_TAG -> {
                val playlist = CloudPlaylist(chart.spec.id, resolvedTitle, 0, chart.artwork)
                val cacheKey = -(1_000_000_000_000L + chart.spec.id)
                cloudContents[cacheKey]?.let { old ->
                    if (!old.loading && old.loadedAt > 0 && System.currentTimeMillis() - old.loadedAt > CloudMetadataCache.FRESH_MS) {
                        cloudContents.remove(cacheKey)
                    }
                }
                val content = cloudContents.getOrPut(cacheKey) { CloudPlaylistContent(playlist, source = "style_chart") }
                while (cloudContents.size > 8) {
                    val old = cloudContents.entries.firstOrNull { it.value !== content && it.value !== cloudQueue } ?: break
                    old.value.job?.cancel(); cloudContents.remove(old.key)
                }
                pushCollection(
                    MusicCollection("cloud:style:${chart.spec.id}", resolvedTitle, "", content.songs, chart.artwork),
                    content,
                )
                if (content.songs.isEmpty() && !content.loading) {
                    if (content.failed || !content.hasMore) {
                        content.failed = false; content.hasMore = true; content.offset = 0
                    }
                    loadCloudSongs(content)
                }
            }
        }
    }

    fun playCloudChart(chart: NeteaseChartItem, title: String) {
        if (!cloudEnabled) return
        val resolvedTitle = title.ifBlank { chart.spec.defaultTitle }
        when (chart.spec.source) {
            NeteaseChartSource.PLAYLIST -> {
                playCloudHomeItem(
                    CloudHomeItem(
                        id = chart.spec.id,
                        title = resolvedTitle,
                        artwork = chart.artwork,
                        kind = "playlist",
                        actionType = "playlist",
                        actionId = chart.spec.id,
                    ),
                )
            }
            NeteaseChartSource.STYLE_TAG -> {
                val playlist = CloudPlaylist(chart.spec.id, resolvedTitle, 0, chart.artwork)
                val cacheKey = -(1_000_000_000_000L + chart.spec.id)
                val cached = cloudContents[cacheKey]?.takeIf {
                    it.songs.isNotEmpty() && !(it.loadedAt > 0 && System.currentTimeMillis() - it.loadedAt > CloudMetadataCache.FRESH_MS)
                }
                if (cached != null) {
                    playCollection(cached.songs, 0, cached)
                    return
                }
                val content = CloudPlaylistContent(playlist, source = "style_chart")
                cloudContents[cacheKey] = content
                val generation = cloudGeneration
                cloudHomePlayJob?.cancel()
                cloudHomePlayJob = viewModelScope.launch {
                    try {
                        val page = app.api.styleChartSongs(chart.spec.id)
                        ensureActive()
                        if (generation != cloudGeneration) return@launch
                        content.songs = page.items
                        content.offset = page.nextOffset
                        content.loadedAt = System.currentTimeMillis()
                        content.hasMore = page.hasMore
                        page.total?.let { content.total = it }
                        if (page.total == null) content.total = maxOf(content.total, content.songs.size)
                        registerSongs(page.items)
                        if (page.items.isNotEmpty()) playCollection(page.items, 0, content)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { if (generation == cloudGeneration) cloudFailure(e) }
                }
            }
        }
    }

    fun loadMoreCloudSongs() { cloudCollection?.let { loadCloudSongs(it) } }
    fun loadMoreCloudSongsFor(content: CloudPlaylistContent) { loadCloudSongs(content) }

    /** 歌单详情首屏请求：等一镜展开落地后由 CollectionPage 调用，避免展开期更新列表状态。 */
    fun ensureCloudPlaylistLoaded(content: CloudPlaylistContent) {
        if (!cloudEnabled || content.loading || content.failed || !content.hasMore || content.songs.isNotEmpty()) return
        loadCloudSongs(content)
    }
    private fun qqChartContent(chart: QqChart) = CloudPlaylistContent(chart.playlist, "qq_chart", chart.period)

    internal fun playQqChart(chart: QqChart) = playQqHomeCollection(qqChartContent(chart))

    internal fun playQqHomePlaylist(playlist: CloudPlaylist) = playQqHomeCollection(CloudPlaylistContent(playlist))

    private fun playQqHomeCollection(content: CloudPlaylistContent) {
        if (!cloudEnabled) return
        qqHomePlayJob?.cancel()
        loadCloudSongs(content, onLoaded = { tracks -> playCollection(tracks, 0, content) })
        qqHomePlayJob = content.job
    }

    internal fun openQqChart(chart: QqChart) {
        if (!cloudEnabled) return
        val playlist = chart.playlist
        val content = qqChartContent(chart)
        pushCollection(MusicCollection("cloud:qq:chart:${playlist.id}", playlist.name, "", emptyList(), playlist.artwork), content)
        loadCloudSongs(content)
    }
    fun refreshCloudSongs() {
        val destination = collectionDestinations[activeCollectionId] ?: return
        refreshCloudSongs(destination)
    }
    /** 页面发现空歌单时自动走一次手动下拉刷新同款绕过缓存的刷新。 */
    fun refreshCloudContent(content: CloudPlaylistContent) {
        val destination = collectionDestinations.values.firstOrNull { it.cloud === content } ?: return
        refreshCloudSongs(destination, force = true)
    }
    private fun refreshCloudSongs(destination: CollectionDestination, force: Boolean = false) {
        val old = destination.cloud ?: return
        if ((!force && old.loading) || old.source == "qq_spotlight") return
        val content = CloudPlaylistContent(old.playlist, old.source, old.remoteId)
        if (old.source == "playlist") cloudContents[contentKey(old.playlist)] = content
        else if (old.source == "style_chart") cloudContents[-(1_000_000_000_000L + old.playlist.id)] = content
        if (old !== cloudQueue) old.job?.cancel()
        destination.cloud = content
        if (destination.id == activeCollectionId) cloudCollection = content
        loadCloudSongs(content, refresh = true)
    }
    private fun CloudPage<KugouSong>.toSongPage(): CloudPage<Song> =
        CloudPage(items.map { it.toSong() }, nextOffset, hasMore, total)

    /** 自己的歌单 / 我喜欢走 listid 接口，其余走 global_collection_id；空结果互相兜底。 */
    private suspend fun kugouPlaylistPage(content: CloudPlaylistContent, remoteId: String): CloudPage<Song> {
        val page = content.offset / 50 + 1
        val likedListId = if (content.playlist.provider == PROVIDER_KUGOU && content.playlist.specialType == 5) {
            // 空串不能当作 listid 传下去（ownPlaylistSongs 会直接返回空页）——缺省用固定位 listid=2。
            kugouLikedListId.takeIf { it.isNotBlank() } ?: KUGOU_LIKED_FALLBACK_LIST_ID
        } else null
        val ownListId = kugouOwnListIds[content.playlist.id]?.takeIf { it.isNotBlank() } ?: likedListId
        val primary = if (ownListId != null) app.kugou.ownPlaylistSongs(ownListId, page, 50)
        else app.kugou.playlistSongs(remoteId, page, 50)
        if (primary.items.isNotEmpty() || remoteId.isBlank()) return primary.toSongPage()
        val fallback = if (ownListId != null) app.kugou.playlistSongs(remoteId, page, 50)
        else app.kugou.ownPlaylistSongs(content.playlist.remoteId.ifBlank { content.playlist.id.toString() }, page, 50)
        return if (fallback.items.isNotEmpty()) fallback.toSongPage() else primary.toSongPage()
    }

    private fun loadCloudSongs(
        content: CloudPlaylistContent,
        refresh: Boolean = false,
        onLoaded: ((List<Song>) -> Unit)? = null,
        allowFreshRetry: Boolean = true,
    ) {
        if (!cloudEnabled || content.loading || !content.hasMore) return
        if (content.source == NETEASE_CLOUD_DRIVE_SOURCE && account?.userId != content.playlist.id) return
        val generation = cloudGeneration
        val isQq = content.playlist.provider == PROVIDER_QQ
        val isKugou = content.playlist.provider == PROVIDER_KUGOU
        val qqSessionGeneration = qqGeneration
        val remoteId = content.remoteId.ifBlank { content.playlist.remoteId }.ifBlank { content.playlist.id.toString() }
        val rankType = if (listeningRankWeek) 1 else 0
        content.loading = true; content.failed = false
        content.job = viewModelScope.launch {
            try {
                val catalog = when (content.source) {
                    "album" -> when {
                        isQq -> app.qq.albumPage(remoteId, content.offset, refresh)
                        isKugou -> app.kugou.albumPage(remoteId, content.offset)
                        else -> app.api.albumPage(content.playlist.id)
                    }
                    "artist" -> when {
                        isQq -> app.qq.artistPage(remoteId, content.offset, refresh)
                        isKugou -> app.kugou.artistPage(remoteId, content.offset)
                        else -> app.api.artistPage(content.playlist.id, content.offset)
                    }
                    else -> null
                }
                val page = catalog?.page ?: when (content.source) {
                    "rank" -> app.api.listeningRank(content.playlist.id, rankType).let { CloudPage(it, it.size, false, it.size) }
                    "recent" -> app.api.recentSongs(limit = 100).let { CloudPage(it, it.size, false, it.size) }
                    NETEASE_CLOUD_DRIVE_SOURCE -> app.api.cloudDriveSongs(content.offset)
                    "radio" -> app.api.radioPrograms(content.playlist.id, content.offset)
                    "style_chart" -> app.api.styleChartSongs(content.playlist.id, content.offset, refresh = refresh)
                    "qq_chart" -> app.qq.chartSongs(content.playlist.id, content.remoteId, content.offset, refresh)
                    "kugou_chart" -> app.kugou.chartSongs(remoteId, content.offset / 50 + 1, 50).toSongPage()
                    "kugou_daily" -> app.kugou.dailySongs().let { songs ->
                        CloudPage(songs.map { it.toSong() }, songs.size, false, songs.size)
                    }
                    "kugou_new" -> app.kugou.newSongs(content.offset / 30 + 1, 30).toSongPage()
                    else -> when {
                        isQq -> app.qq.playlistSongs(content.playlist.id, content.offset, refresh = refresh)
                        isKugou -> kugouPlaylistPage(content, remoteId)
                        else -> app.api.playlistSongs(content.playlist.id, content.offset, limit = 100, refresh = refresh)
                    }
                }
                ensureActive()
                if (generation != cloudGeneration || isQq && qqSessionGeneration != qqGeneration) return@launch
                val emptyFirstPage = page.items.isEmpty() && content.songs.isEmpty() && content.offset == 0 &&
                    !refresh && allowFreshRetry && (content.playlist.count > 0 || (page.total ?: 0) > 0 || content.total > 0)
                if (emptyFirstPage) {
                    // 上游偶发空页（含被缓存住的空响应）：自动绕过缓存重试一次，等同于下拉刷新。
                    content.loading = false
                    viewModelScope.launch {
                        kotlinx.coroutines.yield()
                        loadCloudSongs(content, refresh = true, allowFreshRetry = false, onLoaded = onLoaded)
                    }
                    return@launch
                }
                if (content.source == "rank" && rankType == 0) cloudRankPreviewSongs = page.items
                if (content.source == "recent") cloudRecentSongs = page.items
                if (catalog != null) {
                    val coverFallback = catalog.artwork.takeIf { it.isNotBlank() }
                        ?: page.items.firstNotNullOfOrNull { it.artwork.takeIf(String::isNotBlank) }
                        ?: ""
                    collectionDestinations.values.filter { it.cloud === content }.forEach { destination ->
                        destination.collection = destination.collection.copy(
                            title = catalog.title.ifBlank { destination.collection.title },
                            artwork = coverFallback.ifBlank { destination.collection.artwork },
                        )
                        if (destination.id == activeCollectionId) collection = destination.collection
                    }
                }
                catalog?.info?.let { content.catalog = it }
                // 去重与整表拼接放到 Default：700 首的歌单每翻一页都要重建一次全表，
                // 放在主线程会正好压在展开落地后的补拉窗口里。
                val (newSongs, mergedSongs) = withContext(Dispatchers.Default) {
                    val existing = content.songs.mapTo(hashSetOf()) { it.key }
                    val added = page.items.distinctBy { it.key }.filterNot { it.key in existing }
                    val combined = content.songs + added
                    // 酷狗「我喜欢」上游按添加时间正序返回，本地翻转成官方展示顺序：新喜欢在最前。
                    val merged = if (isKugou && content.playlist.specialType == 5) combined.reversed() else combined
                    added to merged
                }
                content.songs = mergedSongs
                content.offset = page.nextOffset
                content.loadedAt = System.currentTimeMillis()
                content.hasMore = page.hasMore
                page.total?.let { content.total = it }
                if (page.total == null) content.total = maxOf(content.total, content.songs.size)
                registerSongs(newSongs)
                if (content.source == "album" && !page.hasMore && content.songs.isNotEmpty()) {
                    albumTracksCache[content.playlist.provider to content.playlist.id] = content.songs
                    val update = mapOf(content.playlist.id to content.songs)
                    collectionDestinations.values.mapNotNull { it.cloud }
                        .filter { it.source == "artist" && it.playlist.provider == content.playlist.provider }
                        .distinct()
                        .forEach { applyAlbumTracksBatch(it, update) }
                } else if (content.source == "artist" && catalog?.info != null) {
                    hydrateArtistAlbumTracks(content)
                }
                if (originalHeartbeatQueue == null && cloudQueue === content && newSongs.isNotEmpty()) {
                    val srcId = content.playlist.id.takeIf { content.source in setOf("playlist", "album") } ?: 0L
                    controller?.addMediaItems(newSongs.map { mediaItem(it, srcId) })
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == cloudGeneration && (!isQq || qqSessionGeneration == qqGeneration)) {
                    content.failed = true
                    when {
                        isQq -> error = tr("qq_request_failed", "QQ音乐请求失败，请检查网络或服务地址")
                        isKugou -> error = tr("kugou_request_failed", "酷狗请求失败，请检查网络后重试")
                        else -> cloudFailure(e)
                    }
                }
            }
            finally { content.loading = false }
            if (!content.failed && content.songs.isNotEmpty()) onLoaded?.invoke(content.songs)
            // An unavailable slice can be empty despite further IDs being available.
            if (!content.failed && content.hasMore && (content.songs.isEmpty() ||
                    cloudQueue === content && queueIndex >= queue.size - 5)) {
                loadCloudSongs(content, onLoaded = onLoaded.takeIf { content.songs.isEmpty() })
            }
        }
    }
    fun playCollection(
        tracks: List<Song>,
        index: Int = 0,
        content: CloudPlaylistContent? = cloudCollection,
        shuffle: Boolean = false,
    ) {
        val sourceId = content?.playlist?.id?.takeIf { content.source in setOf("playlist", "album") } ?: 0L
        play(tracks, index, shuffle = shuffle, sourceId = sourceId)
        if (controller != null && tracks.isNotEmpty() && content != null) {
            cloudQueue = content
            val activeIndex = controller?.currentMediaItemIndex ?: index
            if (shuffle && content.hasMore) {
                // 随机播放不能只局限在当前已加载的一页：先把整张歌单剩余曲目拉完，
                // 期间新页会追加进播放队列，全部完成后重排一次覆盖全曲目的随机顺序。
                loadAllCloudSongsForShuffle(content)
            } else if (shuffle || activeIndex >= tracks.size - 5) {
                loadCloudSongs(content)
            }
        }
    }

    /** 只有当前正在播放的曲目仍属于这张歌单，才允许后台继续追页。 */
    private fun currentlyPlayingInContent(content: CloudPlaylistContent): Boolean {
        val key = activeSongKey ?: current?.key ?: return false
        if (content.songs.any { it.key == key }) return true
        // 极少数详情页队列来自 collection.songs、content.songs 尚未回填；只要队列仍绑定该歌单且包含当前曲目也算。
        return cloudQueue === content && queue.any { it.key == key }
    }

    /** 随机播放时后台顺序拉完歌单剩余页，避免 700 首歌单只随机到前 50/100 首。 */
    private fun loadAllCloudSongsForShuffle(content: CloudPlaylistContent) {
        shufflePrefetchJob?.cancel()
        val generation = cloudGeneration
        shufflePrefetchJob = viewModelScope.launch {
            // 当前播放已经不在该歌单（如用户从搜索/别的歌单点了歌）就不启动后续追页。
            if (!currentlyPlayingInContent(content)) return@launch
            var guard = 0
            // 覆盖网易云/QQ（每页 100）与酷狗（每页 50，最多约 4000 首）的完整追页。
            while (isActive && cloudGeneration == generation && cloudQueue === content &&
                content.hasMore && !content.failed && guard++ < 80) {
                // 追页期间一旦切走队列/切到不属于该歌单的曲目，就暂停后续页，避免后台空转耗电。
                if (!currentlyPlayingInContent(content)) return@launch
                if (content.loading) {
                    content.job?.join()
                    kotlinx.coroutines.yield()
                    continue
                }
                loadCloudSongs(content)
                content.job?.join()
                if (!currentlyPlayingInContent(content)) return@launch
                // 让出主线程，避免整张 700 首歌单连续追页时把列表状态更新挤在同一帧。
                kotlinx.coroutines.delay(28)
            }
            val player = controller ?: return@launch
            if (cloudQueue === content && !content.failed && generation == cloudGeneration && currentlyPlayingInContent(content)) {
                // 队列已包含全部页；重置一次 shuffle 顺序让全部曲目参与随机（保持当前曲目不变）。
                if (player.shuffleModeEnabled) {
                    player.shuffleModeEnabled = false
                    player.shuffleModeEnabled = true
                }
                if (playbackMode == 1) playbackMode = 1
            }
        }
    }
    /** Cloud search uses its own provider preference, independent of the Cloud tab's display. */
    private suspend fun cloudSearch(query: String, category: SearchCategory, offset: Int, source: String): CloudPage<MusicSearchHit> {
        if (!cloudEnabled) return CloudPage(emptyList(), 0, false)
        val searchLyrics = settings.value.search.searchLyrics
        return when (source) {
            PROVIDER_QQ -> qqApiSnapshot().searchCategory(query, category, offset, searchLyrics)
            PROVIDER_KUGOU -> kugouSearch(query, category, offset)
            else -> app.api.searchCategory(query, category, offset, searchLyrics)
        }
    }

    /** 酷狗概念版搜索：单曲 / 专辑 / 歌手 / 歌词，全部分类都走酷狗自己的接口。 */
    private suspend fun kugouSearch(query: String, category: SearchCategory, offset: Int): CloudPage<MusicSearchHit> {
        val pageSize = 30
        val page = offset / pageSize + 1
        val searchLyrics = settings.value.search.searchLyrics
        return when (category) {
            SearchCategory.ALL -> {
                val pages = coroutineScope {
                    val types = listOf(SearchCategory.SONG, SearchCategory.ALBUM, SearchCategory.ARTIST)
                    (if (searchLyrics) types + SearchCategory.LYRICS else types).map { type ->
                        async { runCatching { kugouSearch(query, type, 0) }.getOrNull() }
                    }.awaitAll()
                }
                if (pages.all { it == null }) return CloudPage(emptyList(), offset, false)
                searchPreviews(pages.filterNotNull())
            }
            SearchCategory.SONG -> app.kugou.searchSongs(query, page, pageSize).toHits(SearchCategory.SONG, offset, pageSize)
            SearchCategory.LYRICS -> {
                if (!searchLyrics) return CloudPage(emptyList(), offset, false)
                app.kugou.searchLyricSongs(query, page, pageSize).toHits(SearchCategory.LYRICS, offset, pageSize)
            }
            SearchCategory.ALBUM -> {
                val result = app.kugou.searchAlbums(query, page, pageSize)
                val hits = result.items.map { album ->
                    val seed = Song(0, "", album.artist, album.name, KugouIds.numeric(album.id),
                        album.artistId.toLongOrNull() ?: 0L, uri = "", artwork = album.artwork, cloud = true,
                        provider = PROVIDER_KUGOU, albumRemoteId = album.id)
                    MusicSearchHit(KugouIds.numeric(album.id), category, album.name, album.artist, album.artwork, seed)
                }
                CloudPage(hits, result.nextOffset, result.hasMore, result.total)
            }
            SearchCategory.ARTIST -> {
                val result = app.kugou.searchArtists(query, page, pageSize)
                val hits = result.items.map { artist ->
                    val credit = SongArtist(artist.id.toLongOrNull() ?: KugouIds.numeric(artist.id), artist.name, artist.avatar, artist.id)
                    val seed = Song(0, "", artist.name, "", artistId = credit.id, uri = "", artwork = artist.avatar,
                        cloud = true, artists = listOf(credit), provider = PROVIDER_KUGOU)
                    MusicSearchHit(credit.id, category, artist.name, "", artist.avatar, seed, artistId = credit.id)
                }
                CloudPage(hits, result.nextOffset, result.hasMore, result.total)
            }
            else -> CloudPage(emptyList(), offset, false)
        }
    }

    private fun List<KugouSong>.toHits(category: SearchCategory, offset: Int, pageSize: Int): CloudPage<MusicSearchHit> {
        val hits = map { song ->
            MusicSearchHit(
                id = KugouSong.stableId(song.hash),
                kind = category,
                title = song.title,
                subtitle = song.artist,
                artwork = song.artwork,
                song = song.toSong(),
                artistId = song.artistId.toLongOrNull() ?: 0L,
                cloud = true,
            )
        }
        return CloudPage(hits, offset + hits.size, hits.size >= pageSize)
    }
    private suspend fun localSearch(request: MusicSearchRequest): CloudPage<MusicSearchHit> {
        val library = songs
        val config = settings.value.search
        return withContext(Dispatchers.IO) {
            localMusicSearch(library, request, config) { song, matches ->
                ensureActive()
                lyricRepository.matchLocalLyrics(song, matches)
            }
        }
    }

    fun search(query: String) { if (query != searchQuery) { searchQuery = query; submitSearch() } }
    fun onSearchOpened() {
        val cfg = settings.value.search
        val queryCleared = !cfg.rememberQuery && searchQuery.isNotEmpty()
        if (queryCleared) searchQuery = ""
        val changed = syncSearchStateToSettings(forceDefaults = !cfg.rememberFilters)
        if (queryCleared || (changed && searchQuery.isNotBlank())) submitSearch()
    }
    private fun syncSearchStateToSettings(forceDefaults: Boolean): Boolean {
        val cfg = settings.value.search
        val allowed = cfg.effectiveSources(settings.value.cloudDisabled)
        val wantedCloud = when {
            allowed.size == 1 -> SearchContentScope.CLOUD in allowed
            forceDefaults -> cfg.effectiveDefaultScope(settings.value.cloudDisabled) == SearchContentScope.CLOUD
            else -> searchCloud && cloudEnabled && SearchContentScope.CLOUD in allowed
        }
        val category = if (forceDefaults) cfg.defaultCategory else searchCategory
        val wantedCategory = availableSearchCategory(category, wantedCloud)
        val changed = wantedCloud != searchCloud || wantedCategory != searchCategory
        searchCloud = wantedCloud
        searchCategory = wantedCategory
        return changed
    }
    fun recordSearchHistory(query: String = searchQuery) {
        val trimmed = query.trim()
        val cfg = settings.value.search
        if (!cfg.historyEnabled || trimmed.isEmpty()) return
        val updated = (listOf(trimmed) + searchHistory.filterNot { it.equals(trimmed, ignoreCase = true) })
            .take(cfg.historyLimit)
        if (updated != searchHistory) {
            searchHistory = updated
            history.saveSearchHistory(updated)
        }
    }
    fun removeSearchHistoryItem(query: String) {
        val updated = searchHistory.filterNot { it == query }
        if (updated != searchHistory) {
            searchHistory = updated
            history.saveSearchHistory(updated)
        }
    }
    fun clearSearchHistory() {
        if (searchHistory.isNotEmpty()) {
            searchHistory = emptyList()
            history.saveSearchHistory(emptyList())
        }
    }
    fun changeSearchScope(cloud: Boolean) {
        val allowed = settings.value.search.effectiveSources(settings.value.cloudDisabled)
        val nextCloud = cloud && cloudEnabled && SearchContentScope.CLOUD in allowed
        searchCloud = if (SearchContentScope.LOCAL !in allowed && cloudEnabled) true else nextCloud
        searchCategory = availableSearchCategory(searchCategory, searchCloud)
        submitSearch()
    }
    private fun availableSearchCategory(category: SearchCategory, cloud: Boolean): SearchCategory {
        val appearance = settings.value
        val scope = if (cloud) SearchContentScope.CLOUD else SearchContentScope.LOCAL
        return category.takeIf { it in appearance.search.categories(scope, appearance.cloudSearchSource) } ?: SearchCategory.ALL
    }
    fun changeSearchCategory(category: SearchCategory) {
        searchCategory = availableSearchCategory(category, searchCloud)
        submitSearch()
    }
    private fun submitSearch() {
        searchJob?.cancel(); searchHits = emptyList(); searchResults = emptyList(); searchHasMore = false
        searching = searchQuery.isNotBlank()
        queries.value = MusicSearchRequest(searchQuery, searchCloud, searchCategory, settings.value.cloudSearchSource, ++searchRevision)
    }
    fun loadMoreSearch() {
        if (searching || !searchHasMore || !searchCloud) return
        val request = queries.value
        searchJob = viewModelScope.launch {
            searching = true
            try {
                val page = cloudSearch(request.query, request.category, cloudSearchOffset, request.source)
                if (request == queries.value) {
                    cloudSearchOffset = page.nextOffset; searchHasMore = page.hasMore
                    searchHits = (searchHits + page.items).distinctBy { it.key }
                    searchResults = searchHits.filter { it.kind == SearchCategory.SONG || it.kind == SearchCategory.LYRICS }.mapNotNull { it.song }
                    registerSongs(searchResults)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = tr("cloud_search_failed", "云端搜索失败，请重试") }
            finally { if (queries.value == request) searching = false }
        }
    }
    fun openSearchHit(hit: MusicSearchHit) {
        recordSearchHistory(searchQuery)
        when (hit.kind) {
            SearchCategory.SONG, SearchCategory.LYRICS -> hit.song?.let { song -> play(searchResults, searchResults.indexOf(song)) }
            SearchCategory.ALBUM -> openSongAlbum(hit.song ?: Song(0, "", hit.subtitle, hit.title, hit.id, hit.artistId, uri = "", artwork = hit.artwork, cloud = hit.cloud))
            SearchCategory.ARTIST -> openSongArtist(hit.song ?: Song(0, "", hit.title, "", artistId = hit.id, uri = "", artwork = hit.artwork, cloud = hit.cloud))
            SearchCategory.VOICE -> viewModelScope.launch { try { app.api.voiceSong(hit.id)?.let { play(listOf(it)) } }
                catch (e: CancellationException) { throw e } catch (e: Exception) { cloudFailure(e) } }
            SearchCategory.BLOG -> {
                val content = CloudPlaylistContent(CloudPlaylist(hit.id, hit.title, 0, hit.artwork), "radio")
                pushCollection(MusicCollection("cloud:radio:${hit.id}", hit.title, hit.subtitle, emptyList(), hit.artwork), content)
                loadCloudSongs(content)
            }
            else -> Unit
        }
    }
    fun isFavorite(song: Song): Boolean = when {
        song.isKugou -> song.kugouHash in kugouLikedHashes
        song.netease -> song.id in cloudLikedIds
        else -> song.key in history.favorites()
    }
    fun toggleFavorite(song: Song) {
        if (song.isKugou) { setKugouLiked(song, song.kugouHash !in kugouLikedHashes); return }
        if (!song.netease) { history.toggle(song); notifyNotificationControlsChanged(); return }
        val user = account ?: run { error = tr("login_required", "请先登录网易云音乐"); return }
        if (!liking.add(song.id)) return
        val generation = cloudGeneration
        viewModelScope.launch {
            try {
                likesJob?.join()
                if (generation != cloudGeneration || account?.userId != user.userId) return@launch
                if (!cloudLikesReady) { cloudLikedIds = app.api.likedSongIds(user.userId); cloudLikesReady = true }
                if (generation != cloudGeneration || account?.userId != user.userId) return@launch
                val like = song.id !in cloudLikedIds
                app.api.likeSong(song.id, like)
                if (generation != cloudGeneration || account?.userId != user.userId) return@launch
                cloudLikedIds = if (like) cloudLikedIds + song.id else cloudLikedIds - song.id
                notifyNotificationControlsChanged()
                val liked = cloudPlaylists.firstOrNull { it.specialType == 5 && it.creatorId == user.userId }
                if (liked != null) {
                    cloudPlaylists = cloudPlaylists.map { if (it.id == liked.id) it.copy(count = (it.count + if (like) 1 else -1).coerceAtLeast(0)) else it }
                    cloudContents.remove(liked.id)
                    collectionDestinations.values.mapNotNull { it.cloud }.filter { it.source == "playlist" && it.playlist.id == liked.id }.distinct().forEach { content ->
                        content.songs = if (like) (listOf(song) + content.songs).distinctBy { it.key } else content.songs.filterNot { it.id == song.id }
                        content.total = (content.total + if (like) 1 else -1).coerceAtLeast(0)
                    }
                    withContext(Dispatchers.IO) { app.api.invalidatePlaylist(liked.id) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == cloudGeneration) cloudFailure(e) }
            finally { liking.remove(song.id) }
        }
    }
    fun isArtistFollowed(artistId: Long): Boolean? = followedArtistStates[artistId]
    suspend fun refreshArtistFollowed(artistId: Long): Boolean? {
        val user = account ?: return null
        if (!cloudEnabled || artistId <= 0L) return null
        val generation = cloudGeneration
        return try {
            val followed = app.api.artistFollowed(artistId)
            if (generation == cloudGeneration && account?.userId == user.userId) {
                followedArtistStates = followedArtistStates + (artistId to followed)
                followed
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    fun toggleArtistFollow(artistId: Long, targetFollow: Boolean, onResult: (Boolean) -> Unit = {}) {
        val user = account ?: run { onResult(false); return }
        if (!cloudEnabled || artistId <= 0L) { onResult(false); return }
        if (!followingArtists.add(artistId)) return
        val generation = cloudGeneration
        viewModelScope.launch {
            try {
                app.api.followArtist(artistId, targetFollow)
                if (generation != cloudGeneration || account?.userId != user.userId) {
                    onResult(false)
                    return@launch
                }
                followedArtistStates = followedArtistStates + (artistId to targetFollow)
                onResult(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == cloudGeneration) cloudFailure(e)
                onResult(false)
            } finally {
                followingArtists.remove(artistId)
            }
        }
    }
    fun addSongToCloudPlaylist(playlist: CloudPlaylist, song: Song, complete: (Boolean) -> Unit = {}) {
        addSongsToCloudPlaylist(playlist, listOf(song), complete)
    }
    fun createCloudPlaylistAndAddSong(name: String, song: Song, complete: (Boolean) -> Unit = {}) {
        val user = account ?: run { complete(false); return }
        val clean = name.trim()
        if (clean.isBlank() || !song.netease || song.id <= 0L) { complete(false); return }
        viewModelScope.launch {
            try {
                val id = app.api.createPlaylist(clean)
                if (id != null && id > 0L) {
                    app.api.addSongToPlaylist(id, song.id)
                    refreshCloud()
                    complete(true)
                } else {
                    error = tr("playlist_create_failed", "新建歌单失败，请稍后重试")
                    complete(false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (account?.userId == user.userId) error = tr("playlist_create_failed", "新建歌单失败，请稍后重试")
                complete(false)
            }
        }
    }

    fun createCloudPlaylist(name: String, complete: (Boolean) -> Unit = {}) {
        val user = account ?: run { complete(false); return }
        val clean = name.trim()
        if (clean.isBlank()) { complete(false); return }
        viewModelScope.launch {
            try {
                val id = app.api.createPlaylist(clean)
                if (id != null && id > 0L) {
                    refreshCloud()
                    complete(true)
                } else {
                    error = tr("playlist_create_failed", "新建歌单失败，请稍后重试")
                    complete(false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (account?.userId == user.userId) error = tr("playlist_create_failed", "新建歌单失败，请稍后重试")
                complete(false)
            }
        }
    }


    fun addSongsToCloudPlaylist(playlist: CloudPlaylist, tracks: List<Song>, complete: (Boolean) -> Unit = {}) {
        val user = account ?: run { complete(false); return }
        val neteaseSongs = tracks.filter { it.netease && it.id > 0L }.distinctBy { it.key }
        val songIds = neteaseSongs.map { it.id }.distinct()
        if (songIds.isEmpty() || playlist.provider == PROVIDER_QQ || playlist.provider == PROVIDER_KUGOU ||
            playlist.creatorId != user.userId || playlist.specialType == 5) {
            complete(false)
            return
        }
        val generation = cloudGeneration
        viewModelScope.launch {
            // 网易云客户端接口偶发限流 / 网络抖动，失败重试一次再判定。
            var added = false
            for (attempt in 0 until 2) {
                try {
                    app.api.addSongsToPlaylist(playlist.id, songIds)
                    added = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (attempt == 0) kotlinx.coroutines.delay(400)
                }
            }
            if (!added) { complete(false); return@launch }
            // 请求已经成功：即便期间发生过云端刷新（generation 变化），也只是跳过本地乐观更新，
            // 不能再回报「添加失败」让用户重复点击。
            if (generation == cloudGeneration) {
                cloudContents.remove(contentKey(playlist))
                collectionDestinations.values.mapNotNull { it.cloud }
                    .filter { it.source == "playlist" && it.playlist.id == playlist.id }
                    .distinct()
                    .forEach { content ->
                        val existingKeys = content.songs.mapTo(hashSetOf()) { it.key }
                        val appended = neteaseSongs.filterNot { it.key in existingKeys }
                        if (appended.isNotEmpty()) {
                            content.songs = appended + content.songs
                            content.total += appended.size
                        }
                    }
                cloudPlaylists = cloudPlaylists.map { entry ->
                    if (entry.id == playlist.id) entry.copy(count = entry.count + songIds.size) else entry
                }
            }
            complete(true)
        }
    }

    fun removeSongsFromCloudPlaylist(playlist: CloudPlaylist, tracks: List<Song>, complete: (Boolean) -> Unit = {}) {
        val user = account ?: run { complete(false); return }
        val ownerId = playlist.creatorId.takeIf { it > 0L }
            ?: cloudPlaylists.firstOrNull { it.id == playlist.id }?.creatorId
            ?: 0L
        val songIds = tracks.filter { it.netease && it.id > 0L }.map { it.id }.distinct()
        if (songIds.isEmpty() || ownerId != user.userId || playlist.provider == PROVIDER_QQ || playlist.provider == PROVIDER_KUGOU) {
            complete(false)
            return
        }
        val idSet = songIds.toHashSet()
        val generation = cloudGeneration
        viewModelScope.launch {
            try {
                app.api.removeSongsFromPlaylist(playlist.id, songIds)
                if (generation != cloudGeneration) { complete(false); return@launch }
                cloudContents.remove(contentKey(playlist))
                collectionDestinations.values.mapNotNull { it.cloud }
                    .filter { it.source == "playlist" && it.playlist.id == playlist.id }
                    .distinct()
                    .forEach { content ->
                        val before = content.songs.size
                        content.songs = content.songs.filterNot { it.id in idSet }
                        val removedCount = (before - content.songs.size).coerceAtLeast(songIds.size)
                        content.total = (content.total - removedCount).coerceAtLeast(content.songs.size)
                    }
                cloudPlaylists = cloudPlaylists.map { entry ->
                    if (entry.id == playlist.id) entry.copy(count = (entry.count - songIds.size).coerceAtLeast(0)) else entry
                }
                if (playlist.specialType == 5) {
                    cloudLikedIds = cloudLikedIds - idSet
                }
                complete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                complete(false)
            }
        }
    }

    fun isOwnedNeteasePlaylist(content: CloudPlaylistContent?): Boolean {
        val user = account ?: return false
        if (content == null || content.source != "playlist" || content.playlist.provider == PROVIDER_QQ || content.playlist.provider == PROVIDER_KUGOU) return false
        val ownerId = content.playlist.creatorId.takeIf { it > 0L }
            ?: cloudPlaylists.firstOrNull { it.id == content.playlist.id }?.creatorId
            ?: 0L
        return ownerId == user.userId && ownerId > 0L
    }

    fun reorderCloudPlaylist(content: CloudPlaylistContent, orderedSongs: List<Song>) {
        val user = account ?: return
        if (content.source != "playlist" || content.playlist.provider == PROVIDER_QQ || content.playlist.provider == PROVIDER_KUGOU) return
        val ownerId = content.playlist.creatorId.takeIf { it > 0L }
            ?: cloudPlaylists.firstOrNull { it.id == content.playlist.id }?.creatorId
            ?: 0L
        if (ownerId != user.userId) return
        val uniqueOrdered = orderedSongs.distinctBy { it.key }
        val previousSongs = content.songs
        content.songs = uniqueOrdered
        cloudContents[contentKey(content.playlist)]?.let { cached ->
            if (cached !== content) cached.songs = uniqueOrdered
        }
        val generation = cloudGeneration
        viewModelScope.launch {
            try {
                val orderedIds = uniqueOrdered.map { it.id }.filter { it > 0L }
                val allIds = if (!content.hasMore) {
                    orderedIds
                } else {
                    val fullIds = app.api.playlistTrackIds(content.playlist.id)
                    if (fullIds.isEmpty()) orderedIds
                    else {
                        val orderedSet = orderedIds.toHashSet()
                        orderedIds + fullIds.filterNot { it in orderedSet }
                    }
                }
                app.api.updatePlaylistSongOrder(content.playlist.id, allIds)
                if (generation != cloudGeneration) return@launch
                cloudContents.remove(contentKey(content.playlist))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == cloudGeneration) {
                    content.songs = previousSongs
                    cloudFailure(e)
                }
            }
        }
    }

    fun addSongsToLocalPlaylist(playlistId: String, tracks: List<Song>) {
        val keys = tracks.filter { !it.cloud }.map { it.key }.distinct()
        if (keys.isEmpty()) return
        history.savePlaylists(history.playlists().map { playlist ->
            if (playlist.id == playlistId) playlist.copy(songKeys = (playlist.songKeys + keys).distinct()) else playlist
        })
    }

    fun createLocalPlaylistWithSongs(name: String, tracks: List<Song>) {
        val trimmed = name.trim()
        val keys = tracks.filter { !it.cloud }.map { it.key }.distinct()
        if (trimmed.isEmpty()) return
        history.savePlaylists(history.playlists() + LocalPlaylist(java.util.UUID.randomUUID().toString(), trimmed, keys))
    }

    fun removeSongsFromLocalPlaylist(playlistId: String, songKeys: Set<String>) {
        if (songKeys.isEmpty()) return
        history.savePlaylists(history.playlists().map { playlist ->
            if (playlist.id == playlistId) playlist.copy(songKeys = playlist.songKeys.filterNot { it in songKeys }) else playlist
        })
    }

    fun reorderLocalPlaylist(playlistId: String, orderedSongKeys: List<String>) {
        val orderedSet = orderedSongKeys.toSet()
        history.savePlaylists(history.playlists().map { playlist ->
            if (playlist.id == playlistId) {
                val hiddenKeys = playlist.songKeys.filterNot { it in orderedSet }
                playlist.copy(songKeys = orderedSongKeys + hiddenKeys)
            } else playlist
        })
    }

    suspend fun refreshCloudDailyCollectionNow() {
        if (!cloudEnabled || account == null) return
        val generation = cloudGeneration
        val tracks = fetchCloudDailySongs(refresh = true)
        if (generation != cloudGeneration) return
        val artwork = tracks.firstOrNull { it.artwork.isNotBlank() }?.artwork.orEmpty()
        collectionDestinations.values.filter { it.collection.key == "cloud:daily" }.forEach { destination ->
            destination.collection = destination.collection.copy(
                songs = tracks,
                artwork = artwork.ifBlank { destination.collection.artwork },
            )
            if (destination.id == activeCollectionId) collection = destination.collection
        }
    }

    fun refreshCloudDailyCollection() {
        viewModelScope.launch { refreshCloudDailyCollectionNow() }
    }
    fun openListeningRank() {
        val user = account ?: return
        listeningRankWeek = false
        val content = CloudPlaylistContent(CloudPlaylist(user.userId, tr("listening_rank", "听歌排行"), 0, ""), "rank")
        pushCollection(MusicCollection("cloud:rank:${user.userId}", content.playlist.name, "", emptyList(), content.playlist.artwork), content)
        loadCloudSongs(content)
    }
    internal fun openNeteaseCloudDrive() {
        val user = account?.takeIf { cloudEnabled } ?: return
        val playlist = CloudPlaylist(user.userId, tr("netease_cloud_drive", "音乐云盘"), 0, "")
        val content = CloudPlaylistContent(playlist, NETEASE_CLOUD_DRIVE_SOURCE)
        pushCollection(MusicCollection("cloud:drive:${user.userId}", playlist.name, "", emptyList()), content)
        loadCloudSongs(content)
    }

    internal fun uploadLocalSongsToNetease(songs: List<Song>): Boolean {
        if (!showLocalCloudUpload) return false
        return uploadToNeteaseCloud(songs.filterNot(Song::cloud).map { Uri.parse(it.uri) to it })
    }

    internal fun uploadFilesToNeteaseCloud(uris: List<Uri>) {
        uploadToNeteaseCloud(uris.map { it to null })
    }

    private fun uploadToNeteaseCloud(files: List<Pair<Uri, Song?>>): Boolean {
        val tracks = files.distinctBy { it.first }
        if (!cloudEnabled || tracks.isEmpty() || neteaseCloudUploadJob?.isCompleted == false) return false
        val user = account ?: run {
            error = tr("login_required", "请先登录网易云音乐")
            return false
        }
        val uploader = app.api.cloudUploader(app)
        neteaseCloudUploadProgress = 1 to tracks.size
        Toast.makeText(app, tr("netease_cloud_upload_started", "开始上传 %d 首歌曲到音乐云盘").format(tracks.size), Toast.LENGTH_SHORT).show()
        neteaseCloudUploadJob = viewModelScope.launch {
            var succeeded = 0
            try {
                tracks.forEachIndexed { index, (uri, song) ->
                    ensureActive()
                    neteaseCloudUploadProgress = index + 1 to tracks.size
                    try {
                        uploader.upload(uri, song)
                        succeeded++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e is CloudApiException && e.status == 301) {
                            cloudFailure(e)
                            return@launch
                        }
                    }
                }
                if (succeeded > 0) {
                    refreshCloudDriveArtwork(force = true)
                    collectionDestinations.values.filter {
                        it.cloud?.source == NETEASE_CLOUD_DRIVE_SOURCE && it.cloud?.playlist?.id == user.userId
                    }.forEach { refreshCloudSongs(it, force = true) }
                }
                val message = when (succeeded) {
                    tracks.size -> tr("netease_cloud_upload_success", "已上传 %d 首歌曲到音乐云盘").format(succeeded)
                    0 -> tr("netease_cloud_upload_failed", "上传到音乐云盘失败，请重试")
                    else -> tr("netease_cloud_upload_partial", "已上传 %1\$d 首歌曲，%2\$d 首上传失败")
                        .format(succeeded, tracks.size - succeeded)
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } finally {
                neteaseCloudUploadProgress = null
            }
        }
        return true
    }

    fun openCloudRecent() {
        val user = account ?: return
        val initialSongs = cloudRecentSongs
        val artwork = initialSongs.firstOrNull()?.artwork.orEmpty()
        val content = CloudPlaylistContent(CloudPlaylist(user.userId, tr("recent_played", "最近播放"), initialSongs.size, artwork), "recent")
        if (initialSongs.isNotEmpty()) {
            content.songs = initialSongs
            content.total = initialSongs.size
            content.hasMore = false
        }
        pushCollection(MusicCollection("cloud:recent:${user.userId}", content.playlist.name, "", initialSongs, artwork), content)
        if (initialSongs.isEmpty()) loadCloudSongs(content)
    }
    /** Device-wide recent playback (local, NetEase, QQ and Kugou). */
    fun openRecentPlayed() {
        // The listening log only keeps qualified plays; local MediaStore history
        // covers short previews and songs played before the log was introduced.
        val localRecent = songs
            .filter { history.recent(it) > 0L }
            .sortedByDescending { history.recent(it) }
        val recent = (app.listeningProfileStore.recentSongs(120) + localRecent)
            .distinctBy { it.key }
            .take(120)
        if (recent.isEmpty()) {
            error = tr("history_empty", "暂无播放记录")
            return
        }
        val artwork = recent.firstOrNull()?.artwork.orEmpty()
        pushCollection(MusicCollection("history:recent", tr("history", "历史播放"), "", recent, artwork), null)
    }

    fun playCloudPlaylist(playlist: CloudPlaylist) {
        if (!cloudEnabled) return
        val key = contentKey(playlist)
        val cached = cloudContents[key]?.takeIf {
            it.songs.isNotEmpty() && !(it.loadedAt > 0 && System.currentTimeMillis() - it.loadedAt > CloudMetadataCache.FRESH_MS)
        }
        if (cached != null) {
            playCollection(cached.songs, 0, cached)
            return
        }
        val content = CloudPlaylistContent(playlist)
        cloudContents[key] = content
        val generation = cloudGeneration
        val isQq = playlist.provider == PROVIDER_QQ
        val isKugou = playlist.provider == PROVIDER_KUGOU
        val qqGen = qqGeneration
        cloudHomePlayJob?.cancel()
        cloudHomePlayJob = viewModelScope.launch {
            try {
                val page = when {
                    isQq -> app.qq.playlistSongs(playlist.id)
                    isKugou -> kugouPlaylistPage(content, playlist.remoteId.ifBlank { playlist.id.toString() })
                    else -> app.api.playlistSongs(playlist.id)
                }
                ensureActive()
                if (generation != cloudGeneration || (isQq && qqGen != qqGeneration)) return@launch
                content.songs = page.items
                content.offset = page.nextOffset
                content.loadedAt = System.currentTimeMillis()
                content.hasMore = page.hasMore
                page.total?.let { content.total = it }
                if (page.items.isNotEmpty()) playCollection(page.items, 0, content)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == cloudGeneration) error = tr("cloud_play_failed", "播放失败，请稍后重试")
            }
        }
    }
    fun changeListeningRankPeriod(week: Boolean) {
        if (listeningRankWeek == week) return
        val old = cloudCollection?.takeIf { it.source == "rank" } ?: return
        listeningRankWeek = week
        old.job?.cancel()
        val content = CloudPlaylistContent(old.playlist, old.source)
        cloudCollection = content
        collectionDestinations[activeCollectionId]?.cloud = content
        loadCloudSongs(content)
    }
    private fun cancelHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        heartbeatLoading = false
    }
    private fun enterHeartbeat(player: MediaController) {
        spotlightPlayingKey = null
        val user = account ?: return
        val startingItem = player.currentMediaItem ?: return
        val generation = cloudGeneration
        heartbeatLoading = true
        heartbeatJob = viewModelScope.launch {
            try {
                var liked = cloudPlaylists.firstOrNull { it.specialType == 5 && it.creatorId == user.userId }
                if (liked == null) liked = app.api.playlists(user.userId).items.firstOrNull { it.specialType == 5 && it.creatorId == user.userId }
                val likedIds = if (liked != null) app.api.likedSongIds(user.userId) else emptySet()
                val seed = current?.id?.takeIf { it in likedIds } ?: likedIds.randomOrNull()
                if (liked == null || seed == null) {
                    error = tr("heartbeat_needs_likes", "先收藏几首喜欢的音乐，再试试心动模式")
                    setListRepeat(player)
                    return@launch
                }
                val heartbeat = app.api.heartbeatSongs(liked.id, seed)
                // 心动模式同样把在线心动推荐与「我喜欢的音乐」穿插（每 3 首夹 1 首）。
                val likedSongs = neteaseLikedCache.ifEmpty {
                    runCatching { app.api.playlistSongs(liked.id, limit = 200).items }.getOrNull().orEmpty()
                }
                if (likedSongs.isNotEmpty()) neteaseLikedCache = likedSongs
                val tracks = interleaveLiked(heartbeat, likedSongs, every = 3).ifEmpty { heartbeat }
                ensureActive()
                if (generation != cloudGeneration || originalHeartbeatQueue != null || !settings.value.heartbeatEnabled ||
                    player.currentMediaItem != startingItem || player.repeatMode != Player.REPEAT_MODE_ONE) return@launch
                if (tracks.isEmpty()) {
                    error = tr("heartbeat_empty", "暂时没有心动推荐")
                    setListRepeat(player)
                    return@launch
                }
                originalHeartbeatQueue = HeartbeatQueue(List(player.mediaItemCount, player::getMediaItemAt),
                    player.currentMediaItemIndex, player.currentPosition.coerceAtLeast(0), cloudQueue)
                cloudQueue = null
                shufflePrefetchJob?.cancel()
                shufflePrefetchJob = null
                playbackMode = HEARTBEAT_PLAYBACK_MODE
                setListRepeat(player)
                registerSongs(tracks)
                player.setMediaItems(tracks.map(::mediaItem), 0, 0L)
                player.prepare()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == cloudGeneration) { setListRepeat(player); cloudFailure(e) }
            }
            finally {
                if (generation == cloudGeneration && isActive) { heartbeatJob = null; heartbeatLoading = false }
            }
        }
    }
    private fun leaveHeartbeat() {
        cancelHeartbeat()
        val original = originalHeartbeatQueue ?: return
        val player = controller ?: return
        originalHeartbeatQueue = null
        val content = original.content ?: cloudQueue
        cloudQueue = content
        playbackMode = 0
        setListRepeat(player)
        val savedIds = original.items.mapTo(hashSetOf()) { it.mediaId }
        val loadedWhileAway = content?.songs.orEmpty().filter { it.key !in savedIds }.map(::mediaItem)
        player.setMediaItems(original.items + loadedWhileAway, original.index, original.positionMs)
        player.prepare()
    }
    private fun markRoaming(active: Boolean, provider: String = roamingProvider) {
        roamingModeActive = active
        roamingProvider = provider
        roamingActiveProvider = if (active) provider else null
        if (active) spotlightPlayingKey = null
        // 把漫游归属同步给播放服务随队列一起持久化，进程/服务重建后仍能识别 FM 会话。
        runCatching {
            btm.m.auraplayer.playback.PlaybackService.activeInstance
                ?.setRoamingSession(if (active) provider else null)
        }
    }

    /** 清空本轮私人FM会话的去重窗口与游标（重新开启/切换 FM 来源时调用）。 */
    private fun resetRoamingSession() {
        roamingSeenOrder.clear()
        roamingSeenSet.clear()
        roamingLastEmptyAtMs = 0L
        roamingSourceCursor = 0
        roamingLastSeedSong = null
    }

    private fun rememberRoamingSeen(tracks: List<Song>) {
        tracks.forEach { song ->
            val key = song.key
            if (key.isBlank() || !roamingSeenSet.add(key)) return@forEach
            roamingSeenOrder.addLast(key)
            while (roamingSeenOrder.size > ROAMING_SEEN_MAX) {
                roamingSeenSet.remove(roamingSeenOrder.removeFirst())
            }
        }
    }

    private fun currentQueueKeys(player: Player?): Set<String> {
        val p = player ?: return emptySet()
        return (0 until p.mediaItemCount).mapTo(HashSet(p.mediaItemCount)) { p.getMediaItemAt(it).mediaId }
    }

    /** 今日精选卡片的播放入口：记录归属卡片，真正的 play() 调用时落到 spotlightPlayingKey。 */
    internal fun playFromSpotlight(key: String, action: () -> Unit) {
        pendingSpotlightKey = key
        pendingSpotlightAtMs = android.os.SystemClock.elapsedRealtime()
        action()
    }

    /** 取出并消费待生效的今日精选卡片归属；超时未触发播放则丢弃，避免串到之后的普通播放。 */
    private fun consumeSpotlightKey(): String? {
        val key = pendingSpotlightKey ?: return null
        val fresh = android.os.SystemClock.elapsedRealtime() - pendingSpotlightAtMs <= 15_000L
        pendingSpotlightKey = null
        return if (fresh) key else null
    }
    fun refreshRoamingPreview() {
        if (!cloudEnabled || account == null || roamingModeActive) return
        val generation = cloudGeneration
        viewModelScope.launch {
            val online = cloudSection { app.api.personalFmSongs() }.orEmpty()
            if (generation != cloudGeneration || online.isEmpty()) return@launch
            // 在线私人FM与「我喜欢的音乐」穿插。
            val songs = interleaveLiked(online, neteaseLikedPool(), every = 3)
            if (songs.isEmpty()) return@launch
            roamingBatch = songs
            roamingPreviewSong = songs.firstOrNull()
        }
    }
    fun startRoamingMode() {
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        // 已有网易云私人FM队列（可能是暂停/服务重建后恢复的）→ 续播当前曲，绝不重建队列从头开始。
        if (roamingModeActive && roamingProvider == "" && player.mediaItemCount > 0) {
            resumeRoamingPlayback(player, "")
            return
        }
        if (!cloudEnabled || account == null) return
        val generation = cloudGeneration
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        viewModelScope.launch {
            resetRoamingSession()
            val seed = roamingBatch
            val tracks = fetchFreshRoamingTracks(emptySet(), kugouSource = false, targetOnline = 9, seed = seed)
                .ifEmpty { seed }
            if (generation != cloudGeneration) return@launch
            if (tracks.isEmpty()) {
                error = tr("roaming_empty", "暂时没有漫游推荐")
                return@launch
            }
            cancelHeartbeat()
            originalHeartbeatQueue = null
            cloudQueue = null
            shufflePrefetchJob?.cancel()
            shufflePrefetchJob = null
            markRoaming(true, "")
            lastExitedRoamingAtMs = 0L
            playbackMode = ROAMING_PLAYBACK_MODE
            setListRepeat(player)
            registerSongs(tracks)
            rememberRoamingSeen(tracks)
            roamingLastSeedSong = tracks.lastOrNull { it.cloud }
            player.setMediaItems(tracks.map(::mediaItem), 0, 0L)
            player.prepare()
            player.play()
            roamingBatch = emptyList()
            notifyNotificationControlsChanged()
        }
    }

    /** 恢复已有的私人FM会话：保留队列与暂停位置，直接继续播放（ENDED 时先续歌）。 */
    private fun resumeRoamingPlayback(player: Player, provider: String) {
        markRoaming(true, provider)
        playbackMode = ROAMING_PLAYBACK_MODE
        lastExitedRoamingAtMs = 0L
        setListRepeat(player)
        if (player.playbackState == Player.STATE_ENDED) {
            resumeRoamingAfterEnded(player)
        } else {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
        notifyNotificationControlsChanged()
    }

    /** 漫游队列处于 STATE_ENDED 时点播放：先续一批新歌接到末尾之后继续；续不到才从头循环本批。 */
    private fun resumeRoamingAfterEnded(player: Player) {
        if (roamingLoadMoreJob?.isActive == true) return
        val kugouSource = roamingProvider == ROAMING_PROVIDER_KUGOU
        if (!cloudEnabled || (!kugouSource && account == null)) {
            if (player.mediaItemCount > 0) { player.seekToDefaultPosition(0); player.play() }
            return
        }
        val generation = if (kugouSource) kugouGeneration else cloudGeneration
        val oldCount = player.mediaItemCount
        roamingLoadMoreJob = viewModelScope.launch {
            try {
                val fresh = fetchFreshRoamingTracks(currentQueueKeys(player), kugouSource, targetOnline = if (kugouSource) 12 else 6)
                val stillSame = if (kugouSource) generation == kugouGeneration else generation == cloudGeneration
                if (!stillSame || !roamingModeActive) return@launch
                if (fresh.isNotEmpty()) {
                    registerSongs(fresh)
                    rememberRoamingSeen(fresh)
                    player.addMediaItems(fresh.map(::mediaItem))
                    trimRoamingQueue(player)
                    val targetIndex = oldCount.coerceIn(0, (player.mediaItemCount - 1).coerceAtLeast(0))
                    if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition(targetIndex)
                    player.prepare()
                    player.play()
                } else if (player.mediaItemCount > 0) {
                    player.seekToDefaultPosition(0)
                    player.play()
                }
            } finally {
                val stillSame = if (kugouSource) generation == kugouGeneration else generation == cloudGeneration
                if (stillSame && roamingLoadMoreJob === coroutineContext[Job]) roamingLoadMoreJob = null
            }
        }
    }

    private fun loadMoreRoamingSongs(player: Player) {
        if (roamingLoadMoreJob?.isActive == true || !roamingModeActive) return
        val kugouSource = roamingProvider == ROAMING_PROVIDER_KUGOU
        if (!cloudEnabled) return
        if (!kugouSource && account == null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (roamingLastEmptyAtMs > 0L && now - roamingLastEmptyAtMs < ROAMING_EMPTY_COOLDOWN_MS) return
        val generation = if (kugouSource) kugouGeneration else cloudGeneration
        roamingLoadMoreJob = viewModelScope.launch {
            try {
                val fresh = fetchFreshRoamingTracks(
                    currentQueueKeys(player),
                    kugouSource = kugouSource,
                    targetOnline = if (kugouSource) 12 else 6,
                )
                val stillSame = if (kugouSource) generation == kugouGeneration else generation == cloudGeneration
                if (!stillSame || !roamingModeActive) return@launch
                if (fresh.isEmpty()) {
                    roamingLastEmptyAtMs = android.os.SystemClock.elapsedRealtime()
                    return@launch
                }
                roamingLastEmptyAtMs = 0L
                registerSongs(fresh)
                rememberRoamingSeen(fresh)
                player.addMediaItems(fresh.map(::mediaItem))
                trimRoamingQueue(player)
            } finally {
                val stillSame = if (kugouSource) generation == kugouGeneration else generation == cloudGeneration
                if (stillSame && roamingLoadMoreJob === coroutineContext[Job]) roamingLoadMoreJob = null
            }
        }
    }

    /** 私人FM 队列过长时裁掉当前曲之前的已播历史（保留当前曲前后缓冲），避免长播无限膨胀。 */
    private fun trimRoamingQueue(player: Player) {
        val count = player.mediaItemCount
        if (count <= ROAMING_TRIM_THRESHOLD) return
        val current = player.currentMediaItemIndex
        val removeCount = (current - ROAMING_TRIM_KEEP_BEHIND).coerceAtMost(count - 40)
        if (removeCount > 0) player.removeMediaItems(0, removeCount)
    }

    /**
     * 拉取一批“全新”的私人FM曲目：在线推荐按来源持续取流（绕过本地缓存、酷狗多源轮换），
     * 会话内去重窗口过滤已推荐过的在线曲目，再与「我喜欢的音乐」每 3 首穿插 1 首；
     * 整批全是重复/接口为空时返回空，由调用方进入冷却。
     */
    private suspend fun fetchFreshRoamingTracks(
        existing: Set<String>,
        kugouSource: Boolean,
        targetOnline: Int,
        seed: List<Song> = emptyList(),
    ): List<Song> {
        val online = collectRoamingOnline(kugouSource, existing, targetOnline, seed)
        val liked = if (kugouSource) kugouLikedPool() else neteaseLikedPool()
        val merged = interleaveRoaming(online, liked, existing)
        if (merged.isNotEmpty()) return merged
        // 在线推荐全被过滤/接口失败：用喜欢列表洗牌兜底，保证 FM 永不断粮。
        return liked.shuffled().filter { it.key !in existing }.distinctBy { it.key }.take(8)
    }

    private suspend fun collectRoamingOnline(
        kugouSource: Boolean,
        existing: Set<String>,
        target: Int,
        seed: List<Song> = emptyList(),
    ): List<Song> {
        val result = LinkedHashMap<String, Song>()
        fun accept(songs: List<Song>): Int {
            var added = 0
            for (song in songs) {
                val key = song.key
                if (key.isBlank() || key in existing || key in roamingSeenSet || result.containsKey(key)) continue
                result[key] = song
                added++
            }
            return added
        }
        accept(seed)
        if (kugouSource) {
            val triedSources = HashSet<Int>()
            var attempts = 0
            while (result.size < target && attempts < 5) {
                val source = nextKugouRoamingSource(triedSources)
                triedSources.add(source)
                attempts++
                val batch = try {
                    fetchKugouRoamingSource(source)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (batch.isNotEmpty() && accept(batch) > 0) {
                    roamingLastSeedSong = batch.lastOrNull { it.cloud } ?: batch.lastOrNull()
                }
            }
            if (result.isEmpty()) {
                // 去重窗口/接口全部命中重复：退一步忽略 seen 取一份新歌速递随机页，避免播放器断粮。
                val raw = runCatching {
                    app.kugou.newSongs(kotlin.random.Random.nextInt(1, 11), 30, noCache = true).items.map { it.toSong() }
                }.getOrNull().orEmpty().filter { it.key !in existing }.distinctBy { it.key }
                raw.forEach { result[it.key] = it }
                if (raw.isNotEmpty()) roamingLastSeedSong = raw.last()
            }
        } else {
            var attempts = 0
            while (result.size < target && attempts < 3) {
                attempts++
                val batch = cloudSection { app.api.personalFmSongs() }.orEmpty()
                if (batch.isEmpty()) break
                accept(batch)
                roamingLastSeedSong = batch.lastOrNull { it.cloud } ?: batch.lastOrNull() ?: roamingLastSeedSong
            }
            if (result.size < 2) {
                // 网易云 FM 一次只给 3 首，且重复/限流时可能拿不满：用当前种子曲的相似歌曲补齐。
                val seedSong = roamingLastSeedSong ?: seed.lastOrNull()
                val seedId = seedSong?.takeIf {
                    it.cloud && it.provider != PROVIDER_QQ &&
                        it.provider != btm.m.auraplayer.data.PROVIDER_KUGOU && it.id > 0L
                }?.id ?: 0L
                if (seedId > 0L) {
                    val similar = cloudSection {
                        app.api.similarSongs(seedId, limit = 20, offset = kotlin.random.Random.nextInt(0, 30))
                    }.orEmpty()
                    accept(similar)
                }
            }
        }
        return result.values.toList()
    }

    private fun nextKugouRoamingSource(tried: Set<Int>): Int {
        val total = 5
        repeat(total) {
            val candidate = (roamingSourceCursor++) % total
            if (candidate !in tried) return candidate
        }
        return (roamingSourceCursor++) % total
    }

    /** 酷狗私人FM 多源取流：心动推荐 → 每日推荐 → 新歌速递随机页 → 榜单随机页 → 同歌手灵感台。 */
    private suspend fun fetchKugouRoamingSource(source: Int): List<Song> {
        return when (source) {
            0 -> app.kugou.guessSongs(noCache = true).map { it.toSong() }
            1 -> app.kugou.dailySongs(noCache = true).map { it.toSong() }
            2 -> app.kugou.newSongs(kotlin.random.Random.nextInt(1, 11), 30, noCache = true).items.map { it.toSong() }
            3 -> {
                val charts = kugouCharts.ifEmpty {
                    runCatching { app.kugou.charts(noCache = true) }.getOrNull().orEmpty()
                }.filter { it.id.isNotBlank() }
                val chart = charts.randomOrNull() ?: return emptyList()
                app.kugou.chartSongs(chart.id, kotlin.random.Random.nextInt(1, 4), 30, noCache = true).items.map { it.toSong() }
            }
            else -> {
                val seedArtist = (roamingLastSeedSong ?: current)?.artist
                    ?.substringBefore('/')?.substringBefore('&')?.trim().orEmpty()
                if (seedArtist.isBlank()) return emptyList()
                app.kugou.searchSongs(seedArtist, kotlin.random.Random.nextInt(1, 4), 15, noCache = true).map { it.toSong() }
            }
        }
    }

    /** 私人FM 的在线推荐与「我喜欢的音乐」穿插：每 [every] 首在线插 1 首喜欢的歌（洗牌），双方都避开已在队列里的歌。 */
    private fun interleaveRoaming(online: List<Song>, liked: List<Song>, existing: Set<String>, every: Int = 3): List<Song> {
        val seen = HashSet<String>(existing)
        val base = ArrayList<Song>(online.size)
        online.forEach { song ->
            val key = song.key
            if (key.isNotBlank() && seen.add(key)) base.add(song)
        }
        val pool = ArrayList<Song>()
        liked.forEach { song ->
            val key = song.key
            if (key.isNotBlank() && key !in seen) pool.add(song)
        }
        pool.shuffle()
        if (base.isEmpty()) return emptyList()
        if (pool.isEmpty() || every <= 0) return base
        val merged = ArrayList<Song>(base.size + (base.size + every - 1) / every)
        var nextLiked = 0
        base.forEachIndexed { index, song ->
            merged.add(song)
            if ((index + 1) % every == 0 && nextLiked < pool.size) merged.add(pool[nextLiked++])
        }
        return merged
    }

    /**
     * 把在线推荐与「我喜欢的音乐」穿插：每 [every] 首在线推荐插入 1 首喜欢的歌（喜欢列表随机顺序），
     * 按 key 去重，保持在线推荐的原有顺序；在线列表为空时返回空。
     */
    private fun interleaveLiked(online: List<Song>, liked: List<Song>, every: Int = 3): List<Song> {
        val base = ArrayList<Song>(online.size)
        val seen = HashSet<String>(online.size + liked.size)
        online.forEach { if (seen.add(it.key)) base.add(it) }
        if (base.isEmpty() || liked.isEmpty() || every <= 0) return base
        val pool = ArrayList<Song>()
        liked.forEach { if (it.key !in seen) pool.add(it) }
        if (pool.isEmpty()) return base
        pool.shuffle()
        val merged = ArrayList<Song>(base.size + (base.size + every - 1) / every)
        var nextLiked = 0
        base.forEachIndexed { index, song ->
            merged.add(song)
            if ((index + 1) % every == 0 && nextLiked < pool.size) merged.add(pool[nextLiked++])
        }
        return merged
    }

    /** 酷狗侧「我喜欢的音乐」池：云端喜欢列表（未就绪时最多等 3 秒），为空时回退本地红心。 */
    private suspend fun kugouLikedPool(): List<Song> {
        if (kugouLikedSongs.isEmpty() && cloudEnabled && app.kugouCookie.isNotBlank() && !kugouLikedLoading) {
            refreshKugouLiked()
            withTimeoutOrNull(3_000L) { kugouLikedJob?.join() }
        }
        return kugouLikedSongs.ifEmpty { localLikedSongs() }
    }

    /** 本地曲库中已点红心的歌曲。 */
    private fun localLikedSongs(): List<Song> {
        val favorites = app.history.favorites()
        if (favorites.isEmpty()) return emptyList()
        return songs.filter { it.key in favorites }
    }

    /** 网易云「我喜欢的音乐」（内存缓存），为空时回退本地红心。 */
    private suspend fun neteaseLikedPool(): List<Song> {
        if (neteaseLikedCache.isNotEmpty()) return neteaseLikedCache
        val user = account ?: return localLikedSongs()
        val list = cloudSection {
            val liked = cloudPlaylists.firstOrNull { it.specialType == 5 && it.creatorId == user.userId }
                ?: app.api.playlists(user.userId).items.firstOrNull { it.specialType == 5 && it.creatorId == user.userId }
            if (liked == null) emptyList() else app.api.playlistSongs(liked.id, limit = 200).items
        }.orEmpty()
        if (list.isNotEmpty()) neteaseLikedCache = list
        return list.ifEmpty { localLikedSongs() }
    }

    /** 首页「私人FM」提取色玻璃卡的预览曲：先复用已有心动列表，没有就请求一次。 */
    fun refreshKugouFmPreview() {
        if (!cloudEnabled || roamingModeActive || kugouFmPreviewJob?.isActive == true) return
        if (kugouFmPreviewSong != null) return
        val generation = kugouGeneration
        kugouFmPreviewJob = viewModelScope.launch {
            try {
                val pool = kugouGuessSongs.ifEmpty {
                    runCatching { app.kugou.guessSongs().map { it.toSong() } }.getOrNull().orEmpty()
                }
                if (generation != kugouGeneration) return@launch
                val pick = pool.randomOrNull() ?: kugouNewSongs.randomOrNull() ?: kugouDailySongs.randomOrNull()
                if (pick != null) {
                    registerSongs(listOf(pick))
                    kugouFmPreviewSong = pick
                }
            } finally {
                if (generation == kugouGeneration && kugouFmPreviewJob === coroutineContext[Job]) kugouFmPreviewJob = null
            }
        }
    }

    /** 进入酷狗概念版漫游（私人FM）：多源持续取流，播到末尾自动续歌，可无限播放。 */
    fun startKugouRoamingMode() {
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        // 已有酷狗私人FM队列（可能是暂停/服务重建后恢复的）→ 续播当前曲，绝不重建队列从头开始。
        if (roamingModeActive && roamingProvider == ROAMING_PROVIDER_KUGOU && player.mediaItemCount > 0) {
            resumeRoamingPlayback(player, ROAMING_PROVIDER_KUGOU)
            return
        }
        if (!cloudEnabled) return
        val generation = kugouGeneration
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        viewModelScope.launch {
            resetRoamingSession()
            val tracks = fetchFreshRoamingTracks(emptySet(), kugouSource = true, targetOnline = 12)
            if (generation != kugouGeneration) return@launch
            if (tracks.isEmpty()) {
                error = tr("roaming_empty", "暂时没有漫游推荐")
                return@launch
            }
            cancelHeartbeat()
            originalHeartbeatQueue = null
            cloudQueue = null
            shufflePrefetchJob?.cancel()
            shufflePrefetchJob = null
            markRoaming(true, ROAMING_PROVIDER_KUGOU)
            lastExitedRoamingAtMs = 0L
            playbackMode = ROAMING_PLAYBACK_MODE
            setListRepeat(player)
            registerSongs(tracks)
            rememberRoamingSeen(tracks)
            roamingLastSeedSong = tracks.lastOrNull { it.cloud }
            player.setMediaItems(tracks.map(::mediaItem), 0, 0L)
            player.prepare()
            player.play()
            notifyNotificationControlsChanged()
        }
    }
    fun openCatalogAlbum(album: CatalogAlbum, cloud: Boolean = true) = openSongAlbum(
        Song(0, "", album.artist, album.title, album.id, album.artistId, uri = "", artwork = album.artwork, cloud = cloud,
            provider = album.provider, albumRemoteId = album.remoteId),
    )
    fun loadMoreSubscribedAlbums(reset: Boolean = false) {
        if (subscribedAlbumsLoading || !reset && !subscribedAlbumsHasMore) return
        val user = account ?: return
        val generation = cloudGeneration
        subscribedAlbumsLoading = true; subscribedAlbumsFailed = false
        subscribedAlbumJob = viewModelScope.launch {
            try {
                val page = app.api.subscribedAlbums(if (reset) 0 else subscribedAlbumOffset)
                if (generation == cloudGeneration && user.userId == account?.userId) {
                    subscribedAlbums = ((if (reset) emptyList() else subscribedAlbums) + page.items).distinctBy { it.id }
                    subscribedAlbumOffset = page.nextOffset; subscribedAlbumsHasMore = page.hasMore
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == cloudGeneration) { subscribedAlbumsFailed = true; cloudFailure(e) } }
            finally { if (generation == cloudGeneration) subscribedAlbumsLoading = false }
        }
    }
    val localFavoriteAlbums: List<CatalogAlbum> get() {
        val rev = app.history.revision
        return if (rev >= 0) app.history.favoriteAlbumRecords() else emptyList()
    }
    fun isAlbumFavorite(collectionKey: String, albumId: Long, isQq: Boolean, isKugou: Boolean = false): Boolean {
        val rev = app.history.revision
        subscribedAlbumStates[collectionKey]?.let { return it }
        if (!isQq && !isKugou && albumId > 0L && subscribedAlbums.any { it.id == albumId }) return true
        return rev >= 0 && collectionKey in app.history.favoriteAlbums()
    }
    suspend fun refreshAlbumFavorite(collectionKey: String, albumId: Long, isQq: Boolean, isKugou: Boolean = false): Boolean? {
        if (isQq || isKugou || albumId <= 0L || !cloudEnabled) return null
        val user = account ?: return null
        val generation = cloudGeneration
        return try {
            val subscribed = app.api.albumSubscribed(albumId)
            if (generation == cloudGeneration && account?.userId == user.userId) {
                subscribedAlbumStates = subscribedAlbumStates + (collectionKey to subscribed)
                app.history.setFavoriteAlbum(collectionKey, subscribed)
                subscribed
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    fun toggleAlbumFavorite(
        collection: MusicCollection,
        albumId: Long,
        isQq: Boolean,
        tracks: List<Song> = emptyList(),
        isKugou: Boolean = false,
        onResult: (Boolean) -> Unit = {},
    ) {
        val key = collection.key
        val target = !isAlbumFavorite(key, albumId, isQq, isKugou)
        if (!isQq && !isKugou && albumId > 0L && account != null && cloudEnabled) {
            if (!subscribingAlbums.add(key)) return
            val generation = cloudGeneration
            val user = account
            viewModelScope.launch {
                try {
                    app.api.subscribeAlbum(albumId, target)
                    if (generation == cloudGeneration && account?.userId == user?.userId) {
                        subscribedAlbumStates = subscribedAlbumStates + (key to target)
                        app.history.setFavoriteAlbum(key, target)
                        subscribedAlbums = if (target) {
                            (listOf(CatalogAlbum(albumId, collection.title, collection.artwork, artistId = tracks.firstOrNull()?.artistId ?: 0L, artist = tracks.firstOrNull()?.artist.orEmpty())) + subscribedAlbums).distinctBy { it.id }
                        } else {
                            subscribedAlbums.filterNot { it.id == albumId }
                        }
                        onResult(true)
                    } else onResult(false)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (generation == cloudGeneration) cloudFailure(e); onResult(false) }
                finally { subscribingAlbums.remove(key) }
            }
            return
        }
        if (isQq && qqAccount != null && cloudEnabled) {
            val remoteId = collectionDestinations.values.firstOrNull { it.collection.key == key }?.cloud?.remoteId
                ?.takeIf(String::isNotBlank)
            val numericId = albumId.takeIf { it > 0L }?.toString()
            val midOrId = if (app.qq.usingCustomEndpoint) remoteId ?: numericId else numericId ?: remoteId
            if (midOrId != null) {
                if (!subscribingAlbums.add(key)) return
                val generation = qqGeneration
                val api = qqApiSnapshot()
                viewModelScope.launch {
                    try {
                        api.subscribeAlbum(midOrId, target)
                        if (generation != qqGeneration) { onResult(false); return@launch }
                        subscribedAlbumStates = subscribedAlbumStates + (key to target)
                        app.history.setFavoriteAlbum(key, target)
                        onResult(true)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        if (generation == qqGeneration) error = tr("qq_request_failed", "QQ音乐请求失败，请检查网络或服务地址")
                        onResult(false)
                    }
                    finally { subscribingAlbums.remove(key) }
                }
                return
            }
        }
        val localAlbum = CatalogAlbum(
            id = albumId,
            title = collection.title,
            artwork = collection.artwork,
            artistId = tracks.firstOrNull()?.artistId ?: 0L,
            artist = collection.subtitle.ifBlank { tracks.firstOrNull()?.artist.orEmpty() },
            count = tracks.size,
            provider = if (isKugou) PROVIDER_KUGOU else if (isQq) PROVIDER_QQ else "",
            remoteId = collection.key.substringAfterLast(':'),
        )
        app.history.setFavoriteAlbum(key, target, localAlbum.takeIf { target })
        subscribedAlbumStates = subscribedAlbumStates + (key to target)
        onResult(true)
    }
    fun loadMoreArtistAlbums(content: CloudPlaylistContent) {
        if (!cloudEnabled || content.albumsLoading || !content.albumsHasMore) return
        val isQq = content.playlist.provider == PROVIDER_QQ
        val isKugou = content.playlist.provider == PROVIDER_KUGOU
        val remoteId = content.remoteId.ifBlank { content.playlist.remoteId }.ifBlank { content.playlist.id.toString() }
        content.albumsLoading = true; content.albumsFailed = false
        content.albumsJob = viewModelScope.launch {
            try {
                val page = when {
                    isQq -> app.qq.artistAlbums(remoteId, content.albumsOffset)
                    isKugou -> {
                        // 酷狗 /artist/albums 按页返回；offset 统一换算成整页边界，避免坏数据/去重后原地打转。
                        val pageNo = content.albumsOffset / 30 + 1
                        val raw = app.kugou.artistAlbums(remoteId, pageNo, 30)
                        val next = pageNo * 30
                        val hasMore = raw.hasMore && (raw.total?.let { next < it } ?: raw.items.isNotEmpty())
                        CloudPage(raw.items.map { it.toCatalogAlbum() }, next, hasMore, raw.total)
                    }
                    else -> app.api.artistAlbums(content.playlist.id, content.albumsOffset)
                }
                content.albums = applyCachedTracksToAlbums((content.albums + page.items).distinctBy { it.id })
                content.albumsOffset = page.nextOffset; content.albumsHasMore = page.hasMore
                hydrateArtistAlbumTracks(content)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                content.albumsFailed = true
                when {
                    isQq -> error = tr("qq_request_failed", "QQ音乐请求失败，请检查网络或服务地址")
                    isKugou -> error = tr("kugou_request_failed", "酷狗请求失败，请检查网络后重试")
                    else -> cloudFailure(e)
                }
            }
            finally { content.albumsLoading = false }
        }
    }

    private fun applyCachedTracksToAlbums(albums: List<CatalogAlbum>): List<CatalogAlbum> = albums.map { album ->
        if (album.tracks.isEmpty()) {
            albumTracksCache[album.provider to album.id]?.let { tracks ->
                album.copy(tracks = tracks, count = album.count.takeIf { it > 0 } ?: tracks.size)
            } ?: album
        } else {
            album
        }
    }

    private fun applyAlbumTracksBatch(content: CloudPlaylistContent, batch: Map<Long, List<Song>>) {
        if (batch.isEmpty()) return
        fun enrich(albums: List<CatalogAlbum>): List<CatalogAlbum>? {
            var changed = false
            val updated = albums.map { album ->
                val tracks = batch[album.id]
                if (tracks != null && tracks.isNotEmpty() && album.tracks != tracks) {
                    changed = true
                    album.copy(tracks = tracks, count = album.count.takeIf { it > 0 } ?: tracks.size)
                } else {
                    album
                }
            }
            return if (changed) updated else null
        }
        content.catalog?.let { info -> enrich(info.albums)?.let { content.catalog = info.copy(albums = it) } }
        if (content.albums.isNotEmpty()) enrich(content.albums)?.let { content.albums = it }
    }

    private fun hydrateArtistAlbumTracks(content: CloudPlaylistContent) {
        if (!cloudEnabled || content.source != "artist") return
        content.catalog?.let { info ->
            val enriched = applyCachedTracksToAlbums(info.albums)
            if (enriched != info.albums) content.catalog = info.copy(albums = enriched)
        }
        if (content.albums.isNotEmpty()) {
            val enriched = applyCachedTracksToAlbums(content.albums)
            if (enriched != content.albums) content.albums = enriched
        }
        val combined = (content.albums + content.catalog?.albums.orEmpty()).distinctBy { it.id }
        val indexById = combined.withIndex().associate { it.value.id to it.index }
        val pending = combined.filter {
            val key = it.provider to it.id
            it.id > 0L &&
                it.tracks.isEmpty() &&
                !albumTracksCache.containsKey(key) &&
                key !in attemptedAlbumTrackIds
        }
        if (pending.isEmpty()) return
        val prioritized = pending.sortedWith(
            compareBy<CatalogAlbum>(
                { it.count != 0 && it.count !in 1..12 },
                { indexById[it.id] ?: Int.MAX_VALUE },
            )
        ).take(12)
        content.albumTracksJob?.cancel()
        val generation = cloudGeneration
        content.albumTracksJob = viewModelScope.launch {
            for (chunk in prioritized.chunked(4)) {
                ensureActive()
                if (generation != cloudGeneration) return@launch
                val results = chunk.map { album ->
                    async(Dispatchers.IO) {
                        val fetched = try {
                            when (album.provider) {
                                PROVIDER_QQ -> app.qq.albumTracks(album.remoteId.ifBlank { album.id.toString() })
                                PROVIDER_KUGOU -> app.kugou.albumSongs(album.remoteId.ifBlank { album.id.toString() }, 1, 50)
                                    .items.map { it.toSong() }
                                else -> app.api.albumTracks(album.id)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                        album.id to fetched
                    }
                }.awaitAll()
                ensureActive()
                if (generation != cloudGeneration) return@launch
                val batch = mutableMapOf<Long, List<Song>>()
                for ((albumId, tracks) in results) {
                    val key = content.playlist.provider to albumId
                    attemptedAlbumTrackIds.add(key)
                    if (tracks.isNotEmpty()) {
                        albumTracksCache[key] = tracks
                        batch[albumId] = tracks
                    }
                }
                if (batch.isNotEmpty()) {
                    applyAlbumTracksBatch(content, batch)
                }
            }
        }
    }
    fun configureApi(value: String): Boolean = runCatching {
        cloudGeneration++
        cloudJob?.cancel()
        val changed = app.endpoint != NeteaseApi.normalizeEndpoint(value)
        if (changed) clearCloudQueue()
        app.saveEndpoint(value)
        syncSavedAccounts()
        if (changed) { account = null; cloudPlaylists = emptyList() }
        loginMessage = tr("api_saved", "服务地址已保存")
    }.onFailure { loginMessage = tr("invalid_api", "请输入 HTTPS 地址；自建局域网服务可使用 HTTP") }.isSuccess

    private fun cloudAction(block: suspend () -> Unit) {
        cloudJob?.cancel()
        cloudJob = viewModelScope.launch {
            cloudBusy = true
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudFailure(e) }
            finally { cloudBusy = false }
        }
    }
    private fun cloudFailure(e: Exception) {
        if (e is CloudApiException && e.status == 301) {
            cloudGeneration++
            resetCloudPaging()
            app.clearCookie(); syncSavedAccounts(); account = null; cloudPlaylists = emptyList()
        }
        val message = when {
            e is CloudApiException && e.status == 301 -> tr("session_expired", "登录已过期，请重新登录")
            e is CloudApiException -> tr("cloud_request_failed", "网易云请求失败") + " (${e.status})"
            else -> tr("cloud_network_error", "连接失败，请检查网络后重试")
        }
        loginMessage = message; error = message
    }
    private fun resetCloudPaging() {
        neteaseCloudUploadJob?.cancel()
        neteaseCloudUploadProgress = null
        cloudDriveArtworkJob?.cancel()
        cloudDriveArtwork = null
        likesJob?.cancel(); subscribedAlbumJob?.cancel()
        cloudHomeJob?.cancel(); cloudChartsJob?.cancel(); cloudHomePlayJob?.cancel(); dailySongsJob?.cancel(); rankPreviewJob?.cancel(); tasteProfileJob?.cancel(); discoverAlbumsJob?.cancel(); leaveHeartbeat()
        dailySongsJob = null; dailySongsUserId = null
        cloudHomeLoadedAtMs = 0L
        cloudRecommendedSinglesCache = emptyList(); cloudRecommendedSinglesUserId = null
        tasteProfile = null; tasteProfileJob = null; tasteProfileKey = null; tasteProfileStoreRevision = -1
        cloudDiscoverAlbumsRefreshing = false
        cloudHomeLoading = false
        cloudChartsLoading = false; cloudChartsFailed = false; cloudChartsHydrated = false
        cloudLikedIds = emptySet(); cloudLikesReady = false; liking.clear()
        neteaseLikedCache = emptyList()
        followedArtistStates = emptyMap(); followingArtists.clear()
        cloudHomeItems = emptyList(); cloudDiscoverAlbums = emptyList(); cloudHomeCharts = NeteaseChartCatalog.defaultHomeItems(); cloudChartsByGroup = NeteaseChartCatalog.defaultGroupedItems(); cloudRecommendedPlaylists = emptyList(); cloudFollowedAlbums = emptyList(); cloudRecentSongs = emptyList(); cloudRankPreviewSongs = emptyList(); cloudDailySongs = emptyList(); cloudPublicBanners = emptyList(); cloudHomeFailed = false
        cloudVipInfo = CloudVipInfo()
        cloudPurchasedAlbumsJob?.cancel(); cloudPurchasedSongsJob?.cancel(); cloudHubExtrasJob?.cancel()
        cloudHubExtrasUserId = null
        cloudPurchasedAlbums = emptyList(); cloudPurchasedAlbumsOffset = 0; cloudPurchasedAlbumsLoading = false; cloudPurchasedAlbumsFailed = false; cloudPurchasedAlbumsHasMore = false; cloudPurchasedAlbumsTotal = 0
        cloudPurchasedSongs = emptyList(); cloudPurchasedSongsOffset = 0; cloudPurchasedSongsLoading = false; cloudPurchasedSongsFailed = false; cloudPurchasedSongsHasMore = false; cloudPurchasedSongsTotal = 0
        cloudFollowsPreview = emptyList(); cloudFollowsTotal = 0
        roamingPreviewSong = null; roamingBatch = emptyList(); roamingRefreshJob?.cancel(); roamingLoadMoreJob?.cancel()
        kugouFmPreviewSong = null; kugouFmPreviewJob?.cancel(); kugouFmPreviewJob = null
        roamingActiveProvider = if (roamingModeActive) roamingProvider else null
        spotlightPlayingKey = null; pendingSpotlightKey = null
        if (!roamingModeActive) roamingProvider = ""
        subscribedAlbums = emptyList(); subscribedAlbumOffset = 0; subscribedAlbumsLoading = false
        subscribedAlbumsHasMore = false; subscribedAlbumsFailed = false
        collectionDestinations.values.forEach {
            it.cloud?.albumsJob?.cancel()
            it.cloud?.albumTracksJob?.cancel()
        }
        albumTracksCache.clear()
        attemptedAlbumTrackIds.clear()
        cloudPlaylistJob?.cancel()
        cloudContents.values.forEach { it.job?.cancel() }
        val cloudIds = collectionDestinations.filterValues { it.cloud != null }.keys.toList()
        cloudIds.forEach { collectionDestinations[it]?.cloud?.job?.cancel(); collectionDestinations.remove(it) }
        cloudCollection?.job?.cancel()
        cloudQueue?.job?.cancel()
        shufflePrefetchJob?.cancel()
        shufflePrefetchJob = null
        cloudQueue = null; cloudCollection = null; cloudContents.clear()
        cloudPlaylistOffset = 0; cloudPlaylistsLoading = false
        cloudPlaylistRetryReset = false; cloudPlaylistRetryRefresh = false
        cloudPlaylistsFailed = false; cloudPlaylistsHasMore = false
        val previous = collectionDestinations.maxByOrNull { it.key }?.value
        collection = previous?.collection; cloudCollection = previous?.cloud; activeCollectionId = previous?.id ?: 0L
    }
    private fun syncSavedAccounts() {
        savedAccounts = app.savedAccounts()
    }
    private fun restoreAccount() {
        syncSavedAccounts()
        syncSavedQqAccounts()
        if (!cloudEnabled) return
        app.activeStoredAccount()?.let { account = it.toAccount() }
        if (app.cookie.isNotBlank()) cloudAction {
            val generation = cloudGeneration
            val user = app.api.account()
            currentCoroutineContext().ensureActive()
            if (generation != cloudGeneration) return@cloudAction
            app.saveAccountSession(user, app.cookie)
            syncSavedAccounts()
            account = user
            loadCloudPlaylists(reset = true)
        }
        qqAccount = app.savedQqAccount()
        if (app.qqCookie.isNotBlank() || (app.qqEndpoint.isNotBlank() && app.qqUin.isNotBlank())) {
            validateQqAccount()
        }
    }
    fun refreshCloud() {
        if (!cloudEnabled) return
        loadCloudPlaylists(reset = true, refresh = true); refreshQq()
    }
    private fun applyToplistMeta(
        specs: List<NeteaseChartSpec>,
        metaMap: Map<Long, NeteaseToplistMeta>,
        existing: Map<String, NeteaseChartItem> = emptyMap(),
    ): List<NeteaseChartItem> = specs.map { spec ->
        val key = "${spec.group.name}:${spec.source.name}:${spec.id}"
        val prev = existing[key]
        if (spec.source == NeteaseChartSource.PLAYLIST) {
            val meta = metaMap[spec.id]
            NeteaseChartItem(
                spec = spec,
                artwork = meta?.artwork?.takeIf { it.isNotBlank() } ?: prev?.artwork.orEmpty(),
                topSongArtwork = meta?.topSongArtwork?.takeIf { it.isNotBlank() } ?: prev?.topSongArtwork.orEmpty(),
                updateFrequency = meta?.updateFrequency?.takeIf { it.isNotBlank() }
                    ?: prev?.updateFrequency?.takeIf { it.isNotBlank() }
                    ?: spec.defaultFrequency,
                tracks = meta?.tracks?.takeIf { it.isNotEmpty() } ?: prev?.tracks.orEmpty(),
            )
        } else {
            prev ?: NeteaseChartItem(spec)
        }
    }

    private suspend fun fetchCloudTasteProfile(forceRefresh: Boolean = false): NeteaseTasteProfile? {
        val user = account ?: return null
        if (!cloudEnabled) return null
        val generation = cloudGeneration
        val key = generation to user.userId
        val storeRev = app.neteaseListenStore.revision
        val staleByRevision = tasteProfileStoreRevision != storeRev
        val cached = tasteProfile?.takeIf {
            !forceRefresh && !staleByRevision && tasteProfileKey == key &&
                System.currentTimeMillis() - it.loadedAtMs < 120_000L
        }
        if (cached != null) return cached
        val inFlight = if (!forceRefresh && !staleByRevision && tasteProfileKey == key) {
            tasteProfileJob?.takeIf { it.isActive }
        } else null
        if (inFlight != null) return inFlight.await()
        tasteProfileKey = key
        tasteProfileStoreRevision = storeRev
        val likedSnapshot = if (cloudLikesReady) cloudLikedIds else null
        val likedPid = cloudPlaylists.firstOrNull { it.specialType == 5 && it.creatorId == user.userId }?.id
        val recentSnapshot = if (!forceRefresh && !staleByRevision) cloudRecentSongs.takeIf { it.isNotEmpty() } else null
        val job = viewModelScope.async {
            cloudSection {
                NeteaseHomeRecommendations.loadTasteProfile(
                    api = app.api,
                    store = app.neteaseListenStore,
                    userId = user.userId,
                    cachedLikedIds = likedSnapshot,
                    cachedLikedPlaylistId = likedPid,
                    cachedRecentSongs = recentSnapshot,
                )
            }
        }
        tasteProfileJob = job
        val profile = job.await()
        if (generation == cloudGeneration && account?.userId == user.userId && profile != null) {
            tasteProfile = profile
        }
        return profile
    }

    suspend fun loadCloudRecommendedSingles(refresh: Boolean, previousKeys: Set<String> = emptySet()): List<Song> {
        if (!cloudEnabled) return emptyList()
        val user = account
        if (!refresh && cloudRecommendedSinglesUserId == user?.userId && cloudRecommendedSinglesCache.isNotEmpty()) {
            return cloudRecommendedSinglesCache
        }
        val profile = if (user != null) fetchCloudTasteProfile(forceRefresh = false) else null
        return NeteaseHomeRecommendations.loadRecommendedSingles(
            api = app.api,
            profile = profile,
            targetCount = 25,
            refresh = refresh,
            previousKeys = previousKeys,
            fallbackPlaylists = cloudRecommendedPlaylists.filter { it.section == "recommended" },
            dailySongsProvider = { force -> fetchCloudDailySongs(force) },
        ).also { loaded ->
            if (loaded.isNotEmpty()) {
                cloudRecommendedSinglesUserId = user?.userId
                cloudRecommendedSinglesCache = loaded
            }
        }
    }

    fun refreshCloudDiscoverAlbums() {
        if (!cloudEnabled || cloudDiscoverAlbumsRefreshing) return
        val user = account
        val generation = cloudGeneration
        val previousIds = cloudDiscoverAlbums.mapTo(hashSetOf()) { it.id }
        val homeAlbumItems = cloudHomeItems.filter { it.kind == "album" }
        cloudDiscoverAlbumsRefreshing = true
        discoverAlbumsJob?.cancel()
        discoverAlbumsJob = viewModelScope.launch {
            try {
                val profile = if (user != null) fetchCloudTasteProfile(forceRefresh = false) else null
                val albums = cloudSection {
                    NeteaseHomeRecommendations.loadDiscoverAlbums(
                        api = app.api,
                        profile = profile,
                        limit = 16,
                        refresh = true,
                        previousIds = previousIds,
                        homeAlbumItems = homeAlbumItems,
                    )
                }.orEmpty()
                ensureActive()
                if (generation == cloudGeneration && account?.userId == user?.userId && albums.isNotEmpty()) {
                    cloudDiscoverAlbums = albums
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (generation == cloudGeneration && isActive) {
                    cloudDiscoverAlbumsRefreshing = false
                }
            }
        }
    }

    fun refreshCloudHome(force: Boolean = false) {
        if (!cloudEnabled) return
        val user = account
        val hidden = settings.value.homeLayout(btm.m.auraplayer.data.HomeSectionTarget.NETEASE).hidden
        val needHomeFeed = "daily_radar" !in hidden || "singles" !in hidden ||
            "recommend" !in hidden || "discover_albums" !in hidden
        val needRecommend = "daily_radar" !in hidden || "singles" !in hidden || "recommend" !in hidden
        val needDaily = user != null && ("daily_radar" !in hidden || "singles" !in hidden)
        val needRadarCovers = "daily_radar" !in hidden
        val needRecent = "recent" !in hidden
        val needCharts = "charts" !in hidden
        val needBanners = "banners" !in hidden
        val needFollow = "follow" !in hidden
        val needDiscover = "discover_albums" !in hidden
        val needTaste = user != null && (needHomeFeed || needRecent)
        if (cloudHomeLoading && cloudHomeUserId == user?.userId) return
        if (!force && cloudHomeUserId == user?.userId &&
            (cloudHomeItems.isNotEmpty() || cloudRecommendedPlaylists.isNotEmpty() ||
                cloudHomeCharts.isNotEmpty() || cloudPublicBanners.isNotEmpty()) &&
            System.currentTimeMillis() - cloudHomeLoadedAtMs < 10 * 60 * 1000L
        ) {
            return
        }
        cloudHomeUserId = user?.userId
        cloudHomeLoading = true; cloudHomeFailed = false
        val generation = cloudGeneration
        cloudHomeJob?.cancel()
        cloudHomeJob = viewModelScope.launch {
            try {
                if (force) withContext(Dispatchers.IO) { app.api.invalidateHomeCaches() }
                // 只在对应首页分区可见时发起请求；隐藏的模块不刷新、也不预取封面。
                val home = if (needHomeFeed) async { cloudSection { app.api.homeItems() } } else null
                val recommended = if (needRecommend) async { cloudSection { app.api.recommendedPlaylists(personalized = user != null) } } else null
                val daily = if (needDaily) async { fetchCloudDailySongs() } else null
                val followed = if (needFollow && user != null) async { cloudSection { app.api.followedArtistAlbums() } } else null
                val banners = if (needBanners) async { cloudSection { app.api.publicBanners() } } else null
                val toplistMetaDeferred = if (needCharts) async { cloudSection { app.api.toplistMetaMap() } } else null
                val tasteProfileDeferred = if (needTaste) async { fetchCloudTasteProfile() } else null
                val homeItems = home?.await()
                val homeAlbumItems = homeItems.orEmpty().filter { it.kind == "album" }
                val profile = tasteProfileDeferred?.await()
                val discoveredAlbums = if (needDiscover) cloudSection {
                    NeteaseHomeRecommendations.loadDiscoverAlbums(
                        api = app.api,
                        profile = profile,
                        limit = 16,
                        refresh = false,
                        homeAlbumItems = homeAlbumItems,
                    )
                } else null
                val recommendations = recommended?.await()
                daily?.await()
                val recentTracks = profile?.recentSongs
                val toplistMeta = toplistMetaDeferred?.await().orEmpty()
                val bannerItems = banners?.await()
                val followedAlbums = followed?.await()
                ensureActive()
                if (generation == cloudGeneration && account?.userId == user?.userId) {
                    if (homeItems != null) cloudHomeItems = homeItems
                    if (!discoveredAlbums.isNullOrEmpty()) cloudDiscoverAlbums = discoveredAlbums
                    if (toplistMeta.isNotEmpty()) {
                        val existingHome = cloudHomeCharts.associateBy { it.stableKey }
                        val existingAll = cloudChartsByGroup.values.flatten().associateBy { it.stableKey }
                        cloudHomeCharts = applyToplistMeta(NeteaseChartCatalog.homeSpecs, toplistMeta, existingHome)
                        cloudChartsByGroup = NeteaseChartCatalog.specsByGroup.mapValues { (_, specs) ->
                            applyToplistMeta(specs, toplistMeta, existingAll)
                        }
                    }
                    if (homeItems != null || recommendations != null) {
                        val playlists = (recommendations.orEmpty() + homeItems.orEmpty().filter { it.kind == "playlist" })
                            .sortedBy { it.section == "recommended" }.distinctBy { it.id }
                        cloudRecommendedPlaylists = playlists
                        if (needRadarCovers) {
                            val covers = playlists.filter { it.section == "radar" }.take(6).map { radar ->
                                async { radar.id to cloudSection { app.api.playlistSongs(radar.id, limit = 1).items.firstOrNull()?.artwork } }
                            }.awaitAll().toMap()
                            cloudRecommendedPlaylists = playlists.map { item ->
                                covers[item.id]?.takeIf(String::isNotBlank)?.let { item.copy(artwork = it) } ?: item
                            }
                        }
                    }
                    if (user == null) {
                        if (needRecent) cloudRecentSongs = emptyList()
                    } else if (needRecent && recentTracks != null) {
                        cloudRecentSongs = recentTracks
                    }
                    if (bannerItems != null) cloudPublicBanners = bannerItems.orEmpty()
                    if (followedAlbums != null) cloudFollowedAlbums = followedAlbums.orEmpty()
                    cloudHomeFailed = needHomeFeed && homeItems == null && recommendations == null &&
                        discoveredAlbums.isNullOrEmpty() && toplistMeta.isEmpty()
                    if (!cloudHomeFailed) cloudHomeLoadedAtMs = System.currentTimeMillis()
                    if (needCharts) {
                        val homeChartPreviews = cloudHomeCharts.filter { it.tracks.isEmpty() }.map { chart ->
                            async {
                                chart.spec.id to cloudSection {
                                    app.api.playlistSongs(chart.spec.id, limit = 3).items
                                }
                            }
                        }.awaitAll().toMap()
                        ensureActive()
                        if (homeChartPreviews.isNotEmpty()) {
                            cloudHomeCharts = cloudHomeCharts.map { chart ->
                                val previewSongs = homeChartPreviews[chart.spec.id].orEmpty()
                                if (previewSongs.isEmpty()) chart
                                else chart.copy(
                                    artwork = chart.artwork.ifBlank { previewSongs.firstOrNull()?.artwork.orEmpty() },
                                    tracks = previewSongs.take(3).map { NeteaseChartTrackPreview(it.title, it.artist) },
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (generation == cloudGeneration) cloudHomeFailed = true }
            finally { if (generation == cloudGeneration && isActive) cloudHomeLoading = false }
        }
    }

    fun refreshCloudCharts(force: Boolean = false) {
        if (!cloudEnabled) return
        if (cloudChartsLoading && !force) return
        if (!force && cloudChartsHydrated && cloudChartsByGroup.values.flatten().any { it.artwork.isNotBlank() }) return
        val generation = cloudGeneration
        cloudChartsLoading = true
        cloudChartsFailed = false
        cloudChartsJob?.cancel()
        cloudChartsJob = viewModelScope.launch {
            try {
                val meta = cloudSection { app.api.toplistMetaMap(refresh = force) }.orEmpty()
                ensureActive()
                if (generation != cloudGeneration) return@launch
                if (meta.isNotEmpty()) {
                    val existingAll = cloudChartsByGroup.values.flatten().associateBy { it.stableKey }
                    val existingHome = cloudHomeCharts.associateBy { it.stableKey }
                    cloudChartsByGroup = NeteaseChartCatalog.specsByGroup.mapValues { (_, specs) ->
                        applyToplistMeta(specs, meta, existingAll)
                    }
                    cloudHomeCharts = applyToplistMeta(NeteaseChartCatalog.homeSpecs, meta, existingHome)
                }
                val styleHydration = NeteaseChartCatalog.styleSpecs.map { spec ->
                    async {
                        spec.id to cloudSection { app.api.styleChartSongs(spec.id, cursor = 0, size = 3, refresh = force).items }
                    }
                }.awaitAll().toMap()
                ensureActive()
                if (generation != cloudGeneration) return@launch
                val currentById = cloudChartsByGroup.values.flatten().associateBy { it.spec.id }
                val playlistsNeedingTopSong = NeteaseChartCatalog.topSongCoverPlaylistSpecs.filter { spec ->
                    force || currentById[spec.id]?.let { it.topSongArtwork.isBlank() || it.tracks.isEmpty() } != false
                }
                val playlistTopSongHydration = playlistsNeedingTopSong.map { spec ->
                    async {
                        spec.id to cloudSection { app.api.playlistSongs(spec.id, offset = 0, limit = 1, refresh = force).items.firstOrNull() }
                    }
                }.awaitAll().toMap()
                ensureActive()
                if (generation != cloudGeneration) return@launch
                cloudChartsByGroup = cloudChartsByGroup.mapValues { (_, list) ->
                    list.map { item ->
                        when (item.spec.source) {
                            NeteaseChartSource.STYLE_TAG -> {
                                val songs = styleHydration[item.spec.id].orEmpty()
                                if (songs.isEmpty()) item
                                else {
                                    val cover = songs.firstOrNull { it.artwork.isNotBlank() }?.artwork
                                        ?.replaceFirst("http://", "https://")
                                        ?: item.artwork
                                    item.copy(
                                        artwork = cover,
                                        topSongArtwork = cover,
                                        tracks = songs.take(3).map { NeteaseChartTrackPreview(it.title, it.artist) },
                                    )
                                }
                            }
                            NeteaseChartSource.PLAYLIST -> {
                                val topSong = playlistTopSongHydration[item.spec.id]
                                if (topSong == null) item
                                else {
                                    val topCover = topSong.artwork.replaceFirst("http://", "https://")
                                    item.copy(
                                        topSongArtwork = topCover.ifBlank { item.topSongArtwork },
                                        tracks = if (item.tracks.isNotEmpty()) item.tracks else listOf(NeteaseChartTrackPreview(topSong.title, topSong.artist)),
                                    )
                                }
                            }
                        }
                    }
                }
                val anyHydrated = meta.isNotEmpty() || styleHydration.values.any { !it.isNullOrEmpty() } || playlistTopSongHydration.values.any { it != null }
                cloudChartsHydrated = anyHydrated
                cloudChartsFailed = !anyHydrated
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == cloudGeneration) cloudChartsFailed = true
            } finally {
                if (generation == cloudGeneration && isActive) cloudChartsLoading = false
            }
        }
    }
    suspend fun fetchCloudDailySongs(refresh: Boolean = false): List<Song> {
        val user = account ?: return emptyList()
        if (!cloudEnabled) return emptyList()
        if (!refresh && dailySongsUserId == user.userId && cloudDailySongs.isNotEmpty()) return cloudDailySongs
        val inFlight = if (!refresh && dailySongsUserId == user.userId) dailySongsJob?.takeIf { it.isActive } else null
        if (inFlight != null) return inFlight.await().orEmpty()
        val generation = cloudGeneration
        dailySongsUserId = user.userId
        val job = viewModelScope.async { cloudSection { app.api.dailySongs(refresh) } }
        dailySongsJob = job
        val tracks = job.await()
        if (generation == cloudGeneration && account?.userId == user.userId && tracks != null) {
            cloudDailySongs = tracks
        }
        return tracks.orEmpty()
    }
    fun refreshListeningRankPreview() {
        val user = account ?: return
        if (!cloudEnabled || cloudRankPreviewSongs.isNotEmpty() || rankPreviewJob?.isActive == true) return
        val generation = cloudGeneration
        rankPreviewJob = viewModelScope.launch {
            val tracks = cloudSection { app.api.listeningRank(user.userId) }
            ensureActive()
            if (generation == cloudGeneration && tracks != null) cloudRankPreviewSongs = tracks
        }
    }
    private fun refreshCloudDriveArtwork(force: Boolean) {
        val user = account ?: return
        if (!cloudEnabled || !force && (cloudDriveArtwork != null || cloudDriveArtworkJob?.isActive == true)) return
        val generation = cloudGeneration
        cloudDriveArtworkJob?.cancel()
        cloudDriveArtworkJob = viewModelScope.launch {
            val page = cloudSection { app.api.cloudDriveSongs(offset = 0, limit = 1) } ?: return@launch
            ensureActive()
            val song = page.items.firstOrNull()
            val artwork = song?.artwork?.takeUnless { it.isBlank() || it == "null" }
                ?: song?.let { cloudSection { app.api.songDetail(it.id) }?.artwork }
            ensureActive()
            if (generation == cloudGeneration && account?.userId == user.userId) {
                cloudDriveArtwork = artwork?.takeUnless { it == "null" }.orEmpty()
            }
        }
    }
    fun refreshCloudHubExtras(force: Boolean = false) {
        val user = account ?: return
        if (!cloudEnabled) return
        refreshCloudDriveArtwork(force)
        if (!force && cloudHubExtrasUserId == user.userId && cloudHubExtrasJob?.isActive == true) return
        if (!force && cloudHubExtrasUserId == user.userId && (cloudVipInfo.label.isNotEmpty() || cloudRecentSongs.isNotEmpty())) return
        val generation = cloudGeneration
        cloudHubExtrasUserId = user.userId
        cloudHubExtrasJob?.cancel()
        cloudHubExtrasJob = viewModelScope.launch {
            val vipDeferred = async { cloudSection { app.api.vipInfo(user.userId, refresh = force) } }
            val recentDeferred = async {
                if (!force && cloudRecentSongs.isNotEmpty()) cloudRecentSongs
                else cloudSection { app.api.recentSongs(limit = 100) }
            }
            val rankDeferred = async {
                if (!force && cloudRankPreviewSongs.isNotEmpty()) cloudRankPreviewSongs
                else cloudSection { app.api.listeningRank(user.userId) }
            }
            val followsDeferred = async {
                if (!force && cloudFollowsPreview.isNotEmpty()) null
                else cloudSection { app.api.follows(user.userId, offset = 0, limit = 10) }
            }
            val albumsDeferred = async {
                if (!force && cloudPurchasedAlbums.isNotEmpty()) null
                else cloudSection { app.api.purchasedAlbums(offset = 0, limit = 30, refresh = force) }
            }
            val songsDeferred = async {
                if (!force && cloudPurchasedSongs.isNotEmpty()) null
                else cloudSection { app.api.purchasedSongs(offset = 0, limit = 30, refresh = force) }
            }
            val vip = vipDeferred.await()
            val recent = recentDeferred.await()
            val rank = rankDeferred.await()
            val follows = followsDeferred.await()
            val boughtAlbums = albumsDeferred.await()
            val boughtSongs = songsDeferred.await()
            ensureActive()
            if (generation != cloudGeneration || account?.userId != user.userId) return@launch
            if (vip != null) cloudVipInfo = vip
            if (recent != null) cloudRecentSongs = recent
            if (rank != null) cloudRankPreviewSongs = rank
            if (follows != null) {
                cloudFollowsPreview = follows.items
                cloudFollowsTotal = follows.total ?: follows.items.size
            }
            if (boughtAlbums != null) {
                cloudPurchasedAlbums = boughtAlbums.items
                cloudPurchasedAlbumsOffset = boughtAlbums.nextOffset
                cloudPurchasedAlbumsHasMore = boughtAlbums.hasMore
                cloudPurchasedAlbumsTotal = boughtAlbums.total ?: boughtAlbums.items.size
                cloudPurchasedAlbumsFailed = false
            }
            if (boughtSongs != null) {
                cloudPurchasedSongs = boughtSongs.items
                cloudPurchasedSongsOffset = boughtSongs.nextOffset
                cloudPurchasedSongsHasMore = boughtSongs.hasMore
                cloudPurchasedSongsTotal = boughtSongs.total ?: boughtSongs.items.size
                cloudPurchasedSongsFailed = false
            }
        }
    }
    fun refreshCloudPurchased(force: Boolean = true) {
        loadCloudPurchasedAlbums(reset = true, refresh = force)
        loadCloudPurchasedSongs(reset = true, refresh = force)
    }
    fun loadMoreCloudPurchasedAlbums() = loadCloudPurchasedAlbums(reset = false, refresh = false)
    fun loadMoreCloudPurchasedSongs() = loadCloudPurchasedSongs(reset = false, refresh = false)
    private fun loadCloudPurchasedAlbums(reset: Boolean, refresh: Boolean) {
        val user = account ?: return
        if (!cloudEnabled || cloudPurchasedAlbumsLoading || (!reset && !cloudPurchasedAlbumsHasMore)) return
        val generation = cloudGeneration
        val offset = if (reset) 0 else cloudPurchasedAlbumsOffset
        cloudPurchasedAlbumsLoading = true
        cloudPurchasedAlbumsFailed = false
        cloudPurchasedAlbumsJob?.cancel()
        cloudPurchasedAlbumsJob = viewModelScope.launch {
            try {
                val page = app.api.purchasedAlbums(offset = offset, limit = 30, refresh = refresh)
                ensureActive()
                if (generation != cloudGeneration || account?.userId != user.userId) return@launch
                cloudPurchasedAlbums = if (reset) page.items else (cloudPurchasedAlbums + page.items).distinctBy { it.id }
                cloudPurchasedAlbumsOffset = page.nextOffset
                cloudPurchasedAlbumsHasMore = page.hasMore
                cloudPurchasedAlbumsTotal = page.total ?: cloudPurchasedAlbums.size
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == cloudGeneration) cloudPurchasedAlbumsFailed = true
            } finally {
                if (generation == cloudGeneration) cloudPurchasedAlbumsLoading = false
            }
        }
    }
    private fun loadCloudPurchasedSongs(reset: Boolean, refresh: Boolean) {
        val user = account ?: return
        if (!cloudEnabled || cloudPurchasedSongsLoading || (!reset && !cloudPurchasedSongsHasMore)) return
        val generation = cloudGeneration
        val offset = if (reset) 0 else cloudPurchasedSongsOffset
        cloudPurchasedSongsLoading = true
        cloudPurchasedSongsFailed = false
        cloudPurchasedSongsJob?.cancel()
        cloudPurchasedSongsJob = viewModelScope.launch {
            try {
                val page = app.api.purchasedSongs(offset = offset, limit = 30, refresh = refresh)
                ensureActive()
                if (generation != cloudGeneration || account?.userId != user.userId) return@launch
                cloudPurchasedSongs = if (reset) page.items else (cloudPurchasedSongs + page.items).distinctBy { it.id }
                cloudPurchasedSongsOffset = page.nextOffset
                cloudPurchasedSongsHasMore = page.hasMore
                cloudPurchasedSongsTotal = page.total ?: cloudPurchasedSongs.size
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == cloudGeneration) cloudPurchasedSongsFailed = true
            } finally {
                if (generation == cloudGeneration) cloudPurchasedSongsLoading = false
            }
        }
    }
    suspend fun loadNeteaseListenReport(period: ListenReportPeriod, periodOffset: Int = 0): NeteaseListenReportData? {
        val user = account ?: return null
        if (!cloudEnabled) return null
        return NeteaseListenReportBuilder.load(app.api, app.neteaseListenStore, user.userId, period, periodOffset)
    }
    private fun refreshCloudExtras() {
        val user = account ?: return
        val generation = cloudGeneration
        likesJob?.cancel()
        likesJob = viewModelScope.launch {
            try { val ids = app.api.likedSongIds(user.userId)
                if (generation == cloudGeneration && account?.userId == user.userId) { cloudLikedIds = ids; cloudLikesReady = true; notifyNotificationControlsChanged() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { if (generation == cloudGeneration) cloudFailure(e) }
        }
        loadMoreSubscribedAlbums(reset = true)
    }
    fun loadMoreCloudPlaylists() {
        loadCloudPlaylists(reset = cloudPlaylistsFailed && cloudPlaylistRetryReset,
            refresh = cloudPlaylistsFailed && cloudPlaylistRetryRefresh)
    }
    fun forgetCloudMetadataCache(categories: Set<CloudCacheCategory>) {
        if (CloudCacheCategory.METADATA in categories) {
            cloudContents.clear()
            cloudHomeLoadedAtMs = 0L
            cloudRecommendedSinglesCache = emptyList()
            lyricRepository.clear()
        }
    }
    private fun loadCloudPlaylists(reset: Boolean = false, refresh: Boolean = false) {
        val user = account ?: return
        if (!cloudEnabled || cloudPlaylistsLoading || !reset && !cloudPlaylistsHasMore) return
        if (reset) refreshCloudExtras()
        val generation = cloudGeneration
        val offset = if (reset) 0 else cloudPlaylistOffset
        cloudPlaylistRetryReset = reset; cloudPlaylistRetryRefresh = refresh
        cloudPlaylistsLoading = true; cloudPlaylistsFailed = false
        cloudPlaylistJob = viewModelScope.launch {
            try {
                val page = app.api.playlists(user.userId, offset, refresh = refresh)
                ensureActive()
                if (generation != cloudGeneration || account?.userId != user.userId) return@launch
                cloudPlaylists = ((if (reset) emptyList() else cloudPlaylists) + page.items).distinctBy { it.id }.sortedByDescending { it.specialType == 5 && it.creatorId == user.userId }
                cloudPlaylistOffset = page.nextOffset; cloudPlaylistsHasMore = page.hasMore
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == cloudGeneration) { cloudPlaylistsFailed = true; cloudFailure(e) }
            }
            finally { if (generation == cloudGeneration) cloudPlaylistsLoading = false }
        }
    }
    // ---------------------------------------------------------------
    // 网易云原生扫码 / 手机号验证码登录（对齐酷狗概念版登录体验）
    // ---------------------------------------------------------------

    var neteaseLoginMode by mutableStateOf(""); private set
    var neteaseLoginMessage by mutableStateOf(""); private set
    var neteaseQrUrl by mutableStateOf(""); private set
    var neteaseCaptchaSending by mutableStateOf(false); private set
    var neteasePhoneLogging by mutableStateOf(false); private set
    var neteasePhoneCountdown by mutableIntStateOf(0); private set
    private var neteaseLoginJob: kotlinx.coroutines.Job? = null
    private var neteasePhoneCountdownJob: kotlinx.coroutines.Job? = null
    private var neteaseQrPrefetch: NeteaseQrLogin? = null
    private var neteaseQrPrefetchJob: kotlinx.coroutines.Job? = null

    /** 进入登录页前预取二维码，点开「扫码登录」就能直接出码。 */
    fun prewarmNeteaseQr() {
        if (account != null || app.endpoint.isNotBlank()) return
        if (neteaseQrPrefetch != null || neteaseLoginJob?.isActive == true || neteaseQrPrefetchJob?.isActive == true) return
        neteaseQrPrefetchJob = viewModelScope.launch {
            val qr = app.api.qrLoginCreate() ?: return@launch
            if (neteaseLoginJob?.isActive != true) neteaseQrPrefetch = qr
        }
    }

    fun startNeteaseLogin(mode: String = "qr") {
        if (app.endpoint.isNotBlank()) return
        neteaseLoginJob?.cancel()
        neteaseLoginJob = null
        neteaseLoginMode = mode
        neteaseQrUrl = ""
        neteaseLoginMessage = ""
        if (mode == "phone") {
            neteaseLoginMessage = "请输入手机号并获取验证码"
            return
        }
        neteaseLoginMessage = "正在获取二维码…"
        neteaseLoginJob = viewModelScope.launch {
            val session = neteaseQrPrefetch.also { neteaseQrPrefetch = null }
                ?: app.api.qrLoginCreate()
            if (session == null) {
                neteaseLoginMessage = "二维码获取失败，请稍后重试"
                return@launch
            }
            neteaseQrUrl = session.url
            neteaseLoginMessage = "请使用网易云音乐 App 扫码登录"
            var scanned = false
            repeat(90) { attempt ->
                delay(if (attempt == 0) 300L else if (scanned) 1000L else 2000L)
                val status = app.api.qrLoginCheck(session.key) ?: return@repeat
                when (status.code) {
                    800 -> {
                        neteaseQrUrl = ""
                        neteaseLoginMessage = "二维码已过期，请重新获取"
                        return@launch
                    }
                    801 -> if (!scanned) neteaseLoginMessage = "请使用网易云音乐 App 扫码登录"
                    802 -> {
                        scanned = true
                        neteaseLoginMessage = "扫码成功，请在手机上确认登录"
                    }
                    803 -> {
                        val cookie = status.cookie
                        if (cookie.split(';').any { it.trim().startsWith("MUSIC_U=") }) {
                            neteaseLoginMode = ""
                            neteaseQrUrl = ""
                            neteaseLoginMessage = ""
                            completeOfficialLogin(cookie)
                        } else {
                            neteaseLoginMessage = "登录验证失败，请重新扫码"
                        }
                        return@launch
                    }
                    else -> {
                        neteaseLoginMessage = status.message.ifBlank { "登录失败，请稍后重试" }
                        return@launch
                    }
                }
            }
            neteaseQrUrl = ""
            neteaseLoginMessage = "二维码已过期，请重新获取"
        }
    }

    fun sendNeteaseLoginCaptcha(mobile: String) {
        if (neteaseCaptchaSending || neteasePhoneCountdown > 0) return
        val phone = mobile.trim()
        if (phone.length != 11) { neteaseLoginMessage = "请输入11位手机号"; return }
        neteaseCaptchaSending = true
        neteaseLoginMessage = "正在发送验证码…"
        viewModelScope.launch {
            val result = runCatching { app.api.sendCaptcha(phone, "86") }
            neteaseCaptchaSending = false
            if (result.isSuccess) {
                neteaseLoginMessage = "验证码已发送"
                startNeteaseCaptchaCountdown()
            } else {
                val apiError = result.exceptionOrNull() as? CloudApiException
                neteaseLoginMessage = apiError?.message
                    ?.takeIf { it.isNotBlank() && it != "API ${apiError.status}" }
                    ?: "发送失败，请检查网络后重试"
            }
        }
    }

    private fun startNeteaseCaptchaCountdown() {
        neteasePhoneCountdownJob?.cancel()
        neteasePhoneCountdown = 60
        neteasePhoneCountdownJob = viewModelScope.launch {
            while (neteasePhoneCountdown > 0) {
                delay(1000)
                neteasePhoneCountdown--
            }
        }
    }

    fun loginNeteaseByPhone(mobile: String, code: String) {
        if (neteasePhoneLogging || cloudBusy) return
        val phone = mobile.trim()
        val captcha = code.trim()
        if (phone.length != 11) { neteaseLoginMessage = "请输入11位手机号"; return }
        if (captcha.isBlank()) { neteaseLoginMessage = "请输入验证码"; return }
        neteasePhoneLogging = true
        neteaseLoginMessage = "正在登录…"
        viewModelScope.launch {
            try {
                val generation = cloudGeneration
                val (cookie, user) = withContext(Dispatchers.IO) { app.api.login(phone, "86", captcha) }
                currentCoroutineContext().ensureActive()
                if (generation != cloudGeneration) return@launch
                val previousUserId = account?.userId
                if (previousUserId != null && previousUserId != user.userId) clearCloudQueue() else resetCloudPaging()
                cloudPlaylists = emptyList()
                app.saveAccountSession(user, cookie)
                syncSavedAccounts()
                account = user
                neteaseSessionExpired = false
                loginMessage = tr("login_success", "登录成功")
                loadCloudPlaylists(reset = true)
                if (settings.value.homeContent == "netease") refreshCloudHome()
                neteaseLoginMode = ""
                neteaseLoginMessage = ""
                neteasePhoneCountdownJob?.cancel()
                neteasePhoneCountdown = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val apiError = e as? CloudApiException
                neteaseLoginMessage = apiError?.message
                    ?.takeIf { it.isNotBlank() && it != "API ${apiError.status}" }
                    ?: "登录失败，请检查网络后重试"
            } finally {
                neteasePhoneLogging = false
            }
        }
    }

    fun cancelNeteaseLogin() {
        neteaseLoginJob?.cancel()
        neteaseLoginJob = null
        neteaseQrUrl = ""
        neteaseLoginMessage = ""
        neteaseLoginMode = ""
        neteaseCaptchaSending = false
        neteasePhoneCountdownJob?.cancel()
        neteasePhoneCountdown = 0
    }

    fun sendCaptcha(phone: String, country: String) {
        if (smsRemaining > 0 || phone.isBlank() || country.isBlank()) return
        cloudAction {
            app.api.sendCaptcha(phone.trim(), country.trim().removePrefix("+"))
            loginMessage = tr("captcha_sent", "验证码已发送")
            viewModelScope.launch { smsRemaining = 60; while (smsRemaining > 0) { delay(1000); smsRemaining-- } }
        }
    }
    fun login(phone: String, country: String, captcha: String, onSuccess: () -> Unit = {}) = cloudAction {
        val generation = cloudGeneration
        val (cookie, user) = app.api.login(phone.trim(), country.trim().removePrefix("+"), captcha.trim())
        currentCoroutineContext().ensureActive()
        if (generation != cloudGeneration) return@cloudAction
        val previousUserId = account?.userId
        if (previousUserId != null && previousUserId != user.userId) clearCloudQueue() else resetCloudPaging()
        cloudPlaylists = emptyList()
        app.saveAccountSession(user, cookie)
        syncSavedAccounts()
        account = user
        loginMessage = tr("login_success", "登录成功")
        loadCloudPlaylists(reset = true)
        if (settings.value.homeContent == "netease") refreshCloudHome()
        onSuccess()
    }
    fun completeOfficialLogin(sessionCookie: String, onSuccess: () -> Unit = {}) {
        if (cloudBusy || app.endpoint.isNotBlank()) return
        cloudAction {
            val generation = cloudGeneration
            val user = withContext(Dispatchers.IO) { NeteaseApi({ "" }, { sessionCookie }).account() }
            currentCoroutineContext().ensureActive()
            if (generation != cloudGeneration) return@cloudAction
            val previousUserId = account?.userId
            if (previousUserId != null && previousUserId != user.userId) clearCloudQueue() else resetCloudPaging()
            cloudPlaylists = emptyList()
            app.saveAccountSession(user, sessionCookie)
            syncSavedAccounts()
            account = user
            neteaseSessionExpired = false
            loginMessage = tr("login_success", "登录成功")
            loadCloudPlaylists(reset = true)
            if (settings.value.homeContent == "netease") refreshCloudHome()
            onSuccess()
        }
    }
    fun switchCloudAccount(userId: Long) {
        if (account?.userId == userId && app.cookie.isNotBlank()) return
        cloudGeneration++
        cloudJob?.cancel()
        clearCloudQueue()
        val selected = app.switchAccount(userId)
        syncSavedAccounts()
        cloudPlaylists = emptyList()
        account = selected?.toAccount()
        if (selected == null) return
        loadCloudPlaylists(reset = true)
        if (settings.value.homeContent == "netease") refreshCloudHome()
        cloudAction {
            val generation = cloudGeneration
            val refreshed = app.api.account()
            currentCoroutineContext().ensureActive()
            if (generation == cloudGeneration && refreshed.userId == userId) {
                app.saveAccountSession(refreshed, app.cookie)
                syncSavedAccounts()
                account = refreshed
            }
        }
    }
    fun deleteCloudAccount(userId: Long) {
        val wasActive = account?.userId == userId || app.activeStoredAccount()?.userId == userId
        val nextActive = app.removeAccount(userId)
        syncSavedAccounts()
        if (wasActive) {
            cloudGeneration++
            cloudJob?.cancel()
            clearCloudQueue()
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            cloudPlaylists = emptyList()
            cloudBusy = false
            account = nextActive?.toAccount()
            if (nextActive != null) {
                loadCloudPlaylists(reset = true)
                if (settings.value.homeContent == "netease") refreshCloudHome()
            } else {
                loginMessage = tr("logged_out", "已退出登录")
            }
        }
    }
    fun useOfficialService() {
        cloudGeneration++
        cloudJob?.cancel()
        clearCloudQueue()
        app.useOfficialService()
        syncSavedAccounts()
        account = null; cloudPlaylists = emptyList(); cloudBusy = false; loginMessage = ""
    }
    fun logout() {
        cancelNeteaseLogin()
        cloudGeneration++
        cloudJob?.cancel()
        clearCloudQueue()
        app.clearCookie()
        syncSavedAccounts()
        WebViewCookies.clear("netease")
        account = null
        cloudPlaylists = emptyList()
        cloudBusy = false
        loginMessage = tr("logged_out", "已退出登录")
    }

    private var lastSessionCheckAt = 0L

    /**
     * 启动/回前台时轻量校验一次登录态（60 秒内不重复请求）。
     * 只有明确的 301（会话过期）才会打标记，网络错误不动状态，避免误报。
     */
    fun validateSessions(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastSessionCheckAt < 60_000L) return
        lastSessionCheckAt = now
        if (app.cookie.isNotBlank()) {
            viewModelScope.launch {
                val result = runCatching { withContext(Dispatchers.IO) { app.api.account() } }
                neteaseSessionExpired = result.exceptionOrNull()
                    ?.let { it is CloudApiException && it.status == 301 } == true
            }
        } else {
            neteaseSessionExpired = false
        }
        if (app.qqCookie.isNotBlank()) {
            viewModelScope.launch {
                val result = runCatching { withContext(Dispatchers.IO) { qqApiSnapshot().account() } }
                qqSessionExpired = result.exceptionOrNull()
                    ?.let { it is CloudApiException && it.status == 301 } == true
            }
        } else {
            qqSessionExpired = false
        }
    }
    private fun clearCloudQueue() {
        resetCloudPaging()
        controller?.let { player ->
            if (player.currentMediaItem?.mediaId?.startsWith("cloud:") == true) player.pause()
            for (index in player.mediaItemCount - 1 downTo 0) {
                if (player.getMediaItemAt(index).mediaId.startsWith("cloud:")) player.removeMediaItem(index)
            }
        }
    }
    override fun onCleared() {
        reconnectJob?.cancel()
        if (app.notificationControlsBridge === notificationControlsBridge) app.notificationControlsBridge = null
        downloadsPreferences.unregisterOnSharedPreferenceChangeListener(downloadsListener)
        app.contentResolver.unregisterContentObserver(observer)
        controller?.removeListener(listener)
        MediaController.releaseFuture(future)
        super.onCleared()
    }
}
