package btm.m.auraplayer.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.zIndex
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.BuildConfig
import btm.m.auraplayer.data.BottomNavigationTab
import btm.m.auraplayer.data.LiquidGlassVersion
import btm.m.auraplayer.data.NETEASE_CLOUD_DRIVE_SOURCE
import btm.m.auraplayer.data.PROVIDER_KUGOU
import btm.m.auraplayer.data.PROVIDER_QQ
import btm.m.auraplayer.data.SearchMaterial
import btm.m.auraplayer.data.SongSort
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.update.AppUpdateManager
import btm.m.auraplayer.update.UpdateInfo
import btm.m.auraplayer.ui.navigation.*
import btm.m.auraplayer.ui.navigation.alive.AliveNavBar
import btm.m.auraplayer.ui.navigation.alive.AliveSearchOrb
import btm.m.auraplayer.ui.navigation.alive.aliveContainerTint
import btm.m.auraplayer.ui.navigation.alive.drawAliveBridge
import btm.m.auraplayer.ui.navigation.alive.aliveOptics
import btm.m.auraplayer.ui.navigation.alive.rememberAliveMaterial
import btm.m.auraplayer.ui.player.LocalSongActions
import btm.m.auraplayer.ui.player.LocalOpenTagEditor
import btm.m.auraplayer.ui.player.PlayerNavigationGeometry
import btm.m.auraplayer.ui.player.playerMiniBlurRadius
import btm.m.auraplayer.ui.player.playerTransitionBlurRadius
import btm.m.auraplayer.ui.player.SongActionRequest
import btm.m.auraplayer.ui.player.SongActionsSheet
import btm.m.auraplayer.ui.player.LyricShareRoute
import btm.m.auraplayer.ui.player.LyricShareTransitionState
import btm.m.auraplayer.ui.player.LocalLyricShareTransition
import com.itos.coui.search.CouiSearchBarDefaults
import com.itos.coui.search.SearchBar
import com.itos.coui.search.rememberCouiSearchBarState
import com.itos.coui.theme.CouiColorScheme
import kotlinx.coroutines.launch
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import com.itos.coui.backdrop.rememberCouiBackdrop
import com.itos.coui.backdrop.couiBackdrop
import com.itos.coui.theme.CouiTheme
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop as miuixLayerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop as rememberMiuixLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.*

internal val colorPresets = listOf(
    Triple("blue", "澄空蓝", 0xFF6E92D8), Triple("cyan", "清泉青", 0xFF4B9BAA),
    Triple("teal", "薄荷绿", 0xFF4D9B86), Triple("moss", "苔庭绿", 0xFF71854C),
    Triple("amber", "暖琥珀", 0xFFB0833D), Triple("apricot", "杏霞", 0xFFC17C5B),
    Triple("rose", "玫瑰砂", 0xFFAD6E85), Triple("wisteria", "藤烟紫", 0xFF8973B0),
    Triple("indigo", "暮靛", 0xFF6376B5), Triple("slate", "岩雾", 0xFF73858A),
    Triple("mono", "黑白极简", 0xFF777777),
)
internal val paletteStyles = listOf(ThemePaletteStyle.TonalSpot, ThemePaletteStyle.Neutral, ThemePaletteStyle.Vibrant,
    ThemePaletteStyle.Expressive, ThemePaletteStyle.Rainbow, ThemePaletteStyle.FruitSalad, ThemePaletteStyle.Monochrome,
    ThemePaletteStyle.Fidelity, ThemePaletteStyle.Content)

private class ClosingPageState(
    val token: Int,
    val index: Int,
    val route: String,
    val returnToPlayer: Boolean,
)

@Composable
fun AuraRoot(model: AuraViewModel) {
    val settings = model.settings.value
    SideEffect { I18n.language = settings.language }
    ProvideAuraAppTheme(
        settings = settings,
        previewColor = model.settings.previewColor,
        coverArtwork = model.current?.artwork.orEmpty(),
    ) {
        AuraAdaptiveLayout {
            val context = LocalContext.current
            val oobePreferences = remember(context) { context.getSharedPreferences("oobe", android.content.Context.MODE_PRIVATE) }
            var showOobe by rememberSaveable {
                mutableStateOf(!oobePreferences.getBoolean("completed", false))
            }
            val surface = MiuixTheme.colorScheme.surface
            val advancedMaterial = LocalAdvancedMaterialEnabled.current
            AnimatedContent(
                targetState = showOobe,
                transitionSpec = {
                    if (targetState) {
                        (slideInHorizontally(tween(520, easing = FastOutSlowInEasing)) { -it / 3 } + fadeIn(tween(380)) + scaleIn(tween(520), initialScale = .975f)) togetherWith
                            (slideOutHorizontally(tween(420, easing = FastOutSlowInEasing)) { it / 7 } + fadeOut(tween(320)) + scaleOut(tween(420), targetScale = .985f))
                    } else {
                        (slideInHorizontally(tween(560, easing = FastOutSlowInEasing)) { it / 7 } + fadeIn(tween(420)) + scaleIn(tween(560), initialScale = .985f)) togetherWith
                            (slideOutHorizontally(tween(460, easing = FastOutSlowInEasing)) { -it / 3 } + fadeOut(tween(360)) + scaleOut(tween(460), targetScale = .975f))
                    }
                },
                label = "oobeRootTransition",
                modifier = Modifier.fillMaxSize().background(surface),
            ) { oobeVisible ->
                val rootBlurRadius by transition.animateFloat(
                    transitionSpec = { tween(560, easing = FastOutSlowInEasing) },
                    label = "oobeRootBlur",
                ) { state ->
                    if (!advancedMaterial) 0f
                    else if (showOobe) {
                        if (state == EnterExitState.PostExit) 14f else 0f
                    } else {
                        if (state == EnterExitState.PreEnter) 14f else 0f
                    }
                }
                Box(Modifier.fillMaxSize().then(if (rootBlurRadius > 0.1f) Modifier.blur(rootBlurRadius.dp) else Modifier)) {
                    if (oobeVisible) {
                        OobeFlow(
                            model = model,
                            onFinished = {
                                oobePreferences.edit().putBoolean("completed", true).apply()
                                showOobe = false
                            },
                        )
                    } else {
                        AuraSourceSwitchHost(model) {
                            AuraShell(model, onEnterOobe = { showOobe = true })
                        }
                    }
                }
            }
        }
    }
}

/**
 * 切换音乐源时盖住整个 AuraShell 的过场：底层先模糊、渐隐，
 * 中央用同材质卡片显示平台名和加载环，结束后再渐显回来。
 */
@Composable
private fun AuraSourceSwitchHost(model: AuraViewModel, content: @Composable () -> Unit) {
    val source = model.settings.value.cloudSource
    var lastSource by remember { mutableStateOf(source) }
    var switchingTo by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(source) {
        if (source != lastSource) {
            lastSource = source
            switchingTo = source
            delay(900)
            switchingTo = null
        }
    }

    val progress by animateFloatAsState(
        targetValue = if (switchingTo != null) 1f else 0f,
        animationSpec = tween(300, easing = FastOutSlowInEasing),
        label = "sourceSwitchProgress",
    )

    val sourceSmooth = model.settings.value.navigation == NavigationStyle.SMOOTH.preferenceValue
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = 1f - 0.46f * progress }
                .then(if (progress > 0.01f && !sourceSmooth) Modifier.blur((8f * progress).dp) else Modifier),
        ) {
            content()
        }

        if (progress > 0.01f) {
            val label = when (switchingTo) {
                "qq" -> tr("qq_music", "QQ音乐")
                "kugou" -> tr("kugou_music", "酷狗概念版")
                "netease" -> tr("netease", "网易云音乐")
                else -> tr("all_sources", "全部音源")
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .zIndex(100f)
                    .graphicsLayer { alpha = progress }
                    .background(MiuixTheme.colorScheme.surface.copy(alpha = 0.38f))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier
                        .widthIn(min = 220.dp)
                        .clip(RoundedCornerShape(26.dp))
                        .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.88f))
                        .border(
                            0.8.dp,
                            MiuixTheme.colorScheme.outline.copy(alpha = 0.16f),
                            RoundedCornerShape(26.dp),
                        )
                        .padding(horizontal = 30.dp, vertical = 26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SourceSwitchSpinner()
                    Text(
                        tr("switching_music_source", "正在切换音源"),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        label,
                        style = MiuixTheme.textStyles.title3,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceSwitchSpinner() {
    val color = MiuixTheme.colorScheme.primary
    val transition = rememberInfiniteTransition(label = "sourceSwitchSpinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "sourceSwitchSpinnerAngle",
    )
    Canvas(Modifier.size(30.dp)) {
        rotate(angle) {
            drawArc(
                color = color,
                startAngle = -90f,
                sweepAngle = 280f,
                useCenter = false,
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
            )
        }
    }
}

@Composable
internal fun ProvideAuraCouiTheme(monet: Boolean, content: @Composable () -> Unit) {
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < .5f
    val couiColors = remember(scheme, dark) {
        CouiColorScheme(
            accent = scheme.primary,
            onAccent = scheme.onPrimary,
            surface = scheme.surface,
            container = scheme.surfaceContainer,
            onSurface = scheme.onSurface,
            onSurfaceVariant = scheme.onSurfaceVariantSummary,
            outlineVariant = scheme.outline,
            background = scheme.background,
            card = scheme.surfaceContainer,
        )
    }
    CouiTheme(
        darkTheme = dark,
        colorScheme = couiColors,
        materialTint = if (monet) scheme.surface else Color.Transparent,
        content = content,
    )
}

/** HyperChanger Shell ownership: retained page stack, delayed pop, per-page gesture owner. */
@Composable
private fun AuraShell(model: AuraViewModel, onEnterOobe: () -> Unit = {}) {
    val context = LocalContext.current
    val settings = model.settings.value
    val smoothMaterial = settings.navigation == NavigationStyle.SMOOTH.preferenceValue
    // 与迷你播放器材质同源的模糊半径：展开/收起时由 playerTransitionBlurRadius 按进度渐入。
    val miniBlurRadius = if (smoothMaterial) 0.dp else playerMiniBlurRadius(
        settings.navigation,
        rememberModuleNavigationMaterial(settings.navigation).blur,
    )
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        model.refreshLibrary()
    }
    val requestPermission: () -> Unit = {
        if (permissionDenied) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        else permission.launch(Manifest.permission.READ_MEDIA_AUDIO)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refreshLibrary() }
    // Restored sessions must also leave the local home; login can happen on another page.
    LaunchedEffect(model.kugouLoggedIn) {
        if (model.kugouLoggedIn && model.settings.value.homeContent == "local" &&
            !model.settings.value.cloudDisabled && model.settings.value.cloudSource == "kugou") {
            model.updateSettings { it.copy(homeContent = "kugou") }
        }
    }
    val selected = rememberSaveable { mutableIntStateOf(0) }
    val navigationTabs = settings.visibleBottomNavigationTabs()
    val tabIds = navigationTabs.map { it.ordinal }
    val activeTab = selected.intValue.takeIf { it in tabIds } ?: tabIds.first()
    val railLayout = LocalAuraLayout.current
    val railConfiguration = LocalConfiguration.current
    val navigationMode = railLayout.navigationMode(
        orientationLandscape = railConfiguration.orientation == Configuration.ORIENTATION_LANDSCAPE,
    )
    val railChrome = navigationMode != AuraNavigationMode.BOTTOM_BAR
    // 高度自适应：手机横屏 / 矮屏平板先压迷你胶囊，再整列等比缩小，仍不够就切成双栏。
    val railStatusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val railToolCount = if (settings.homeSidebar.enabled) 2 else 1
    val railFitPlan = remember(railLayout.height, railStatusTop, navigationTabs.size, railToolCount) {
        computeRailFitPlan(
            screenHeight = railLayout.height.dp,
            statusBarTop = railStatusTop,
            tabCount = navigationTabs.size,
            tools = railToolCount,
        )
    }
    val railWidth = if (railChrome) railFitPlan.totalWidth else RAIL_COLUMN_WIDTH
    val railSong = model.current ?: model.queue.getOrNull(model.queueIndex) ?: model.queue.firstOrNull()
    LaunchedEffect(tabIds) {
        if (selected.intValue !in tabIds) selected.intValue = tabIds.first()
    }
    val pages = remember { mutableStateListOf<String>() }
    val tagEditorExitGuard = remember { TagEditorExitGuard() }
    val seamless = remember { SeamlessNavigationState() }
    val lyricShareTransition = remember { LyricShareTransitionState() }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    var closingIndex by remember { mutableIntStateOf(-1) }
    val closingPage = remember { arrayOfNulls<ClosingPageState>(1) }
    val closingJob = remember { arrayOfNulls<Job>(1) }
    val closingToken = remember { intArrayOf(0) }
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    var playerReturnIndex by rememberSaveable { mutableIntStateOf(-1) }
    var restoreLyricsRequest by remember { mutableIntStateOf(0) }
    var playerExpansion by remember { mutableFloatStateOf(0f) }
    var railMiniRect by remember { mutableStateOf(Rect.Zero) }
    // 旋转进 Rail 布局（平板/横屏）时不要打断正在看的播放器：
    // 竖屏打开的全屏播放器要留在原地，并顺带切到歌词页。
    LaunchedEffect(railChrome) {
        if (railChrome && playerOpen) restoreLyricsRequest++
    }
    val mainActivity = context as btm.m.auraplayer.MainActivity
    val mediaPlayerRequest = mainActivity.mediaPlayerRequest
    var handledMediaPlayerRequest by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(mediaPlayerRequest, model.current) {
        if (mediaPlayerRequest > handledMediaPlayerRequest && model.current != null) {
            handledMediaPlayerRequest = mediaPlayerRequest
            if (model.app.nowPlaying.state.value.openFromNotification) playerOpen = true
        }
    }
    val floatingLyricsSettingsRequest = mainActivity.floatingLyricsSettingsRequest
    var handledFloatingLyricsRequest by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(floatingLyricsSettingsRequest) {
        if (floatingLyricsSettingsRequest > handledFloatingLyricsRequest) {
            handledFloatingLyricsRequest = floatingLyricsSettingsRequest
            playerOpen = false
            if (pages.lastOrNull() != "floating_lyrics") {
                pages.add("floating_lyrics")
            }
        }
    }
    var songActions by remember { mutableStateOf<SongActionRequest?>(null) }
    var songActionsOpen by remember { mutableStateOf(false) }
    var pendingUpdate by remember { mutableStateOf<UpdateInfo?>(AppUpdateManager.startupUpdatePending) }
    LaunchedEffect(Unit) {
        if (AppUpdateManager.startupUpdateChecked) {
            pendingUpdate = AppUpdateManager.startupUpdatePending
            return@LaunchedEffect
        }
        var resolved: UpdateInfo? = null
        val updateChannel = AppUpdateManager.getUpdateChannel(context)
        for (attempt in 0 until 3) {
            if (attempt > 0) delay(3_000L)
            val result = withContext(Dispatchers.IO) {
                runCatching { AppUpdateManager.fetchUpdateInfo(updateChannel) }
            }
            if (result.isSuccess) {
                resolved = result.getOrNull()
                break
            }
        }
        val info = resolved ?: return@LaunchedEffect
        AppUpdateManager.startupUpdateChecked = true
        if (info.versionCode > BuildConfig.VERSION_CODE.toLong()) {
            AppUpdateManager.startupUpdatePending = info
            pendingUpdate = info
        }
    }
    LaunchedEffect(model.current) { if (model.current == null) playerOpen = false }
    val playerDark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val nowPlayingConfig by (context.applicationContext as btm.m.auraplayer.AuraApplication).nowPlaying.state.collectAsState()
    val playerHasLightSurface = !nowPlayingConfig.resolveDarkTheme(appDark = playerDark)
    val topRoute = pages.lastOrNull()
    val visibleCollection = topRoute?.takeIf {
        it.substringBefore(':') in setOf("collection", "albumInfo", "artistInfo")
    }?.substringAfter(':')?.toLongOrNull()?.let(model::collectionDestination)?.collection
    val catalogDark = topRoute?.substringBefore(':') in setOf("albumInfo", "artistInfo") ||
        visibleCollection?.key?.let { it.startsWith("artist:") || it.startsWith("cloud:artist:") } == true
    val playerCoveringBars = playerOpen && (!lyricShareTransition.active || lyricShareTransition.progress < .45f)
    val configuration = LocalConfiguration.current
    val isLandscapeMode = LocalAuraLayout.current.landscape || configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val hideStatusBar = shouldHideStatusBar(
        mode = nowPlayingConfig.statusBarHideMode,
        playerCoveringBars = playerCoveringBars,
        isLandscape = isLandscapeMode,
    )
    val applySystemBars: () -> Unit = {
        val activity = context as btm.m.auraplayer.MainActivity
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = if (playerCoveringBars) playerHasLightSurface else !playerDark && !catalogDark
        controller.isAppearanceLightNavigationBars = if (playerCoveringBars) playerHasLightSurface else !playerDark
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hideStatusBar) {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
    }
    SideEffect {
        val activity = context as btm.m.auraplayer.MainActivity
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = if (playerCoveringBars) playerHasLightSurface else !playerDark && !catalogDark
            isAppearanceLightNavigationBars = if (playerCoveringBars) playerHasLightSurface else !playerDark
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        activity.window.statusBarColor = android.graphics.Color.TRANSPARENT
        activity.window.navigationBarColor = android.graphics.Color.TRANSPARENT
        activity.window.isStatusBarContrastEnforced = false
        activity.window.isNavigationBarContrastEnforced = false
    }
    LaunchedEffect(playerCoveringBars, playerDark, playerHasLightSurface, catalogDark, hideStatusBar) {
        applySystemBars()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (hideStatusBar) applySystemBars()
    }
    var searchOpen by remember { mutableStateOf(false) }
    var searchVisible by remember { mutableStateOf(false) }
    var searchProgress by remember { mutableFloatStateOf(0f) }
    var searchAnchor by remember { mutableStateOf(Rect.Zero) }
    var searchReturnDepth by remember { mutableStateOf<Int?>(null) }
    var searchRestored by remember { mutableStateOf(false) }
    val searchStateHolder = rememberSaveableStateHolder()
    val searchConfig = settings.search
    val searchOwnsBack = searchVisible && searchReturnDepth == null
    val searchBlurDp = 20f * searchConfig.fullScreenBlurScale
    var homeSidebarOpen by rememberSaveable { mutableStateOf(false) }
    var homeSidebarProgress by remember { mutableFloatStateOf(0f) }
    var homeSidebarDragProgress by remember { mutableStateOf<Float?>(null) }
    var bannerOverviewRequest by remember { mutableStateOf<BannerOverviewRequest?>(null) }
    var bannerOverviewProgress by remember { mutableFloatStateOf(0f) }
    var localSelectionMode by remember { mutableStateOf(false) }
    var localSelectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var localConfirmDelete by remember { mutableStateOf(false) }
    var localPlaylistSheetOpen by remember { mutableStateOf(false) }
    var localPlaylistSheetMounted by remember { mutableStateOf(false) }
    LaunchedEffect(selected) {
        snapshotFlow { selected.intValue }.collect { tab ->
            if (tab != 0 && homeSidebarOpen) homeSidebarOpen = false
            if (tab != 2 && localSelectionMode) {
                localSelectionMode = false
                localSelectedKeys = emptySet()
            }
        }
    }
    LaunchedEffect(settings.homeSidebar.enabled) {
        if (!settings.homeSidebar.enabled) homeSidebarOpen = false
    }
    val localSelectionActive by remember { derivedStateOf { localSelectionMode && selected.intValue == 2 } }
    val page = pages.lastOrNull()
    BackHandler(enabled = page == null && localSelectionActive && !searchOwnsBack && !playerOpen) {
        localSelectionMode = false
        localSelectedKeys = emptySet()
    }
    fun finishClosingPage(expectedToken: Int? = null) {
        val info = closingPage[0]
        if (info == null) {
            if (expectedToken == null) {
                closingJob[0]?.cancel()
                closingJob[0] = null
                closing = false
                closingIndex = -1
            }
            return
        }
        if (expectedToken != null && info.token != expectedToken) return
        closingPage[0] = null
        closingToken[0]++
        val job = closingJob[0]
        closingJob[0] = null
        // Called by a new open(): cancel the old exit and remove its page in this event
        // frame so the tap expands immediately instead of being dropped or queued.
        if (expectedToken == null) job?.cancel()
        closing = false
        closingIndex = -1
        seamless.entries.remove(info.index)
        if (pages.lastIndex == info.index && pages.getOrNull(info.index) == info.route) {
            pages.removeAt(info.index)
        }
        if (info.returnToPlayer) {
            playerReturnIndex = -1
            if (info.route == "lyricShare") restoreLyricsRequest++
            if (model.current != null) playerOpen = true
        }
        if (info.route.startsWith("collection:")) {
            info.route.substringAfter(':').toLongOrNull()?.let(model::closeCollection)
        }
        if (info.route == "directory") model.closeDirectory()
    }
    val open: (String) -> Unit = { target ->
        if (pages.lastOrNull() != target || closing) {
            if (closing) finishClosingPage()
            if (pages.lastOrNull() != target) {
                if (searchOpen) {
                    if (searchConfig.restoreSearchOnBack) searchReturnDepth = pages.size
                    searchOpen = false
                }
                // 横屏下的设置页不启用一镜展开，走经典滑入/淡入转场。
                val allowSeamless = settings.seamlessAnimationEnabled &&
                    !(target == "settings" && (isLandscapeMode || railChrome))
                seamless.open(pages.size, enabled = allowSeamless)
                pages += target
            }
        }
    }
    // Route every collection creation through the same click-frame open: no observer
    // effect, no timer, and no tap is lost while a previous page is still closing.
    SideEffect {
        model.onCollectionOpened = { id -> open("collection:$id") }
    }
    DisposableEffect(Unit) {
        onDispose { model.onCollectionOpened = null }
    }
    LaunchedEffect(pages.size, searchReturnDepth, searchConfig.restoreSearchOnBack) {
        val depth = searchReturnDepth ?: return@LaunchedEffect
        if (!searchConfig.restoreSearchOnBack) {
            searchReturnDepth = null
        } else if (pages.size <= depth) {
            // Resume this search without applying the defaults for a new search.
            searchReturnDepth = null
            searchRestored = true
            searchVisible = true
            searchOpen = true
        }
    }
    val openFromPlayer: (String) -> Unit = { target ->
        open(target)
        if (pages.lastOrNull() == target) {
            playerReturnIndex = pages.lastIndex
        }
    }
    val collectionIds = model.collectionDestinationIds
    LaunchedEffect(collectionIds) {
        for (index in pages.lastIndex downTo 0) {
            val route = pages[index]
            if (route.substringBefore(':') in setOf("collection", "albumInfo", "artistInfo", "artistSongs", "artistAlbums", "artistSingles") && route.substringAfter(':').toLongOrNull() !in collectionIds) {
                pages.removeAt(index); seamless.entries.remove(index)
                if (index == playerReturnIndex) playerReturnIndex = -1
                else if (index < playerReturnIndex) playerReturnIndex--
                val searchDepth = searchReturnDepth
                if (searchDepth != null && index < searchDepth) searchReturnDepth = searchDepth - 1
            }
        }
    }
    LaunchedEffect(model.directory) {
        if (model.directory != null && "directory" !in pages) open("directory")
    }
    val dismissPage: () -> Unit = {
        if (!closing && pages.isNotEmpty() && !tagEditorExitGuard.intercept(pages.lastOrNull())) {
            val index = pages.lastIndex
            val leaving = pages.last()
            val entry = seamless.entries[index]
            val returnToPlayer = index == playerReturnIndex
            closing = true
            if (entry == null) closingIndex = index
            val token = ++closingToken[0]
            closingPage[0] = ClosingPageState(token, index, leaving, returnToPlayer)
            val job = scope.launch {
                try {
                    if (entry != null) entry.close(if (entry.gesturing) entry.releaseVelocity else 0f,
                        if (entry.gesturing) entry.progress.value else null)
                    else delay(207)
                    finishClosingPage(token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    finishClosingPage(token)
                }
            }
            if (closingPage[0]?.token == token) closingJob[0] = job
        }
    }
    // 平板/横屏左侧 Rail 始终可见：处于设置、歌单详情等二级页时点标签页，
    // 需要先关掉整层页面栈再切到对应标签页，而不是只改被盖住的 selected。
    val selectRailTab: (Int) -> Unit = { tab ->
        selected.intValue = tab
        if (pages.isNotEmpty() && !closing) {
            val leavingRoutes = pages.toList()
            seamless.entries.clear()
            pages.clear()
            playerReturnIndex = -1
            searchReturnDepth = null
            for (route in leavingRoutes) {
                if (route.startsWith("collection:")) route.substringAfter(':').toLongOrNull()?.let(model::closeCollection)
                if (route == "directory") model.closeDirectory()
            }
        }
    }
    val backState = rememberMomentumPredictiveBack(
        enabled = page != null && settings.predictive && seamless.entries[pages.lastIndex] == null && !closing && !searchOwnsBack && !playerOpen,
        maxProgress = settings.maxBackProgress, onBack = dismissPage)
    val exitDirection = remember(closingIndex) { backState.exitDirection }
    val momentumOwner = remember(backState.isSwiping) { pages.lastIndex to page }
    LaunchedEffect(pages.size) { if (pages.isNotEmpty()) backState.reset() }
    BackHandler(enabled = page != null && (closing || !settings.predictive) && !searchOwnsBack && !playerOpen, onBack = dismissPage)
    SeamlessPredictiveBack(seamless.entries[pages.lastIndex], page != null && settings.predictive && !closing && !searchOwnsBack && !playerOpen,
        settings.maxBackProgress, dismissPage)
    val surface = MiuixTheme.colorScheme.surface
    val backdrop = rememberLayerBackdrop { drawRect(surface); drawContent() }
    val navigationBackdrop = if (
        !smoothMaterial &&
        (settings.navigation == NavigationStyle.HYPER_OS.preferenceValue || settings.homeSidebar.enabled) &&
        LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()
    ) {
        rememberMiuixLayerBackdrop { drawRect(surface); drawContent() }
    } else null
    // ColorOS 底栏要自己采样正文；只有选中该样式且系统支持时才建录制层。
    val couiBackdrop = if (settings.navigation == NavigationStyle.COUI.preferenceValue &&
        android.os.Build.VERSION.SDK_INT >= 34
    ) {
        rememberCouiBackdrop { drawRect(surface); drawContent() }
    } else null
    val topEntry = seamless.entries[pages.lastIndex]
    val revealingBase = page == null || closingIndex == 0
    // A completed nested back gesture can outlive the page that owned it until the
    // stack-size effect resets backState. Never apply that gesture to the revealed page.
    val rootBackGesture = pages.size == 1 && backState.isSwiping && !closing &&
        momentumOwner == (pages.lastIndex to page)
    // Non-seamless pages keep the existing tween. Seamless pages expose the entry spring /
    // predictive-back progress directly so the dock, bottom bar and pointer stay frame-locked.
    val fallbackSecondaryProgress by animateFloatAsState(
        targetValue = when {
            // 栈深 > 1 时下面的页面本身就是二级页：底栏/迷你播放器已经收缩，嵌套跳转期间
            // 必须保持完全收缩，不能跟着新页面 entry.progress 从 1 掉回 0 再展开一次。
            pages.size > 1 -> 1f
            topEntry != null -> 0f
            revealingBase -> 0f
            rootBackGesture ->
                1f - (backState.gestureProgress / settings.maxBackProgress).coerceIn(0f, 1f)
            else -> 1f
        },
        animationSpec = when {
            pages.size > 1 || topEntry != null || rootBackGesture -> snap()
            else -> tween(280, easing = FastOutSlowInEasing)
        },
        label = "secondaryPlayerDock",
    )
    val secondaryProgress: () -> Float = {
        if (pages.size > 1) {
            1f
        } else {
            val entry = seamless.entries[pages.lastIndex]
            if (entry != null) entry.progress.value.coerceIn(0f, 1f) else fallbackSecondaryProgress
        }
    }
    val chromeHidden = shouldHideBottomChrome(pages, closingIndex)
    val materialChromeExit by animateFloatAsState(
        if (chromeHidden) 1f else 0f,
        if (lyricShareTransition.active && chromeHidden) snap() else tween(280, easing = FastOutSlowInEasing),
        label = "materialPreviewChromeExit",
    )
    // Static part of the home blur. Seamless and root-back progress are read inside the
    // graphicsLayer below, so spring/gesture frames never recompose the whole shell.
    val baseBlur by animateFloatAsState(
        targetValue = when {
            smoothMaterial || revealingBase -> 0f
            topEntry != null && pages.size == 1 -> 0f
            rootBackGesture -> 0f
            else -> 12f
        },
        animationSpec = if (!revealingBase && (rootBackGesture || (topEntry != null && pages.size == 1))) {
            snap()
        } else {
            tween(252, easing = FastOutSlowInEasing)
        },
        label = "baseBlur",
    )
    val homeContent = if (settings.cloudDisabled) "local" else settings.homeContent
    val homeLibrary = if (homeContent != "netease" && homeContent != "qq") rememberHomeLibrary(model) else null
    val settingsHighlight = remember { SettingsHighlightController() }
    // 总开关：关闭一镜展开时清除已有 entry，本次及后续页面切换走经典滑动+淡入转场。
    seamless.enabled = settings.seamlessAnimationEnabled
    LaunchedEffect(settings.seamlessAnimationEnabled) {
        if (!settings.seamlessAnimationEnabled) seamless.entries.clear()
    }
    val boostView = LocalView.current
    DisposableEffect(seamless, boostView) {
        seamless.onBoost = {
            btm.m.auraplayer.data.SeamlessAnimationBooster.boost(boostView, critical = true, durationMs = 700L)
        }
        // 按下卡片时先提一档帧率（非 critical、窗口更短），把显示模式切换挪到点击之前。
        seamless.onPreBoost = {
            btm.m.auraplayer.data.SeamlessAnimationBooster.boost(boostView, critical = false, durationMs = 450L)
        }
        onDispose {
            seamless.onBoost = null
            seamless.onPreBoost = null
        }
    }
    LaunchedEffect(settings.limitIdleRefresh60, boostView) {
        btm.m.auraplayer.data.SeamlessAnimationBooster.setIdleCap(boostView, settings.limitIdleRefresh60)
    }
    DisposableEffect(boostView) {
        onDispose { btm.m.auraplayer.data.SeamlessAnimationBooster.release(boostView) }
    }
    val playerOverlayActive = remember { derivedStateOf { playerExpansion > .001f } }
    val homeCovered = remember {
        derivedStateOf {
            pages.isNotEmpty() || searchVisible || homeSidebarOpen || bannerOverviewRequest != null
        }
    }
    // 只在“是否远离 0”跨阈值时通知组合，避免搜索/侧栏/横幅预览/播放器拖动的每一帧重组整个壳层。
    val bypassShellBackdropLayerState = remember(chromeHidden) {
        derivedStateOf {
            chromeHidden && searchProgress <= .001f && bannerOverviewProgress <= .001f &&
                homeSidebarProgress <= .001f && !playerOverlayActive.value
        }
    }
    val railPlayerHostVisible = remember { derivedStateOf { playerExpansion < .995f } }
    CompositionLocalProvider(LocalSeamlessNavigation provides seamless, LocalDialogBackdrop provides backdrop,
        LocalSeamlessAnimationActive provides seamless.animationActive,
        LocalPlayerOverlayActive provides playerOverlayActive,
        LocalHomeCovered provides homeCovered,
        LocalCouiChromeBackdrop provides couiBackdrop,
        LocalRailContentInset provides if (railChrome) railWidth - 4.dp else 0.dp,
        LocalSettingsHighlight provides settingsHighlight,
        LocalLyricShareTransition provides lyricShareTransition,
        LocalTagEditorExitGuard provides tagEditorExitGuard,
        LocalBannerOverviewOpener provides { bannerOverviewRequest = it },
        LocalOpenTagEditor provides { song -> playerOpen = false; open(tagEditorRoute(song)) },
        LocalSongActions provides { request -> songActions = request; songActionsOpen = true }) {
        // MIUIX PopupLayout(renderInRootScaffold=true) must be hosted outside recorded pages.
        Scaffold(containerColor = Color.Transparent) {
            val bypassShellBackdropLayer = bypassShellBackdropLayerState.value
            val searchPageBackdrop = if (searchVisible) rememberLayerBackdrop { drawRect(surface); drawContent() } else null
            val usbHudBackdrop = rememberLayerBackdrop { drawRect(surface); drawContent() }
            var usbHudMounted by remember { mutableStateOf(false) }
            Box(Modifier.fillMaxSize().background(surface)) {
                Box(Modifier.fillMaxSize().then(if (usbHudMounted) Modifier.layerBackdrop(usbHudBackdrop) else Modifier)) {
                // Record page content only; floating controls sample the currently visible page
                // without recording themselves back into their own glass backgrounds.
                // Pages that hide bottom chrome without active search/player blur bypass the extra
                // RenderNodeLayer so HWUI platform blur/blend views (e.g. About) sample behind directly.
                // Keep the transition BlurEffect on an outer graphicsLayer so per-frame blur updates
                // do not invalidate the inner layerBackdrop for floating glass controls.
                val pageBlurModifier = if (bypassShellBackdropLayer) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.fillMaxSize().graphicsLayer {
                        // Keep page state, but stop rendering its blur/captures while
                        // the fully opaque player covers the shell. Restore on drag.
                        val covered = playerExpansion >= 1f
                        alpha = if (covered) 0f else 1f
                        // Read progress in the draw layer, without recomposing the whole page stack
                        // for each spring/gesture frame. Clamp keeps the screen edges filled.
                        val fullScreenBlurDp = (12f + settings.homeSidebar.fullScreenBlurOffset * 0.18f).coerceIn(0f, 28f)
                        val sidebarBlur = if (settings.homeSidebar.backdropBlur) homeSidebarProgress * fullScreenBlurDp else 0f
                        // 一镜展开/收起时恢复底层页面的渐变模糊；可在设置中关闭以降低绘制负载。
                        // 半径随 playerExpansion 从 0 平滑增至迷你播放器材质的 80%，完全覆盖后停下。
                        val expansionBlur = if (settings.seamlessBackdropBlur) {
                            playerTransitionBlurRadius(miniBlurRadius, playerExpansion)
                        } else {
                            0.dp
                        }
                        val radius = if (smoothMaterial) 0f else ((searchProgress * searchBlurDp + bannerOverviewProgress * 18f + sidebarBlur).dp + expansionBlur).toPx()
                        renderEffect = if (!covered && radius > .01f) BlurEffect(radius, radius, TileMode.Clamp) else null
                    }
                }
                val pageBackdropModifier = if (bypassShellBackdropLayer) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.fillMaxSize().layerBackdrop(backdrop)
                        .then(if (navigationBackdrop != null) Modifier.miuixLayerBackdrop(navigationBackdrop) else Modifier)
                        .then(if (usesMochiGlass()) Modifier.graphicsLayer() else Modifier)
                        .then(if (couiBackdrop != null) Modifier.couiBackdrop(couiBackdrop) else Modifier)
                }
                // Search samples the page after the fullscreen blur. Shell controls keep their original source.
                // 播放器完全覆盖后直接短路页面栈绘制，不再遍历首页列表/横幅/背景层。
                val pageCoveredSkipModifier = Modifier.drawWithContent {
                    if (playerExpansion < 1f) drawContent()
                }
                Box((if (searchPageBackdrop != null) Modifier.layerBackdrop(searchPageBackdrop).then(pageBlurModifier) else pageBlurModifier).then(pageCoveredSkipModifier)) {
                Box(pageBackdropModifier) {
                val homeSwipeGesture = settings.homeSidebar.swipeGesture
                // 一镜页展开/收起期间把首页整页冻结成一张快照，避免底下的首页每帧继续重绘列表/横幅。
                val homeFreezeHolder = remember { SeamlessFreezeHolder() }
                val homeFrozenState = remember(seamless) {
                    derivedStateOf { pages.isNotEmpty() && seamless.animationActive.value }
                }
                // 源页整页快照延后两帧再录：点击帧已经排满目标页的组合/布局/首帧绘制。
                val homeFreezeArmed = remember { mutableStateOf(false) }
                LaunchedEffect(homeFrozenState.value) {
                    if (homeFrozenState.value) {
                        repeat(SEAMLESS_FREEZE_DELAY_FRAMES) { withFrameNanos { } }
                        homeFreezeArmed.value = true
                    } else {
                        homeFreezeArmed.value = false
                    }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .seamlessFreezeDraw(homeFrozenState, homeFreezeArmed, homeFreezeHolder)
                        .then(if (smoothMaterial || (topEntry != null && pages.size == 1)) Modifier else Modifier.graphicsLayer {
                            val radiusDp = when {
                                // Seamless expansion uses a cheap dim scrim below instead of a
                                // full-screen live blur every spring frame.
                                topEntry != null && pages.size == 1 -> 0f
                                rootBackGesture ->
                                    12f - 8f * (backState.gestureProgress / settings.maxBackProgress).coerceIn(0f, 1f)
                                else -> baseBlur
                            }
                            renderEffect = if (radiusDp > .01f) {
                                val r = radiusDp.dp.toPx()
                                BlurEffect(r, r, TileMode.Clamp)
                            } else null
                        })
                        .then(
                            if (settings.homeSidebar.enabled &&
                                homeSwipeGesture != btm.m.auraplayer.data.SidebarSwipeGesture.DISABLED &&
                                pages.isEmpty() && selected.intValue == 0 && !searchVisible && !playerOpen && !homeSidebarOpen
                            ) {
                                Modifier.pointerInput(settings.homeSidebar.enabled, homeSwipeGesture, settings.homeSidebar.widthPercent) {
                                    val slopPx = 12.dp.toPx()
                                    val drawerWidthPx = (size.width * (settings.homeSidebar.widthPercent / 100f))
                                        .coerceIn(272.dp.toPx(), 420.dp.toPx())
                                        .coerceAtLeast(1f)
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        val startPos = down.position
                                        var horizontalConsumedByChild = false
                                        var activeDrag = false
                                        var dragSign = 0f
                                        var lastStepDx = 0f
                                        var lastProgress = 0f
                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent(PointerEventPass.Final)
                                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                if (!change.pressed) break
                                                val totalDx = change.position.x - startPos.x
                                                val totalDy = change.position.y - startPos.y
                                                val stepDelta = change.position - change.previousPosition
                                                if (!activeDrag) {
                                                    if (change.isConsumed && kotlin.math.abs(stepDelta.x) > kotlin.math.abs(stepDelta.y) * 1.1f && kotlin.math.abs(stepDelta.x) > 1f) {
                                                        horizontalConsumedByChild = true
                                                    }
                                                    val matchesDirection = when (homeSwipeGesture) {
                                                        btm.m.auraplayer.data.SidebarSwipeGesture.LEFT -> totalDx <= -slopPx
                                                        btm.m.auraplayer.data.SidebarSwipeGesture.RIGHT -> totalDx >= slopPx
                                                        btm.m.auraplayer.data.SidebarSwipeGesture.BOTH -> kotlin.math.abs(totalDx) >= slopPx
                                                        btm.m.auraplayer.data.SidebarSwipeGesture.DISABLED -> false
                                                    }
                                                    if (!horizontalConsumedByChild &&
                                                        matchesDirection &&
                                                        kotlin.math.abs(totalDx) > kotlin.math.abs(totalDy) * 1.2f
                                                    ) {
                                                        activeDrag = true
                                                        dragSign = if (totalDx >= 0f) 1f else -1f
                                                    }
                                                }
                                                if (activeDrag) {
                                                    change.consume()
                                                    lastStepDx = stepDelta.x * dragSign
                                                    val effectiveDistance = (totalDx * dragSign - slopPx).coerceAtLeast(0f)
                                                    lastProgress = (effectiveDistance / drawerWidthPx).coerceIn(0f, 1f)
                                                    homeSidebarDragProgress = lastProgress
                                                }
                                            }
                                        } finally {
                                            if (activeDrag) {
                                                if (lastProgress >= 0.25f || lastStepDx >= 10f) {
                                                    homeSidebarOpen = true
                                                }
                                                homeSidebarDragProgress = null
                                            }
                                        }
                                    }
                                }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    SeamlessFreezeLayerBinder(homeFrozenState, homeFreezeHolder)
                    AnimatedMainTabs(activeTab, remember(navigationTabs) { navigationTabs.map { it.ordinal } },
                        verticalTransition = railChrome, transitionBlurEnabled = !smoothMaterial) { tab ->
                        // 首页选定的横图风格对「收藏」和「我的」同样生效：这两页与首页共用同一张
                        // 背景横图与模糊，视觉上才是同一套壳；本地页保持素面。
                        val sharesHomeBackdrop = tab == 0 || tab == 1 || tab == 3 || tab == BottomNavigationTab.GUESS.ordinal
                        val activeHomeTarget = if (!sharesHomeBackdrop) null else when {
                            settings.cloudDisabled || settings.homeContent == "local" -> btm.m.auraplayer.data.HomeBannerTarget.LOCAL
                            settings.homeContent == "netease" -> btm.m.auraplayer.data.HomeBannerTarget.NETEASE
                            settings.homeContent == "qq" -> btm.m.auraplayer.data.HomeBannerTarget.QQ
                            settings.homeContent == "kugou" -> btm.m.auraplayer.data.HomeBannerTarget.KUGOU
                            else -> btm.m.auraplayer.data.HomeBannerTarget.LOCAL
                        }
                        val activeBannerConfig = activeHomeTarget?.let { settings.bannerConfig(it) }
                        val activeStyleConfig = activeBannerConfig?.let { it.styleConfig(it.style) }
                        val activeBannerStyle = activeBannerConfig?.style
                        val homeImmersiveBanner = activeBannerStyle == btm.m.auraplayer.data.LocalBannerStyle.IMMERSIVE ||
                            activeBannerStyle == btm.m.auraplayer.data.LocalBannerStyle.IMMERSIVE_GLASS
                        // 沉浸式布局（隐藏大标题、内容顶到状态栏）只在首页生效；
                        // 收藏页/我的页只共享背景层，标题与内边距保持常规。
                        val immersiveHomeBanner = tab == 0 && homeImmersiveBanner
                        val coloredHomeBg = homeImmersiveBanner && activeStyleConfig != null &&
                            activeStyleConfig.backgroundStyle != btm.m.auraplayer.data.HomeBackgroundStyle.DEFAULT
                        val homeBannerTheme = if (coloredHomeBg && activeBannerConfig != null) {
                            rememberHomeBannerTheme(activeBannerConfig.imagePath)
                        } else {
                            null
                        }
                        // iOS 分组背景：浅色 #F2F2F7，深色 #1C1C1E。
                        val iosGroupedBackground = if (MiuixTheme.colorScheme.surface.luminance() < 0.5f) {
                            Color(0xFF1C1C1E)
                        } else {
                            Color(0xFFF2F2F7)
                        }
                        val localToolbarBottomPadding = settings.navigationOffsetDp.coerceAtLeast(0).dp +
                            PlayerNavigationGeometry.barHeight +
                            PlayerNavigationGeometry.bottomSpacing +
                            12.dp +
                            if (model.current != null) {
                                PlayerNavigationGeometry.miniHeight + PlayerNavigationGeometry.miniGap
                            } else {
                                0.dp
                            }
                        val settingsSeamlessTrigger = rememberSeamlessTrigger(
                            cornerRadius = 23.dp,
                            enabled = !railChrome && !isLandscapeMode,
                        )
                        // 首页、收藏、心动、我的都带设置入口；本地页保留自己的菜单。
                        val showTabSettings = !railChrome && (
                            tab == 0 || tab == 1 || tab == 3 || tab == BottomNavigationTab.GUESS.ordinal ||
                                BottomNavigationTab.HOME !in navigationTabs
                            )
                        val showSidebarButton = !railChrome && tab == 0 &&
                            settings.homeSidebar.enabled && settings.homeSidebar.showHeaderButton
                        AppPage(
                            title = if (immersiveHomeBanner) "" else if (tab == 0) "AliveSmusic"
                                else bottomNavigationTabLabel(BottomNavigationTab.entries[tab]),
                            navigationIcon = if (showSidebarButton) {
                                {
                                    GlassToolbarIconButton(SidebarMenuIcon, tr("listening_archive", "听歌档案")) {
                                        homeSidebarOpen = true
                                    }
                                }
                            } else null,
                            showLargeTitle = !immersiveHomeBanner,
                            titleMode = settings.navigationTitleMode,
                            // 标题隐藏时各导航页统一保留一行按钮高度，内容上方留空与首页一致。
                            topBarControls = showSidebarButton || showTabSettings || tab == 2,
                            // 顶栏染色只服务于首页的沉浸式横幅，收藏/我的沿用常规配色。
                            topBarTint = if (tab == 0) homeBannerTheme?.topBarTint else null,
                            useLegacyTopBarBackdrop = false,
                            rasterizeBackdropContent = tab == BottomNavigationTab.HOME.ordinal && usesMochiGlass(),
                            bleedRailContent = railChrome && tab == BottomNavigationTab.HOME.ordinal,
                            pageBackground = if (coloredHomeBg && homeBannerTheme != null && activeBannerConfig != null && activeStyleConfig != null) {
                                {
                                    HomeBannerPageBackground(
                                        bannerUri = activeBannerConfig.imagePath,
                                        styleConfig = activeStyleConfig,
                                        theme = homeBannerTheme,
                                        modifier = Modifier.matchParentSize(),
                                    )
                                }
                            } else if (sharesHomeBackdrop || settings.pageBackgroundMode != btm.m.auraplayer.data.PageBackgroundMode.DEFAULT) {
                                // 没配横图时的默认底：iOS 分组列表灰；设置-主题与颜色里可改为自定义色或当前播放封面取色/模糊。
                                {
                                    PageBackgroundLayer(
                                        mode = settings.pageBackgroundMode,
                                        customColor = settings.pageBackgroundColor,
                                        coverArtwork = model.current?.artwork.orEmpty(),
                                        previewCustomColor = model.settings.previewPageBackgroundColor,
                                        modifier = Modifier.matchParentSize(),
                                    )
                                }
                            } else {
                                null
                            },
                            actions = {
                                if (showTabSettings) {
                                    GlassToolbarIconButton(
                                        icon = MiuixIcons.Symbol.Settings.toImageVector(),
                                        description = tr("settings", "设置"),
                                        modifier = settingsSeamlessTrigger?.modifier ?: Modifier,
                                        onClick = { settingsSeamlessTrigger.runClick { open("settings") } },
                                    )
                                }
                                if (tab == 2) SongsToolbarMenu(model) {
                                    localSelectionMode = true
                                    localSelectedKeys = emptySet()
                                }
                            },
                            floatingToolbarPosition = ToolbarPosition.BottomCenter,
                            floatingToolbar = {
                                if (tab == 2) {
                                    val localSongs = model.sortedSongs
                                    val selectedLocalSongs = remember(localSongs, localSelectedKeys) {
                                        if (localSelectedKeys.isEmpty()) emptyList()
                                        else localSongs.filter { it.key in localSelectedKeys }
                                    }
                                    SongMultiSelectFloatingToolbar(
                                        visible = localSelectionMode,
                                        hasTracks = localSongs.isNotEmpty(),
                                        selectedCount = selectedLocalSongs.size,
                                        showDownload = false,
                                        downloadEnabled = false,
                                        showDelete = true,
                                        deleteAsHide = true,
                                        busy = false,
                                        bottomPadding = localToolbarBottomPadding,
                                        onSelectAll = {
                                            val allKeys = localSongs.mapTo(linkedSetOf()) { it.key }
                                            val allSelected = allKeys.isNotEmpty() && allKeys.all { it in localSelectedKeys }
                                            localSelectedKeys = if (allSelected) emptySet() else allKeys
                                        },
                                        onDownload = {},
                                        onDelete = { localConfirmDelete = true },
                                        onAddToQueue = {
                                            if (model.enqueueAll(selectedLocalSongs)) {
                                                Toast.makeText(
                                                    context,
                                                    tr("added_to_queue_count", "已添加 %d 首歌曲到播放队列").format(selectedLocalSongs.size),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                                localSelectionMode = false
                                                localSelectedKeys = emptySet()
                                            }
                                        },
                                        onAddToPlaylist = {
                                            localPlaylistSheetMounted = true
                                            localPlaylistSheetOpen = true
                                        },
                                        onUpload = if (model.showLocalCloudUpload) ({
                                            if (model.uploadLocalSongsToNetease(selectedLocalSongs)) {
                                                localSelectionMode = false
                                                localSelectedKeys = emptySet()
                                            }
                                        }) else null,
                                        uploadEnabled = selectedLocalSongs.isNotEmpty() && model.neteaseCloudUploadProgress == null,
                                        onClose = {
                                            localSelectionMode = false
                                            localSelectedKeys = emptySet()
                                        },
                                    )
                                }
                            },
                        ) { padding, _ ->
                            val chromeSpace = when {
                                railChrome -> 0
                                model.current != null -> 184
                                else -> 112
                            }
                            val contentPadding = auraContentPadding(padding, chromeSpace + settings.navigationOffsetDp.coerceAtLeast(0))
                            val homeContentPadding = if (immersiveHomeBanner) {
                                PaddingValues(bottom = contentPadding.calculateBottomPadding())
                            } else {
                                contentPadding
                            }
                            // 首页内容整体上提一点，搜索框与卡片不要压着状态栏。
                            val immersiveTop = if (immersiveHomeBanner) {
                                (padding.calculateTopPadding() - 20.dp).coerceAtLeast(0.dp)
                            } else {
                                0.dp
                            }
                            when (tab) {
                                0 -> when (homeContent) {
                                    "netease" -> CloudHomePage(
                                        model = model,
                                        padding = homeContentPadding,
                                        login = { open("login") },
                                        onRecommended = { open("cloud_recommended") },
                                        onCharts = { open("cloud_charts") },
                                        immersiveTopPadding = immersiveTop,
                                        onReport = { open("cloud_report") },
                                    )
                                    "qq" -> QqHomePage(model, homeContentPadding, { open("qq_login") }, immersiveTop) {
                                        open("qq_charts")
                                    }
                                    "kugou" -> KugouHomePage(
                                        model = model,
                                        padding = homeContentPadding,
                                        login = { open("kugou_login") },
                                        immersiveTopPadding = immersiveTop,
                                        onCharts = { open("kugou_charts") },
                                    )
                                    else -> HomePage(
                                        model = model,
                                        library = checkNotNull(homeLibrary).value,
                                        padding = homeContentPadding,
                                        requestPermission = requestPermission,
                                        immersiveTopPadding = immersiveTop,
                                    )
                                }
                                1 -> CloudHubPage(
                                    model = model,
                                    padding = contentPadding,
                                    login = { open("login") },
                                    loginQq = { open("qq_login") },
                                    openFollows = { open("cloud_follows") },
                                    openReport = { open("cloud_report") },
                                    openPurchased = { open("cloud_purchased") },
                                    openQqPurchased = { open("qq_purchased") },
                                    openQqCharts = { open("qq_charts") },
                                    loginKugou = { open("kugou_login") },
                                    openKugouPurchased = { open("kugou_purchased") },
                                    openKugouCharts = { open("kugou_charts") },
                                    openLyricBookmarks = { open("lyric_bookmarks") },
                                    openPage = open,
                                    favoritesOnly = true,
                                )
                                2 -> SongsPage(
                                    model = model,
                                    padding = contentPadding,
                                    requestPermission = requestPermission,
                                    selectionMode = localSelectionMode,
                                    selectedKeys = localSelectedKeys,
                                    onEnterSelection = { song ->
                                        localSelectionMode = true
                                        localSelectedKeys = localSelectedKeys + song.key
                                    },
                                    onToggleSelect = { song ->
                                        localSelectedKeys = if (song.key in localSelectedKeys) {
                                            localSelectedKeys - song.key
                                        } else {
                                            localSelectedKeys + song.key
                                        }
                                    },
                                ) { secondary ->
                                    open(
                                        when (secondary) {
                                            0 -> "albums"
                                            1 -> "artists"
                                            2 -> "localPlaylists"
                                            else -> "lyric_bookmarks"
                                        },
                                    )
                                }
                                3 -> MyPage(model, contentPadding, open)
                                else -> HeartbeatPage(model, contentPadding, open)
                            }
                        }
                    }
                }
                pages.forEachIndexed { index, stackPage ->
                    key(index, stackPage) {
                        // 不 remember：主题里关闭一镜展开时会清空 entries，当前已打开的页面
                        // 也要立刻按无 entry 处理，返回时才能走经典滑动+淡出退出动画。
                        val entry = seamless.entries[index]
                        val isTop = index == pages.lastIndex
                        val revealing = isTop || closingIndex == index + 1
                        val coveredDynamic = !revealing && index == pages.lastIndex - 1 && (topEntry != null || backState.isSwiping)
                        val nestedSwipe = topEntry == null && !revealing &&
                            index == pages.lastIndex - 1 && backState.isSwiping
                        val coveredBlur by animateFloatAsState(when {
                            smoothMaterial -> 0f
                            revealing -> 0f
                            coveredDynamic -> 0f
                            else -> 8f
                        }, animationSpec = if (coveredDynamic) snap() else tween(252, easing = FastOutSlowInEasing))
                        val visible = remember { MutableTransitionState(false).apply { targetState = true } }
                        if (closingIndex == index) visible.targetState = false
                        val seamlessLyricEntry = stackPage == "lyricShare" && lyricShareTransition.active
                        AnimatedVisibility(visibleState = visible,
                            enter = if (entry != null || seamlessLyricEntry) EnterTransition.None else slideInHorizontally(tween(252, easing = FastOutSlowInEasing)) { it / 7 } + fadeIn(tween(189)),
                            exit = if (entry != null) ExitTransition.None else slideOutHorizontally(tween(240, easing = FastOutSlowInEasing)) { exitDirection * it / 5 } + fadeOut(tween(180)),
                            modifier = Modifier.fillMaxSize()) {
                            val transitionBlur by transition.animateFloat(transitionSpec = { tween(207, easing = FastOutSlowInEasing) }) { state ->
                                if (smoothMaterial || entry != null || seamlessLyricEntry || state == EnterExitState.Visible) 0f else 8f
                            }
                            val pageTransitionBlur = coveredBlur + transitionBlur
                            Box(Modifier.fillMaxSize()
                                .then(if (smoothMaterial || entry != null) Modifier else Modifier.graphicsLayer {
                                    val radiusDp = if (index == pages.lastIndex - 1 && topEntry != null) {
                                        8f * topEntry.progress.value.coerceIn(0f, 1f)
                                    } else if (nestedSwipe) {
                                        12f - 8f * (backState.gestureProgress / settings.maxBackProgress).coerceIn(0f, 1f)
                                    } else {
                                        pageTransitionBlur
                                    }
                                    renderEffect = if (radiusDp > .01f) {
                                        val r = radiusDp.dp.toPx()
                                        BlurEffect(r, r, TileMode.Clamp)
                                    } else null
                                })
                                .then(
                                if (isTop && entry == null && momentumOwner == (index to stackPage)) Modifier.momentumBackTransform(backState) else Modifier)) {
                                SeamlessPageFrame(
                                    entry,
                                    lightTransition = seamlessLightRoute(stackPage),
                                    heroTransition = stackPage.substringBefore(':') == "collection",
                                    speed = settings.seamlessSpeed,
                                    dim = settings.seamlessDim,
                                    tilt = settings.seamlessTilt,
                                    freezeWhenCovered = index < pages.lastIndex && topEntry != null,
                                ) {
                                    DetailPage(stackPage, model, if (isTop) dismissPage else ({}), open, isActive = isTop && closingIndex != index, onEnterOobe = onEnterOobe)
                                }
                            }
                        }
                    }
                }
                }
                }
                if (!railChrome) AuraBottomBar(selected, model, backdrop, Modifier.align(Alignment.BottomCenter).graphicsLayer {
                    val playerHide = ((playerExpansion - 0.08f) / 0.42f).coerceIn(0f, 1f)
                    val covered = playerHide >= 1f && searchProgress <= .001f && bannerOverviewProgress <= .001f && homeSidebarProgress <= .001f
                    alpha = if (covered) 0f else (1f - playerHide) * (1f - bannerOverviewProgress * 0.45f) * (1f - homeSidebarProgress * 0.25f)
                    val fullScreenBlurDp = (12f + settings.homeSidebar.fullScreenBlurOffset * 0.18f).coerceIn(0f, 28f)
                    val sidebarBlur = if (settings.homeSidebar.backdropBlur) homeSidebarProgress * fullScreenBlurDp else 0f
                    val radius = if (smoothMaterial) 0f else (searchProgress * searchBlurDp + bannerOverviewProgress * 18f + sidebarBlur).dp.toPx()
                    renderEffect = if (!covered && radius > .01f) BlurEffect(radius, radius, TileMode.Clamp) else null
                }.drawWithContent {
                    if (playerExpansion < 0.50f || searchProgress > .001f || bannerOverviewProgress > .001f || homeSidebarProgress > .001f) drawContent()
                },
                    searchVisible, { searchProgress }, secondaryProgress,
                    {
                        if (searchAnchor.width > 0f && searchReturnDepth == null && !closing) {
                            searchStateHolder.removeState("homeSearch")
                            searchRestored = false
                            model.onSearchOpened()
                            searchVisible = true
                            searchOpen = true
                        }
                    },
                    { if (!searchVisible && materialChromeExit < .01f) searchAnchor = it },
                    searchExitProgress = materialChromeExit, miuixBackdrop = navigationBackdrop,
                    tabs = navigationTabs)
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val radius = if (smoothMaterial) 0f else (bannerOverviewProgress * 18f).dp.toPx()
                            renderEffect = if (radius > .01f) BlurEffect(radius, radius, TileMode.Clamp) else null
                            alpha = 1f - bannerOverviewProgress * 0.35f
                        },
                ) {
                    btm.m.auraplayer.ui.player.PlayerHost(model, backdrop, miniVisible = !searchVisible,
                        navigationBackdrop = navigationBackdrop,
                        secondaryProgress = secondaryProgress,
                        chromeExitProgress = materialChromeExit,
                        restoreLyricsRequest = restoreLyricsRequest,
                        onExpansionProgress = { playerExpansion = it },
                        open = playerOpen, onOpenChange = { playerOpen = it }, openPage = openFromPlayer,
                        miniSurfaceVisible = !railChrome,
                        railStartRect = railMiniRect,
                        railMorph = railChrome,
                        // 播放器全屏铺满，不给左侧导航留位；导航在展开过程中淡出。
                        railInset = 0.dp)
                }

                // 展开时导航在前 20% 内淡到全透明，但仍留在组合树里，等动画结束再移除：
                // 否则会在展开中途触发布局重组，掉一帧看起来就像"跳一下才全屏"。
                if (railChrome && railPlayerHostVisible.value) {
                    // 挂载/从播放器回来时整列从左侧轻轻滑入：只动导航自己，列表保持原位，
                    // 避免为了"让位"去改内容内边距，那会让整页每帧重新布局、反而掉帧。
                    val railEnter = remember { Animatable(0f) }
                    LaunchedEffect(Unit) {
                        railEnter.animateTo(1f, spring(dampingRatio = .86f, stiffness = 380f, visibilityThreshold = .001f))
                    }
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .fillMaxHeight()
                            .zIndex(10f)
                            .graphicsLayer {
                                // 播放器从迷你胶囊长到全屏，导航在展开前 20% 内淡出，避免压在播放器上面。
                                val presence = railEnter.value
                                alpha = (1f - (playerExpansion / .2f).coerceIn(0f, 1f)) * presence
                                translationX = -14.dp.toPx() * (1f - presence)
                            }
                    ) {
                        LeftNavRail(
                            model = model,
                            song = railSong,
                            selected = selected.intValue,
                            tabs = navigationTabs,
                            onSelectTab = selectRailTab,
                            navigationStyle = settings.navigation,
                            backdrop = backdrop,
                            navigationBackdrop = navigationBackdrop,
                            playerExpansion = { playerExpansion },
                            onMiniAnchor = { railMiniRect = it },
                            onOpenPlayer = { playerOpen = true },
                            onSearch = {
                                if (searchAnchor.width > 0f && searchReturnDepth == null && !closing) {
                                    searchStateHolder.removeState("homeSearch")
                                    searchRestored = false
                                    model.onSearchOpened()
                                    searchVisible = true
                                    searchOpen = true
                                }
                            },
                            onSearchAnchor = { if (!searchVisible && materialChromeExit < .01f) searchAnchor = it },
                            sidebarEnabled = settings.homeSidebar.enabled,
                            onOpenSidebar = {
                                playerOpen = false
                                homeSidebarOpen = true
                            },
                            onOpenSettings = {
                                playerOpen = false
                                open("settings")
                            },
                            fit = railFitPlan,
                        )
                    }
                }
                HomeListeningSidebarOverlay(
                    model = model,
                    open = homeSidebarOpen && settings.homeSidebar.enabled,
                    dragProgress = if (settings.homeSidebar.enabled) ({ homeSidebarDragProgress }) else null,
                    miuixBackdrop = navigationBackdrop,
                    backdrop = backdrop,
                    onDismiss = { homeSidebarOpen = false },
                    onOpenSettings = { open("home_sidebar_settings") },
                    onProgress = { homeSidebarProgress = it },
                    rightAligned = railChrome,
                )
                if (searchPageBackdrop != null) {
                    val searchMaterial = searchConfig.material
                    val explicitLiquid = searchMaterial == SearchMaterial.LIQUID_GLASS
                    val searchNavigationStyle = if (explicitLiquid) NavigationStyle.LIQUID_GLASS.preferenceValue else settings.navigation
                    CompositionLocalProvider(
                        LocalToolbarBackdrop provides searchPageBackdrop,
                        LocalAdvancedMaterialEnabled provides (LocalAdvancedMaterialEnabled.current && searchMaterial != SearchMaterial.SOLID &&
                            (searchMaterial.glassMaterial ?: settings.appGlassMaterial) != btm.m.auraplayer.data.AppGlassMaterial.SOLID),
                        LocalAppGlassMaterial provides (searchMaterial.glassMaterial ?: settings.appGlassMaterial),
                        LocalLiquidGlassVersion provides LiquidGlassVersion.V26,
                        LocalAppUiStyle provides if (explicitLiquid) AppUiStyle.HYPER else LocalAppUiStyle.current,
                    ) {
                        val allowedScopes = searchConfig.effectiveSources(settings.cloudDisabled)
                        val showScopeTabs = model.cloudEnabled && allowedScopes.size > 1
                        val emptyHint = when {
                            !model.cloudEnabled || allowedScopes == setOf(btm.m.auraplayer.data.SearchContentScope.LOCAL) ->
                                tr("search_start_local_only", "搜索本地歌曲、艺术家或专辑")
                            allowedScopes == setOf(btm.m.auraplayer.data.SearchContentScope.CLOUD) ->
                                tr("search_start_cloud_only", "搜索云端歌曲、艺术家或专辑")
                            else -> tr("category_search_start", "搜索本地与酷狗歌曲、歌手或专辑")
                        }
                        val hits = model.searchHits
                        val hasMore = model.searchHasMore
                        val moreLabel = tr("load_more", "加载更多")
                        val results = remember(hits, hasMore, settings, backdrop, I18n.language) {
                            hits.map { hit ->
                                val songForMenu = hit.song?.takeIf {
                                    searchConfig.showResultMore &&
                                        hit.kind != btm.m.auraplayer.data.SearchCategory.ALBUM &&
                                        hit.kind != btm.m.auraplayer.data.SearchCategory.ARTIST
                                }
                                HomeSearchResult(
                                    key = hit.key,
                                    title = hit.title,
                                    description = hit.subtitle,
                                    scopes = searchCategoryLabel(hit.kind),
                                    artwork = hit.artwork,
                                    showVipBadge = hit.song?.shouldShowVipBadge(settings) == true,
                                    requiresService = false,
                                    onMore = songForMenu?.let { song ->
                                        {
                                            songActions = SongActionRequest(song, backdrop)
                                            songActionsOpen = true
                                        }
                                    },
                                    onClick = {
                                        model.openSearchHit(hit)
                                        val closeAfterPlayback = searchConfig.closeOnPlay && hit.kind in listOf(
                                            btm.m.auraplayer.data.SearchCategory.SONG,
                                            btm.m.auraplayer.data.SearchCategory.LYRICS,
                                            btm.m.auraplayer.data.SearchCategory.VOICE,
                                        )
                                        if (closeAfterPlayback) searchOpen = false
                                    },
                                )
                            }.let { items ->
                                if (hasMore) items + HomeSearchResult("more", moreLabel, "", "", requiresService = false, onClick = model::loadMoreSearch)
                                else items
                            }
                        }
                        searchStateHolder.SaveableStateProvider("homeSearch") {
                            HomeSearchOverlay(searchOpen, navigationStyle = searchNavigationStyle, anchorInWindow = searchAnchor,
                                config = searchConfig,
                                interactionEnabled = searchReturnDepth == null,
                                query = model.searchQuery, onQueryChange = { value ->
                                    model.search(value)
                                    if (settings.kugouOnly || settings.cloudSearchSource == "kugou") {
                                        model.updateKugouSuggestions(value)
                                    }
                                }, results = results, searching = model.searching,
                                showScopeTabs = showScopeTabs,
                                showCategoryTabs = searchConfig.showCategoryTabs,
                                autoFocus = searchConfig.autoFocusKeyboard && !searchRestored,
                                emptyHint = emptyHint,
                                searchHistory = if (searchConfig.historyEnabled) model.searchHistory else emptyList(),
                                onSubmitQuery = { model.recordSearchHistory() },
                                onSelectHistory = { term -> model.search(term); model.recordSearchHistory(term) },
                                suggestions = if (settings.kugouOnly || settings.cloudSearchSource == "kugou") model.kugouSuggestions else emptyList(),
                                onSelectSuggestion = { term ->
                                    model.search(term)
                                    model.recordSearchHistory(term)
                                },
                                onRemoveHistory = model::removeSearchHistoryItem,
                                onClearHistory = model::clearSearchHistory,
                                filterContent = { SearchFilters(model, searchNavigationStyle, enabled = searchOpen, forceInline = railChrome) },
                                enabled = true,
                                onDismiss = { searchOpen = false },
                                onClosed = {
                                    if (!searchOpen) {
                                        searchVisible = false
                                        searchProgress = 0f
                                    }
                                },
                                onProgress = { searchProgress = it },
                                railInset = if (railChrome) railWidth + 12.dp else 0.dp,
                            )
                        }
                    }
                }
                bannerOverviewRequest?.let { request ->
                    BannerOverviewOverlay(
                        request = request,
                        onProgress = { bannerOverviewProgress = it },
                        onClosed = {
                            bannerOverviewRequest = null
                            bannerOverviewProgress = 0f
                        },
                    )
                }
                PresetChangeGuard(model.app.effects)
                UpdateAvailableDialog(
                    show = pendingUpdate != null,
                    currentVersion = BuildConfig.VERSION_NAME,
                    latestVersion = pendingUpdate?.versionName.orEmpty(),
                    onDismiss = {
                        pendingUpdate = null
                        AppUpdateManager.startupUpdatePending = null
                    },
                    onViewUpdate = {
                        pendingUpdate = null
                        AppUpdateManager.startupUpdatePending = null
                        open("software_update")
                    },
                )
                WindowDialog(model.error != null, title = tr("notice", "提示"), summary = model.error, onDismissRequest = model::dismissError) {
                    GlassDialogButton(model::dismissError, Modifier.fillMaxWidth()) { Text(tr("ok", "确定")) }
                }
                songActions?.let { request -> key(request.song.key) {
                    CompositionLocalProvider(LocalDialogBackdrop provides (request.backdrop ?: backdrop)) {
                        SongActionsSheet(model, request, songActionsOpen, dismiss = { songActionsOpen = false },
                            onDismissFinished = { if (!songActionsOpen) songActions = null },
                            openPage = open)
                    }
                } }
                val activeLocalSelectedSongs = remember(model.sortedSongs, localSelectedKeys) {
                    model.sortedSongs.filter { it.key in localSelectedKeys }
                }
                BatchDeleteConfirmDialog(
                    show = localConfirmDelete && activeLocalSelectedSongs.isNotEmpty(),
                    title = tr("batch_block_songs_title", "屏蔽选中的 %d 首歌曲？").format(activeLocalSelectedSongs.size),
                    summary = tr(
                        "batch_block_songs_summary",
                        "屏蔽后这些歌曲将不会在本地音乐库中显示，你可以在“设置 - 音频 - 扫描 - 已屏蔽的歌曲”中随时取消屏蔽。",
                    ),
                    confirmLabel = tr("block_song_confirm_action", "屏蔽"),
                    onDismiss = { localConfirmDelete = false },
                    onConfirm = {
                        model.blockSongs(activeLocalSelectedSongs)
                        localConfirmDelete = false
                        localSelectionMode = false
                        localSelectedKeys = emptySet()
                    },
                )
                if (localPlaylistSheetMounted) {
                    CompositionLocalProvider(LocalDialogBackdrop provides backdrop) {
                        BatchPlaylistPickerSheet(
                            model = model,
                            songs = activeLocalSelectedSongs,
                            show = localPlaylistSheetOpen,
                            backdrop = backdrop,
                            dismiss = { localPlaylistSheetOpen = false },
                            onDismissFinished = { if (!localPlaylistSheetOpen) localPlaylistSheetMounted = false },
                            onCompleted = {
                                localSelectionMode = false
                                localSelectedKeys = emptySet()
                            },
                        )
                    }
                }
                }
                IosUsbVolumeHud(
                    effects = model.app.effects,
                    backdrop = usbHudBackdrop,
                    navigationStylePreference = settings.navigation,
                    onMountedChange = { usbHudMounted = it },
                )
                val activeThemePrimaryArgb = MiuixTheme.colorScheme.primary.toArgb()
                LaunchedEffect(activeThemePrimaryArgb) {
                    model.app.cutoutRingController.updateThemePrimaryColor(activeThemePrimaryArgb)
                    model.app.floatingLyricsController.updateThemePrimaryColor(activeThemePrimaryArgb)
                    model.app.hyperIslandLyricsController.updateThemePrimaryColor(activeThemePrimaryArgb)
                }
                // 播放进度只在协程内用 snapshotFlow 观察，避免进度每秒变化时让整个 AuraRoot 重组；
                // 这是冷启动流畅、页面越用越多后逐渐卡顿的主要来源之一。
                LaunchedEffect(model) {
                    snapshotFlow {
                        val song = model.current
                        PlaybackFallbackSnapshot(
                            song = song,
                            positionMs = model.position,
                            durationMs = model.duration,
                            isPlaying = model.playing,
                            playbackSpeed = model.playbackSpeed,
                        )
                    }.collect { snapshot ->
                        val song = snapshot.song
                        val lyricsSnapshot = if (song == null) null else FloatingLyricsPlaybackSnapshot(
                            song = song,
                            positionMs = snapshot.positionMs,
                            durationMs = snapshot.durationMs,
                            isPlaying = snapshot.isPlaying,
                            playbackSpeed = snapshot.playbackSpeed,
                        )
                        model.app.cutoutRingController.updateUiPlaybackFallback(
                            if (song == null) null else CutoutRingPlaybackSnapshot(
                                positionMs = snapshot.positionMs,
                                durationMs = snapshot.durationMs,
                                isPlaying = snapshot.isPlaying,
                                playbackSpeed = snapshot.playbackSpeed,
                                artworkUri = song.artwork,
                            ),
                        )
                        model.app.floatingLyricsController.updateUiPlaybackFallback(lyricsSnapshot)
                        model.app.hyperIslandLyricsController.updateUiPlaybackFallback(lyricsSnapshot)
                    }
                }
                InAppCutoutRingOverlay()
            }
        }
    }
}

private data class PlaybackFallbackSnapshot(
    val song: btm.m.auraplayer.data.Song?,
    val positionMs: Long,
    val durationMs: Long,
    val isPlaying: Boolean,
    val playbackSpeed: Float,
)

@Composable
private fun AnimatedMainTabs(
    tab: Int,
    displayOrder: List<Int> = emptyList(),
    verticalTransition: Boolean = false,
    transitionBlurEnabled: Boolean = true,
    startInsetOverride: Dp? = null,
    content: @Composable (Int) -> Unit,
) {
    val saveableTabs = rememberSaveableStateHolder()
    val mochi = usesMochiGlass()
    AnimatedContent(
        targetState = tab,
        transitionSpec = {
            // 方向要按底栏的视觉顺序算，否则排序后会出现「往反方向滑」。
            val from = displayOrder.indexOf(initialState).takeIf { it >= 0 } ?: initialState
            val to = displayOrder.indexOf(targetState).takeIf { it >= 0 } ?: targetState
            val direction = if (to >= from) 1 else -1
            // 出画距离从 1/3 收到 1/5、时长 240ms：原来出画太快，观感像掉帧。
            // 缩放会把页面缩到容器里，两侧露出底色，看起来就是白边；只保留位移+淡入淡出。
            // 回到「滑动 + 淡入淡出」的版本，并把过渡拉长、模糊加大：
            // 出画页先保持不透明，等滑走大半再淡出，配合逐帧 blur 把交叠期糊掉，残影就看不出来了。
            // 与设置页压栈完全同一套：入场 252ms 滑 1/7 + 189ms 淡入，出场 240ms 滑 1/5 + 180ms 淡出。
            val enter = if (verticalTransition) {
                slideInVertically(tween(252, easing = FastOutSlowInEasing)) { direction * it / 7 } +
                    fadeIn(tween(189, easing = FastOutSlowInEasing))
            } else {
                slideInHorizontally(tween(252, easing = FastOutSlowInEasing)) { direction * it / 7 } +
                    fadeIn(tween(189, easing = FastOutSlowInEasing))
            }
            val exit = if (verticalTransition) {
                slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { -direction * it / 5 } +
                    fadeOut(tween(180, easing = FastOutSlowInEasing))
            } else {
                slideOutHorizontally(tween(240, easing = FastOutSlowInEasing)) { -direction * it / 5 } +
                    fadeOut(tween(180, easing = FastOutSlowInEasing))
            }
            (enter togetherWith exit).using(SizeTransform(clip = true))
        },
        modifier = Modifier.fillMaxSize(),
        label = "mainTabNavigation",
    ) { visibleTab ->
        val tabBlur by transition.animateFloat(transitionSpec = { tween(207, easing = FastOutSlowInEasing) }) { state ->
            if (!transitionBlurEnabled || state == EnterExitState.Visible) 0f else 5f
        }
        saveableTabs.SaveableStateProvider(visibleTab) {
            val compositeHome = mochi && visibleTab == BottomNavigationTab.HOME.ordinal
            // Observe the animated radius in the layer so the page does not recompose each frame.
            Box(Modifier.fillMaxSize().graphicsLayer {
                val radius = tabBlur.dp.toPx()
                // The shell and glass sample one rasterized home tab. Keep the same layer
                // while the outgoing tab is still visible during the slide and blur.
                compositingStrategy = if (compositeHome) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                clip = radius > 0f
                renderEffect = if (clip) BlurEffect(radius, radius, TileMode.Clamp) else null
            }) {
                AuraWideCenteredBox(Modifier.fillMaxSize(), startInsetOverride = startInsetOverride) { content(visibleTab) }
            }
        }
    }
}

@Composable
private fun auraContentPadding(padding: PaddingValues, bottom: Int, extraStart: Dp = 0.dp): PaddingValues {
    // 左避让默认由 AppPage 容器统一给出；详情页把容器放开（背景铺满）时，
    // 由这里补回 rail 宽度，内容和背景各管一半。
    return PaddingValues(LocalAuraLayout.current.pageMargin + extraStart, padding.calculateTopPadding() + 4.dp,
        LocalAuraLayout.current.pageMargin, padding.calculateBottomPadding() + bottom.dp)
}

@Composable
private fun DetailPage(route: String, model: AuraViewModel, back: () -> Unit, open: (String) -> Unit, isActive: Boolean, onEnterOobe: () -> Unit = {}) {
    var presetTab by rememberSaveable { mutableIntStateOf(0) }
    var floatingLyricsMaterialTab by rememberSaveable {
        mutableIntStateOf(model.app.floatingLyrics.state.value.backgroundMaterial.ordinal)
    }
    var cloudTab by rememberSaveable { mutableIntStateOf(0) }
    var widgetTierTab by rememberSaveable { mutableIntStateOf(3) }
    var reportTab by rememberSaveable { mutableIntStateOf(0) }
    var reportRefreshNonce by rememberSaveable { mutableIntStateOf(0) }
    var chartsTab by rememberSaveable { mutableIntStateOf(0) }
    var qqChartsTab by rememberSaveable { mutableIntStateOf(0) }
    var purchasedTab by rememberSaveable { mutableIntStateOf(0) }
    var qqPurchasedTab by rememberSaveable { mutableIntStateOf(0) }
    var kugouChartsTab by rememberSaveable { mutableIntStateOf(0) }
    var kugouPurchasedTab by rememberSaveable { mutableIntStateOf(0) }
    val tagEditorExitGuard = LocalTagEditorExitGuard.current
    val destination = route.takeIf { it.startsWith("collection:") }?.substringAfter(':')?.toLongOrNull()?.let(model::collectionDestination)
    val albumInfoDestination = route.takeIf { it.substringBefore(':') in setOf("albumInfo", "artistInfo", "artistSongs", "artistAlbums", "artistSingles") }?.substringAfter(':')?.toLongOrNull()?.let(model::collectionDestination)
    val page = when {
        route.startsWith("tagEditor:") -> "tagEditor"
        route.startsWith("llm_translation_edit:") -> "llm_translation_edit"
        route.startsWith("song_credits:") -> "song_credits"
        route.startsWith("collection:") -> "collection"
        route.startsWith("spatial_cover_preview:") -> "spatial_cover_preview"
        route.startsWith("home_order:") -> "home_order"
        route.substringBefore(':') in setOf("albumInfo", "artistInfo", "artistSongs", "artistAlbums", "artistSingles") -> route.substringBefore(':')
        else -> route
    }
    val collection = destination?.collection ?: albumInfoDestination?.collection
    val catalog = collection?.isCatalog() == true
    val app = LocalContext.current.applicationContext as AuraApplication
    val nowPlayingConfig by app.nowPlaying.state.collectAsState()
    val activeCatalogDestination = destination ?: albumInfoDestination
    val activeCatalogTracks = activeCatalogDestination?.cloud?.songs ?: collection?.songs.orEmpty()
    val catalogMotionPath = rememberCatalogMotionCoverPath(
        collection = if (page in setOf("collection", "albumInfo") && catalog && !collection.isArtist()) collection else null,
        tracks = activeCatalogTracks,
        enabled = nowPlayingConfig.albumAnimatedCover,
    )
    val catalogAlbumRecordLabel = rememberCatalogAlbumRecordLabel(
        collection = if (page in setOf("collection", "albumInfo") && catalog && !collection.isArtist()) collection else null,
        tracks = activeCatalogTracks,
        catalogArtist = activeCatalogDestination?.cloud?.catalog?.artist,
        cloudLoading = activeCatalogDestination?.cloud?.loading == true,
        enabled = nowPlayingConfig.appleMusicAlbumRecordLabel,
    )
    val artistCatalogMedia = rememberCatalogArtistMedia(
        collection = if (page in setOf("collection", "artistInfo") && catalog && collection.isArtist()) collection else null,
        needLogo = page == "collection" && nowPlayingConfig.artistWordmarkLogo,
        needArtwork = nowPlayingConfig.appleMusicArtistArtwork,
        needMotionVideo = page in setOf("collection", "artistInfo") && nowPlayingConfig.artistAnimatedCover,
    )
    val effectiveCollection = if (collection != null && page in setOf("collection", "artistInfo") && collection.isArtist() &&
        nowPlayingConfig.appleMusicArtistArtwork && !artistCatalogMedia.artworkUrl.isNullOrBlank()
    ) {
        collection.copy(artwork = artistCatalogMedia.artworkUrl)
    } else {
        collection
    }
    val immersiveAlbumCatalog = shouldShowImmersiveAlbumHero(
        isArtist = effectiveCollection?.isArtist() == true,
        albumAnimatedCoverEnabled = nowPlayingConfig.albumAnimatedCover,
        motionVideoPath = catalogMotionPath,
    )
    val catalogTopBarTint = if (effectiveCollection != null && (page in setOf("albumInfo", "artistInfo") || (page == "collection" && (effectiveCollection.isArtist() || immersiveAlbumCatalog)))) {
        btm.m.auraplayer.ui.player.rememberCatalogPlayerThemeTokens(
            artwork = effectiveCollection.artwork,
            config = nowPlayingConfig,
            fallbackDarkSurface = MiuixTheme.colorScheme.surface.luminance() < .5f,
            forceHeroSurface = effectiveCollection.isArtist() || immersiveAlbumCatalog,
        ).surface
    } else null
    val title = when (page) {
        "tagEditor" -> tr("tag_editor", "标签编辑器")
        "settings" -> tr("settings", "设置")
        "appearance_settings" -> tr("appearance", "外观")
        "cloud_settings" -> tr("cloud", "云端")
        "local_settings" -> tr("local", "本地")
        "search_settings" -> tr("category_search_title", "搜索")
        "home_sidebar_settings" -> tr("home_sidebar", "首页侧边栏")
        "desktop_widget_settings" -> tr("desktop_widgets", "桌面小部件")
        "theme" -> tr("theme_color", "主题与颜色")
        "navigation_material" -> tr("nav_material_title", "材质参数调整")
        "alive_material" -> tr("alive_material_title", "Alive 材质")
        "login" -> tr("netease", "网易云音乐")
        "qq_login" -> tr("qq_music", "QQ音乐")
        "home_order" -> tr("home_section_order", "首页排序")
        "switch_user", "qq_switch_user" -> tr("switch_user", "切换账号")
        "cloud_recommended" -> tr("recommended_playlists", "推荐歌单")
        "cloud_charts", "qq_charts", "kugou_charts" -> tr("charts", "排行榜")
        "kugou_recommended" -> tr("recommended_playlists", "推荐歌单")
        "cloud_follows" -> tr("my_follows", "我的关注")
        "cloud_report" -> tr("listening_report", "听歌报告")
        "cloud_purchased", "qq_purchased", "kugou_purchased" -> tr("purchased_music", "已购")
        "kugou_login" -> tr("kugou_music", "酷狗概念版")
        "downloads" -> tr("downloaded_music", "已下载的音乐")
        "audio_effects" -> tr("audio_effects", "音效")
        "effect_library" -> tr("preset_library", "预设库与调音")
        "effect_custom" -> tr("custom", "自定义")
        "effect_online" -> tr("online_presets", "在线预设库")
        "audio_settings" -> tr("audio_settings", "音频")
        "blocked_songs" -> tr("blocked_songs", "已屏蔽的歌曲")
        "artist_album_settings" -> tr("artist_and_album", "艺术家与专辑")
        "llm_translation" -> tr("llm_translation", "大模型翻译")
        "llm_translation_cache" -> tr("llm_translation_cache", "翻译缓存")
        "llm_raw_output_history" -> tr("llm_raw_history_title", "历史输出")
        "llm_translation_edit" -> tr("llm_edit_lines", "编辑译文")
        "llm_auto_language_rules" -> tr("llm_auto_rules_title", "自动翻译语言规则")
        "song_credits" -> tr("production_team", "制作团队")
        "now_playing_settings" -> tr("now_playing_page", "正在播放界面")
        "lyrics_settings" -> tr("lyrics", "歌词")
        "lyric_library" -> tr("lyric_library", "歌词库")
        "floating_lyrics" -> tr("floating_lyrics_title", "悬浮歌词")
        "floating_lyrics_material" -> tr("floating_lyrics_material_title", "背景材质参数调整")
        "island_lyrics" -> tr("island_lyrics_title", "超级岛歌词")
        "aura_sing" -> tr("aura_sing_title", "Aura Sing")
        "aura_sing_downloads" -> tr("spatial_model_downloads", "模型下载")
        "aura_sing_cache" -> tr("aura_sing_cache_title", "伴奏与人声分离缓存")
        "spatial_cover_downloads" -> tr("spatial_model_downloads", "模型下载")
        "spatial_cover_cache" -> tr("spatial_cover_cache_title", "空间封面数据缓存")
        "cutout_ring" -> tr("cutout_ring", "挖孔光环")
        "rear_screen" -> tr("rear_screen", "背屏")
        "about" -> tr("about", "关于")
        "diagnostics" -> tr("diagnostics_center", "诊断与导出")
        "performance_monitor" -> tr("performance_monitor", "性能统计")
        "software_update" -> tr("software_update", "软件更新")
        "update_log" -> tr("update_log", "更新日志")
        "donate" -> tr("donate", "捐赠")
        "localPlaylists" -> tr("playback_lists", "播放列表")
        "lyric_bookmarks" -> tr("lyric_bookmarks", "歌词收藏夹")
        "albums" -> tr("albums", "专辑")
        "artists" -> tr("artists", "艺术家")
        "collection" -> collection?.title.orEmpty()
        "albumInfo", "artistInfo" -> collection?.title.orEmpty()
        "artistSongs" -> tr("top_songs", "热门歌曲")
        "artistAlbums" -> tr("albums", "专辑")
        "artistSingles" -> tr("singles_and_eps", "单曲与EP")
        "directory" -> model.directory?.title.orEmpty()
        else -> legalTitle(page)
    }
    if (page == "tagEditor") {
        val uri = Uri.decode(route.substringAfter(':'))
        TagEditorPage(model, model.localSong(uri), { if (!tagEditorExitGuard.intercept(route)) back() }, isActive)
        return
    }
    if (page == "lyricShare") {
        LyricShareRoute(model, back, isActive, onOpenBookmarks = { open("lyric_bookmarks") })
        return
    }
    if (page == "lyric_bookmarks") {
        LyricBookmarksPage(model = model, back = back, open = open)
        return
    }
    if (page == "lyric_library") {
        LyricLibraryPage(model = model, back = back)
        return
    }
    if (page == "spatial_cover_preview") {
        val key = route.substringAfter(':')
        SpatialCoverPreviewPage(key, back)
        return
    }
    if (page == "llm_translation_cache") {
        LlmTranslationCachePage(
            model = model,
            back = back,
            open = open,
            isActive = isActive,
        )
        return
    }
    if (page == "llm_raw_output_history") {
        LlmRawOutputHistoryPage(
            model = model,
            back = back,
            isActive = isActive,
        )
        return
    }
    if (page == "llm_translation_edit") {
        val cacheKey = Uri.decode(route.substringAfter(':'))
        LlmTranslationLineEditorRoute(
            cacheKey = cacheKey,
            model = model,
            back = back,
        )
        return
    }
    val detailContext = LocalContext.current
    val playlistPage = page == "collection" && !catalog && effectiveCollection != null
    val playlistSearchSupported = playlistPage
    val playlistRevision = model.history.revision
    val playlistSortRevision = model.playlistSort.revision
    val playlistCloud = destination?.cloud
    val isNeteaseCloudDrive = playlistPage && playlistCloud?.source == NETEASE_CLOUD_DRIVE_SOURCE
    val selectCloudUploadFiles = if (isNeteaseCloudDrive) {
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), model::uploadFilesToNeteaseCloud)
    } else null
    val playlistSortOrder = if (playlistPage && effectiveCollection != null) {
        remember(effectiveCollection.key, playlistSortRevision) {
            model.playlistSortOrder(effectiveCollection.key)
        }
    } else SongSort.DEFAULT
    val localPlaylist = if (playlistPage && effectiveCollection != null) {
        remember(effectiveCollection.key, playlistRevision) {
            model.history.playlists().find { "playlist:${it.id}" == effectiveCollection.key }
        }
    } else null
    val isLocalUserPlaylist = localPlaylist != null
    val isOwnedCloudPlaylist = playlistPage && model.isOwnedNeteasePlaylist(playlistCloud)
    val isDailyCollection = effectiveCollection?.key == "cloud:daily"
    val playlistRawTracks = remember(
        playlistPage,
        localPlaylist,
        model.songs,
        playlistCloud?.songs,
        effectiveCollection?.songs,
    ) {
        when {
            !playlistPage || effectiveCollection == null -> emptyList()
            localPlaylist != null -> {
                // 只有本地用户歌单才需要全曲库索引；云端歌单已带 songs 时不再白建一遍 associateBy。
                val byKey = model.songs.associateBy { it.key }
                localPlaylist.songKeys.mapNotNull(byKey::get).distinctBy { it.key }
            }
            playlistCloud?.songs != null -> playlistCloud.songs.distinctBy { it.key }
            else -> {
                val source = effectiveCollection.songs
                if (source.all { it.cloud }) source.distinctBy { it.key }
                else {
                    val visible = model.songs.mapTo(HashSet(model.songs.size)) { it.key }
                    source.filter { it.cloud || it.key in visible }.distinctBy { it.key }
                }
            }
        }
    }
    var playlistReverseOrder by remember(effectiveCollection?.key) { mutableStateOf(false) }
    val playlistSortedTracks = remember(playlistRawTracks, playlistSortOrder, playlistReverseOrder) {
        val sorted = playlistSortOrder.applyToPlaylist(playlistRawTracks)
        if (playlistReverseOrder) sorted.reversed() else sorted
    }
    val playlistCoverUri = if (playlistPage && effectiveCollection != null) {
        remember(effectiveCollection.key, effectiveCollection.artwork, destination?.cloud?.songs, model.songs, playlistRevision) {
            resolvePlaylistCoverUri(model, effectiveCollection, destination?.cloud)
        }
    } else ""
    // 兜底预取封面主色：没走卡片 onPress 的入口（榜单、目录页等）在页面组合时就开始取色，
    // 展开落地后直接命中缓存，不必落地后再解码 + 跑 9 路颜色动画。
    val coverPrefetchContext = LocalContext.current
    LaunchedEffect(playlistCoverUri) {
        if (playlistCoverUri.isNotBlank()) prefetchHomeBannerTheme(coverPrefetchContext, playlistCoverUri)
    }
    // 歌单一镜展开期间不启动封面取色/9 路颜色动画，等 entry.settled 落地后再算；
    // 尾段只预热材质，不再顺带解码取色抢帧。
    val seamlessSettled = LocalSeamlessSettled.current
    val playlistHeroTheme = if (playlistPage) rememberHomeBannerTheme(playlistCoverUri, enabled = seamlessSettled) else null
    var playlistAddSongs by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistSearchQuery by rememberSaveable { mutableStateOf("") }
    var playlistSearchExpanded by rememberSaveable { mutableStateOf(false) }
    var settingsSearchQuery by rememberSaveable { mutableStateOf("") }
    var settingsSearchExpanded by rememberSaveable { mutableStateOf(false) }
    val playlistDisplayedTracks = remember(playlistSortedTracks, playlistSearchQuery) {
        filterPlaylistSongs(playlistSortedTracks, playlistSearchQuery)
    }
    var playlistSelectionMode by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistSelectedKeys by remember(effectiveCollection?.key) { mutableStateOf<Set<String>>(emptySet()) }
    var playlistConfirmDelete by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistDeleting by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistDownloadSheetOpen by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistDownloadSheetMounted by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistAddSheetOpen by remember(effectiveCollection?.key) { mutableStateOf(false) }
    var playlistAddSheetMounted by remember(effectiveCollection?.key) { mutableStateOf(false) }
    val selectedPlaylistSongs = remember(playlistDisplayedTracks, playlistSelectedKeys) {
        playlistDisplayedTracks.filter { it.key in playlistSelectedKeys }
    }
    val closePlaylistSelection = {
        playlistSelectionMode = false
        playlistSelectedKeys = emptySet()
        Unit
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val closePlaylistSearch = {
        playlistSearchExpanded = false
        playlistSearchQuery = ""
        keyboard?.hide()
        Unit
    }
    val closeSettingsSearch = {
        settingsSearchExpanded = false
        settingsSearchQuery = ""
        keyboard?.hide()
        Unit
    }
    BackHandler(
        enabled = playlistPage && playlistSelectionMode,
        onBack = closePlaylistSelection,
    )
    BackHandler(
        enabled = playlistSearchSupported && !playlistSelectionMode && (playlistSearchExpanded || playlistSearchQuery.isNotEmpty()),
        onBack = closePlaylistSearch,
    )
    BackHandler(
        enabled = page == "settings" && (settingsSearchExpanded || settingsSearchQuery.isNotEmpty()),
        onBack = closeSettingsSearch,
    )
    val playlistToolbarBottomPadding = model.settings.value.navigationOffsetDp.coerceAtLeast(0).dp +
        if (model.current != null) {
            PlayerNavigationGeometry.miniHeight + PlayerNavigationGeometry.bottomSpacing + 14.dp
        } else {
            0.dp
        }
    AppPage(title, back, showLargeTitle = page != "about" && page != "collection" && (!catalog || page in setOf("artistSongs", "artistAlbums", "artistSingles")),
        actions = {
            if (page == "cloud_report") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { reportRefreshNonce++ }
            } else if (page == "cloud_charts") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { model.refreshCloudCharts(force = true) }
            } else if (page == "qq_charts") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { model.refreshQqCharts(force = true) }
            } else if (page == "kugou_charts") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { model.refreshKugouCharts(force = true) }
            } else if (page == "cloud_purchased") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { model.refreshCloudPurchased(force = true) }
            } else if (page == "qq_purchased") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { model.refreshQq() }
            } else if (page == "kugou_purchased") {
                GlassToolbarIconButton(MiuixIcons.Symbol.Refresh.toImageVector(), tr("refresh", "刷新")) { model.refreshKugou() }
            } else if (playlistPage && effectiveCollection != null) {
                if (selectCloudUploadFiles != null && model.cloudEnabled &&
                    model.account != null && model.neteaseCloudUploadProgress == null
                ) {
                    GlassToolbarIconButton(
                        MiuixIcons.Symbol.UploadCloud.toImageVector(),
                        tr("netease_cloud_upload", "上传到音乐云盘"),
                    ) { selectCloudUploadFiles.launch(arrayOf("audio/*")) }
                }
                PlaylistToolbarMenu(
                    model = model,
                    isLocalUserPlaylist = isLocalUserPlaylist,
                    cloud = playlistCloud,
                    isDailyCollection = isDailyCollection,
                    tracks = playlistDisplayedTracks,
                    sortOrder = playlistSortOrder,
                    reverseOrder = playlistReverseOrder,
                    onToggleReverse = { playlistReverseOrder = !playlistReverseOrder },
                    onAddSongs = { playlistAddSongs = true },
                    onEnterMultiSelect = {
                        playlistSelectionMode = true
                        playlistSelectedKeys = emptySet()
                    },
                    onSelectSort = { sort ->
                        model.setPlaylistSortOrder(effectiveCollection.key, sort)
                    },
                )
            }
        },
        floatingToolbarPosition = ToolbarPosition.BottomCenter,
        floatingToolbar = {
            if (playlistPage && effectiveCollection != null) {
                val showDownload = playlistCloud?.playlist?.provider != PROVIDER_QQ &&
                    playlistCloud?.playlist?.provider != PROVIDER_KUGOU &&
                    (playlistCloud != null || playlistDisplayedTracks.any { it.netease })
                val downloadEnabled = selectedPlaylistSongs.any { it.netease }
                val showDelete = isLocalUserPlaylist || isOwnedCloudPlaylist
                SongMultiSelectFloatingToolbar(
                    visible = playlistSelectionMode,
                    hasTracks = playlistDisplayedTracks.isNotEmpty(),
                    selectedCount = selectedPlaylistSongs.size,
                    showDownload = showDownload,
                    downloadEnabled = downloadEnabled,
                    showDelete = showDelete,
                    busy = playlistDeleting || model.downloadBusy,
                    bottomPadding = playlistToolbarBottomPadding,
                    onSelectAll = {
                        val allKeys = playlistDisplayedTracks.mapTo(linkedSetOf()) { it.key }
                        val allSelected = allKeys.isNotEmpty() && allKeys.all { it in playlistSelectedKeys }
                        playlistSelectedKeys = if (allSelected) emptySet() else allKeys
                    },
                    onDownload = {
                        playlistDownloadSheetMounted = true
                        playlistDownloadSheetOpen = true
                    },
                    onDelete = { playlistConfirmDelete = true },
                    onAddToQueue = {
                        if (model.enqueueAll(selectedPlaylistSongs)) {
                            Toast.makeText(
                                detailContext,
                                tr("added_to_queue_count", "已添加 %d 首歌曲到播放队列").format(selectedPlaylistSongs.size),
                                Toast.LENGTH_SHORT,
                            ).show()
                            closePlaylistSelection()
                        }
                    },
                    onAddToPlaylist = {
                        playlistAddSheetMounted = true
                        playlistAddSheetOpen = true
                    },
                    onClose = closePlaylistSelection,
                    onUpload = if (model.showLocalCloudUpload && playlistDisplayedTracks.any { !it.cloud }) ({
                        if (model.uploadLocalSongsToNetease(selectedPlaylistSongs)) closePlaylistSelection()
                    }) else null,
                    uploadEnabled = selectedPlaylistSongs.any { !it.cloud } && model.neteaseCloudUploadProgress == null,
                )
            }
        },
        header = {
            when (page) {
                "settings" -> PlaylistHeaderSearchBar(
                    query = settingsSearchQuery,
                    expanded = settingsSearchExpanded,
                    onQueryChange = { settingsSearchQuery = it },
                    onExpandedChange = { expanded ->
                        settingsSearchExpanded = expanded
                        if (!expanded) settingsSearchQuery = ""
                    },
                    onSearch = { keyboard?.hide() },
                    placeholder = tr("settings_search_hint", "搜索设置项"),
                )
                "effect_library" -> SoftGlassHeaderTabs(listOf(tr("builtin_presets", "内置预设"), tr("user_presets", "用户预设")), presetTab) { presetTab = it }
                "floating_lyrics_material" -> SoftGlassHeaderTabs(
                    listOf(
                        tr("floating_lyrics_material_solid", "纯色"),
                        tr("floating_lyrics_material_blur", "模糊"),
                    ),
                    floatingLyricsMaterialTab.coerceIn(0, btm.m.auraplayer.data.FloatingLyricsBackgroundMaterial.entries.lastIndex),
                ) { floatingLyricsMaterialTab = it }
                "cloud_settings" -> {
                    val kugouOnly = model.settings.value.kugouOnly
                    val cloudTabs = if (kugouOnly) {
                        listOf(tr("cloud_tab_general", "通用"), tr("kugou_music", "酷狗概念版"))
                    } else {
                        listOf(
                            tr("cloud_tab_general", "通用"),
                            tr("netease", "网易云音乐"),
                            tr("qq_music", "QQ音乐"),
                            tr("kugou_music", "酷狗概念版"),
                        )
                    }
                    val displayCloudTab = if (kugouOnly) {
                        if (cloudTab == 3) 1 else 0
                    } else {
                        cloudTab.coerceIn(0, cloudTabs.lastIndex)
                    }
                    SoftGlassHeaderTabs(cloudTabs, displayCloudTab) {
                        cloudTab = if (kugouOnly) {
                            if (it == 1) 3 else 0
                        } else {
                            it
                        }
                    }
                }
                "desktop_widget_settings" -> SoftGlassHeaderTabs(
                    tabs = listOf("2 × 1", "2 × 2", "4 × 1", "4 × 2", "4 × 3", "4 × 4"),
                    selected = widgetTierTab,
                    widthScale = 1f,
                    scrollable = true,
                ) { widgetTierTab = it }
                "cloud_report" -> SoftGlassHeaderTabs(
                    listOf(tr("report_day", "日"), tr("report_week", "周"), tr("report_month", "月"), tr("report_year", "年")),
                    reportTab,
                ) { reportTab = it }
                "cloud_purchased" -> SoftGlassHeaderTabs(
                    listOf(tr("purchased_albums", "数字专辑"), tr("purchased_songs", "已购单曲")),
                    purchasedTab,
                ) { purchasedTab = it }
                "qq_purchased" -> SoftGlassHeaderTabs(
                    listOf(tr("purchased_albums", "数字专辑"), tr("purchased_songs", "已购单曲")),
                    qqPurchasedTab,
                ) { qqPurchasedTab = it }
                "kugou_purchased" -> SoftGlassHeaderTabs(
                    listOf(tr("purchased_albums", "数字专辑"), tr("purchased_songs", "已购单曲")),
                    kugouPurchasedTab,
                ) { kugouPurchasedTab = it }
                "cloud_charts" -> SoftGlassHeaderTabs(
                    tabs = listOf(
                        tr("charts_tab_all", "全部"),
                        tr("charts_group_featured", "精选榜"),
                        tr("charts_group_genre", "曲风榜"),
                        tr("charts_group_global", "全球榜"),
                        tr("charts_group_language", "语种榜"),
                    ),
                    selected = chartsTab,
                    widthScale = 1f,
                    scrollable = true,
                ) { chartsTab = it }
                "qq_charts" -> SoftGlassHeaderTabs(
                    tabs = listOf(tr("charts_tab_all", "全部")) + model.qqCharts.map { qqChartGroupTitle(it.title) },
                    selected = qqChartsTab.coerceAtMost(model.qqCharts.size),
                    widthScale = 1f,
                    scrollable = true,
                ) { qqChartsTab = it }
                // 排行榜只有一组数据，不显示只有「全部」一项的筛选条。
                "kugou_charts" -> Unit
                "collection" -> if (playlistSearchSupported) {
                    Column(Modifier.fillMaxWidth()) {
                        if (destination?.cloud?.source == "rank") {
                            SoftGlassHeaderTabs(
                                listOf(tr("rank_week", "最近一周"), tr("rank_all", "所有时间")),
                                if (model.listeningRankWeek) 0 else 1,
                                onSelected = { model.changeListeningRankPeriod(it == 0) },
                            )
                        }
                        PlaylistHeaderSearchBar(
                            query = playlistSearchQuery,
                            expanded = playlistSearchExpanded,
                            onQueryChange = { playlistSearchQuery = it },
                            onExpandedChange = { expanded ->
                                playlistSearchExpanded = expanded
                                if (!expanded) playlistSearchQuery = ""
                            },
                            onSearch = { keyboard?.hide() },
                        )
                    }
                }
            }
        },
        useLegacyTopBarBackdrop = page == "about",
        topBarTint = catalogTopBarTint ?: playlistHeroTheme?.topBarTint,
        overlay = {
            if (playlistPage && effectiveCollection != null) {
                val backdrop = LocalDialogBackdrop.current
                BatchDeleteConfirmDialog(
                    show = playlistConfirmDelete && selectedPlaylistSongs.isNotEmpty(),
                    title = tr("batch_remove_from_playlist_title", "从歌单移除选中的 %d 首歌曲？").format(selectedPlaylistSongs.size),
                    summary = if (isLocalUserPlaylist) {
                        tr("batch_remove_local_playlist_summary", "只会从当前歌单移除，不会删除本地音频文件。")
                    } else {
                        tr("batch_remove_cloud_playlist_summary", "确认将选中的歌曲从该云端歌单中移除吗？")
                    },
                    confirmLabel = tr("delete", "删除"),
                    busy = playlistDeleting,
                    onDismiss = { playlistConfirmDelete = false },
                    onConfirm = {
                        if (localPlaylist != null) {
                            model.removeSongsFromLocalPlaylist(localPlaylist.id, selectedPlaylistSongs.mapTo(hashSetOf()) { it.key })
                            playlistConfirmDelete = false
                            closePlaylistSelection()
                        } else if (playlistCloud != null && isOwnedCloudPlaylist) {
                            playlistDeleting = true
                            model.removeSongsFromCloudPlaylist(playlistCloud.playlist, selectedPlaylistSongs) { success ->
                                playlistDeleting = false
                                if (success) {
                                    playlistConfirmDelete = false
                                    closePlaylistSelection()
                                } else {
                                    Toast.makeText(
                                        detailContext,
                                        tr("playlist_remove_failed", "移除失败，请重试"),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        }
                    },
                )
                if (playlistDownloadSheetMounted) {
                    BatchDownloadQualitySheet(
                        model = model,
                        songs = selectedPlaylistSongs,
                        show = playlistDownloadSheetOpen,
                        backdrop = backdrop,
                        dismiss = { playlistDownloadSheetOpen = false },
                        onDismissFinished = { if (!playlistDownloadSheetOpen) playlistDownloadSheetMounted = false },
                        onComplete = { succeeded, failed ->
                            val message = when {
                                succeeded > 0 && failed == 0 -> tr("batch_download_started", "已开始下载 %d 首歌曲").format(succeeded)
                                succeeded > 0 && failed > 0 -> tr("batch_download_partial", "已开始下载 %d 首，%d 首失败").format(succeeded, failed)
                                else -> tr("download_unavailable", "下载失败，此音质可能需要会员或购买，请选择其他音质重试")
                            }
                            Toast.makeText(detailContext, message, Toast.LENGTH_SHORT).show()
                            if (succeeded > 0) closePlaylistSelection()
                        },
                    )
                }
                if (playlistAddSheetMounted) {
                    BatchPlaylistPickerSheet(
                        model = model,
                        songs = selectedPlaylistSongs,
                        show = playlistAddSheetOpen,
                        backdrop = backdrop,
                        dismiss = { playlistAddSheetOpen = false },
                        onDismissFinished = { if (!playlistAddSheetOpen) playlistAddSheetMounted = false },
                        onCompleted = closePlaylistSelection,
                    )
                }
            }
        },
        pageBackground = when {
            page == "settings" || page.endsWith("_settings") || page in setOf(
                "theme", "navigation_material", "alive_material", "kugou_login",
                "floating_lyrics", "island_lyrics", "cutout_ring", "rear_screen", "llm_translation",
            ) -> ({
                PageBackgroundLayer(
                    mode = model.settings.value.pageBackgroundMode,
                    customColor = model.settings.value.pageBackgroundColor,
                    coverArtwork = model.current?.artwork.orEmpty(),
                    previewCustomColor = model.settings.previewPageBackgroundColor,
                    modifier = Modifier.matchParentSize(),
                )
            })
            page in setOf("albumInfo", "artistInfo") && effectiveCollection != null -> ({ AlbumInfoBackground(effectiveCollection, Modifier.matchParentSize()) })
            catalog && page !in setOf("artistSongs", "artistAlbums", "artistSingles") -> ({
                CatalogBackground(
                    collection = effectiveCollection,
                    modifier = Modifier.matchParentSize(),
                    nowPlayingConfig = nowPlayingConfig,
                    immersiveAlbum = immersiveAlbumCatalog,
                )
            })
            playlistHeroTheme != null -> ({
                Box(Modifier.matchParentSize().background(playlistHeroTheme.surfaceColor))
            })
            page == "about" -> ({ AboutMaterialBackground(Modifier.matchParentSize(), model.settings.value.dynamicColorEnabled) })
            else -> null
        }) { padding, _ ->
        val chromeSpace = if (model.current != null && page !in CHROME_HIDDEN_ROUTES) {
            104 + model.settings.value.navigationOffsetDp.coerceAtLeast(0)
        } else 28
        val contentPadding = auraContentPadding(padding, chromeSpace)
        when (page) {
            "settings" -> SettingsPage(
                model = model,
                padding = contentPadding,
                open = open,
                searchQuery = settingsSearchQuery,
                searchExpanded = settingsSearchExpanded,
                onDismissSearch = closeSettingsSearch,
            )
            "appearance_settings" -> AppearanceSettingsPage(model, contentPadding, open)
            "kugou_login" -> {
                LaunchedEffect(Unit) { cloudTab = 3 }
                CloudSettingsPage(model, contentPadding, 3, open)
            }
            "cloud_settings" -> {
                val highlightController = LocalSettingsHighlight.current
                val highlightTarget = highlightController?.current
                LaunchedEffect(highlightTarget?.nonce) {
                    when (highlightTarget?.targetId) {
                        // 云端设置只剩「通用 / 酷狗概念版」两页（索引 3 承载酷狗）。
                        "cloud_kugou_account" -> {
                            cloudTab = 3
                            highlightController.consume(highlightTarget.nonce)
                        }
                    }
                }
                CloudSettingsPage(model, contentPadding, cloudTab, open)
            }
            "local_settings" -> LocalSettingsPage(model, contentPadding)
            "search_settings" -> SearchSettingsPage(model, contentPadding)
            "home_sidebar_settings" -> HomeSidebarSettingsPage(model, contentPadding)
            "desktop_widget_settings" -> DesktopWidgetSettingsPage(model, contentPadding, widgetTierTab)
            "theme" -> ThemePage(model, contentPadding)
            "navigation_material" -> NavigationMaterialPage(model, contentPadding)
            "alive_material" -> AliveMaterialPage(model, contentPadding)
            "login" -> LoginPage(model, contentPadding, open)
            "qq_login" -> QqMusicPage(model, contentPadding, open)
            "home_order" -> HomeOrderPage(
                model = model,
                target = when (route.substringAfter(':', "")) {
                    "qq" -> btm.m.auraplayer.data.HomeSectionTarget.QQ
                    "kugou" -> btm.m.auraplayer.data.HomeSectionTarget.KUGOU
                    else -> btm.m.auraplayer.data.HomeSectionTarget.NETEASE
                },
                padding = contentPadding,
            )
            "switch_user" -> SwitchUserPage(model, contentPadding)
            "qq_switch_user" -> SwitchUserPage(model, contentPadding, isQq = true)
            "cloud_recommended" -> CloudRecommendedPage(model, contentPadding)
            "kugou_recommended" -> KugouRecommendedPage(model, contentPadding)
            "cloud_charts" -> CloudChartsPage(model, contentPadding, chartsTab)
            "qq_charts" -> CloudChartsPage(model, contentPadding, qqChartsTab, isQq = true)
            "kugou_charts" -> CloudChartsPage(model, contentPadding, kugouChartsTab, isKugou = true)
            "kugou_recommended" -> {
                LaunchedEffect(Unit) { if (model.kugouRecommended.isEmpty()) model.refreshKugou() }
                KugouRecommendedPage(model, contentPadding)
            }
            "cloud_follows" -> CloudFollowsPage(model, contentPadding)
            "cloud_report" -> NeteaseListenReportPage(model, contentPadding, reportTab, reportRefreshNonce) { open("login") }
            "cloud_purchased" -> CloudPurchasedPage(model, contentPadding, purchasedTab, isQq = false)
            "qq_purchased" -> CloudPurchasedPage(model, contentPadding, qqPurchasedTab, isQq = true)
            "kugou_purchased" -> CloudPurchasedPage(model, contentPadding, kugouPurchasedTab, isKugou = true)
            "downloads" -> DownloadedMusicPage(model, contentPadding)
            "audio_effects" -> AudioEffectsPage(model, contentPadding, isActive, open)
            "effect_library" -> PresetLibraryPage(contentPadding, presetTab, open)
            "effect_custom" -> CustomEffectsPage(contentPadding)
            "audio_settings" -> AudioPreferencesPage(model, contentPadding, open)
            "blocked_songs" -> BlockedSongsPage(model, contentPadding)
            "aura_sing" -> AuraSingPage(contentPadding, isActive, open)
            "aura_sing_downloads" -> AuraSingDownloadsPage(contentPadding)
            "aura_sing_cache" -> AuraSingCachePage(contentPadding)
            "effect_online" -> Box(Modifier.fillMaxSize().padding(contentPadding))
            "artist_album_settings" -> ArtistAlbumSettingsPage(contentPadding)
            "llm_translation" -> LlmTranslationSettingsPage(model, contentPadding, open)
            "llm_auto_language_rules" -> LlmAutoLanguageRulesPage(contentPadding)
            "song_credits" -> route.substringAfter(':').takeIf(String::isNotBlank)?.let { songKey ->
                SongCreditsPage(songKey, model, contentPadding)
            }
            "now_playing_settings" -> NowPlayingSettingsPage(contentPadding, open)
            "lyrics_settings" -> LyricsSettingsPage(contentPadding, open)
            "floating_lyrics" -> FloatingLyricsSettingsPage(contentPadding, open)
            "island_lyrics" -> HyperIslandLyricsSettingsPage(contentPadding)
            "floating_lyrics_material" -> FloatingLyricsMaterialPage(
                model = model,
                padding = contentPadding,
                material = btm.m.auraplayer.data.FloatingLyricsBackgroundMaterial.entries[
                    floatingLyricsMaterialTab.coerceIn(
                        0,
                        btm.m.auraplayer.data.FloatingLyricsBackgroundMaterial.entries.lastIndex,
                    ),
                ],
            )
            "spatial_cover_downloads" -> SpatialCoverDownloadsPage(contentPadding)
            "spatial_cover_cache" -> SpatialCoverCachePage(contentPadding, open)
            "cutout_ring" -> CutoutRingSettingsPage(contentPadding)
            "rear_screen" -> RearScreenSettingsPage(contentPadding)
            "about" -> AboutPage(model, contentPadding, open, onEnterOobe)
            "diagnostics" -> DiagnosticsPage(model, contentPadding, open)
            "performance_monitor" -> PerformanceMonitorPage(model, contentPadding)
            "crash_logs" -> CrashLogPage(contentPadding)
            "software_update" -> SoftwareUpdatePage(contentPadding, open)
            "update_log" -> UpdateLogPage(contentPadding)
            "donate" -> DonatePage(contentPadding)
            "localPlaylists" -> LocalPlaylistsPage(model, contentPadding)
            "albums" -> AlbumsArtistsPage(model, contentPadding, 0)
            "artists" -> AlbumsArtistsPage(model, contentPadding, 1)
            "collection" -> if (effectiveCollection != null && destination != null) {
                if (catalog) CatalogDetailPage(
                    model = model,
                    padding = contentPadding,
                    collection = effectiveCollection,
                    cloud = destination.cloud,
                    destinationId = destination.id,
                    open = open,
                    nowPlayingConfig = nowPlayingConfig,
                    motionVideoPath = catalogMotionPath,
                    artistLogoUrl = artistCatalogMedia.logoUrl,
                    artistMotionVideoPath = artistCatalogMedia.motionVideoPath,
                    appleMusicRecordLabel = catalogAlbumRecordLabel,
                )
                else CollectionPage(
                    model = model,
                    padding = PaddingValues(bottom = contentPadding.calculateBottomPadding()),
                    collection = effectiveCollection,
                    cloud = destination.cloud,
                    searchQuery = playlistSearchQuery,
                    searchExpanded = playlistSearchExpanded,
                    immersiveTopPadding = padding.calculateTopPadding(),
                    bannerTheme = playlistHeroTheme,
                    addToPlaylist = playlistAddSongs,
                    onDismissAddToPlaylist = { playlistAddSongs = false },
                    sortOrder = playlistSortOrder,
                    reverseOrder = playlistReverseOrder,
                    selectionMode = playlistSelectionMode,
                    selectedKeys = playlistSelectedKeys,
                    onEnterSelection = { song ->
                        playlistSelectionMode = true
                        playlistSelectedKeys = playlistSelectedKeys + song.key
                    },
                    onToggleSelect = { song ->
                        playlistSelectedKeys = if (song.key in playlistSelectedKeys) {
                            playlistSelectedKeys - song.key
                        } else {
                            playlistSelectedKeys + song.key
                        }
                    },
                    onResetSortToDefault = {
                        model.setPlaylistSortOrder(effectiveCollection.key, SongSort.DEFAULT)
                    },
                    providedRawTracks = playlistRawTracks,
                    providedTracks = playlistSortedTracks,
                    providedFilteredTracks = playlistDisplayedTracks,
                )
            }
            "artistSongs", "artistAlbums", "artistSingles" -> if (collection != null && albumInfoDestination != null) {
                ArtistContentsPage(
                    model = model,
                    padding = contentPadding,
                    collection = collection,
                    cloud = albumInfoDestination.cloud,
                    mode = when (page) {
                        "artistAlbums" -> ArtistContentMode.ALBUMS
                        "artistSingles" -> ArtistContentMode.SINGLES_EPS
                        else -> ArtistContentMode.SONGS
                    },
                )
            }
            "albumInfo" -> if (collection != null && albumInfoDestination != null) AlbumInfoPage(model, contentPadding, collection, albumInfoDestination.cloud, catalogAlbumRecordLabel, catalogMotionPath)
            "artistInfo" -> if (effectiveCollection != null && albumInfoDestination != null) ArtistInfoPage(contentPadding, effectiveCollection, albumInfoDestination.cloud, artistCatalogMedia.motionVideoPath)
            "directory" -> DirectoryPage(model, contentPadding)
            else -> LegalPage(page, contentPadding)
        }
    }
}

internal fun shouldHideStatusBar(
    mode: btm.m.auraplayer.playback.StatusBarHideMode,
    playerCoveringBars: Boolean,
    isLandscape: Boolean,
): Boolean = when (mode) {
    btm.m.auraplayer.playback.StatusBarHideMode.NEVER -> false
    btm.m.auraplayer.playback.StatusBarHideMode.ALWAYS -> true
    btm.m.auraplayer.playback.StatusBarHideMode.NOW_PLAYING_ONLY -> playerCoveringBars
    btm.m.auraplayer.playback.StatusBarHideMode.LANDSCAPE_ONLY -> isLandscape
}

private val CHROME_HIDDEN_ROUTES = setOf("navigation_material", "alive_material", "floating_lyrics_material", "lyricShare", "about", "spatial_cover_preview")

internal fun shouldHideBottomChrome(pages: List<String>, closingIndex: Int): Boolean {
    val topIndex = pages.lastIndex
    if (topIndex < 0) return false
    val routeKey = { r: String -> r.substringBefore(':') }
    val topHidesChrome = routeKey(pages[topIndex]) in CHROME_HIDDEN_ROUTES && closingIndex != topIndex
    val revealingHiddenUnderlay = topIndex >= 1 && closingIndex == topIndex && routeKey(pages[topIndex - 1]) in CHROME_HIDDEN_ROUTES
    return topHidesChrome || revealingHiddenUnderlay
}

/** Original HyperChanger BottomBar geometry and search-exit animation. */
internal fun bottomNavigationTabLabel(tab: BottomNavigationTab): String = when (tab) {
    BottomNavigationTab.HOME -> tr("home", "首页")
    BottomNavigationTab.CLOUD -> tr("favorites", "收藏")
    BottomNavigationTab.LOCAL -> tr("local", "本地")
    BottomNavigationTab.MY -> tr("my", "我的")
    BottomNavigationTab.GUESS -> tr("heartbeat", "心动")
}

@Composable
internal fun AuraBottomBar(selected: MutableIntState, model: AuraViewModel, backdrop: com.kyant.backdrop.Backdrop,
    modifier: Modifier, searchMounted: Boolean, searchProgress: () -> Float, secondaryProgress: () -> Float,
    onSearch: () -> Unit, onPositioned: (Rect) -> Unit,
    navigationStyle: String = model.settings.value.navigation, searchExitProgress: Float = 0f,
    miuixBackdrop: MiuixBackdrop? = null,
    tabs: List<BottomNavigationTab> = model.settings.value.visibleBottomNavigationTabs()) {
    val settings = model.settings.value
    // 底栏必须保持实时背景采样：一镜转场期间如果断开 backdrop，白色底栏会非常明显。
    val effectiveMiuixBackdrop = miuixBackdrop
    val liquid = navigationStyle == "liquid_glass"
    val smooth = navigationStyle == NavigationStyle.SMOOTH.preferenceValue
    val hyperGlass = navigationStyle == NavigationStyle.HYPER_OS.preferenceValue
    val alive = navigationStyle == NavigationStyle.ALIVE.preferenceValue
    val aliveMaterial = rememberAliveMaterial()
    val aliveDark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val view = LocalView.current
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val barHeight = btm.m.auraplayer.ui.player.PlayerNavigationGeometry.barHeight
    val navExit = { maxOf(searchPhase(searchProgress(), 0f, .65f), secondaryProgress()) }
    val tabIds = tabs.map { it.ordinal }
    val labels = tabs.map {
        bottomNavigationTabLabel(it)
    }
    val onSelect: (Int) -> Unit = { index ->
        if (!searchMounted && secondaryProgress() < .01f) selected.intValue = tabIds[index]
    }
    val navSelected = remember { mutableIntStateOf(0) }
    navSelected.intValue = tabIds.indexOf(selected.intValue).coerceAtLeast(0)
    BoxWithConstraints(Modifier.offset(y = -settings.navigationOffsetDp.dp).then(modifier).fillMaxWidth().height(100.dp + navInset)) {
        val buttonSize = barHeight
        val gap = btm.m.auraplayer.ui.player.PlayerNavigationGeometry.searchGap
        // Reserve the same outer insets and gap as the original; measure the real pill width.
        val externalButtons = buttonSize + gap
        val barWidth = btm.m.auraplayer.ui.player.PlayerNavigationGeometry.bodyWidth(maxWidth)
        val shift = -externalButtons / 2
        val right = maxWidth / 2 + barWidth / 2 + shift
        val centerY = maxHeight - navInset - (8f * .82f).dp - barHeight / 2
        val widthFactor = if (liquid) barWidth.value / ((maxWidth.value - 28f) * .53f * .82f * 1.10f)
            else barWidth.value / (maxWidth.value * .53f * .82f)
        val heightFactor = if (liquid) barHeight.value / 64f else .95f
        val dimensions = NavigationScaleSettings.Settings(widthEnabled = true, widthHundredths = ((widthFactor - 1f) * 10000f).roundToInt(),
            heightEnabled = true, heightHundredths = ((heightFactor - 1f) * 10000f).roundToInt())
        val accent by animateColorAsState(MiuixTheme.colorScheme.primary, tween(420, easing = FastOutSlowInEasing))
        Box(Modifier.fillMaxSize().graphicsLayer {
            val exit = navExit()
            translationX = shift.toPx()
            translationY = exit * (barHeight + navInset + 24.dp).toPx() + if (liquid) .44.dp.toPx() else 0f
            alpha = 1f - exit
            clip = exit > 0f && exit < .999f
            val radius = (exit * 10f).dp.toPx()
            // 流畅材质不做导航退场模糊，避免额外 RenderEffect 采样。
            renderEffect = if (clip && !smooth) BlurEffect(radius, radius, TileMode.Clamp) else null
        }.drawWithContent {
            if (navExit() < .999f) drawContent()
        }) {
        key(tabIds) {
                if (smooth) {
                    SmoothNavigationBar(
                        tabIds = tabIds,
                        labels = labels,
                        selectedIndex = navSelected.intValue,
                        labelMode = LabelMode.fromPreference(settings.labels),
                        width = barWidth,
                        height = barHeight,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = navInset + PlayerNavigationGeometry.bottomSpacing),
                        onSelect = onSelect,
                    )
                } else if (alive || hyperGlass) {
                    HyperOsGlassNavigation(
                        tabIds = tabIds,
                        labels = labels,
                        selectedIndex = navSelected.intValue,
                        labelMode = LabelMode.fromPreference(settings.labels),
                        height = barHeight,
                        backdrop = effectiveMiuixBackdrop,
                        accent = accent,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = navInset + PlayerNavigationGeometry.bottomSpacing)
                            .width(barWidth)
                            .then(
                                if (alive) {
                                    Modifier.aliveOptics(
                                        radius = barHeight / 2,
                                        material = aliveMaterial,
                                        dark = aliveDark,
                                        pressGrowth = 0f,
                                        rubberBand = true,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                        onSelect = onSelect,
                    )
                } else {
                    CustomNavigation(view, tabs = labels.mapIndexed { index, label ->
                        HostTab(label, "aura.${tabIds[index]}") { onSelect(index) }
                    }, selectedIndex = navSelected, blurRadius = if (liquid) 3 else 18, labelMode = settings.labels,
                        navigationStyle = navigationStyle, advancedMaterial = LocalAdvancedMaterialEnabled.current, colorMode = settings.theme,
                        accentColorOverride = accent, material = rememberModuleNavigationMaterial(navigationStyle),
                        dimensionScale = dimensions, liquidBottomSpacingDp = 7, onHostPreDraw = {}, backdropOverride = backdrop,
                        tabIconContent = { index, color -> AuraTabIcon(tabIds.getOrElse(index) { index }, color) })
                }
            }
        }
        if (!searchMounted) {
            // Opaque glass layers clip their own Modifier.shadow. Paint the lift
            // as a sibling at the bar level so the home search orb always reads
            // as floating, matching the initial navigation-bar design.
            val searchLeft = right + gap
            val searchTop = centerY - buttonSize / 2
            val searchExit = searchExitProgress * (barHeight + navInset + 24.dp)
            // Same 2dp tight elevation as the soft navigation bar; the old
            // full-screen radial canvas spread a grey cloud around the orb.
            // 流畅材质没有阴影/光晕，跳过搜索按钮的投影画布。
            if (!smooth) SearchOrbElevation(
                left = searchLeft,
                top = searchTop + searchExit,
                size = buttonSize,
                dark = aliveDark,
            )
            SearchRoundButton(
            backdrop, buttonSize, false, 0f,
            if (alive) NavigationStyle.HYPER_OS.preferenceValue else navigationStyle,
            icon = appleMusicTabIcon(4),
            miuixBackdrop = miuixBackdrop,
            forceSoftSurface = LocalAdvancedMaterialEnabled.current,
            drawShadow = false,
            // The button's padded motion layer leaves room for glass deformation and
            // shadows. A blur on this fixed-size anchor clips them even at radius zero.
            motionAlpha = 1f - searchExitProgress,
            motionBlur = if (smooth) 0.dp else (searchExitProgress * 10f).dp,
            modifier = Modifier.offset(right + gap, centerY - buttonSize / 2).graphicsLayer {
                translationY = searchExitProgress * (barHeight + navInset + 24.dp).toPx()
            }.then(
                if (alive) {
                    Modifier.aliveOptics(
                        radius = buttonSize / 2,
                        material = aliveMaterial,
                        dark = aliveDark,
                        pressGrowth = aliveMaterial.pressGrowth,
                    )
                } else {
                    Modifier
                },
            ).onGloballyPositioned { onPositioned(it.boundsInWindow()) },
            enabled = searchExitProgress < .01f, onClick = onSearch)
        }
    }
}

/**
 * 流畅材质底部导航：纯色半透明胶囊 + 纯色选中块，不采样背景、不做模糊、
 * 不使用阴影/内晕光/高光/跟手光，也不运行任何渲染 Effect 动画。
 */
@Composable
private fun SmoothNavigationBar(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    labelMode: LabelMode,
    width: Dp,
    height: Dp,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit,
) {
    val view = LocalView.current
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < .5f
    val container = if (dark) Color(0xFF1E1E1E).copy(alpha = .82f) else Color(0xFFF7F7F7).copy(alpha = .88f)
    val selectedPill = scheme.primary.copy(alpha = if (dark) .22f else .14f)
    val selectedInk = scheme.primary
    val idleInk = scheme.onSurface.copy(alpha = .66f)
    Box(
        modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(height / 2))
            .background(container)
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            tabIds.forEachIndexed { index, id ->
                val selected = index == selectedIndex
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) selectedPill else Color.Transparent)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                            onSelect(index)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val tint = if (selected) selectedInk else idleInk
                    if (labelMode == LabelMode.ICON_ONLY) {
                        AuraTabIcon(id, tint)
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            if (labelMode != LabelMode.TEXT_ONLY) AuraTabIcon(id, tint)
                            Text(
                                labels.getOrElse(index) { "" },
                                color = tint,
                                fontSize = if (labelMode == LabelMode.TEXT_ONLY) 13.sp else 10.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}
