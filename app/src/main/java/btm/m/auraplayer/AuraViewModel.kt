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
        var lastExitedRoamingAtMs: Long = 0L
        const val KUGOU_REFRESH_TTL_MS = 5 * 60 * 1000L
        const val VIP_TTL_MS = 15 * 60 * 1000L
        const val KUGOU_GUESS_PAGE = 20
    }

    val app = application as AuraApplication
    val settings get() = app.settings
    val history get() = app.history
    val lyricBookmarks get() = app.lyricBookmarks
    val songSort = SongSortSettings(application)
    val playlistSort = PlaylistSortSettings(application)
    var sortedSongs by mutableStateOf<List<Song>>(emptyList()); private set
    var roamingPreviewSong by mutableStateOf<Song?>(null); private set
    private var roamingBatch: List<Song> = emptyList()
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
    var duration by mutableLongStateOf(0L); private set
    var queue by mutableStateOf<List<Song>>(emptyList()); private set
    var queueIndex by mutableIntStateOf(-1); private set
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
        originalHeartbeatQueue = null
        roamingModeActive = false
        lastExitedRoamingAtMs = 0L
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        if (playbackMode == HEARTBEAT_PLAYBACK_MODE || playbackMode == ROAMING_PLAYBACK_MODE) playbackMode = 0
        cloudQueue = null
        val queueSongs = if (!song.cloud && sortedSongs.any { it.key == song.key }) sortedSongs else listOf(song)
        val startIndex = queueSongs.indexOfFirst { it.key == song.key }.coerceAtLeast(0)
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
    private val lyricRepository get() = app.lyricsRepository
    private var lyricJob: Job? = null
    private var lyricKey: String? = null
    var buffering by mutableStateOf(false); private set
    var collection by mutableStateOf<MusicCollection?>(null); private set
    private val collectionDestinations = mutableStateMapOf<Long, CollectionDestination>()
    private var collectionSerial = 0L
    var activeCollectionId by mutableLongStateOf(0L); private set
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
    private val kugouCollectedListIds = mutableMapOf<String, String>()
    private var kugouJob: Job? = null
    private var kugouChartsJob: Job? = null
    private var kugouHomeJob: Job? = null
    private var kugouHomePlayJob: Job? = null
    private var kugouGeneration = 0
    private var lastKugouRefreshMs = 0L
    private var lastVipRefreshMs = 0L

    fun refreshKugou(force: Boolean = false) {
        if (!cloudEnabled || kugouLoading) return
        if (!force && System.currentTimeMillis() - lastKugouRefreshMs < KUGOU_REFRESH_TTL_MS) return
        val generation = kugouGeneration
        val loggedIn = app.kugouCookie.isNotBlank()
        kugouLoading = true; kugouFailed = false
        kugouJob = viewModelScope.launch {
            try {
                val mine = async { if (loggedIn) runCatching { app.kugou.userPlaylists(1, 60) }.getOrNull() else emptyList() }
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
                    kugouCollectedListIds.clear()
                    all.filter { (it.isOwn || it.isLiked) && it.listId.isNotBlank() }
                        .forEach { kugouOwnListIds[it.toCloudPlaylist().id] = it.listId }
                    // 别人的歌单（type=1）：记下 global_collection_id → 自己 listid，供取消收藏用。
                    all.filterNot { it.isOwn || it.isLiked || it.isCollectedAlbum }
                        .filter { it.globalCollectionId.isNotBlank() && it.listId.isNotBlank() }
                        .forEach { kugouCollectedListIds[it.globalCollectionId] = it.listId }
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
            finally { if (generation == kugouGeneration) kugouLoading = false }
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
            val collected = gcid in kugouCollectedListIds
            val targetListId = kugouCollectedListIds[gcid].orEmpty()
            var newListId: String? = null
            val ok = runCatching {
                if (collected) {
                    if (targetListId.isBlank()) false else app.kugou.deletePlaylist(targetListId, collected = true)
                } else {
                    app.kugou.collectPlaylist(playlist.name, gcid).also { newListId = it } != null
                }
            }.getOrDefault(false)
            if (ok) {
                if (collected) kugouCollectedListIds.remove(gcid)
                else kugouCollectedListIds[gcid] = newListId.orEmpty()
                kugouMessage = if (collected) tr("kugou_uncollected", "已取消收藏") else tr("kugou_collected", "已收藏到我的歌单")
                refreshKugou(force = true)
            } else {
                kugouMessage = if (collected) tr("kugou_uncollect_failed", "取消收藏失败")
                else tr("kugou_collect_failed", "收藏失败，请稍后重试")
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
        if (!force && kugouNewSongs.isNotEmpty()) return
        val loggedIn = app.kugouCookie.isNotBlank()
        kugouHomeLoading = true
        kugouHomeJob = viewModelScope.launch {
            try {
                val daily = async { if (loggedIn) runCatching { app.kugou.dailySongs().map { it.toSong() } }.getOrNull() else null }
                val fresh = async { runCatching { app.kugou.newSongs(1, 30).items.map { it.toSong() } }.getOrNull() }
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
        kugouGeneration++
        kugouLoading = false; kugouFailed = false; kugouMessage = ""
        kugouAccount = null; kugouVipInfo = CloudVipInfo()
        kugouPlaylists = emptyList(); pendingKugouPlaylists = emptyList(); kugouPlaylistBusy = false
        kugouSubscribedAlbums = emptyList()
        kugouPurchasedAlbums = emptyList(); kugouPurchasedSongs = emptyList()
        kugouRecommended = emptyList(); kugouDailySongs = emptyList(); kugouNewSongs = emptyList()
        kugouCharts = emptyList(); kugouChartsLoading = false; kugouChartsFailed = false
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
        if (cloudQueue?.playlist?.provider == PROVIDER_QQ) { cloudQueue?.job?.cancel(); cloudQueue = null }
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
    private val knownSongs = mutableMapOf<String, Song>()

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
    private val songArtistCache = mutableMapOf<String, List<SongArtist>>()
    private val cloudCreditsSongSeeds = mutableMapOf<Long, Song>()
    private val songCreditsCache = mutableMapOf<Long, SongCreditsData>()
    private val prefetchedArtists = mutableSetOf<Long>()
    private var lastCurrentKey: String? = null
    private val future = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            current = player.currentMediaItem?.let(::songFor)
            if (current?.key != lastCurrentKey) {
                lastCurrentKey = current?.key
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
            playbackMode = when {
                originalHeartbeatQueue != null -> HEARTBEAT_PLAYBACK_MODE
                roamingModeActive -> ROAMING_PLAYBACK_MODE
                player.repeatMode == Player.REPEAT_MODE_ONE -> 2
                player.shuffleModeEnabled -> 1
                else -> 0
            }
            duration = player.duration.takeIf { it > 0 } ?: current?.duration ?: 0
            position = player.currentPosition.coerceAtLeast(0)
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
            if (roamingModeActive && player.currentMediaItemIndex >= player.mediaItemCount - 2) {
                loadMoreRoamingSongs(player)
            }
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            knownSongs[mediaItem?.mediaId]?.let(history::record)
        }
        override fun onPlayerError(e: PlaybackException) {
            // PlaybackService 统一负责重试、自动跳过与严重错误提示，避免界面先弹一次错误。
        }
    }
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { refreshLibrary(debounce = true) }
    }
    init {
        app.contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
        future.addListener({
            runCatching { future.get() }.onSuccess { controller = it; it.addListener(listener); listener.onEvents(it, Player.Events(androidx.media3.common.FlagSet.Builder().build())) }
                .onFailure { error = tr("player_connect_error", "无法连接播放服务") }
        }, ContextCompat.getMainExecutor(app))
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
                controller?.let { player ->
                    streamInfo = current?.let(btm.m.auraplayer.playback.PlaybackStreams::forSong)
                    position = player.currentPosition.coerceAtLeast(0)
                    duration = player.duration.takeIf { it > 0 } ?: current?.duration ?: 0
                    currentLyricLine = lyrics.lastOrNull { it.start <= position }?.text?.trim().orEmpty()
                    sleepRemaining = (playbackPreferences.sleepDeadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    sleepTimerEnd = PlaybackService.activeInstance?.sleepTimerEnd
                }
                delay(100)
            }
        }
        refreshLibrary()
        restoreAccount()
        refreshDownloadedSongs()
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
        cancelHeartbeat()
        originalHeartbeatQueue = null
        roamingModeActive = false
        lastExitedRoamingAtMs = 0L
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        if (playbackMode == HEARTBEAT_PLAYBACK_MODE || playbackMode == ROAMING_PLAYBACK_MODE) playbackMode = 0
        cloudQueue = null
        registerSongs(queue)
        val items = queue.map { mediaItem(it, sourceId) }
        val startIndex = if (shuffle) items.indices.random() else start.coerceIn(0, items.lastIndex)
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
        btm.m.auraplayer.playback.BluetoothLyricsBridge.clear()
        if (song == null) return
        lyricJob = viewModelScope.launch {
            try {
                lyricRepository.resolveLyrics(song).collect { resolved ->
                    resolvedLyricsVariant = resolved
                    hasDualTranslationSources = resolved.hasDualTranslationSources
                    lyrics = resolved.select(lyricTranslationSource)
                    publishBluetoothLyrics(song.key)
                    if (lyrics.isNotEmpty()) lyricsLoading = false
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("AuraLyrics", "Lyrics lookup failed", e) }
            finally { if (lyricKey == song.key) lyricsLoading = false }
        }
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
    fun lyricsOptions(translation: Boolean, pronunciation: Boolean) {
        showTranslation = translation; showPronunciation = pronunciation
        playbackPreferences.translation = translation; playbackPreferences.pronunciation = pronunciation
    }
    fun changeLyricTranslationSource(source: btm.m.auraplayer.playback.LyricTranslationSource) {
        lyricTranslationSource = source
        playbackPreferences.translationSource = source
        resolvedLyricsVariant?.let { lyrics = it.select(source) }
        publishBluetoothLyrics(lyricKey.orEmpty())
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
    fun seekTo(value: Long) { controller?.seekTo(value.coerceIn(0L, duration.coerceAtLeast(0))); position = value.coerceIn(0L, duration.coerceAtLeast(0)) }
    fun queueTo(index: Int) { controller?.let { if (index in 0 until it.mediaItemCount) { it.seekToDefaultPosition(index); it.play() } } }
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
                roamingModeActive = false
                lastExitedRoamingAtMs = android.os.SystemClock.elapsedRealtime()
                playbackMode = 0
                setListRepeat(player)
            }
            playbackMode == 0 -> { player.repeatMode = Player.REPEAT_MODE_ALL; player.shuffleModeEnabled = true }
            playbackMode == 1 -> { player.shuffleModeEnabled = false; player.repeatMode = Player.REPEAT_MODE_ONE }
            lastExitedRoamingAtMs > 0L && android.os.SystemClock.elapsedRealtime() - lastExitedRoamingAtMs <= 10_000L -> {
                lastExitedRoamingAtMs = 0L
                roamingModeActive = true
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
            player.play()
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
    fun next() { controller?.seekToNextMediaItem() }
    fun previous() { controller?.seekToPrevious() }
    fun enqueueNext(song: Song) {
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        if (player.mediaItemCount == 0) { play(listOf(song)); return }
        knownSongs[song.key] = song
        player.addMediaItem((player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount), mediaItem(song))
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
    fun refreshDownloadedSongs() { downloadedSongs = btm.m.auraplayer.download.MusicDownloads.downloadedSongs(app) }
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
    }
    internal fun setSleepTimerEnd(target: SleepTimerEnd) {
        val service = PlaybackService.activeInstance ?: return
        service.setSleepTimerEnd(target)
        sleepTimerEnd = service.sleepTimerEnd
        sleepRemaining = (playbackPreferences.sleepDeadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }
    fun download(song: Song, quality: btm.m.auraplayer.playback.StreamQuality, complete: (Boolean) -> Unit) {
        if (!song.netease || downloadBusy) { if (song.isQq) complete(false); return }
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
    fun openSongAlbum(song: Song) = openSongCatalog(song, false)
    fun openSongArtist(song: Song) = openSongCatalog(song, true)
    fun openSongArtist(song: Song, artist: SongArtist) {
        if (song.netease && artist.artwork.isNotBlank()) artistArtworkCache[artist.id] = artist.artwork
        openSongArtist(song.copy(artist = artist.name, artistId = artist.id, artists = listOf(artist)))
    }
    fun rememberSongForCredits(song: Song) {
        if (song.cloud && song.id > 0L) cloudCreditsSongSeeds[song.id] = song
    }
    fun findCloudSongForCredits(songId: Long): Song? {
        if (songId <= 0L) return null
        return cloudCreditsSongSeeds[songId]
            ?: current?.takeIf { it.cloud && it.id == songId }
            ?: knownSongs["cloud:$songId"]
            ?: queue.firstOrNull { it.cloud && it.id == songId }
            ?: collection?.songs?.firstOrNull { it.cloud && it.id == songId }
            ?: cloudCollection?.songs?.firstOrNull { it.cloud && it.id == songId }
            ?: cloudRecentSongs.firstOrNull { it.cloud && it.id == songId }
            ?: cloudRankPreviewSongs.firstOrNull { it.cloud && it.id == songId }
    }
    suspend fun loadSongCredits(songId: Long, forceRefresh: Boolean = false): SongCreditsData {
        if (!forceRefresh) songCreditsCache[songId]?.let { return it }
        if (findCloudSongForCredits(songId)?.isQq == true) throw java.io.IOException("UNSUPPORTED")
        val data = app.api.songCredits(songId, findCloudSongForCredits(songId))
        songCreditsCache[songId] = data
        return data
    }
    suspend fun resolveSongArtists(song: Song): List<SongArtist> = coroutineScope {
        // 酷狗没有接入歌手详情接口，直接用歌曲里的歌手名，避免拿 hash 化的 id 去请求网易云
        if (song.isQq || song.isKugou) return@coroutineScope song.creditedArtists()
        val credits = if (song.cloud) songArtistCache[song.key] ?: song.artists.ifEmpty {
            try { app.api.songArtists(song.id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
        }.ifEmpty { song.creditedArtists() }.also { if (it.all { artist -> artist.id > 0 }) songArtistCache[song.key] = it }
        else song.creditedArtists()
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
                    artistArtworkCache[artist.id] = artwork
                    if (prefetchedArtists.add(artist.id)) SingletonImageLoader.get(app).enqueue(
                        ImageRequest.Builder(app).data(artwork).size(512).build())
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
        if (content.songs.isEmpty() && !content.failed) loadCloudSongs(content)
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
                if (content.songs.isEmpty() && !content.failed) loadCloudSongs(content)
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
                        else -> app.api.playlistSongs(content.playlist.id, content.offset, refresh = refresh)
                    }
                }
                ensureActive()
                if (generation != cloudGeneration || isQq && qqSessionGeneration != qqGeneration) return@launch
                if (content.source == "rank" && rankType == 0) cloudRankPreviewSongs = page.items
                if (content.source == "recent") cloudRecentSongs = page.items
                if (catalog != null) collectionDestinations.values.filter { it.cloud === content }.forEach { destination ->
                    destination.collection = destination.collection.copy(
                        title = catalog.title.ifBlank { destination.collection.title }, artwork = catalog.artwork.ifBlank { destination.collection.artwork })
                    if (destination.id == activeCollectionId) collection = destination.collection
                }
                catalog?.info?.let { content.catalog = it }
                val existing = content.songs.mapTo(hashSetOf()) { it.key }
                val newSongs = page.items.distinctBy { it.key }.filterNot { it.key in existing }
                content.songs = content.songs + newSongs
                // 酷狗「我喜欢」上游按添加时间正序返回，本地翻转成官方展示顺序：新喜欢在最前。
                if (isKugou && content.playlist.specialType == 5) content.songs = content.songs.reversed()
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
            if (shuffle || activeIndex >= tracks.size - 5) loadCloudSongs(content)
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
        if (!song.netease) { history.toggle(song); return }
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
        if (songIds.isEmpty() || playlist.creatorId != user.userId || playlist.specialType == 5) {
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
        if (songIds.isEmpty() || ownerId != user.userId || playlist.provider == PROVIDER_QQ) {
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
        if (content == null || content.source != "playlist" || content.playlist.provider == PROVIDER_QQ) return false
        val ownerId = content.playlist.creatorId.takeIf { it > 0L }
            ?: cloudPlaylists.firstOrNull { it.id == content.playlist.id }?.creatorId
            ?: 0L
        return ownerId == user.userId && ownerId > 0L
    }

    fun reorderCloudPlaylist(content: CloudPlaylistContent, orderedSongs: List<Song>) {
        val user = account ?: return
        if (content.source != "playlist" || content.playlist.provider == PROVIDER_QQ) return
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
                val tracks = app.api.heartbeatSongs(liked.id, seed)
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
    fun refreshRoamingPreview() {
        if (!cloudEnabled || account == null) return
        val generation = cloudGeneration
        viewModelScope.launch {
            val songs = cloudSection { app.api.personalFmSongs() }.orEmpty()
            if (generation != cloudGeneration || songs.isEmpty()) return@launch
            roamingBatch = songs
            roamingPreviewSong = songs.firstOrNull()
        }
    }
    fun startRoamingMode() {
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        if (!cloudEnabled || account == null) return
        val generation = cloudGeneration
        roamingRefreshJob?.cancel()
        roamingLoadMoreJob?.cancel()
        viewModelScope.launch {
            val tracks = roamingBatch.ifEmpty { cloudSection { app.api.personalFmSongs() }.orEmpty() }
            if (generation != cloudGeneration) return@launch
            if (tracks.isEmpty()) {
                error = tr("roaming_empty", "暂时没有漫游推荐")
                return@launch
            }
            cancelHeartbeat()
            originalHeartbeatQueue = null
            cloudQueue = null
            roamingModeActive = true
            lastExitedRoamingAtMs = 0L
            playbackMode = ROAMING_PLAYBACK_MODE
            setListRepeat(player)
            registerSongs(tracks)
            player.setMediaItems(tracks.map(::mediaItem), 0, 0L)
            player.prepare()
            player.play()
            roamingBatch = emptyList()
            roamingRefreshJob = viewModelScope.launch {
                delay(30_000L)
                if (generation == cloudGeneration) {
                    refreshRoamingPreview()
                }
            }
        }
    }
    private fun loadMoreRoamingSongs(player: Player) {
        if (roamingLoadMoreJob?.isActive == true || !cloudEnabled || account == null) return
        val generation = cloudGeneration
        roamingLoadMoreJob = viewModelScope.launch {
            try {
                val tracks = cloudSection { app.api.personalFmSongs() }.orEmpty()
                if (generation != cloudGeneration || !roamingModeActive || tracks.isEmpty()) return@launch
                val existingIds = (0 until player.mediaItemCount).mapTo(hashSetOf()) { player.getMediaItemAt(it).mediaId }
                val fresh = tracks.filter { it.key !in existingIds }
                if (fresh.isNotEmpty()) {
                    registerSongs(fresh)
                    player.addMediaItems(fresh.map(::mediaItem))
                }
            } finally {
                if (generation == cloudGeneration) roamingLoadMoreJob = null
            }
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
    fun isAlbumFavorite(collectionKey: String, albumId: Long, isQq: Boolean): Boolean {
        val rev = app.history.revision
        subscribedAlbumStates[collectionKey]?.let { return it }
        if (!isQq && albumId > 0L && subscribedAlbums.any { it.id == albumId }) return true
        return rev >= 0 && collectionKey in app.history.favoriteAlbums()
    }
    suspend fun refreshAlbumFavorite(collectionKey: String, albumId: Long, isQq: Boolean): Boolean? {
        if (isQq || albumId <= 0L || !cloudEnabled) return null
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
        onResult: (Boolean) -> Unit = {},
    ) {
        val key = collection.key
        val target = !isAlbumFavorite(key, albumId, isQq)
        if (!isQq && albumId > 0L && account != null && cloudEnabled) {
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
        app.history.setFavoriteAlbum(key, target)
        subscribedAlbumStates = subscribedAlbumStates + (key to target)
        onResult(true)
    }
    fun loadMoreArtistAlbums(content: CloudPlaylistContent) {
        if (!cloudEnabled || content.albumsLoading || !content.albumsHasMore) return
        val isQq = content.playlist.provider == PROVIDER_QQ
        content.albumsLoading = true; content.albumsFailed = false
        content.albumsJob = viewModelScope.launch {
            try {
                val page = if (isQq) app.qq.artistAlbums(content.remoteId.ifBlank { content.playlist.id.toString() }, content.albumsOffset)
                    else app.api.artistAlbums(content.playlist.id, content.albumsOffset)
                content.albums = applyCachedTracksToAlbums((content.albums + page.items).distinctBy { it.id })
                content.albumsOffset = page.nextOffset; content.albumsHasMore = page.hasMore
                hydrateArtistAlbumTracks(content)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                content.albumsFailed = true
                if (isQq) error = tr("qq_request_failed", "QQ音乐请求失败，请检查网络或服务地址") else cloudFailure(e)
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
        followedArtistStates = emptyMap(); followingArtists.clear()
        cloudHomeItems = emptyList(); cloudDiscoverAlbums = emptyList(); cloudHomeCharts = NeteaseChartCatalog.defaultHomeItems(); cloudChartsByGroup = NeteaseChartCatalog.defaultGroupedItems(); cloudRecommendedPlaylists = emptyList(); cloudFollowedAlbums = emptyList(); cloudRecentSongs = emptyList(); cloudRankPreviewSongs = emptyList(); cloudDailySongs = emptyList(); cloudPublicBanners = emptyList(); cloudHomeFailed = false
        cloudVipInfo = CloudVipInfo()
        cloudPurchasedAlbumsJob?.cancel(); cloudPurchasedSongsJob?.cancel(); cloudHubExtrasJob?.cancel()
        cloudHubExtrasUserId = null
        cloudPurchasedAlbums = emptyList(); cloudPurchasedAlbumsOffset = 0; cloudPurchasedAlbumsLoading = false; cloudPurchasedAlbumsFailed = false; cloudPurchasedAlbumsHasMore = false; cloudPurchasedAlbumsTotal = 0
        cloudPurchasedSongs = emptyList(); cloudPurchasedSongsOffset = 0; cloudPurchasedSongsLoading = false; cloudPurchasedSongsFailed = false; cloudPurchasedSongsHasMore = false; cloudPurchasedSongsTotal = 0
        cloudFollowsPreview = emptyList(); cloudFollowsTotal = 0
        roamingPreviewSong = null; roamingBatch = emptyList(); roamingRefreshJob?.cancel(); roamingLoadMoreJob?.cancel()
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
        if (cloudHomeLoading && cloudHomeUserId == user?.userId) return
        if (!force && cloudHomeUserId == user?.userId &&
            (cloudHomeItems.isNotEmpty() || cloudRecommendedPlaylists.isNotEmpty()) &&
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
                val home = async { cloudSection { app.api.homeItems() } }
                val recommended = async { cloudSection { app.api.recommendedPlaylists(personalized = user != null) } }
                val daily = async { if (user != null) fetchCloudDailySongs() else emptyList() }
                val followed = async { if (user != null) cloudSection { app.api.followedArtistAlbums() } else null }
                val banners = async { cloudSection { app.api.publicBanners() } }
                val toplistMetaDeferred = async { cloudSection { app.api.toplistMetaMap() } }
                val tasteProfileDeferred = async { if (user != null) fetchCloudTasteProfile() else null }
                val homeItems = home.await()
                val homeAlbumItems = homeItems.orEmpty().filter { it.kind == "album" }
                val profile = tasteProfileDeferred.await()
                val discoveredAlbums = cloudSection {
                    NeteaseHomeRecommendations.loadDiscoverAlbums(
                        api = app.api,
                        profile = profile,
                        limit = 16,
                        refresh = false,
                        homeAlbumItems = homeAlbumItems,
                    )
                }
                val recommendations = recommended.await()
                daily.await()
                val recentTracks = profile?.recentSongs
                val toplistMeta = toplistMetaDeferred.await().orEmpty()
                ensureActive()
                if (generation == cloudGeneration && account?.userId == user?.userId) {
                    cloudHomeItems = homeItems.orEmpty()
                    if (!discoveredAlbums.isNullOrEmpty()) cloudDiscoverAlbums = discoveredAlbums
                    if (toplistMeta.isNotEmpty()) {
                        val existingHome = cloudHomeCharts.associateBy { it.stableKey }
                        val existingAll = cloudChartsByGroup.values.flatten().associateBy { it.stableKey }
                        cloudHomeCharts = applyToplistMeta(NeteaseChartCatalog.homeSpecs, toplistMeta, existingHome)
                        cloudChartsByGroup = NeteaseChartCatalog.specsByGroup.mapValues { (_, specs) ->
                            applyToplistMeta(specs, toplistMeta, existingAll)
                        }
                    }
                    val playlists = (recommendations.orEmpty() + homeItems.orEmpty().filter { it.kind == "playlist" })
                        .sortedBy { it.section == "recommended" }.distinctBy { it.id }
                    cloudRecommendedPlaylists = playlists
                    if (user == null) cloudRecentSongs = emptyList()
                    else recentTracks?.let { cloudRecentSongs = it }
                    cloudPublicBanners = banners.await()
                        .orEmpty()
                    cloudFollowedAlbums = followed.await().orEmpty()
                    cloudHomeFailed = homeItems == null && recommendations == null && discoveredAlbums.isNullOrEmpty() && toplistMeta.isEmpty()
                    if (!cloudHomeFailed) cloudHomeLoadedAtMs = System.currentTimeMillis()
                    val covers = playlists.filter { it.section == "radar" }.take(6).map { radar ->
                        async { radar.id to cloudSection { app.api.playlistSongs(radar.id, limit = 1).items.firstOrNull()?.artwork } }
                    }.awaitAll().toMap()
                    val homeChartPreviews = cloudHomeCharts.filter { it.tracks.isEmpty() }.map { chart ->
                        async {
                            chart.spec.id to cloudSection {
                                app.api.playlistSongs(chart.spec.id, limit = 3).items
                            }
                        }
                    }.awaitAll().toMap()
                    ensureActive()
                    cloudRecommendedPlaylists = playlists.map { item ->
                        covers[item.id]?.takeIf(String::isNotBlank)?.let { item.copy(artwork = it) } ?: item
                    }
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
                if (generation == cloudGeneration && account?.userId == user.userId) { cloudLikedIds = ids; cloudLikesReady = true }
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
        downloadsPreferences.unregisterOnSharedPreferenceChangeListener(downloadsListener)
        app.contentResolver.unregisterContentObserver(observer)
        controller?.removeListener(listener)
        MediaController.releaseFuture(future)
        super.onCleared()
    }
}
