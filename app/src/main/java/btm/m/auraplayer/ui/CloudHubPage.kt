package btm.m.auraplayer.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.R
import btm.m.auraplayer.data.Appearance
import btm.m.auraplayer.data.CatalogAlbum
import btm.m.auraplayer.data.CloudFollow
import btm.m.auraplayer.data.CloudPlaylist
import btm.m.auraplayer.data.CloudVipInfo
import btm.m.auraplayer.data.SearchCategory
import btm.m.auraplayer.data.SearchContentScope
import btm.m.auraplayer.data.cloudSection
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.glass.GlassScrollableTabRow
import top.yukonga.miuix.kmp.glass.GlassTabColors
import top.yukonga.miuix.kmp.glass.GlassTabRowDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Album1
import top.yukonga.miuix.kmp.icon.symbol.BookmarkSelected
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Music1
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.Play
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CloudHubPage(
    model: AuraViewModel,
    padding: PaddingValues,
    login: () -> Unit,
    loginQq: () -> Unit,
    openFollows: () -> Unit,
    openReport: () -> Unit,
    openPurchased: () -> Unit,
    openQqPurchased: () -> Unit,
    openQqCharts: () -> Unit,
    loginKugou: () -> Unit,
    openKugouPurchased: () -> Unit,
    openKugouCharts: () -> Unit,
    openLyricBookmarks: () -> Unit,
    openPage: (String) -> Unit = {},
    favoritesOnly: Boolean = false,
) {
    val user = model.account
    val settings = model.settings.value
    val source = when {
        settings.kugouOnly -> "kugou"
        settings.cloudSource == "netease" || settings.cloudSource == "qq" || settings.cloudSource == "kugou" ->
            settings.cloudSource
        user != null -> "netease"
        model.qqAccount != null -> "qq"
        else -> "kugou"
    }
    val auraDisplaySources = run {
        val multi = settings.cloudDisplaySources.filter { it == "netease" || it == "qq" || it == "kugou" }
        if (multi.isNotEmpty() && !settings.kugouOnly) multi.toSortedSet() else setOf(source)
    }
    val showNetease = !settings.kugouOnly && ("netease" in auraDisplaySources)
    val showQq = !settings.kugouOnly && ("qq" in auraDisplaySources)
    val showKugou = settings.kugouOnly || ("kugou" in auraDisplaySources)
    val pullToRefreshState = rememberPullToRefreshState()
    val favoritesListState = rememberLazyListState()
    val favoritesScrolling = remember { { favoritesListState.isScrollInProgress } }
    var isRefreshing by remember { mutableStateOf(false) }

    LaunchedEffect(isRefreshing) {
        if (!isRefreshing) return@LaunchedEffect
        val start = System.currentTimeMillis()
        try {
            model.refreshLibrary()
            model.refreshCloud()
            if (showNetease) model.refreshCloudHubExtras(force = true)
            if (showKugou) {
                model.refreshKugou(force = true)
                model.refreshKugouLiked(force = true)
                model.refreshKugouCharts(force = true)
                model.refreshKugouHome(force = true)
            }
            snapshotFlow {
                model.cloudPlaylistsLoading || model.subscribedAlbumsLoading || model.qqLoading || model.kugouLoading
            }.first { !it }
            val elapsed = System.currentTimeMillis() - start
            if (elapsed < 350L) delay(350L - elapsed)
        } finally {
            isRefreshing = false
        }
    }

    LaunchedEffect(showQq, model.app.qqEndpoint) {
        if (showQq && model.qqPlaylists.isEmpty() && model.qqRecommended.isEmpty()) model.refreshQq()
    }
    LaunchedEffect(showNetease, user?.userId) {
        if (showNetease && user != null) model.refreshCloudHubExtras(force = false)
    }
    LaunchedEffect(showKugou, model.kugouLoggedIn) {
        if (showKugou && model.kugouPlaylists.isEmpty() && model.kugouRecommended.isEmpty()) model.refreshKugou()
        if (showKugou) model.refreshKugouLiked()
    }
    LaunchedEffect(showKugou) {
        if (showKugou) {
            model.refreshKugouCharts()
            model.refreshKugouHome()
        }
    }

    val likedNeteasePlaylist = remember(model.cloudPlaylists, user?.userId) {
        user?.let { u ->
            model.cloudPlaylists.firstOrNull { it.specialType == 5 && it.creatorId == u.userId }
        }
    }
    val createdNeteasePlaylists = remember(model.cloudPlaylists, user?.userId, likedNeteasePlaylist?.id) {
        if (user == null) emptyList()
        else model.cloudPlaylists.filter { it.creatorId == user.userId && it.id != likedNeteasePlaylist?.id }
    }
    val collectedNeteasePlaylists = remember(model.cloudPlaylists, user?.userId) {
        if (user == null) emptyList()
        else model.cloudPlaylists.filter { it.creatorId != user.userId }
    }
    val neteasePurchasedCount = remember(
        model.cloudPurchasedAlbumsTotal,
        model.cloudPurchasedAlbums.size,
        model.cloudPurchasedSongsTotal,
        model.cloudPurchasedSongs.size,
    ) {
        maxOf(model.cloudPurchasedAlbumsTotal, model.cloudPurchasedAlbums.size) +
            maxOf(model.cloudPurchasedSongsTotal, model.cloudPurchasedSongs.size)
    }
    val neteasePurchasedArtwork = remember(model.cloudPurchasedAlbums, model.cloudPurchasedSongs) {
        model.cloudPurchasedAlbums.firstOrNull()?.artwork?.takeIf { it.isNotBlank() }
            ?: model.cloudPurchasedSongs.firstOrNull()?.artwork.orEmpty()
    }
    val reportCoverArtwork = remember(user?.userId, model.cloudRankPreviewSongs, model.cloudRecentSongs) {
        val topCandidates = (model.cloudRankPreviewSongs.ifEmpty { model.cloudRecentSongs })
            .take(10)
            .mapNotNull { it.artwork.takeIf(String::isNotBlank) }
            .distinct()
        val rankTopArtwork = model.cloudRankPreviewSongs.firstOrNull()?.artwork.orEmpty()
        val pool = topCandidates.filterNot { it == rankTopArtwork }.ifEmpty { topCandidates }
        pool.randomOrNull().orEmpty()
    }

    val pageMargin = LocalAuraLayout.current.pageMargin
    val verticalPadding = PaddingValues(
        top = padding.calculateTopPadding(),
        bottom = padding.calculateBottomPadding(),
    )
    PullToRefresh(
        isRefreshing = isRefreshing,
        onRefresh = { isRefreshing = true },
        modifier = Modifier.fillMaxSize(),
        pullToRefreshState = pullToRefreshState,
        contentPadding = padding,
        topAppBarScrollBehavior = LocalPageScroll.current,
        color = MiuixTheme.colorScheme.primary,
        refreshTexts = listOf(
            tr("pull_to_refresh", "下拉刷新"),
            tr("release_to_refresh", "松开刷新"),
            tr("refreshing", "正在刷新…"),
            tr("refresh_completed", "刷新完成"),
        ),
    ) {
        WheelLazyColumn(pageContentModifier(), state = favoritesListState, contentPadding = verticalPadding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (favoritesOnly) {
                item("unified_favorites") {
                    UnifiedFavoritesContent(
                        model = model,
                        source = source,
                        settings = settings,
                        pageMargin = pageMargin,
                        scrolling = favoritesScrolling,
                        openPage = openPage,
                        loginNetease = login,
                        loginQq = loginQq,
                        loginKugou = loginKugou,
                    )
                }
            } else if (showKugou && settings.kugouOnly) {
                kugouFavoritesSection(model, settings.dynamicColorEnabled, pageMargin, loginKugou)
            } else {
            // 旧的多来源布局（关闭「仅酷狗概念版」时仍可用）。
            if (showNetease) {
                item("account") {
                    CloudAccountHeaderCard(
                        avatar = user?.avatar.orEmpty(),
                        name = user?.nickname ?: tr("netease", "网易云音乐"),
                        idLabel = user?.let { "UID ${it.userId}" }.orEmpty(),
                        vipInfo = model.cloudVipInfo,
                        showVipLevel = settings.cloudShowVipLevel,
                        modifier = Modifier.padding(horizontal = pageMargin),
                        expired = model.neteaseSessionExpired,
                        onClick = login,
                    )
                }
                item("netease_quick_cards") {
                    val bookmarks = remember(model.lyricBookmarks.revision) { model.lyricBookmarks.all() }
                    val quickCards = listOf(
                        CloudQuickCardData(
                            key = "liked",
                            title = tr("liked_short", "喜欢"),
                            count = likedNeteasePlaylist?.count?.takeIf { it > 0 },
                            artwork = likedNeteasePlaylist?.artwork.orEmpty(),
                            fallbackIcon = MiuixIcons.Symbol.Music1.toImageVector(),
                            playable = true,
                            onClick = {
                                when {
                                    user == null -> login()
                                    likedNeteasePlaylist != null -> model.openCloudPlaylist(likedNeteasePlaylist)
                                    else -> model.refreshCloud()
                                }
                            },
                            onPlay = {
                                when {
                                    user == null -> login()
                                    likedNeteasePlaylist != null -> model.playCloudPlaylist(likedNeteasePlaylist)
                                    else -> model.refreshCloud()
                                }
                            },
                        ),
                        CloudQuickCardData(
                            key = "recent",
                            title = tr("recent_short", "最近"),
                            count = model.cloudRecentSongs.size.takeIf { it > 0 },
                            artwork = model.cloudRecentSongs.firstOrNull()?.artwork.orEmpty(),
                            fallbackIcon = MiuixIcons.Symbol.Notes.toImageVector(),
                            playable = true,
                            onClick = { if (user == null) login() else model.openCloudRecent() },
                            onPlay = {
                                when {
                                    user == null -> login()
                                    model.cloudRecentSongs.isNotEmpty() -> model.play(model.cloudRecentSongs, 0)
                                    else -> model.openCloudRecent()
                                }
                            },
                        ),
                        CloudQuickCardData(
                            key = "report",
                            title = tr("listening_report", "听歌报告"),
                            count = null,
                            artwork = reportCoverArtwork,
                            fallbackIcon = MiuixIcons.Symbol.Notes.toImageVector(),
                            playable = false,
                            onClick = { if (user == null) login() else openReport() },
                        ),
                        CloudQuickCardData(
                            key = "rank",
                            title = tr("listening_rank", "听歌排行"),
                            count = model.cloudRankPreviewSongs.size.takeIf { it > 0 },
                            artwork = model.cloudRankPreviewSongs.firstOrNull()?.artwork.orEmpty(),
                            fallbackIcon = MiuixIcons.Symbol.Music1.toImageVector(),
                            playable = true,
                            onClick = { if (user == null) login() else model.openListeningRank() },
                            onPlay = {
                                when {
                                    user == null -> login()
                                    model.cloudRankPreviewSongs.isNotEmpty() -> model.play(model.cloudRankPreviewSongs, 0)
                                    else -> model.openListeningRank()
                                }
                            },
                        ),
                        CloudQuickCardData(
                            key = "music_cloud_drive",
                            title = tr("netease_cloud_drive", "音乐云盘"),
                            count = null,
                            artwork = model.cloudDriveArtwork.orEmpty(),
                            fallbackIcon = MiuixIcons.Symbol.UploadCloud.toImageVector(),
                            playable = false,
                            onClick = { if (user == null) login() else model.openNeteaseCloudDrive() },
                        ),
                        CloudQuickCardData(
                            key = "follows",
                            title = tr("my_follows", "我的关注"),
                            count = model.cloudFollowsTotal.takeIf { it > 0 },
                            artwork = model.cloudFollowsPreview.firstOrNull()?.avatar.orEmpty(),
                            fallbackIcon = MiuixIcons.Symbol.Music1.toImageVector(),
                            playable = false,
                            onClick = { if (user == null) login() else openFollows() },
                        ),
                        CloudQuickCardData(
                            key = "lyric_bookmarks",
                            title = tr("lyric_bookmarks", "歌词收藏夹"),
                            count = bookmarks.size.takeIf { it > 0 },
                            artwork = bookmarks.firstOrNull { it.songArtwork.isNotBlank() }?.songArtwork.orEmpty(),
                            fallbackIcon = MiuixIcons.Symbol.BookmarkSelected.toImageVector(),
                            playable = false,
                            onClick = openLyricBookmarks,
                        ),
                        CloudQuickCardData(
                            key = "purchased",
                            title = tr("purchased_music", "已购"),
                            count = neteasePurchasedCount.takeIf { it > 0 },
                            artwork = neteasePurchasedArtwork,
                            fallbackIcon = MiuixIcons.Symbol.Album1.toImageVector(),
                            playable = true,
                            onClick = { if (user == null) login() else openPurchased() },
                            onPlay = {
                                when {
                                    user == null -> login()
                                    model.cloudPurchasedSongs.isNotEmpty() -> model.play(model.cloudPurchasedSongs, 0)
                                    model.cloudPurchasedAlbums.isNotEmpty() -> model.openCatalogAlbum(model.cloudPurchasedAlbums.first().toCatalogAlbum())
                                    else -> openPurchased()
                                }
                            },
                        ),
                    )
                    CloudQuickAccessRow(quickCards, PaddingValues(horizontal = pageMargin))
                }
                item("netease_library_card") {
                    CloudLibraryTabsCard(
                        loggedIn = user != null,
                        loginPrompt = tr("login_required", "请先登录网易云音乐"),
                        onLogin = login,
                        dynamicColorEnabled = settings.dynamicColorEnabled,
                        createdPlaylists = createdNeteasePlaylists,
                        collectedPlaylists = collectedNeteasePlaylists,
                        savedAlbums = model.subscribedAlbums,
                        playlistsLoading = model.cloudPlaylistsLoading,
                        playlistsFailed = model.cloudPlaylistsFailed,
                        playlistsHasMore = model.cloudPlaylistsHasMore,
                        onLoadMorePlaylists = model::loadMoreCloudPlaylists,
                        albumsLoading = model.subscribedAlbumsLoading,
                        albumsFailed = model.subscribedAlbumsFailed,
                        albumsHasMore = model.subscribedAlbumsHasMore,
                        onLoadMoreAlbums = { model.loadMoreSubscribedAlbums() },
                        onOpenPlaylist = model::openCloudPlaylist,
                        onOpenAlbum = model::openCatalogAlbum,
                        modifier = Modifier.padding(horizontal = pageMargin),
                    )
                }
            }
            if (showQq) qqSection(model, settings.cloudShowVipLevel, settings.dynamicColorEnabled, pageMargin, loginQq, openQqPurchased, openQqCharts)
            if (showKugou) kugouSection(model, settings.cloudShowVipLevel, settings.dynamicColorEnabled, pageMargin, loginKugou, openKugouPurchased, openKugouCharts)
            }
        }
    }
}

private data class FavoriteGridEntry(
    val key: String,
    val title: String,
    val subtitle: String,
    val artwork: String,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null,
    val seamless: Boolean = false,
)

/**
 * 三个音源共用的「收藏」页。
 *
 * 第一张始终是放大的「我喜欢的音乐」卡；下面保留自建/收藏/专辑切换，
 * 但列表改成酷狗概念版的两列网格。卡片底色、圆角和描边直接复用
 * 侧边栏 /「我的」页的 surfaceContainer 材质。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedFavoritesContent(
    model: AuraViewModel,
    source: String,
    settings: Appearance,
    pageMargin: androidx.compose.ui.unit.Dp,
    scrolling: () -> Boolean,
    openPage: (String) -> Unit,
    loginNetease: () -> Unit,
    loginQq: () -> Unit,
    loginKugou: () -> Unit,
) {
    val isKugou = source == "kugou"
    val isQq = source == "qq"
    val navigationStyle = settings.navigation
    val login = when {
        isKugou -> loginKugou
        isQq -> loginQq
        else -> loginNetease
    }

    val qqUser = model.qqAccount
    val qqLoggedIn = qqUser != null || model.app.qqUin.isNotBlank() || model.app.qqCookie.isNotBlank()
    val qqOwner = qqUser?.userId ?: model.app.qq.userUin().toLongOrNull() ?: 0L

    val loggedIn = when {
        isKugou -> model.kugouLoggedIn
        isQq -> qqLoggedIn
        else -> model.account != null
    }
    val loginPrompt = when {
        isKugou -> tr("kugou_login_required", "请先登录酷狗概念版")
        isQq -> tr("qq_login_required", "请先登录 QQ音乐")
        else -> tr("login_required", "请先登录网易云音乐")
    }
    val liked = when {
        isKugou -> model.kugouPlaylists.firstOrNull { it.specialType == 5 }
        isQq -> model.qqPlaylists.firstOrNull { it.specialType == 5 }
        else -> model.cloudPlaylists.firstOrNull {
            it.specialType == 5 && model.account != null && it.creatorId == model.account?.userId
        }
    }
    val createdPlaylists = when {
        // 酷狗的自建/收藏必须按服务端 type=0 判定（model.isKugouOwnPlaylist）。
        // 不能再用 creatorId == 当前用户：/user/playlist 里收藏来的歌单 creatorId
        // 解析出来也等于自己，导致收藏歌单全部跑进「自建歌单」；
        // 也不能用 id 正负：global_collection_id 的 hashCode 有一半概率是负数。
        isKugou -> model.kugouPlaylists.filter {
            it.specialType != 5 && model.isKugouOwnPlaylist(it)
        }
        isQq -> model.qqPlaylists.filter {
            it.specialType != 5 && it.id != liked?.id && (qqOwner <= 0L || it.creatorId == qqOwner)
        }
        else -> model.cloudPlaylists.filter {
            it.specialType != 5 && it.id != liked?.id && model.account != null && it.creatorId == model.account?.userId
        }
    }
    val collectedPlaylists = when {
        isKugou -> if (!model.kugouLoggedIn) emptyList() else model.kugouPlaylists.filter {
            it.specialType != 5 && !model.isKugouOwnPlaylist(it)
        }
        isQq -> model.qqPlaylists.filter {
            it.specialType != 5 && it.id != liked?.id && qqOwner > 0L && it.creatorId != qqOwner
        }
        else -> model.cloudPlaylists.filter {
            it.specialType != 5 && it.id != liked?.id && model.account != null && it.creatorId != model.account?.userId
        }
    }
    val albums = when {
        isKugou -> {
            val local = model.localFavoriteAlbums.filter { it.provider == "kugou" }
            (model.kugouSubscribedAlbums + local).distinctBy { it.remoteId.ifBlank { it.id.toString() } }
        }
        isQq -> model.qqSubscribedAlbums
        else -> model.subscribedAlbums
    }
    val loading = when {
        isKugou -> model.kugouLoading
        isQq -> model.qqLoading
        else -> model.cloudPlaylistsLoading || model.subscribedAlbumsLoading
    }
    val failed = when {
        isKugou -> model.kugouFailed
        isQq -> model.qqFailed
        else -> model.cloudPlaylistsFailed || model.subscribedAlbumsFailed
    }
    val message = when {
        isKugou -> model.kugouMessage
        isQq -> model.qqMessage
        else -> ""
    }
    val onRefresh: () -> Unit = {
        when {
            isKugou -> {
                model.refreshKugou(force = true)
                model.refreshKugouLiked(force = true)
            }
            isQq -> model.refreshQq()
            else -> {
                model.refreshCloud()
                model.refreshCloudHubExtras(force = true)
            }
        }
    }

    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val cardRadius = settings.homeSidebar.cornerRadiusDp.dp.coerceIn(18.dp, 30.dp)
    val gridRadius = (cardRadius - 3.dp).coerceAtLeast(15.dp)
    val cardShape = RoundedCornerShape(cardRadius)
    val gridShape = RoundedCornerShape(gridRadius)
    val container = MiuixTheme.colorScheme.surfaceContainer.copy(alpha = if (dark) 0.58f else 0.76f)
    val borderColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.16f)
    val showBorder = settings.homeSidebar.showBorder
    val heroFill = container.copy(alpha = if (dark) 0.50f else 0.62f)
    val heroBrush = Brush.linearGradient(
        listOf(
            heroFill,
            Color.White.copy(alpha = if (dark) 0.07f else 0.13f),
            heroFill,
        ),
    )

    // 酷狗仍保留新建/导入/长按管理；其余平台只保留歌单切换。
    var createOpen by rememberSaveable { mutableStateOf(false) }
    var importOpen by rememberSaveable { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<CloudPlaylist?>(null) }
    var menuTarget by remember { mutableStateOf<CloudPlaylist?>(null) }
    var deleteTarget by remember { mutableStateOf<CloudPlaylist?>(null) }
    var createName by rememberSaveable { mutableStateOf("") }
    var importUrl by rememberSaveable { mutableStateOf("") }

    fun playlistEntry(playlist: CloudPlaylist): FavoriteGridEntry = FavoriteGridEntry(
        key = "playlist:${playlist.id}:${playlist.name}",
        title = playlist.name,
        subtitle = if (playlist.count > 0) "${playlist.count} ${tr("songs", "首")}" else tr("songs", "首"),
        artwork = playlist.artwork,
        onClick = {
            val before = model.activeCollectionId
            model.openCloudPlaylist(playlist)
            val opened = model.activeCollectionId
            if (opened != before) openPage("collection:$opened")
        },
        onLongClick = if (isKugou) ({ menuTarget = playlist }) else null,
        seamless = true,
    )

    var tab by rememberSaveable(source) { mutableIntStateOf(0) }
    val tabBlur = remember { Animatable(0f) }
    var tabReady by remember(source) { mutableStateOf(false) }
    LaunchedEffect(tab, source) {
        if (!tabReady) {
            tabReady = true
        } else {
            tabBlur.snapTo(7f)
            tabBlur.animateTo(0f, tween(260, easing = FastOutSlowInEasing))
        }
    }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = pageMargin),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 第一张：放大的「我喜欢的音乐」，网易云的大封面样式。
        val hubContext = LocalContext.current
        val likedSource = rememberSeamlessCardSource(
            cornerRadius = cardRadius,
            containerColor = heroFill,
            // 按下就预取封面主色，展开落地时直接命中缓存。
            onPress = { prefetchHomeBannerTheme(hubContext, liked?.artwork.orEmpty()) },
            )
        Box(
            Modifier
                .fillMaxWidth()
                .then(likedSource?.modifier ?: Modifier)
                .heroHighlightSurface(cardShape, cardRadius, heroBrush)
                .clickable {
                    likedSource.runClick {
                        when {
                            !loggedIn -> login()
                            liked != null -> model.openCloudPlaylist(liked)
                            else -> onRefresh()
                        }
                    }
                }
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Artwork(
                    liked?.artwork.orEmpty(),
                    Modifier.size(112.dp).shadow(9.dp, RoundedCornerShape(22.dp), clip = false),
                    cornerRadius = 22.dp,
                    requestSize = 384,
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        tr("liked_songs", "我喜欢的音乐"),
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        when {
                            !loggedIn -> tr("login_to_sync_favorites", "登录后同步收藏")
                            liked != null && liked.count > 0 -> "${liked.count} ${tr("song_count", "首歌曲")}"
                            loading -> tr("syncing", "正在同步…")
                            else -> tr("no_songs_yet", "暂无歌曲")
                        },
                        fontSize = 12.5.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(26.dp).clip(CircleShape)
                                .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                MiuixIcons.Symbol.Play.toImageVector(),
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.onSurfaceVariantSummary),
                            )
                        }
                        Text(
                            if (loggedIn) tr("open_playlist", "打开歌单") else tr("login", "登录"),
                            fontSize = 11.5.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                if (isKugou) {
                    Image(
                        MiuixIcons.Symbol.ChevronForward.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.onSurfaceVariantSummary),
                    )
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                tr("my_playlists", "我的歌单"),
                modifier = Modifier.weight(1f),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (!isQq) {
                LibraryChip(tr("new_playlist", "新建"), navigationStyle) {
                    if (!loggedIn) login() else { createName = ""; createOpen = true }
                }
            }
            if (isKugou) {
                LibraryChip(tr("import_playlist", "导入"), navigationStyle) {
                    if (!loggedIn) login() else { importUrl = ""; importOpen = true }
                }
            }
        }

        FavoriteFilterSlider(tab, navigationStyle) { tab = it }

        when {
            !loggedIn -> FavoriteStateCard(loginPrompt, cardShape, container, showBorder, borderColor, navigationStyle, onClick = login)
            failed -> FavoriteStateCard(
                message.ifBlank { tr("load_failed", "加载失败，点此重试") },
                cardShape, container, showBorder, borderColor, navigationStyle, onClick = onRefresh,
            )
            loading && createdPlaylists.isEmpty() && collectedPlaylists.isEmpty() && albums.isEmpty() ->
                FavoriteStateCard(tr("loading", "加载中…"), cardShape, container, showBorder, borderColor, navigationStyle, onClick = {})
            else -> {
                val entries = when (tab) {
                    0 -> createdPlaylists.map(::playlistEntry)
                    1 -> collectedPlaylists.map(::playlistEntry)
                    else -> albums.map { album ->
                        FavoriteGridEntry(
                            key = "album:${album.id}:${album.title}",
                            title = album.title,
                            subtitle = album.artist,
                            artwork = album.artwork,
                            onClick = { model.openCatalogAlbum(album) },
                            seamless = true,
                        )
                    }
                }
                AnimatedContent(
                    targetState = tab,
                    transitionSpec = {
                        (fadeIn(tween(220)) + scaleIn(tween(220), initialScale = .985f)) togetherWith
                            (fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 1.01f))
                    },
                    label = "favoriteTabContent",
                ) { _ ->
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.blur(tabBlur.value.dp)) {
                            if (entries.isEmpty()) {
                                FavoriteStateCard(
                                    when (tab) {
                                        0 -> tr("no_created_playlists", "暂无自建歌单")
                                        1 -> tr("no_collected_playlists", "暂无收藏歌单")
                                        else -> tr("no_saved_albums", "暂无收藏的专辑")
                                    },
                                    cardShape, container, showBorder, borderColor, navigationStyle, onClick = {},
                                )
                            } else {
                                FavoriteGrid(entries, gridShape, gridRadius, container, showBorder, borderColor, navigationStyle, scrolling)
                            }
                        }
                        if (tab < 2 && ((!isKugou && !isQq && model.cloudPlaylistsHasMore) || (isQq && false))) {
                            // NetEase keeps its paging footer; QQ/Kugou return a full list.
                        }
                        if (!isKugou && !isQq && tab < 2 && model.cloudPlaylistsHasMore) {
                            CloudPagingFooter(model.cloudPlaylistsLoading, model.cloudPlaylistsFailed, model::loadMoreCloudPlaylists)
                        }
                        if (!isKugou && !isQq && tab == 2 && model.subscribedAlbumsHasMore) {
                            CloudPagingFooter(model.subscribedAlbumsLoading, model.subscribedAlbumsFailed) {
                                model.loadMoreSubscribedAlbums()
                            }
                        }
                    }
                }
            }
        }
    }

    val menu = menuTarget
    val menuIsOwn = menu?.let { model.isKugouOwned(it) } ?: true
    WindowDialog(menu != null, title = menu?.name, onDismissRequest = { menuTarget = null }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (menuIsOwn) {
                GlassDialogButton({ menu?.let { renameTarget = it }; menuTarget = null }, Modifier.fillMaxWidth()) {
                    Text(tr("rename_playlist", "重命名歌单"))
                }
            }
            GlassDialogButton({ menu?.let { deleteTarget = it }; menuTarget = null }, Modifier.fillMaxWidth()) {
                Text(if (menuIsOwn) tr("delete_playlist", "删除歌单") else tr("uncollect_playlist", "取消收藏"))
            }
        }
    }
    WindowDialog(createOpen, title = tr("new_playlist", "新建歌单"), onDismissRequest = { createOpen = false }) {
        AuraTextField(createName, { createName = it.take(40) }, Modifier.fillMaxWidth(), label = tr("playlist_name", "歌单名称"), singleLine = true)
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ createOpen = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                val done: (Boolean) -> Unit = { ok -> if (ok) createOpen = false }
                when {
                    isKugou -> model.kugouCreatePlaylist(createName, done)
                    isQq -> done(false)
                    else -> model.createCloudPlaylist(createName, done)
                }
            }, Modifier.weight(1f), enabled = createName.isNotBlank() && !model.kugouPlaylistBusy) { Text(tr("create", "创建")) }
        }
    }
    WindowDialog(importOpen, title = tr("import_playlist", "导入歌单"), onDismissRequest = { if (!model.kugouImportBusy) importOpen = false }) {
        AuraTextField(importUrl, { importUrl = it.take(500) }, Modifier.fillMaxWidth(), label = tr("playlist_link", "歌单链接（QQ / 网易云 / 酷狗）"), singleLine = false)
        if (model.kugouImportBusy || model.kugouMessage.isNotBlank()) {
            Text(
                if (model.kugouImportBusy) tr("kugou_import_processing", "正在导入歌单…") else model.kugouMessage,
                modifier = Modifier.padding(top = 8.dp),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ if (!model.kugouImportBusy) importOpen = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                model.importKugouPlaylist(importUrl) { ok -> if (ok) importOpen = false }
            }, Modifier.weight(1f), enabled = importUrl.isNotBlank() && !model.kugouImportBusy) {
                Text(if (model.kugouImportBusy) tr("importing", "导入中…") else tr("import_apply", "导入"))
            }
        }
    }
    val renaming = renameTarget
    WindowDialog(renaming != null, title = tr("rename_playlist", "重命名歌单"), onDismissRequest = { renameTarget = null }) {
        var name by remember(renaming?.id) { mutableStateOf(renaming?.name.orEmpty()) }
        AuraTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = tr("playlist_name", "歌单名称"), singleLine = true)
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ renameTarget = null }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                renaming?.let { target ->
                    model.kugouRenamePlaylist(model.kugouManageListId(target), name) { ok -> if (ok) renameTarget = null }
                }
            }, Modifier.weight(1f), enabled = name.isNotBlank() && !model.kugouPlaylistBusy) { Text(tr("save", "保存")) }
        }
    }
    val deleting = deleteTarget
    val deletingIsOwn = deleting?.let { model.isKugouOwned(it) } ?: true
    WindowDialog(
        deleting != null,
        title = if (deletingIsOwn) tr("delete_playlist_confirm", "删除这个歌单？") else tr("uncollect_playlist_confirm", "取消收藏这个歌单？"),
        summary = deleting?.name,
        onDismissRequest = { deleteTarget = null },
    ) {
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ deleteTarget = null }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                deleting?.let { target ->
                    model.kugouDeletePlaylist(model.kugouManageListId(target), collected = !deletingIsOwn) { ok ->
                        if (ok) deleteTarget = null
                    }
                }
            }, Modifier.weight(1f), enabled = !model.kugouPlaylistBusy) { Text(tr("delete", "删除")) }
        }
    }
}

/**
 * 「我喜欢的音乐」专用材质：磨砂底 + 顶部高光边缘 + 内侧白色/主题色晕光。
 * 只做静态绘制，不采样页面背景，避免之前 Backdrop 玻璃导致的闪退。
 */
internal fun Modifier.heroHighlightSurface(
    shape: RoundedCornerShape,
    radius: androidx.compose.ui.unit.Dp,
    base: Brush,
): Modifier = this
    .clip(shape)
    .drawBehind {
        val corner = CornerRadius(radius.toPx())
        drawRoundRect(brush = base, cornerRadius = corner)
        drawRoundRect(
            brush = Brush.verticalGradient(
                0f to Color.White.copy(alpha = 0.11f),
                0.48f to Color.Transparent,
                1f to Color.Black.copy(alpha = 0.05f),
            ),
            cornerRadius = corner,
        )
        drawRoundRect(
            brush = Brush.radialGradient(
                colors = listOf(Color.White.copy(alpha = 0.26f), Color.Transparent),
                center = Offset(size.width * 0.24f, 0f),
                radius = size.maxDimension * 0.72f,
            ),
            cornerRadius = corner,
        )
        drawRoundRect(
            brush = Brush.radialGradient(
                colors = listOf(Color.White.copy(alpha = 0.10f), Color.Transparent),
                center = Offset(size.width * 0.92f, size.height * 1.05f),
                radius = size.maxDimension * 0.58f,
            ),
            cornerRadius = corner,
        )
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.72f),
                    Color.White.copy(alpha = 0.18f),
                    Color.White.copy(alpha = 0.08f),
                ),
                start = Offset.Zero,
                end = Offset(size.width, size.height),
            ),
            cornerRadius = corner,
            style = Stroke(width = 1.dp.toPx()),
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.10f),
            topLeft = Offset(1.dp.toPx(), 1.dp.toPx()),
            size = Size(size.width - 2.dp.toPx(), size.height - 2.dp.toPx()),
            cornerRadius = CornerRadius((radius - 1.dp).toPx()),
            style = Stroke(width = 0.6.dp.toPx()),
        )
    }

@Composable
private fun FavoriteFilterSlider(
    selected: Int,
    navigationStyle: String,
    onSelect: (Int) -> Unit,
) {
    val labels = listOf(
        tr("created_playlists", "自建歌单"),
        tr("collected_playlists", "收藏歌单"),
        tr("saved_albums", "收藏专辑"),
    )
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val shape = RoundedCornerShape(22.dp)
    val fill = scheme.surfaceContainer.copy(alpha = if (dark) 0.58f else 0.76f)
    Box(
        Modifier.fillMaxWidth().height(50.dp)
            .clip(shape)
            .background(fill)
            .border(0.8.dp, scheme.outline.copy(alpha = 0.10f), shape),
    ) {
        val progress by animateFloatAsState(
            targetValue = selected.coerceIn(0, labels.lastIndex).toFloat(),
            animationSpec = tween(260, easing = FastOutSlowInEasing),
            label = "favoriteFilterSlider",
        )
        Canvas(Modifier.fillMaxSize().padding(4.dp)) {
            val segment = size.width / labels.size
            val activeColor = scheme.primaryContainer
            drawRoundRect(
                brush = Brush.verticalGradient(
                    listOf(
                        activeColor.copy(alpha = if (dark) .72f else .88f),
                        activeColor.copy(alpha = if (dark) .56f else .70f),
                    ),
                ),
                topLeft = Offset(segment * progress, 0f),
                size = Size(segment, size.height),
                cornerRadius = CornerRadius(18.dp.toPx()),
            )
        }
            Row(Modifier.fillMaxSize()) {
                labels.forEachIndexed { index, label ->
                    val active = index == selected
                    Box(
                        Modifier.weight(1f).fillMaxHeight().clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(index) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            fontSize = 12.5.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) scheme.onPrimaryContainer else scheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
    }
}

@Composable
private fun FavoriteStateCard(
    text: String,
    shape: Shape,
    container: Color,
    showBorder: Boolean,
    borderColor: Color,
    navigationStyle: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().clip(shape)
            .background(container)
            .then(if (showBorder) Modifier.border(0.8.dp, borderColor, shape) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 22.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            modifier = Modifier.fillMaxWidth(),
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FavoriteGrid(
    entries: List<FavoriteGridEntry>,
    shape: Shape,
    cornerRadius: androidx.compose.ui.unit.Dp,
    container: Color,
    showBorder: Boolean,
    borderColor: Color,
    navigationStyle: String,
    scrolling: () -> Boolean = { false },
) {
    val opaqueSurface = lerp(
        MiuixTheme.colorScheme.surface,
        MiuixTheme.colorScheme.surfaceContainer,
        container.alpha.coerceIn(0f, 1f),
    )
    val columns = if (LocalAuraLayout.current.tablet) 3 else 2
    // Grid cards are many and recycled while scrolling; the static material
    // keeps the same sheen without a per-tile backdrop shader.
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        entries.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { entry ->
                    val tileModifier = Modifier.weight(1f)
                    key(entry.key) {
                        FavoriteGridTile(
                            entry = entry,
                            shape = shape,
                            cornerRadius = cornerRadius,
                            surfaceColor = opaqueSurface,
                            container = container,
                            showBorder = showBorder,
                            borderColor = borderColor,
                            modifier = tileModifier,
                            scrolling = scrolling,
                        )
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FavoriteGridTile(
    entry: FavoriteGridEntry,
    shape: Shape,
    cornerRadius: androidx.compose.ui.unit.Dp,
    surfaceColor: Color,
    container: Color,
    showBorder: Boolean,
    borderColor: Color,
    modifier: Modifier = Modifier,
    scrolling: () -> Boolean = { false },
) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val cardContext = LocalContext.current
    val source = rememberSeamlessCardSource(
        cornerRadius = cornerRadius,
        containerColor = surfaceColor,
        enabled = entry.seamless,
        // 按下就预取封面主色，展开落地时直接命中缓存。
        onPress = { prefetchHomeBannerTheme(cardContext, entry.artwork) },
    )
    Column(
        modifier = modifier
            .then(source?.modifier ?: Modifier)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        container.copy(alpha = if (dark) .56f else .76f),
                        container.copy(alpha = if (dark) .48f else .66f),
                    ),
                ),
            )
            .then(if (showBorder) Modifier.border(0.8.dp, borderColor, shape) else Modifier)
            .combinedClickable(
                onClick = {
                    if (source != null) {
                        source.arm()
                        // The playlist route is opened synchronously inside onClick now, so the
                        // pending card source is consumed on this exact event frame. Clearing in
                        // finally avoids a timeout timer racing with a later tap.
                        try { entry.onClick() } finally { source.clearIfPending() }
                    } else {
                        entry.onClick()
                    }
                },
                onLongClick = { entry.onLongClick?.invoke() },
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Artwork(
            entry.artwork,
            Modifier.fillMaxWidth().aspectRatio(1f),
            cornerRadius = 16.dp,
            requestSize = 384,
        )
        Text(
            entry.title,
            modifier = Modifier.fillMaxWidth(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Text(
            entry.subtitle,
            modifier = Modifier.fillMaxWidth(),
            fontSize = 11.5.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

private data class CloudQuickCardData(
    val key: String,
    val title: String,
    val count: Int? = null,
    val artwork: String = "",
    val fallbackIcon: ImageVector,
    val playable: Boolean = false,
    val onClick: () -> Unit,
    val onPlay: (() -> Unit)? = null,
)

@Composable
private fun CloudAccountHeaderCard(
    avatar: String,
    name: String,
    idLabel: String,
    vipInfo: CloudVipInfo,
    showVipLevel: Boolean,
    modifier: Modifier = Modifier,
    expired: Boolean = false,
    onClick: () -> Unit,
) {
    SeamlessCard(modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.5.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (avatar.isNotBlank()) {
                Artwork(avatar, Modifier.padding(end = 14.dp).size(48.dp), circular = true)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = name,
                    style = MiuixTheme.textStyles.headline2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val shouldShowVip = showVipLevel && vipInfo.label.isNotBlank()
                if (shouldShowVip) {
                    CloudVipBadgeBox(vipInfo)
                } else if (idLabel.isNotBlank()) {
                    Text(
                        text = idLabel,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (expired) {
                    Text(
                        text = tr("session_expired_relogin", "登录已失效，点此重新登录"),
                        style = MiuixTheme.textStyles.body2,
                        color = Color(0xFFE53935),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Image(
                imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                contentDescription = null,
                modifier = Modifier.padding(start = 8.dp).size(18.dp),
                colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.onSurfaceVariantSummary),
            )
        }
    }
}

@Composable
internal fun CloudVipBadgeBox(vipInfo: CloudVipInfo, modifier: Modifier = Modifier) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val (accent, container) = when (vipInfo.tier) {
        "svip" -> if (dark) Color(0xFFFFD580) to Color(0xFF3E2E14) else Color(0xFF9A6300) to Color(0xFFFFF2D6)
        "vip" -> if (dark) Color(0xFFFF9E9E) to Color(0xFF3D1E20) else Color(0xFFB3261E) to Color(0xFFFFE5E4)
        "qq_svip" -> if (dark) Color(0xFFFFD580) to Color(0xFF3B2E12) else Color(0xFF8F6200) to Color(0xFFFFF3D1)
        "qq_green" -> if (dark) Color(0xFF7BE3A1) to Color(0xFF153823) else Color(0xFF137333) to Color(0xFFE0F7E9)
        else -> MiuixTheme.colorScheme.primary to MiuixTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    }
    val text = if (vipInfo.level > 0) "${vipInfo.label} · Lv.${vipInfo.level}" else vipInfo.label
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(container)
            .border(0.75.dp, accent.copy(alpha = 0.45f), shape)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun CloudQuickAccessRow(
    cards: List<CloudQuickCardData>,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(cards, key = { it.key }) { card ->
            CloudQuickAccessCard(card)
        }
    }
}

@Composable
private fun CloudQuickAccessCard(data: CloudQuickCardData) {
    val scheme = MiuixTheme.colorScheme
    SeamlessCard(
        modifier = Modifier
            .width(152.dp)
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = data.onClick),
        cornerRadius = 22.dp,
        insideMargin = PaddingValues(14.dp),
    ) {
        Column {
            StackedCoverThumb(
                artwork = data.artwork,
                fallbackIcon = data.fallbackIcon,
            )
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = data.title,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (data.count != null) {
                        Text(
                            text = data.count.toString(),
                            fontSize = 13.5.sp,
                            color = scheme.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                    }
                }
                val playInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurface.copy(alpha = 0.07f))
                        .pressBloom(playInteraction, CircleShape, glowColor = scheme.onSurface, glowAlpha = 0.16f)
                        .clickable(interactionSource = playInteraction, indication = null, onClick = data.onPlay ?: data.onClick),
                    contentAlignment = Alignment.Center,
                ) {
                    if (data.playable) {
                        Image(
                            painter = painterResource(R.drawable.ic_player_play),
                            contentDescription = tr("play", "播放"),
                            modifier = Modifier.size(13.dp),
                            colorFilter = ColorFilter.tint(scheme.onSurface.copy(alpha = 0.85f)),
                        )
                    } else {
                        Image(
                            imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            colorFilter = ColorFilter.tint(scheme.onSurface.copy(alpha = 0.72f)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StackedCoverThumb(
    artwork: String,
    fallbackIcon: ImageVector,
) {
    val scheme = MiuixTheme.colorScheme
    Box(
        modifier = Modifier.width(94.dp).height(76.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset(x = 18.dp)
                .size(width = 74.dp, height = 52.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(scheme.onSurface.copy(alpha = 0.055f)),
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset(x = 9.dp)
                .size(width = 74.dp, height = 64.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(scheme.onSurface.copy(alpha = 0.095f)),
        )
        if (artwork.isNotBlank()) {
            Artwork(
                uri = artwork,
                modifier = Modifier.size(76.dp),
                cornerRadius = 15.dp,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(scheme.primaryContainer.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    imageVector = fallbackIcon,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    colorFilter = ColorFilter.tint(scheme.primary),
                )
            }
        }
    }
}

@Composable
private fun rememberCloudNeutralPillColors(dynamicColorEnabled: Boolean): GlassTabColors {
    val base = GlassTabRowDefaults.neutralColors()
    if (!dynamicColorEnabled) return base
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val selectedContainer = lerp(scheme.primaryContainer, scheme.primary, if (dark) 0.34f else 0.18f)
    val selectedContent = if (dark) scheme.onPrimaryContainer else scheme.primary
    val restingContainer = lerp(base.restingContainerColor, scheme.primaryContainer, if (dark) 0.24f else 0.28f)
    val container = lerp(base.containerColor, scheme.primaryContainer, if (dark) 0.20f else 0.24f)
    val content = lerp(base.contentColor, scheme.onSurface, 0.22f)
    val pressed = scheme.primary.copy(alpha = if (dark) 0.18f else 0.12f)
    return base.copy(
        selectedContainerColor = selectedContainer,
        selectedContentColor = selectedContent,
        restingContainerColor = restingContainer,
        containerColor = container,
        contentColor = content,
        pressedOverlayColor = pressed,
    )
}

@Composable
private fun CloudLibraryTabsCard(
    loggedIn: Boolean,
    loginPrompt: String,
    onLogin: () -> Unit,
    dynamicColorEnabled: Boolean,
    createdPlaylists: List<CloudPlaylist>,
    collectedPlaylists: List<CloudPlaylist>,
    savedAlbums: List<CatalogAlbum>,
    playlistsLoading: Boolean,
    playlistsFailed: Boolean,
    playlistsHasMore: Boolean,
    onLoadMorePlaylists: () -> Unit,
    albumsLoading: Boolean,
    albumsFailed: Boolean,
    albumsHasMore: Boolean,
    onLoadMoreAlbums: () -> Unit,
    onOpenPlaylist: (CloudPlaylist) -> Unit,
    onOpenAlbum: (CatalogAlbum) -> Unit,
    modifier: Modifier = Modifier,
    emptyPlaylistMessage: String = tr("no_cloud_playlists", "暂无歌单"),
    tabLabels: List<String>? = null,
    pageKinds: List<Int> = listOf(0, 1, 2),
    initialPage: Int = 0,
) {
    val tabs = tabLabels ?: listOf(
        tr("created_playlists", "自建歌单"),
        tr("collected_playlists", "收藏歌单"),
        tr("saved_albums", "收藏专辑"),
    )
    val kinds = pageKinds.takeIf { it.size == tabs.size } ?: List(tabs.size) { it }
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, tabs.lastIndex),
        pageCount = { tabs.size },
    )
    val scope = rememberCoroutineScope()

    SeamlessCard(modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
        Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)) {
            val pillColors = rememberCloudNeutralPillColors(dynamicColorEnabled)
            GlassScrollableTabRow(
                tabs = tabs,
                selectedIndex = pagerState.currentPage,
                onSelect = { index -> scope.launch { pagerState.animateScrollToPage(index) } },
                backdrop = null,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
                height = GlassTabRowDefaults.NeutralHeight,
                colors = pillColors,
            )
            Spacer(Modifier.height(6.dp))
            HorizontalPager(
                state = pagerState,
                verticalAlignment = Alignment.Top,
                modifier = Modifier.fillMaxWidth(),
            ) { page ->
                Column(Modifier.fillMaxWidth()) {
                    if (!loggedIn) {
                        Preference(loginPrompt, onClick = onLogin)
                    } else {
                        when (kinds[page]) {
                            0 -> {
                                createdPlaylists.forEach { playlist ->
                                    ArrowPreference(
                                        title = playlist.name,
                                        summary = "${playlist.count} ${tr("song_count", "首歌曲")}",
                                        onClick = { onOpenPlaylist(playlist) },
                                        startAction = {
                                            Artwork(
                                                playlist.artwork,
                                                Modifier.padding(end = 12.dp).size(48.dp),
                                                cornerRadius = ListArtworkCornerRadius,
                                            )
                                        },
                                    )
                                }
                                if (createdPlaylists.isEmpty() && !playlistsLoading) {
                                    Text(
                                        emptyPlaylistMessage,
                                        Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                if (playlistsHasMore || playlistsLoading || playlistsFailed) {
                                    CloudPagingFooter(playlistsLoading, playlistsFailed, onLoadMorePlaylists)
                                }
                            }
                            1 -> {
                                collectedPlaylists.forEach { playlist ->
                                    ArrowPreference(
                                        title = playlist.name,
                                        summary = "${playlist.count} ${tr("song_count", "首歌曲")}",
                                        onClick = { onOpenPlaylist(playlist) },
                                        startAction = {
                                            Artwork(
                                                playlist.artwork,
                                                Modifier.padding(end = 12.dp).size(48.dp),
                                                cornerRadius = ListArtworkCornerRadius,
                                            )
                                        },
                                    )
                                }
                                if (collectedPlaylists.isEmpty() && !playlistsLoading) {
                                    Text(
                                        tr("no_collected_playlists", "暂无收藏歌单"),
                                        Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                if (playlistsHasMore || playlistsLoading || playlistsFailed) {
                                    CloudPagingFooter(playlistsLoading, playlistsFailed, onLoadMorePlaylists)
                                }
                            }
                            else -> {
                                savedAlbums.forEach { album ->
                                    ArrowPreference(
                                        title = album.title,
                                        summary = album.artist,
                                        onClick = { onOpenAlbum(album) },
                                        startAction = {
                                            Artwork(
                                                album.artwork,
                                                Modifier.padding(end = 12.dp).size(48.dp),
                                                cornerRadius = ListArtworkCornerRadius,
                                            )
                                        },
                                    )
                                }
                                if (savedAlbums.isEmpty() && !albumsLoading) {
                                    Text(
                                        tr("no_saved_albums", "暂无收藏的专辑"),
                                        Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                if (albumsHasMore || albumsLoading || albumsFailed) {
                                    CloudPagingFooter(albumsLoading, albumsFailed, onLoadMoreAlbums)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CloudFollowsPage(model: AuraViewModel, padding: PaddingValues) {
    val user = model.account?.takeIf { model.cloudEnabled } ?: return
    val follows = remember(user.userId) { mutableStateListOf<CloudFollow>() }
    var offset by remember(user.userId) { mutableIntStateOf(0) }
    var hasMore by remember(user.userId) { mutableStateOf(true) }
    var loading by remember(user.userId) { mutableStateOf(true) }
    var failed by remember(user.userId) { mutableStateOf(false) }
    var request by remember(user.userId) { mutableIntStateOf(0) }
    LaunchedEffect(user.userId, request) {
        loading = true
        failed = false
        val page = cloudSection { model.app.api.follows(user.userId, offset) }
        if (page == null) failed = true
        else {
            val existing = follows.mapTo(hashSetOf()) { it.userId }
            follows.addAll(page.items.filter { existing.add(it.userId) })
            offset = page.nextOffset
            hasMore = page.hasMore
        }
        loading = false
    }
    val listState = rememberLazyListState()
    var wasEmpty by remember(user.userId) { mutableStateOf(follows.isEmpty()) }
    LaunchedEffect(follows.isEmpty()) {
        if (wasEmpty && follows.isNotEmpty() && listState.firstVisibleItemIndex > 0) {
            listState.scrollToItem(0)
        }
        wasEmpty = follows.isEmpty()
    }
    WheelLazyColumn(pageContentModifier(), state = listState, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(follows, key = { it.userId }) { follow ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(follow.avatar, Modifier.size(46.dp), circular = true)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(follow.nickname, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (follow.signature.isNotBlank()) Text(
                        follow.signature,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (loading || failed || hasMore) item(if (follows.isEmpty()) "initial_more" else "more") {
            CloudPagingFooter(loading, failed) { if (!loading) request++ }
        } else if (follows.isEmpty()) item("empty") {
            Text(tr("no_follows", "暂无关注"), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

/** QQ Music section of the Cloud tab: account/service entry, quick cards, Neutral Pills library card, then recommendations. */
private fun androidx.compose.foundation.lazy.LazyListScope.qqSection(
    model: AuraViewModel,
    showVipLevel: Boolean,
    dynamicColorEnabled: Boolean,
    pageMargin: androidx.compose.ui.unit.Dp,
    loginQq: () -> Unit,
    openQqPurchased: () -> Unit,
    openCharts: () -> Unit,
) {
    val qqUser = model.qqAccount
    val hasUser = qqUser != null || model.app.qqUin.isNotBlank() || model.app.qqCookie.isNotBlank()
    val likedQqPlaylist = model.qqPlaylists.firstOrNull { it.specialType == 5 }
    val qqOwnerId = qqUser?.userId ?: model.app.qq.userUin().toLongOrNull() ?: 0L
    val createdQqPlaylists = model.qqPlaylists.filter {
        it.id != likedQqPlaylist?.id && (qqOwnerId <= 0L || it.creatorId == qqOwnerId)
    }
    val collectedQqPlaylists = model.qqPlaylists.filter {
        it.id != likedQqPlaylist?.id && qqOwnerId > 0L && it.creatorId != qqOwnerId
    }

    item("qq_account") {
        CloudAccountHeaderCard(
            avatar = qqAccountAvatar(qqUser),
            name = qqUser?.nickname ?: tr("qq_music", "QQ音乐"),
            idLabel = qqUser?.takeIf { it.userId > 0L }?.let { "QQ ${it.userId}" }.orEmpty(),
            vipInfo = model.qqVipInfo,
            showVipLevel = showVipLevel,
            modifier = Modifier.padding(horizontal = pageMargin),
            expired = model.qqSessionExpired,
            onClick = loginQq,
        )
    }
    item("qq_quick_cards") {
        val qqCards = listOf(
            CloudQuickCardData(
                key = "qq_liked",
                title = tr("liked_short", "喜欢"),
                count = likedQqPlaylist?.count?.takeIf { it > 0 },
                artwork = likedQqPlaylist?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Music1.toImageVector(),
                playable = true,
                onClick = {
                    when {
                        !hasUser -> loginQq()
                        likedQqPlaylist != null -> model.openCloudPlaylist(likedQqPlaylist)
                        else -> model.refreshQq()
                    }
                },
                onPlay = {
                    when {
                        !hasUser -> loginQq()
                        likedQqPlaylist != null -> model.playCloudPlaylist(likedQqPlaylist)
                        else -> model.refreshQq()
                    }
                },
            ),
            CloudQuickCardData(
                key = "qq_charts",
                title = tr("charts", "排行榜"),
                count = null,
                artwork = model.qqCharts.firstOrNull()?.charts?.firstOrNull()?.playlist?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Notes.toImageVector(),
                playable = false,
                onClick = openCharts,
            ),
            CloudQuickCardData(
                key = "qq_purchased",
                title = tr("purchased_music", "已购"),
                count = (model.qqPurchasedAlbums.size + model.qqPurchasedSongs.size).takeIf { it > 0 },
                artwork = model.qqPurchasedAlbums.firstOrNull()?.artwork?.takeIf { it.isNotBlank() }
                    ?: model.qqPurchasedSongs.firstOrNull()?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Album1.toImageVector(),
                playable = true,
                onClick = { if (!hasUser) loginQq() else openQqPurchased() },
                onPlay = {
                    when {
                        !hasUser -> loginQq()
                        model.qqPurchasedSongs.isNotEmpty() -> model.play(model.qqPurchasedSongs, 0)
                        model.qqPurchasedAlbums.isNotEmpty() -> model.openCatalogAlbum(model.qqPurchasedAlbums.first().toCatalogAlbum())
                        else -> openQqPurchased()
                    }
                },
            ),
        )
        CloudQuickAccessRow(qqCards, PaddingValues(horizontal = pageMargin))
    }
    item("qq_library_card") {
        CloudLibraryTabsCard(
            loggedIn = hasUser,
            loginPrompt = tr("qq_login_required", "请先登录 QQ音乐"),
            onLogin = loginQq,
            dynamicColorEnabled = dynamicColorEnabled,
            createdPlaylists = createdQqPlaylists,
            collectedPlaylists = collectedQqPlaylists,
            savedAlbums = model.qqSubscribedAlbums,
            playlistsLoading = model.qqLoading,
            playlistsFailed = model.qqFailed,
            playlistsHasMore = false,
            onLoadMorePlaylists = model::refreshQq,
            albumsLoading = model.qqLoading,
            albumsFailed = false,
            albumsHasMore = false,
            onLoadMoreAlbums = model::refreshQq,
            onOpenPlaylist = model::openCloudPlaylist,
            onOpenAlbum = model::openCatalogAlbum,
            modifier = Modifier.padding(horizontal = pageMargin),
            emptyPlaylistMessage = if (model.qqFailed) model.qqMessage else tr("no_qq_playlists", "暂无 QQ音乐 歌单"),
        )
    }
    if (model.qqRecommended.isNotEmpty()) item("qq_recommended") {
        Box(Modifier.padding(horizontal = pageMargin)) {
            Group(tr("recommended_playlists", "推荐歌单")) {
                model.qqRecommended.take(12).forEach { playlist ->
                    ArrowPreference(
                        title = playlist.name,
                        summary = if (playlist.count > 0) "${playlist.count} ${tr("song_count", "首歌曲")}" else null,
                        onClick = { model.openCloudPlaylist(playlist) },
                        startAction = {
                            Artwork(
                                playlist.artwork,
                                Modifier.padding(end = 12.dp).size(48.dp),
                                cornerRadius = ListArtworkCornerRadius,
                            )
                        },
                    )
                }
            }
        }
    }
}

/** 酷狗概念版区块：账号卡、快捷入口、歌单库、推荐歌单，与 QQ 音乐区块结构一致。 */
private fun androidx.compose.foundation.lazy.LazyListScope.kugouSection(
    model: AuraViewModel,
    showVipLevel: Boolean,
    dynamicColorEnabled: Boolean,
    pageMargin: androidx.compose.ui.unit.Dp,
    loginKugou: () -> Unit,
    openKugouPurchased: () -> Unit,
    openCharts: () -> Unit,
) {
    val kugouUser = model.kugouAccount
    val hasUser = model.kugouLoggedIn

    item("kugou_account") {
        CloudAccountHeaderCard(
            avatar = kugouUser?.avatar.orEmpty(),
            name = kugouUser?.nickname?.takeIf { it.isNotBlank() }
                ?: model.kugouNickname.takeIf { it.isNotBlank() }
                ?: tr("kugou_music", "酷狗概念版"),
            idLabel = kugouUser?.takeIf { it.userId > 0L }?.let { "KG ${it.userId}" }.orEmpty(),
            vipInfo = model.kugouVipInfo,
            showVipLevel = showVipLevel,
            modifier = Modifier.padding(horizontal = pageMargin),
            onClick = loginKugou,
        )
    }
    item("kugou_quick_cards") {
        val likedPlaylist = model.kugouPlaylists.firstOrNull { it.specialType == 5 }
        val cards = listOf(
            CloudQuickCardData(
                key = "kugou_liked",
                title = tr("liked_short", "喜欢"),
                count = likedPlaylist?.count?.takeIf { it > 0 },
                artwork = likedPlaylist?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Music1.toImageVector(),
                playable = true,
                onClick = {
                    when {
                        !hasUser -> loginKugou()
                        likedPlaylist != null -> model.openCloudPlaylist(likedPlaylist)
                        else -> model.refreshKugou()
                    }
                },
                onPlay = {
                    when {
                        !hasUser -> loginKugou()
                        likedPlaylist != null -> model.playCloudPlaylist(likedPlaylist)
                        else -> model.refreshKugou()
                    }
                },
            ),
            CloudQuickCardData(
                key = "kugou_daily",
                title = tr("daily_recommend", "每日推荐"),
                count = model.kugouDailySongs.size.takeIf { it > 0 },
                artwork = model.kugouDailySongs.firstOrNull()?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Notes.toImageVector(),
                playable = true,
                onClick = { if (!hasUser) loginKugou() else model.openKugouDaily() },
                onPlay = { if (!hasUser) loginKugou() else model.playKugouDaily() },
            ),
            CloudQuickCardData(
                key = "kugou_new",
                title = tr("new_songs", "新歌速递"),
                count = model.kugouNewSongs.size.takeIf { it > 0 },
                artwork = model.kugouNewSongs.firstOrNull()?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Music1.toImageVector(),
                playable = true,
                onClick = { model.openKugouNew() },
                onPlay = { model.playKugouNew() },
            ),
            CloudQuickCardData(
                key = "kugou_charts",
                title = tr("charts", "排行榜"),
                count = model.kugouCharts.size.takeIf { it > 0 },
                artwork = model.kugouCharts.firstOrNull()?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Notes.toImageVector(),
                playable = false,
                onClick = openCharts,
            ),
            CloudQuickCardData(
                key = "kugou_purchased",
                title = tr("purchased_music", "已购"),
                count = (model.kugouPurchasedAlbums.size + model.kugouPurchasedSongs.size).takeIf { it > 0 },
                artwork = model.kugouPurchasedAlbums.firstOrNull()?.artwork?.takeIf { it.isNotBlank() }
                    ?: model.kugouPurchasedSongs.firstOrNull()?.artwork.orEmpty(),
                fallbackIcon = MiuixIcons.Symbol.Album1.toImageVector(),
                playable = true,
                onClick = { if (!hasUser) loginKugou() else openKugouPurchased() },
                onPlay = {
                    when {
                        !hasUser -> loginKugou()
                        model.kugouPurchasedSongs.isNotEmpty() -> model.play(model.kugouPurchasedSongs, 0)
                        model.kugouPurchasedAlbums.isNotEmpty() ->
                            model.openCatalogAlbum(model.kugouPurchasedAlbums.first().toCatalogAlbum())
                        else -> openKugouPurchased()
                    }
                },
            ),
        )
        CloudQuickAccessRow(cards, PaddingValues(horizontal = pageMargin))
    }
    item("kugou_library_card") {
        // Read the live playlist state inside the lazy item. Capturing these lists in
        // the LazyListScope builder froze them until the whole page was rebuilt, so a
        // newly created/deleted playlist only showed up after re-entering the page.
        val liked = model.kugouPlaylists.firstOrNull { it.specialType == 5 }
        // 自建/收藏按服务端 type=0 判定，不能用 creatorId（收藏歌单的 creatorId 会等于自己）。
        val created = model.kugouPlaylists.filter {
            it.id != liked?.id && model.isKugouOwnPlaylist(it)
        }
        val collected = if (!model.kugouLoggedIn) emptyList() else model.kugouPlaylists.filter {
            it.id != liked?.id && !model.isKugouOwnPlaylist(it)
        }
        CloudLibraryTabsCard(
            loggedIn = hasUser,
            loginPrompt = tr("kugou_login_required", "请先登录酷狗概念版"),
            onLogin = loginKugou,
            dynamicColorEnabled = dynamicColorEnabled,
            createdPlaylists = created,
            collectedPlaylists = collected,
            savedAlbums = model.kugouSubscribedAlbums,
            playlistsLoading = model.kugouLoading,
            playlistsFailed = model.kugouFailed,
            playlistsHasMore = false,
            onLoadMorePlaylists = model::refreshKugou,
            albumsLoading = model.kugouLoading,
            albumsFailed = false,
            albumsHasMore = false,
            onLoadMoreAlbums = model::refreshKugou,
            onOpenPlaylist = model::openCloudPlaylist,
            onOpenAlbum = model::openCatalogAlbum,
            modifier = Modifier.padding(horizontal = pageMargin),
            emptyPlaylistMessage = if (model.kugouFailed) model.kugouMessage else tr("no_kugou_playlists", "暂无酷狗歌单"),
        )
    }
    if (model.kugouRecommended.isNotEmpty()) item("kugou_recommended") {
        Box(Modifier.padding(horizontal = pageMargin)) {
            Group(tr("recommended_playlists", "推荐歌单")) {
                model.kugouRecommended.take(12).forEach { playlist ->
                    ArrowPreference(
                        title = playlist.name,
                        summary = if (playlist.count > 0) "${playlist.count} ${tr("song_count", "首歌曲")}" else null,
                        onClick = { model.openCloudPlaylist(playlist) },
                        startAction = {
                            Artwork(
                                playlist.artwork,
                                Modifier.padding(end = 12.dp).size(48.dp),
                                cornerRadius = ListArtworkCornerRadius,
                            )
                        },
                    )
                }
            }
        }
    }
}

/** 网易云账号对应的「收藏」页：账号卡 + 我喜欢的音乐 + 自建/收藏歌单/专辑。 */
private fun androidx.compose.foundation.lazy.LazyListScope.neteaseFavoritesSection(
    model: AuraViewModel,
    settings: Appearance,
    pageMargin: androidx.compose.ui.unit.Dp,
    login: () -> Unit,
) {
    val user = model.account
    val liked = model.cloudPlaylists.firstOrNull { it.specialType == 5 && user != null && it.creatorId == user.userId }
    val created = if (user == null) emptyList() else model.cloudPlaylists.filter {
        it.creatorId == user.userId && it.id != liked?.id
    }
    val collected = if (user == null) emptyList() else model.cloudPlaylists.filter {
        it.creatorId != user.userId
    }
    item("netease_favorites_account") {
        CloudAccountHeaderCard(
            avatar = user?.avatar.orEmpty(),
            name = user?.nickname ?: tr("netease", "网易云音乐"),
            idLabel = user?.let { "UID ${it.userId}" }.orEmpty(),
            vipInfo = model.cloudVipInfo,
            showVipLevel = settings.cloudShowVipLevel,
            modifier = Modifier.padding(horizontal = pageMargin),
            expired = model.neteaseSessionExpired,
            onClick = login,
        )
    }
    if (user != null && liked != null) item("netease_favorites_liked") {
        Box(Modifier.padding(horizontal = pageMargin)) {
            Group(tr("favorites", "收藏")) {
                ArrowPreference(
                    title = tr("liked_songs", "我喜欢的音乐"),
                    summary = if (liked.count > 0) "${liked.count} ${tr("song_count", "首歌曲")}" else null,
                    onClick = { model.openCloudPlaylist(liked) },
                    startAction = {
                        Artwork(
                            liked.artwork,
                            Modifier.padding(end = 12.dp).size(48.dp),
                            cornerRadius = ListArtworkCornerRadius,
                        )
                    },
                )
            }
        }
    }
    item("netease_favorites_library") {
        CloudLibraryTabsCard(
            loggedIn = user != null,
            loginPrompt = tr("login_required", "请先登录网易云音乐"),
            onLogin = login,
            dynamicColorEnabled = settings.dynamicColorEnabled,
            createdPlaylists = created,
            collectedPlaylists = collected,
            savedAlbums = model.subscribedAlbums,
            playlistsLoading = model.cloudPlaylistsLoading,
            playlistsFailed = model.cloudPlaylistsFailed,
            playlistsHasMore = model.cloudPlaylistsHasMore,
            onLoadMorePlaylists = model::loadMoreCloudPlaylists,
            albumsLoading = model.subscribedAlbumsLoading,
            albumsFailed = model.subscribedAlbumsFailed,
            albumsHasMore = model.subscribedAlbumsHasMore,
            onLoadMoreAlbums = { model.loadMoreSubscribedAlbums() },
            onOpenPlaylist = model::openCloudPlaylist,
            onOpenAlbum = model::openCatalogAlbum,
            modifier = Modifier.padding(horizontal = pageMargin),
        )
    }
}

/** QQ音乐账号对应的「收藏」页，结构与网易云收藏页保持一致。 */
private fun androidx.compose.foundation.lazy.LazyListScope.qqFavoritesSection(
    model: AuraViewModel,
    settings: Appearance,
    pageMargin: androidx.compose.ui.unit.Dp,
    loginQq: () -> Unit,
) {
    val qqUser = model.qqAccount
    val hasUser = qqUser != null || model.app.qqUin.isNotBlank() || model.app.qqCookie.isNotBlank()
    val owner = qqUser?.userId ?: model.app.qq.userUin().toLongOrNull() ?: 0L
    val liked = model.qqPlaylists.firstOrNull { it.specialType == 5 }
    val created = model.qqPlaylists.filter {
        it.id != liked?.id && (owner <= 0L || it.creatorId == owner)
    }
    val collected = model.qqPlaylists.filter {
        it.id != liked?.id && owner > 0L && it.creatorId != owner
    }
    item("qq_favorites_account") {
        CloudAccountHeaderCard(
            avatar = qqAccountAvatar(qqUser),
            name = qqUser?.nickname ?: tr("qq_music", "QQ音乐"),
            idLabel = qqUser?.takeIf { it.userId > 0L }?.let { "QQ ${it.userId}" }.orEmpty(),
            vipInfo = model.qqVipInfo,
            showVipLevel = settings.cloudShowVipLevel,
            modifier = Modifier.padding(horizontal = pageMargin),
            expired = model.qqSessionExpired,
            onClick = loginQq,
        )
    }
    if (hasUser && liked != null) item("qq_favorites_liked") {
        Box(Modifier.padding(horizontal = pageMargin)) {
            Group(tr("favorites", "收藏")) {
                ArrowPreference(
                    title = tr("liked_songs", "我喜欢的音乐"),
                    summary = if (liked.count > 0) "${liked.count} ${tr("song_count", "首歌曲")}" else null,
                    onClick = { model.openCloudPlaylist(liked) },
                    startAction = {
                        Artwork(
                            liked.artwork,
                            Modifier.padding(end = 12.dp).size(48.dp),
                            cornerRadius = ListArtworkCornerRadius,
                        )
                    },
                )
            }
        }
    }
    item("qq_favorites_library") {
        CloudLibraryTabsCard(
            loggedIn = hasUser,
            loginPrompt = tr("qq_login_required", "请先登录 QQ音乐"),
            onLogin = loginQq,
            dynamicColorEnabled = settings.dynamicColorEnabled,
            createdPlaylists = created,
            collectedPlaylists = collected,
            savedAlbums = model.qqSubscribedAlbums,
            playlistsLoading = model.qqLoading,
            playlistsFailed = model.qqFailed,
            playlistsHasMore = false,
            onLoadMorePlaylists = model::refreshQq,
            albumsLoading = model.qqLoading,
            albumsFailed = false,
            albumsHasMore = false,
            onLoadMoreAlbums = model::refreshQq,
            onOpenPlaylist = model::openCloudPlaylist,
            onOpenAlbum = model::openCatalogAlbum,
            modifier = Modifier.padding(horizontal = pageMargin),
            emptyPlaylistMessage = if (model.qqFailed) model.qqMessage else tr("no_qq_playlists", "暂无 QQ音乐 歌单"),
        )
    }
}

/** 仅酷狗模式下的「收藏」页：默认展示收藏歌单，其次收藏专辑。 */
private fun androidx.compose.foundation.lazy.LazyListScope.kugouFavoritesSection(
    model: AuraViewModel,
    dynamicColorEnabled: Boolean,
    pageMargin: androidx.compose.ui.unit.Dp,
    loginKugou: () -> Unit,
) {
    item("kugou_library_grid") {
        KugouLibrarySection(model, pageMargin, loginKugou)
    }
}

@Composable
private fun KugouLibrarySection(
    model: AuraViewModel,
    pageMargin: androidx.compose.ui.unit.Dp,
    loginKugou: () -> Unit,
) {
    // 「我喜欢的歌」永远排在第一位；后面是自建歌单，再接收藏来的歌单。
    val likedPlaylist = model.kugouPlaylists.firstOrNull { it.specialType == 5 }
    // 自建/收藏按服务端 type=0 判定（isKugouOwnPlaylist），不能用 creatorId：
    // /user/playlist 里收藏来的歌单 creatorId 解析结果也等于自己，会全被分进「自建歌单」。
    val ownPlaylists = remember(model.kugouPlaylists) {
        model.kugouPlaylists.filter { it.specialType != 5 && model.isKugouOwnPlaylist(it) }
    }
    val collectedPlaylists = remember(model.kugouPlaylists) {
        if (!model.kugouLoggedIn) emptyList()
        else model.kugouPlaylists.filter { it.specialType != 5 && !model.isKugouOwnPlaylist(it) }
    }
    val playlists = remember(likedPlaylist, ownPlaylists, collectedPlaylists) {
        listOfNotNull(likedPlaylist) + ownPlaylists + collectedPlaylists
    }
    var createOpen by rememberSaveable { mutableStateOf(false) }
    var importOpen by rememberSaveable { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<CloudPlaylist?>(null) }
    var menuTarget by remember { mutableStateOf<CloudPlaylist?>(null) }
    var deleteTarget by remember { mutableStateOf<CloudPlaylist?>(null) }
    var createName by rememberSaveable { mutableStateOf("") }
    var importUrl by rememberSaveable { mutableStateOf("") }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = pageMargin),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                tr("my_playlists", "我的歌单"),
                modifier = Modifier.weight(1f),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            LibraryChip(tr("new_playlist", "新建")) {
                if (!model.kugouLoggedIn) loginKugou() else { createName = ""; createOpen = true }
            }
            LibraryChip(tr("import_playlist", "导入")) {
                if (!model.kugouLoggedIn) loginKugou() else { importUrl = ""; importOpen = true }
            }
        }
        if (!model.kugouLoggedIn) {
            Box(Modifier.padding(horizontal = pageMargin)) {
                SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                    ArrowPreference(
                        title = tr("kugou_login_required", "请先登录酷狗概念版"),
                        summary = tr("kugou_login_for_playlists", "登录后可同步歌单、收藏与签到"),
                        onClick = loginKugou,
                    )
                }
            }
        } else if (playlists.isEmpty() && model.kugouLoading) {
            Box(Modifier.padding(horizontal = pageMargin)) {
                CloudPagingFooter(true, false) { model.refreshKugou() }
            }
        } else if (playlists.isEmpty()) {
            Box(Modifier.padding(horizontal = pageMargin)) {
                SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                    Preference(tr("no_kugou_playlists", "暂无收藏歌单"), tr("new_playlist_hint", "点右上角新建或导入歌单"), onClick = {})
                }
            }
        } else {
            Box(Modifier.padding(horizontal = pageMargin)) {
                PlaylistGrid(playlists, onClick = { model.openCloudPlaylist(it) }, onLongClick = { menuTarget = it })
            }
        }
    }

    val menu = menuTarget
    val menuIsOwn = menu?.let { model.isKugouOwned(it) } ?: true
    WindowDialog(menu != null, title = menu?.name, onDismissRequest = { menuTarget = null }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (menuIsOwn) {
                GlassDialogButton({ menu?.let { renameTarget = it }; menuTarget = null }, Modifier.fillMaxWidth()) {
                    Text(tr("rename_playlist", "重命名歌单"))
                }
            }
            GlassDialogButton({ menu?.let { deleteTarget = it }; menuTarget = null }, Modifier.fillMaxWidth()) {
                Text(if (menuIsOwn) tr("delete_playlist", "删除歌单") else tr("uncollect_playlist", "取消收藏"))
            }
        }
    }
    WindowDialog(createOpen, title = tr("new_playlist", "新建歌单"), onDismissRequest = { createOpen = false }) {
        AuraTextField(createName, { createName = it.take(40) }, Modifier.fillMaxWidth(), label = tr("playlist_name", "歌单名称"), singleLine = true)
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ createOpen = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                model.kugouCreatePlaylist(createName) { ok -> if (ok) createOpen = false }
            }, Modifier.weight(1f), enabled = createName.isNotBlank() && !model.kugouPlaylistBusy) { Text(tr("create", "创建")) }
        }
    }
    WindowDialog(importOpen, title = tr("import_playlist", "导入歌单"), onDismissRequest = { if (!model.kugouImportBusy) importOpen = false }) {
        AuraTextField(importUrl, { importUrl = it.take(500) }, Modifier.fillMaxWidth(), label = tr("playlist_link", "歌单链接（QQ / 网易云 / 酷狗）"), singleLine = false)
        if (model.kugouImportBusy || model.kugouMessage.isNotBlank()) {
            Text(
                if (model.kugouImportBusy) tr("kugou_import_processing", "正在导入歌单…") else model.kugouMessage,
                modifier = Modifier.padding(top = 8.dp),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ if (!model.kugouImportBusy) importOpen = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                model.importKugouPlaylist(importUrl) { ok -> if (ok) importOpen = false }
            }, Modifier.weight(1f), enabled = importUrl.isNotBlank() && !model.kugouImportBusy) {
                Text(if (model.kugouImportBusy) tr("importing", "导入中…") else tr("import_apply", "导入"))
            }
        }
    }
    val renaming = renameTarget
    WindowDialog(renaming != null, title = tr("rename_playlist", "重命名歌单"), onDismissRequest = { renameTarget = null }) {
        var name by remember(renaming?.id) { mutableStateOf(renaming?.name.orEmpty()) }
        AuraTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = tr("playlist_name", "歌单名称"), singleLine = true)
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ renameTarget = null }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                renaming?.let { target ->
                    model.kugouRenamePlaylist(model.kugouManageListId(target), name) { ok -> if (ok) renameTarget = null }
                }
            }, Modifier.weight(1f), enabled = name.isNotBlank() && !model.kugouPlaylistBusy) { Text(tr("save", "保存")) }
        }
    }
    val deleting = deleteTarget
    val deletingIsOwn = deleting?.let { model.isKugouOwned(it) } ?: true
    WindowDialog(
        deleting != null,
        title = if (deletingIsOwn) tr("delete_playlist_confirm", "删除这个歌单？") else tr("uncollect_playlist_confirm", "取消收藏这个歌单？"),
        summary = deleting?.name,
        onDismissRequest = { deleteTarget = null },
    ) {
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ deleteTarget = null }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                deleting?.let { target ->
                    model.kugouDeletePlaylist(
                        model.kugouManageListId(target),
                        collected = !deletingIsOwn,
                    ) { ok -> if (ok) deleteTarget = null }
                }
            }, Modifier.weight(1f), enabled = !model.kugouPlaylistBusy) { Text(tr("delete", "删除")) }
        }
    }
}

@Composable
private fun LibraryChip(
    label: String,
    navigationStyle: String = "",
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val interaction = remember { MutableInteractionSource() }
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val fill = MiuixTheme.colorScheme.surfaceContainer.copy(alpha = if (dark) .58f else .76f)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(fill)
            .border(0.8.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.10f), shape)
            .pressBloom(interaction, shape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlaylistGrid(
    playlists: List<CloudPlaylist>,
    onClick: (CloudPlaylist) -> Unit,
    onLongClick: (CloudPlaylist) -> Unit = {},
) {
    val gridColumns = if (LocalAuraLayout.current.tablet) 3 else 2
    val columns = playlists.chunked(gridColumns)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        columns.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { playlist ->
                    val isLiked = playlist.specialType == 5
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .combinedClickable(
                                onClick = { onClick(playlist) },
                                // 「我喜欢的歌」是系统歌单，不能改名或删除。
                                onLongClick = { if (!isLiked) onLongClick(playlist) },
                            ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Artwork(
                            playlist.artwork,
                            Modifier.fillMaxWidth().aspectRatio(1f),
                            cornerRadius = 16.dp,
                        )
                        Text(
                            if (isLiked) tr("liked_songs_title", "我喜欢的歌") else playlist.name,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${playlist.count} ${tr("songs", "首")}",
                            fontSize = 11.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                    }
                }
                repeat(gridColumns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

internal fun searchCategoryLabel(category: SearchCategory): String = when (category) {
    SearchCategory.ALL -> tr("search_all", "综合")
    SearchCategory.SONG -> tr("search_song", "单曲")
    SearchCategory.ALBUM -> tr("albums", "专辑")
    SearchCategory.ARTIST -> tr("artists", "艺术家")
    SearchCategory.LYRICS -> tr("lyrics", "歌词")
    SearchCategory.VOICE -> tr("search_voice", "声音")
    SearchCategory.BLOG -> tr("search_blog", "博客")
}

@Composable
internal fun SearchFilters(model: AuraViewModel, navigationStyle: String, enabled: Boolean, forceInline: Boolean = false) {
    val settings = model.settings.value
    val searchConfig = settings.search
    val allowedScopes = searchConfig.effectiveSources(settings.cloudDisabled)
    val showScopeTabs = model.cloudEnabled && allowedScopes.size > 1
    val showCategoryTabs = searchConfig.showCategoryTabs
    if (!showScopeTabs && !showCategoryTabs) return
    val scope = if (model.searchCloud) SearchContentScope.CLOUD else SearchContentScope.LOCAL
    val types = searchConfig.categories(scope, settings.cloudSearchSource)
    val material = rememberModuleNavigationMaterial(navigationStyle)
    val inline = forceInline || LocalAuraLayout.current.let { it.tablet && it.landscape }
    val scopeTabs: @Composable () -> Unit = {
        SoftGlassHeaderTabs(
            listOf(tr("local", "本地"), tr("cloud", "云端")),
            if (model.searchCloud) 1 else 0,
            navigationStyle = navigationStyle,
            material = material,
            forceSoft = true,
        ) { if (enabled) model.changeSearchScope(it == 1) }
    }
    val categoryTabs: @Composable () -> Unit = {
        SoftGlassHeaderTabs(
            types.map { searchCategoryLabel(it) },
            types.indexOf(model.searchCategory).coerceAtLeast(0),
            widthScale = 1f,
            scrollable = true,
            navigationStyle = navigationStyle,
            material = material,
            forceSoft = true,
        ) { if (enabled) model.changeSearchCategory(types[it]) }
    }
    val scopeTabsFull: @Composable () -> Unit = {
        SoftGlassHeaderTabs(
            listOf(tr("local", "本地"), tr("cloud", "云端")),
            if (model.searchCloud) 1 else 0,
            navigationStyle = navigationStyle,
            material = material,
            forceSoft = true,
            pillInset = 0.dp,
        ) { if (enabled) model.changeSearchScope(it == 1) }
    }
    val categoryTabsFull: @Composable () -> Unit = {
        SoftGlassHeaderTabs(
            types.map { searchCategoryLabel(it) },
            types.indexOf(model.searchCategory).coerceAtLeast(0),
            widthScale = 1f,
            scrollable = false,
            navigationStyle = navigationStyle,
            material = material,
            forceSoft = true,
            pillInset = 0.dp,
        ) { if (enabled) model.changeSearchCategory(types[it]) }
    }
    if (inline) {
        // 平板宽横屏：来源切换与分类筛选压成一行；胶囊不再让出 pageMargin，
        // 让筛选条左右边缘与上方搜索行、下方结果列表严格对齐。
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showScopeTabs) Box(Modifier.width(132.dp)) { scopeTabsFull() }
            if (showCategoryTabs) Box(Modifier.weight(1f)) { categoryTabsFull() }
        }
    } else {
        Column {
            if (showScopeTabs) scopeTabs()
            if (showCategoryTabs) categoryTabs()
        }
    }
}
