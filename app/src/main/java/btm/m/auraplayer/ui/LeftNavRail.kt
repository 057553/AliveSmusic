// SPDX-License-Identifier: GPL-3.0-or-later
package btm.m.auraplayer.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Path
import kotlinx.coroutines.launch
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.R
import btm.m.auraplayer.data.BottomNavigationTab
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.ui.drawMaterialFollowLight
import btm.m.auraplayer.ui.materialOptics
import btm.m.auraplayer.ui.miuixHyperGlassSurface
import btm.m.auraplayer.ui.rememberModuleNavigationMaterial
import btm.m.auraplayer.ui.withMaterialShadow
import btm.m.auraplayer.ui.rememberMiuixBackdropFromKyant
import btm.m.auraplayer.ui.navigation.HyperOsGlassNavigation
import btm.m.auraplayer.ui.softGlassSurface
import btm.m.auraplayer.ui.navigation.LabelMode
import btm.m.auraplayer.ui.navigation.NavigationStyle
import btm.m.auraplayer.ui.navigation.alive.aliveOptics
import btm.m.auraplayer.ui.navigation.alive.rememberAliveMaterial
import btm.m.auraplayer.ui.navigation.appleMusicTabIcon
import btm.m.auraplayer.ui.navigation.withNavigationHighlight
import btm.m.auraplayer.ui.player.Cover
import btm.m.auraplayer.ui.player.PlayerButton
import btm.m.auraplayer.ui.player.PlayerNavigationGeometry
import btm.m.auraplayer.ui.player.miniPlayerMaterial
import com.kyant.backdrop.Backdrop
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop

/**
 * 竖向 Rail。
 *
 * 页签条是按手机底栏那套材质原生竖着画的（图标保持正向、默认只显示图标），滑块弹簧、拖拽跟随、
 * 跟手光、按压反馈全部保留；迷你胶囊与圆钮直接复用手机底栏的玻璃材质，采样来源就是导航栏背景。
 *
 * 高度自适应（手机横屏 / 矮屏平板）：先压迷你胶囊，再整列等比缩小（尺寸与间距同比例，间距保持平均），
 * 仍不够时改成左右双栏：左列导航（搜索、页签条、工具），第二列整条迷你播放器。
 */
private val RAIL_HORIZONTAL_PADDING = 12.dp
private val RAIL_VERTICAL_PADDING = 10.dp
private val RAIL_NAV_THICKNESS = PlayerNavigationGeometry.barHeight
private val RAIL_MINI_THICKNESS = PlayerNavigationGeometry.miniHeight
internal val RAIL_COLUMN_WIDTH = RAIL_HORIZONTAL_PADDING * 2 + RAIL_MINI_THICKNESS
private val RAIL_GAP = 10.dp
/** 工具钮（侧边栏 / 设置）之间的间距，比组间距再大一点，避免两颗钮黏在一起。 */
private val RAIL_TOOL_GAP = 18.dp
/** 每个页签沿列方向的高度，对应手机底栏里一个槽位的宽度。 */
private val RAIL_TAB_SLOT = 62.dp
/** 迷你胶囊最短 / 最长长度；两者之间所有剩余高度都给它，工具钮因此落在最底部。 */
private val RAIL_MINI_MIN = 168.dp
/** 压缩迷你胶囊时的下限：再矮封面与播放/下一首按钮就放不下了。 */
private val RAIL_MINI_TIGHT = 144.dp
private val RAIL_MINI_MAX = 420.dp
/** 双栏模式下两列之间的间距。 */
private val RAIL_TWO_COLUMN_GAP = 10.dp
/** 单列整体缩小允许的最小比例，低于它就不是「小一点」而是点不准了，改用双栏。 */
private const val RAIL_MIN_SINGLE_SCALE = 0.72f
/** 双栏再缩的比例下限；低于它只可能是分屏等极端高度，退回可滚动兜底。 */
private const val RAIL_MIN_TWO_COLUMN_SCALE = 0.56f

internal enum class RailFitMode { SINGLE, TWO_COLUMN, SCROLL }

internal data class RailFitPlan(
    val mode: RailFitMode,
    val scale: Float,
    val navThickness: Dp,
    val miniThickness: Dp,
    val tabSlot: Dp,
    val gap: Dp,
    val toolGap: Dp,
    val miniLength: Dp,
    val totalWidth: Dp,
)

internal fun computeRailFitPlan(
    screenHeight: Dp,
    statusBarTop: Dp,
    tabCount: Int,
    tools: Int,
): RailFitPlan {
    val tabN = tabCount.coerceAtLeast(1)
    val toolN = tools.coerceAtLeast(1)
    val available = (screenHeight - statusBarTop - RAIL_VERTICAL_PADDING * 2).coerceAtLeast(1.dp)

    val toolGroup = RAIL_NAV_THICKNESS * toolN + RAIL_TOOL_GAP * (toolN - 1)
    val strip = RAIL_TAB_SLOT * tabN
    val fixed = RAIL_NAV_THICKNESS + strip + toolGroup
    val gaps = RAIL_GAP * 4

    fun single(scale: Float, mini: Dp, mode: RailFitMode = RailFitMode.SINGLE) = RailFitPlan(
        mode = mode,
        scale = scale,
        navThickness = RAIL_NAV_THICKNESS * scale,
        miniThickness = RAIL_MINI_THICKNESS * scale,
        tabSlot = RAIL_TAB_SLOT * scale,
        gap = RAIL_GAP * scale,
        toolGap = RAIL_TOOL_GAP * scale,
        miniLength = mini,
        totalWidth = RAIL_HORIZONTAL_PADDING * 2 + maxOf(RAIL_MINI_THICKNESS, RAIL_NAV_THICKNESS) * scale,
    )

    // 1) 高度充裕：迷你胶囊吃掉固定件和 4 段等距间距之外的全部高度（原有行为不变）。
    // 2) 高度略紧：先压迷你胶囊，其余尺寸与间距保持原样。
    val slack = available - fixed - gaps
    if (slack >= RAIL_MINI_MIN) {
        return single(1f, slack.coerceAtMost(RAIL_MINI_MAX))
    }
    if (slack >= RAIL_MINI_TIGHT) {
        return single(1f, slack)
    }

    // 3) 还不够：整列等比缩小，所有尺寸与间距乘同一个系数，间距仍然平均。
    val singleBase = fixed + gaps + RAIL_MINI_TIGHT
    val singleScale = available.value / singleBase.value
    if (singleScale >= RAIL_MIN_SINGLE_SCALE) {
        return single(singleScale, RAIL_MINI_TIGHT * singleScale)
    }

    // 4) 双栏：左列是导航（搜索、页签条、工具），第二列放整条迷你播放器，各自占满高度。
    val twoColumnBase = fixed + RAIL_GAP * 3
    val twoScale = (available.value / twoColumnBase.value).coerceAtMost(1f)
    if (twoScale >= RAIL_MIN_TWO_COLUMN_SCALE) {
        val navWidth = RAIL_NAV_THICKNESS * twoScale
        return RailFitPlan(
            mode = RailFitMode.TWO_COLUMN,
            scale = twoScale,
            navThickness = navWidth,
            miniThickness = RAIL_MINI_THICKNESS,
            tabSlot = RAIL_TAB_SLOT * twoScale,
            gap = RAIL_GAP * twoScale,
            toolGap = RAIL_TOOL_GAP * twoScale,
            miniLength = available.coerceIn(RAIL_MINI_TIGHT, RAIL_MINI_MAX),
            totalWidth = RAIL_HORIZONTAL_PADDING * 2 + navWidth + RAIL_TWO_COLUMN_GAP + RAIL_MINI_THICKNESS,
        )
    }

    // 5) 极端高度（分屏 / 超矮横屏）：按最小可读比例排布，并保留纵向滚动兜底。
    return single(RAIL_MIN_TWO_COLUMN_SCALE, RAIL_MINI_TIGHT * RAIL_MIN_TWO_COLUMN_SCALE, RailFitMode.SCROLL)
}

@Composable
internal fun LeftNavRail(
    model: AuraViewModel,
    song: Song?,
    selected: Int,
    tabs: List<BottomNavigationTab>,
    onSelectTab: (Int) -> Unit,
    navigationStyle: String,
    backdrop: Backdrop,
    navigationBackdrop: MiuixBackdrop? = null,
    playerExpansion: () -> Float,
    onMiniAnchor: (Rect) -> Unit,
    onOpenPlayer: () -> Unit,
    onSearch: () -> Unit,
    onSearchAnchor: (Rect) -> Unit,
    sidebarEnabled: Boolean,
    onOpenSidebar: () -> Unit,
    onOpenSettings: () -> Unit,
    fit: RailFitPlan,
) {
    val mini: @Composable (Modifier) -> Unit = { modifier ->
        RailMiniCapsule(
            model = model,
            song = song,
            navigationStyle = navigationStyle,
            backdrop = backdrop,
            navigationBackdrop = navigationBackdrop,
            thickness = fit.miniThickness,
            length = fit.miniLength,
            scale = if (fit.mode == RailFitMode.TWO_COLUMN) 1f else fit.scale,
            onOpenPlayer = onOpenPlayer,
            anchor = onMiniAnchor,
            modifier = modifier.graphicsLayer {
                val expansion = playerExpansion().coerceIn(0f, 1f)
                alpha = 1f - expansion * 0.94f
                val s = 1f - expansion * 0.08f
                scaleX = s
                scaleY = s
            },
        )
    }
    val searchOrb: @Composable () -> Unit = {
        RailSearchOrb(
            backdrop = backdrop,
            navigationStyle = navigationStyle,
            navigationBackdrop = navigationBackdrop,
            size = fit.navThickness,
            anchor = onSearchAnchor,
            onClick = onSearch,
        )
    }
    val tabStrip: @Composable () -> Unit = {
        RailTabStrip(
            tabs = tabs,
            selected = selected,
            backdrop = backdrop,
            navigationStyle = navigationStyle,
            navigationBackdrop = navigationBackdrop,
            slot = fit.tabSlot,
            thickness = fit.navThickness,
            scale = fit.scale,
            onSelectTab = onSelectTab,
        )
    }
    val toolsGroup: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(fit.toolGap),
        ) {
            if (sidebarEnabled) {
                RailCircleButton(
                    icon = SidebarMenuIcon,
                    description = tr("listening_archive", "听歌档案"),
                    backdrop = backdrop,
                    navigationStyle = navigationStyle,
                    navigationBackdrop = navigationBackdrop,
                    size = fit.navThickness,
                    iconSize = 24.dp * fit.scale,
                    onClick = onOpenSidebar,
                )
            }
            RailCircleButton(
                icon = MiuixIcons.Symbol.Settings.toImageVector(),
                description = tr("settings", "设置"),
                backdrop = backdrop,
                navigationStyle = navigationStyle,
                navigationBackdrop = navigationBackdrop,
                size = fit.navThickness,
                iconSize = 24.dp * fit.scale,
                // 横屏 Rail 的设置页不使用一镜展开，直接走经典页面切换，避免卡片快照转场崩溃。
                onClick = onOpenSettings,
            )
        }
    }

    Box(
        Modifier
            .width(fit.totalWidth)
            .fillMaxHeight()
            .statusBarsPadding()
            .padding(horizontal = RAIL_HORIZONTAL_PADDING, vertical = RAIL_VERTICAL_PADDING),
    ) {
        if (fit.mode == RailFitMode.TWO_COLUMN) {
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(RAIL_TWO_COLUMN_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier.width(fit.navThickness).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(fit.gap),
                ) {
                    searchOrb()
                    tabStrip()
                    Spacer(Modifier.weight(1f))
                    toolsGroup()
                }
                mini(Modifier)
            }
        } else {
            val scrollable = fit.mode == RailFitMode.SCROLL
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(fit.gap),
            ) {
                mini(Modifier)
                searchOrb()
                tabStrip()
                if (!scrollable) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(fit.toolGap))
                toolsGroup()
            }
        }
    }
}

/**
 * 迷你播放器：竖向长胶囊。封面在上、竖排歌词在中、播放/下一首在下；
 * 外壳沿用手机迷你条那套玻璃（导航栏背景采样），所以观感和底栏一致。
 */
@Composable
private fun RailMiniCapsule(
    model: AuraViewModel,
    song: Song?,
    navigationStyle: String,
    backdrop: Backdrop,
    navigationBackdrop: MiuixBackdrop?,
    thickness: Dp,
    length: Dp,
    scale: Float,
    onOpenPlayer: () -> Unit,
    anchor: (Rect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(thickness / 2)
    val coverSize = (thickness - 18.dp * scale).coerceAtLeast(16.dp * scale)

    Box(
        modifier
            .width(thickness)
            .height(length)
            .then(Modifier.onGloballyPositioned { anchor(it.boundsInWindow()) })
            .clip(shape)
            .miniPlayerMaterial(
                backdrop = backdrop,
                style = navigationStyle,
                shape = shape,
                expansion = 0f,
                navigationBackdrop = navigationBackdrop,
            )
            .clickable(onClick = onOpenPlayer),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 7.dp * scale, vertical = 9.dp * scale),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (song != null) {
                Cover(song.artwork, Modifier.size(coverSize), 13.dp * scale)
            } else {
                Box(
                    Modifier
                        .size(coverSize)
                        .clip(RoundedCornerShape(13.dp * scale))
                        .background(scheme.onSurfaceVariantSummary.copy(alpha = 0.12f)),
                )
            }
            Spacer(Modifier.height(8.dp * scale))
            RailVerticalLyric(model, Modifier.weight(1f).fillMaxWidth(), scale)
            Spacer(Modifier.height(2.dp * scale))
            // 胶囊只有 60dp 宽，两颗按钮竖着放才有够大的点击区。
            PlayerButton(
                if (model.playbackRequested) R.drawable.ic_player_pause else R.drawable.ic_player_play,
                tr("play", "播放"),
                scheme.onSurface, 19.dp * scale, 28.dp * scale, model::togglePlayback,
            )
            PlayerButton(
                R.drawable.ic_player_next,
                tr("next_track", "下一首"),
                scheme.onSurface, 17.dp * scale, 26.dp * scale, model::next,
            )
        }
    }
}

/**
 * 竖排歌词：一句一列，一个字一格沿 Rail 方向从上往下排。
 * 换句时新的一列从下方滑入、旧的一列向上滑出（不做滚动字幕）。
 */
@Composable
private fun RailVerticalLyric(model: AuraViewModel, modifier: Modifier, scale: Float = 1f) {
    val scheme = MiuixTheme.colorScheme
    val lines = model.lyrics
    if (lines.isEmpty()) {
        val only = model.currentLyricLine
        if (only.isNotBlank()) {
            RailVerticalLine(only, scheme.onSurface, modifier, scale)
        }
        return
    }

    val current by remember(lines) {
        derivedStateOf { lines.indexOfLast { it.start <= model.position }.coerceAtLeast(0) }
    }

    AnimatedContent(
        targetState = current,
        modifier = modifier,
        transitionSpec = {
            (slideInVertically(tween(260)) { it } + fadeIn(tween(200))).togetherWith(
                slideOutVertically(tween(260)) { -it } + fadeOut(tween(150)),
            )
        },
        label = "railLyricLine",
    ) { index ->
        RailVerticalLine(
            text = lines.getOrNull(index)?.text?.trim().orEmpty(),
            color = scheme.onSurface,
            modifier = Modifier.fillMaxSize(),
            scale = scale,
        )
    }
}

/** 把一句歌词拆成单字竖排；字多时自动收窄字距，仍放不下就用省略号收尾。 */
@Composable
private fun RailVerticalLine(text: String, color: Color, modifier: Modifier, scale: Float = 1f) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        if (text.isEmpty()) return@BoxWithConstraints
        val available = maxHeight
        val s = scale.coerceIn(0.5f, 1f)
        val maxCell = 17.dp * s
        val minCell = 11.dp * s
        // 胶囊长度被压得很短时剩余高度连一个字都放不下：宁可不画，也不让字形溢出压到封面/按钮上。
        if (available < minCell) return@BoxWithConstraints
        val cell = (available / text.length.coerceAtLeast(1)).coerceIn(minCell, maxCell)
        val fit = (available / cell).toInt().coerceAtLeast(1)
        val shown = if (text.length <= fit) text else text.take((fit - 1).coerceAtLeast(1)) + "…"
        val fontSize = kotlin.math.min(cell.value * 0.86f, 15f * s).sp
        Column(
            Modifier.fillMaxSize().clipToBounds(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            shown.forEach { glyph ->
                Text(
                    text = glyph.toString(),
                    modifier = Modifier.height(cell),
                    fontSize = fontSize,
                    fontWeight = FontWeight.Medium,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Visible,
                )
            }
        }
    }
}

/** 搜索钮：手机底栏右侧那颗圆形搜索钮，图标保持正向。 */
@Composable
private fun RailSearchOrb(
    backdrop: Backdrop,
    navigationStyle: String,
    navigationBackdrop: MiuixBackdrop?,
    size: Dp,
    onClick: () -> Unit,
    anchor: (Rect) -> Unit,
) {
    Box(
        Modifier
            .size(size)
            .then(Modifier.onGloballyPositioned { anchor(it.boundsInWindow()) }),
        contentAlignment = Alignment.Center,
    ) {
        SearchRoundButton(
            backdrop = backdrop,
            size = size,
            primary = false,
            closeProgress = 0f,
            navigationStyle = navigationStyle,
            icon = appleMusicTabIcon(4),
            miuixBackdrop = navigationBackdrop,
            forceSoftSurface = LocalAdvancedMaterialEnabled.current,
            onClick = onClick,
        )
    }
}

/**
 * 竖向页签条：外壳竖着画（kyant 玻璃，按节点真实位置采样页面背景），
 * 里面的滑块不自己配色，直接取 Miuix 的 indicatorColor / indicatorPressedColor 和几何尺寸；
 * 弹簧（.82 / 420）、跟手拖拽、松手弹回、按压 0.6 透明、图标覆盖度染色全部照抄底栏那一份。
 * 之所以不把 GlassNavigationBar 整条转 90°：它内部仍会自己画一层采样，
 * 转过来就会把隔壁列表的图斜着糊在条上。
 */
@Composable
private fun RailTabStrip(
    tabs: List<BottomNavigationTab>,
    selected: Int,
    backdrop: Backdrop,
    navigationStyle: String,
    navigationBackdrop: MiuixBackdrop?,
    slot: Dp,
    thickness: Dp,
    scale: Float,
    onSelectTab: (Int) -> Unit,
) {
    if (tabs.isEmpty()) return
    val view = LocalView.current
    val scheme = MiuixTheme.colorScheme
    val density = LocalDensity.current
    val length = slot * tabs.size
    val shape = RoundedCornerShape(thickness / 2)
    val material = rememberModuleNavigationMaterial(NavigationStyle.HYPER_OS.preferenceValue)
    val dark = scheme.surface.luminance() < .5f
    val accent = scheme.primary
    val unselected = scheme.onBackground.copy(alpha = .72f)
    val alive = navigationStyle == NavigationStyle.ALIVE.preferenceValue
    val smoothStyle = navigationStyle == NavigationStyle.SMOOTH.preferenceValue
    val aliveMaterial = rememberAliveMaterial()
    val indicatorFill = GlassNavigationBarDefaults.indicatorColor()
    val indicatorPressed = GlassNavigationBarDefaults.indicatorPressedColor()

    val tabIds = remember(tabs) { tabs.map { it.ordinal } }
    val labels = remember(tabs) { tabs.map { bottomNavigationTabLabel(it) } }
    val selectedIndex = tabIds.indexOf(selected).coerceAtLeast(0)

    val slotPx = with(density) { slot.toPx() }
    val lengthPx = with(density) { length.toPx() }
    val overhangPx = with(density) { (GlassNavigationBarDefaults.IndicatorOverhang * scale).toPx() }
    val padPx = with(density) { (GlassNavigationBarDefaults.IndicatorPaddingVertical * scale).toPx() }
    // 底栏滑块沿条方向比槽位长一点（IndicatorOverhang），横向留 IndicatorPaddingVertical。
    val pillPx = slotPx + overhangPx * 2f
    val pillThicknessPx = (with(density) { thickness.toPx() } - padPx * 2f).coerceAtLeast(1f)

    val indicator = remember { Animatable(0f) }
    var initialized by remember { mutableStateOf(false) }
    // touching 只用于跟手光/按压态；dragging 表示已越过 touch slop 真正开始拖拽滑块。
    // 纯点按时不移动滑块，避免「按下瞬间先跳到手指位置再弹」的跳变。
    var touching by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var touchY by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var pressedIndex by remember { mutableIntStateOf(-1) }
    val navSpring = spring<Float>(dampingRatio = .9f, stiffness = 460f)
    val railScope = rememberCoroutineScope()
    val glowProgress by animateFloatAsState(
        targetValue = if (touching) 1f else 0f,
        animationSpec = tween(durationMillis = if (touching) 90 else 180),
        label = "railFollowLight",
    )

    fun centerOf(index: Int): Float = (index.coerceIn(0, tabs.lastIndex) + .5f) * slotPx
    fun indexAt(y: Float): Int = ((y / slotPx.coerceAtLeast(1f)).toInt()).coerceIn(0, tabs.lastIndex)

    LaunchedEffect(selectedIndex, slotPx, dragging) {
        // 拖拽过程中滑块由手势直接驱动；松手时在手势协程里 snap 并弹回目标槽位。
        if (dragging) return@LaunchedEffect
        val target = centerOf(selectedIndex)
        if (!initialized) {
            indicator.snapTo(target)
            initialized = true
        } else {
            indicator.animateTo(target, navSpring)
        }
    }

    val activeCenter = if (dragging) dragY else indicator.value
    val pillTop = (activeCenter - pillPx / 2f).coerceIn(0f, (lengthPx - pillPx).coerceAtLeast(0f))
    val pillRadius = kotlin.math.min(pillPx, pillThicknessPx) / 2f

    Box(
        Modifier
            .width(thickness)
            .height(length)
            .then(
                if (smoothStyle) {
                    // 流畅材质：纯色半透明条，无实时模糊采样、无阴影/内晕光/跟手光。
                    Modifier.background(scheme.surfaceContainer.copy(alpha = .88f), shape)
                } else if (navigationBackdrop != null) {
                    Modifier
                        .miuixHyperGlassSurface(
                            backdrop = navigationBackdrop,
                            shape = shape,
                            material = GlassNavigationBarDefaults.material(),
                            stroke = GlassNavigationBarDefaults.stroke().withNavigationHighlight(material),
                            shadow = GlassShadows.Float.withMaterialShadow(material.shadowScale()),
                            fill = scheme.surfaceContainer,
                            alpha = 1f,
                            navigationMaterial = material,
                        )
                        .materialOptics(shape, material, dark)
                } else {
                    Modifier
                        .softGlassSurface(
                            backdrop = backdrop,
                            shape = shape,
                            fill = scheme.surfaceContainer,
                            navigationMaterial = material,
                        )
                        .materialOptics(shape, material, dark)
                },
            )
            .then(
                if (alive && !smoothStyle) {
                    Modifier.aliveOptics(
                        radius = thickness / 2,
                        material = aliveMaterial,
                        dark = dark,
                        pressGrowth = 0f,
                        rubberBand = true,
                    )
                } else {
                    Modifier
                },
            )
            .clip(shape)
            .pointerInput(tabIds, slotPx) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    touching = true
                    touchY = down.position.y
                    pressedIndex = indexAt(down.position.y)
                    var dragged = false
                    var releaseY = down.position.y
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!dragged && kotlin.math.abs(change.position.y - down.position.y) > slop) {
                                dragged = true
                                dragging = true
                                dragY = change.position.y
                            }
                            if (dragged) {
                                dragY = change.position.y.coerceIn(0f, lengthPx)
                                pressedIndex = indexAt(change.position.y)
                            }
                            touchY = change.position.y
                            releaseY = change.position.y
                            if (!change.pressed) break
                        }
                    } finally {
                        val releaseIndex = indexAt(releaseY)
                        pressedIndex = -1
                        touching = false
                        if (dragged) {
                            val settleY = releaseY.coerceIn(0f, lengthPx)
                            val targetCenter = centerOf(releaseIndex)
                            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            // 手势 awaitEachGesture 作用域受限，动画放到 pointerInput 协程里：
                            // 先对齐手指，再退出拖拽态并弹向落点槽位。
                            railScope.launch {
                                indicator.snapTo(settleY)
                                dragging = false
                                onSelectTab(tabIds[releaseIndex])
                                indicator.animateTo(targetCenter, navSpring)
                            }
                        } else {
                            dragging = false
                        }
                    }
                }
            },
        contentAlignment = Alignment.TopStart,
    ) {
        Canvas(Modifier.matchParentSize()) {
            drawRoundRect(
                color = if (touching) indicatorPressed else indicatorFill,
                topLeft = Offset(padPx, pillTop),
                size = Size(pillThicknessPx, pillPx),
                cornerRadius = CornerRadius(pillRadius),
            )
        }

        // 跟手光只贴在滑块上（和底栏一致），不铺满整条。
        Canvas(Modifier.matchParentSize()) {
            if (smoothStyle || glowProgress <= .01f || material.followLight <= 0) return@Canvas
            val path = Path().apply {
                addRoundRect(
                    androidx.compose.ui.geometry.RoundRect(
                        padPx,
                        pillTop,
                        padPx + pillThicknessPx,
                        pillTop + pillPx,
                        CornerRadius(pillRadius),
                    ),
                )
            }
            drawMaterialFollowLight(
                path = path,
                center = Offset(size.width / 2f, touchY),
                scale = (material.followLight / 100f) * 1.4f * glowProgress.coerceIn(0f, 1f),
                dark = dark,
            )
        }

        Column(Modifier.matchParentSize()) {
            tabIds.forEachIndexed { index, id ->
                val coverage = if (slotPx <= 0f) 0f else {
                    (1f - kotlin.math.abs(activeCenter - centerOf(index)) / slotPx).coerceIn(0f, 1f)
                }
                val eased = coverage * coverage * (3f - 2f * coverage)
                val tint = lerp(unselected, accent, eased)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(slot)
                        .alpha(if (touching && pressedIndex == index) GlassNavigationBarDefaults.PressedAlpha else 1f)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            onSelectTab(tabIds[index])
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(auraTabImageVector(id), labels[index], Modifier.size(24.dp * scale), tint = tint)
                }
            }
        }
    }
}

/** 圆形工具按钮（侧边栏 / 设置）：沿用迷你胶囊同一套导航栏玻璃。 */
@Composable
private fun RailCircleButton(
    icon: ImageVector,
    description: String,
    backdrop: Backdrop,
    navigationStyle: String,
    navigationBackdrop: MiuixBackdrop?,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    anchor: ((Rect) -> Unit)? = null,
) {
    val view = LocalView.current
    Box(
        Modifier
            .size(size)
            .then(modifier)
            .then(if (anchor != null) Modifier.onGloballyPositioned { anchor(it.boundsInWindow()) } else Modifier)
            .pressScale(1.06f)
            .clip(CircleShape)
            .miniPlayerMaterial(
                backdrop = backdrop,
                style = navigationStyle,
                shape = CircleShape,
                expansion = 0f,
                navigationBackdrop = navigationBackdrop,
            )
            .clickable {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(iconSize), tint = MiuixTheme.colorScheme.onSurface)
    }
}