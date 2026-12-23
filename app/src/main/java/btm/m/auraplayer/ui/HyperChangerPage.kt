// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported directly from HyperChanger MainActivity.kt; Xposed restart actions excluded.
package btm.m.auraplayer.ui
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import btm.m.auraplayer.ui.navigation.*
import com.itos.coui.backdrop.CouiBackdrop
import com.itos.coui.backdrop.ProvideCouiBackdrop
import com.itos.coui.backdrop.couiBackdrop
import com.itos.coui.backdrop.rememberCouiBackdrop
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.*
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.layerBackdrop as miuixLayerBackdrop
import top.yukonga.miuix.kmp.blur.progressiveTextureBlur
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop as rememberMiuixLayerBackdrop
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
internal val LocalAuraCouiBackdrop = staticCompositionLocalOf<CouiBackdrop?> { null }
internal val LocalRailContentInset = staticCompositionLocalOf { 0.dp }

@Composable
internal fun AppPage(
    title: String,
    onBack: (() -> Unit)? = null,
    navigationIcon: (@Composable () -> Unit)? = null,
    compactTopBar: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    floatingToolbarPosition: ToolbarPosition = ToolbarPosition.BottomCenter,
    floatingToolbar: @Composable () -> Unit = {},
    showLargeTitle: Boolean = true,
    titleMode: btm.m.auraplayer.data.NavigationTitleMode = btm.m.auraplayer.data.NavigationTitleMode.NORMAL,
    onLargeTitleClick: (() -> Unit)? = null,
    pageBackground: (@Composable BoxScope.() -> Unit)? = null,
    useLegacyTopBarBackdrop: Boolean = pageBackground != null,
    topBarTint: ComposeColor? = null,
    recordCouiBackdrop: Boolean = false,
    rasterizeBackdropContent: Boolean = false,
    header: @Composable () -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
    coveredBlur: Dp = 0.dp,
    // 只有首页要「内容可滑到悬浮导航栏下方」：它自己用 contentPadding 承担左避让。
    // 其余页面继续由容器统一避让，避免整页内容顶到 Rail 底下。
    bleedRailContent: Boolean = false,
    /** 标题隐藏时顶栏是否还需要保留一行导航/操作按钮（没有控件时只留状态栏安全区）。 */
    topBarControls: Boolean = true,
    content: @Composable (PaddingValues, ScrollBehavior) -> Unit,
) {
    val scroll = MiuixScrollBehavior()
    val railInset = LocalRailContentInset.current
    val uiStyle = LocalAppUiStyle.current
    val isOne = uiStyle == AppUiStyle.ONE
    val liteChrome = LocalSeamlessLiteChrome.current
    // 导航页标题显示方式：收缩=只保留单行小标题；正常=大标题滚动收起；隐藏=不显示标题文字。
    val titleHidden = titleMode == btm.m.auraplayer.data.NavigationTitleMode.HIDDEN
    val compactBar = compactTopBar ||
        (titleMode == btm.m.auraplayer.data.NavigationTitleMode.COLLAPSED && title.isNotBlank())
    val largeTitleVisible = showLargeTitle && !titleHidden &&
        titleMode != btm.m.auraplayer.data.NavigationTitleMode.COLLAPSED && title.isNotBlank()
    val onePalette = if (isOne) rememberActiveOneUiPalette() else null
    val surface = MiuixTheme.colorScheme.surface
    val resolvedSurface = if (isOne && onePalette != null) ComposeColor(onePalette.background) else surface
    val materialTint = topBarTint ?: resolvedSurface
    val backdrop = rememberLayerBackdrop { drawRect(materialTint); drawContent() }
    val couiBackdrop = if (recordCouiBackdrop) rememberCouiBackdrop {
        drawRect(materialTint)
        drawContent()
    } else null
    val progressiveRecording = if (!rasterizeBackdropContent) rememberMiuixLayerBackdrop {
        drawRect(materialTint)
        drawContent()
    } else null
    val progressiveBackdrop = progressiveRecording ?: rememberMiuixBackdropFromKyant(backdrop)
    // 只有「正常」模式且确实渲染了大标题的页面，Miuix 才会设置大标题收起范围；
    // 收缩/隐藏/小标题页没有大标题，不能依赖 heightOffsetLimit（切换模式后它还会残留旧值）。
    val usesLargeTitleCollapse = largeTitleVisible && !compactBar
    // 隐藏/收缩/无大标题时页面不渲染 Miuix TopAppBar，heightOffsetLimit 会停在默认的
    // -Float.MAX_VALUE，导致 Miuix 的 ExitUntilCollapsed 滚动行为在 onPreScroll 里
    // 把向上的滑动全部当成"收起大标题"吃掉，列表完全滑不动。这里显式归零。
    SideEffect {
        if (!usesLargeTitleCollapse) {
            if (scroll.state.heightOffsetLimit != 0f) scroll.state.heightOffsetLimit = 0f
            if (scroll.state.heightOffset != 0f) scroll.state.heightOffset = 0f
        }
    }
    val collapseScrollRangePx = with(LocalDensity.current) { 48.dp.toPx() }
    // 顶栏收起进度：用 derivedStateOf 收敛成 0..1 的进度，只在顶栏和按钮自己的组合域里读取，
    // 页面根作用域不读取滚动状态，滚动时不会带着整页/列表每帧重组。
    val toolbarCollapseState = remember(scroll, collapseScrollRangePx, usesLargeTitleCollapse) {
        derivedStateOf {
            if (usesLargeTitleCollapse) {
                // 大标题模式：Miuix 按大标题可收起距离给出 0..1。
                val fraction = scroll.state.collapsedFraction
                if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
            } else {
                // 小标题 / 隐藏标题 / 无大标题时没有大标题滚动范围，
                // collapsedFraction 会一直是 0，改为按列表实际滚过的距离推导 0..1。
                (-scroll.state.contentOffset / collapseScrollRangePx).coerceIn(0f, 1f)
            }
        }
    }
    val toolbarCollapse = remember(toolbarCollapseState) { { toolbarCollapseState.value } }
    val canRecordProgressiveBackdrop = !liteChrome && !useLegacyTopBarBackdrop &&
        uiStyle != AppUiStyle.MATERIAL && LocalAdvancedMaterialEnabled.current &&
        usesLargeTitleCollapse
    // 只把「是否已开始滚动」这个布尔结果暴露给页面根作用域。
    // 无大标题模式下不挂 progressive 录制层：顶栏材质本身是渐变着色，按钮玻璃用常驻的 backdrop，
    // 避免滚动中途动态给内容层加录制修饰符（会打断手感并拖低帧率）。
    val recordProgressiveBackdrop by remember(canRecordProgressiveBackdrop, toolbarCollapseState) {
        derivedStateOf { canRecordProgressiveBackdrop && toolbarCollapseState.value > 0f }
    }
    val provideScope: @Composable (@Composable () -> Unit) -> Unit = { inner ->
        if (couiBackdrop != null) ProvideCouiBackdrop(couiBackdrop, inner) else inner()
    }
    CompositionLocalProvider(
        LocalToolbarBackdrop provides if (liteChrome) null else backdrop,
        LocalToolbarCollapsed provides toolbarCollapse,
        LocalDialogBackdrop provides backdrop,
        LocalAuraCouiBackdrop provides if (liteChrome) null else couiBackdrop,
    ) {
    provideScope {
    Box(Modifier.fillMaxSize().background(resolvedSurface)) {
    if (useLegacyTopBarBackdrop) pageBackground?.let {
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) { it() }
    }
    Scaffold(
        modifier = Modifier.blur(coveredBlur),
        containerColor = ComposeColor.Transparent,
        floatingToolbar = floatingToolbar,
        floatingToolbarPosition = floatingToolbarPosition,
        topBar = {
            if (titleMode == btm.m.auraplayer.data.NavigationTitleMode.HIDDEN) {
                // 标题隐藏：不再渲染大标题/小标题，也不占原来的标题高度，只留状态栏安全区
                // 和必要的一行导航/操作按钮，页面内容整体上移补上空位。
                val collapsedFraction = toolbarCollapseState.value
                val topBarMaterialProgress by animateFloatAsState(
                    collapsedFraction, tween(280, easing = FastOutSlowInEasing), label = "topBarMaterialProgress",
                )
                val hiddenTopBarContent: @Composable () -> Unit = {
                    Column(Modifier.fillMaxWidth().padding(start = railInset)) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.statusBars)
                                .then(if (topBarControls) Modifier.height(52.dp) else Modifier),
                        ) {
                            if (topBarControls) {
                                Row(
                                    Modifier.fillMaxSize().padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(if (liteChrome) null else backdrop, 1f, it) }
                                    Spacer(Modifier.weight(1f))
                                    actions()
                                }
                            }
                        }
                        header()
                    }
                }
                if (uiStyle == AppUiStyle.MATERIAL) {
                    val scheme = rememberActiveExpressiveScheme()
                    val scrolledColor = topBarTint ?: scheme.surfaceContainer
                    val defaultSurface = scheme.surface
                    val baseColor = if (pageBackground != null) scrolledColor.copy(alpha = 0f) else defaultSurface
                    val barContainer = lerp(baseColor, scrolledColor, topBarMaterialProgress)
                    Box(
                        Modifier.fillMaxWidth().background(
                            Brush.verticalGradient(
                                0f to barContainer.copy(alpha = 0f),
                                0.20f to barContainer,
                                0.68f to barContainer.copy(alpha = barContainer.alpha * 0.82f),
                                1f to barContainer.copy(alpha = 0f),
                            ),
                        ),
                    ) { hiddenTopBarContent() }
                } else {
                    ProgressiveTopBarMaterial(
                        backdrop = if (liteChrome || !usesLargeTitleCollapse) null else progressiveBackdrop,
                        collapsedFraction = topBarMaterialProgress,
                        tint = materialTint,
                        progressiveBlurRadius = if (isOne) ONE_PROGRESSIVE_TOP_BAR_BLUR_RADIUS else PROGRESSIVE_TOP_BAR_BLUR_RADIUS,
                        legacyBlurRadius = if (isOne) ONE_LEGACY_PROGRESSIVE_TOP_BAR_BLUR else LEGACY_PROGRESSIVE_TOP_BAR_BLUR,
                        legacyBackdrop = if (useLegacyTopBarBackdrop) pageBackground?.let { backdrop } else null,
                    ) { hiddenTopBarContent() }
                }
            } else {
            val collapsedFraction = toolbarCollapseState.value
            val topBarMaterialProgress by animateFloatAsState(
                collapsedFraction, tween(280, easing = FastOutSlowInEasing), label = "topBarMaterialProgress",
            )
            // 小标题与材质共用一个进度，缓入缓出，避免标题先跳出来、材质再跟上。
            val titleReveal = ((topBarMaterialProgress - 0.14f) / 0.52f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
            if (uiStyle == AppUiStyle.MATERIAL) {
                val scheme = rememberActiveExpressiveScheme()
                val scrolledColor = topBarTint ?: scheme.surfaceContainer
                val defaultSurface = scheme.surface
                val baseColor = if (pageBackground != null) scrolledColor.copy(alpha = 0f) else defaultSurface
                val barContainer = lerp(baseColor, scrolledColor, topBarMaterialProgress)
                val titleColor = scheme.onSurface
                val hasNav = navigationIcon != null || onBack != null
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = railInset)
                        // 实心色块会在底边切出一条硬线；改为向下渐隐，横幅过渡才自然。
                        .background(
                            Brush.verticalGradient(
                                0f to barContainer.copy(alpha = 0f),
                                0.20f to barContainer,
                                0.68f to barContainer.copy(alpha = barContainer.alpha * 0.82f),
                                1f to barContainer.copy(alpha = 0f),
                            ),
                        ),
                ) {
                    if (compactBar) {
                        Row(
                            modifier = Modifier
                                .windowInsetsPadding(WindowInsets.statusBars)
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(if (liteChrome) null else backdrop, 1f, it) }
                            if (titleHidden) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                Text(
                                    text = title,
                                    color = titleColor,
                                    fontSize = 21.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(start = 14.dp, end = 8.dp),
                                )
                            }
                            actions()
                        }
                    } else {
                        Box(Modifier.fillMaxWidth()) {
                            TopAppBar(
                                title = "",
                                largeTitle = if (largeTitleVisible) title else "",
                                color = ComposeColor.Transparent,
                                scrollBehavior = scroll,
                                navigationIcon = {
                                    navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(if (liteChrome) null else backdrop, collapsedFraction, it) }
                                },
                                actions = { actions() },
                            )
                            Box(Modifier.matchParentSize()) {
                                if (largeTitleVisible && onLargeTitleClick != null && collapsedFraction < 1f / 3f) {
                                    Box(
                                        Modifier.matchParentSize()
                                            .windowInsetsPadding(WindowInsets.statusBars)
                                            .padding(top = TopAppBarDefaults.CollapsedHeight)
                                            .padding(horizontal = TopAppBarDefaults.TitlePadding)
                                            .clickable(
                                                interactionSource = null,
                                                indication = null,
                                                onClickLabel = title,
                                                onClick = onLargeTitleClick,
                                            ),
                                    )
                                }
                                if (!titleHidden) {
                                    Box(
                                        Modifier.windowInsetsPadding(WindowInsets.statusBars).height(52.dp).fillMaxWidth()
                                            .graphicsLayer {
                                                alpha = titleReveal
                                                translationY = (1f - titleReveal) * 4.dp.toPx()
                                            }
                                            .padding(start = if (hasNav) 70.dp else 20.dp, end = 64.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        Text(
                                            text = title,
                                            color = titleColor,
                                            fontSize = 21.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    header()
                }
            } else {
            ProgressiveTopBarMaterial(
                backdrop = if (liteChrome || !usesLargeTitleCollapse) null else progressiveBackdrop,
                collapsedFraction = topBarMaterialProgress,
                tint = materialTint,
                progressiveBlurRadius = if (isOne) ONE_PROGRESSIVE_TOP_BAR_BLUR_RADIUS else PROGRESSIVE_TOP_BAR_BLUR_RADIUS,
                legacyBlurRadius = if (isOne) ONE_LEGACY_PROGRESSIVE_TOP_BAR_BLUR else LEGACY_PROGRESSIVE_TOP_BAR_BLUR,
                legacyBackdrop = if (useLegacyTopBarBackdrop) pageBackground?.let { backdrop } else null,
            ) {
                Column(Modifier.fillMaxWidth().padding(start = railInset)) {
                    if (compactBar) {
                        val compactTitle = if (title.length > 26) title.take(26) + "…" else title
                        SmallTopAppBar(
                            title = if (titleHidden) "" else compactTitle,
                            scrollBehavior = scroll,
                            color = ComposeColor.Transparent,
                            navigationIcon = {
                                navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(if (liteChrome) null else backdrop, 1f, it) }
                            },
                            actions = {
                                actions()
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxWidth()) {
                            TopAppBar(
                                title = "",
                                largeTitle = if (largeTitleVisible) title else "",
                                color = ComposeColor.Transparent,
                                scrollBehavior = scroll,
                                navigationIcon = {
                                    navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(if (liteChrome) null else backdrop, collapsedFraction, it) }
                                },
                                actions = {
                                actions()
                                },
                            )
                            // Overlay the collapsed title without contributing another row's height.
                            Box(Modifier.matchParentSize()) {
                                if (largeTitleVisible && onLargeTitleClick != null && collapsedFraction < 1f / 3f) {
                                    // Restrict taps to the expanded title area, below navigation/actions.
                                    Box(
                                        Modifier.matchParentSize()
                                            .windowInsetsPadding(WindowInsets.statusBars)
                                            .padding(top = TopAppBarDefaults.CollapsedHeight)
                                            .padding(horizontal = TopAppBarDefaults.TitlePadding)
                                            .clickable(
                                                interactionSource = null,
                                                indication = null,
                                                onClickLabel = title,
                                                onClick = onLargeTitleClick,
                                            ),
                                    )
                                }
                                if (!titleHidden) {
                                    Box(
                                        Modifier.windowInsetsPadding(WindowInsets.statusBars).height(52.dp).fillMaxWidth()
                                            .graphicsLayer {
                                                alpha = titleReveal
                                                translationY = (1f - titleReveal) * 5.dp.toPx()
                                            }
                                            .padding(horizontal = 64.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = title,
                                            style = MiuixTheme.textStyles.title3,
                                            color = if (isOne && onePalette != null) ComposeColor(onePalette.text) else ComposeColor.Unspecified,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    header()
                }
            }
            }
            }
        }
    ) { padding ->
        // Legacy pages already record their background above. A LayerBackdrop must
        // have a single writer; recording content into it too includes its readers.
        val baseContentModifier = if (liteChrome) Modifier.fillMaxSize() else Modifier.fillMaxSize().then(
            if (useLegacyTopBarBackdrop && pageBackground != null) Modifier else Modifier.layerBackdrop(backdrop)
        )
        val contentModifier = if (!liteChrome && couiBackdrop != null) baseContentModifier.couiBackdrop(couiBackdrop) else baseContentModifier
        val backdropModifier = if (!liteChrome && recordProgressiveBackdrop && progressiveRecording != null) contentModifier.miuixLayerBackdrop(progressiveRecording)
            else contentModifier
        Box(
            // Both the toolbar glass and the scroll-edge blur read the same list and artwork.
            when {
                liteChrome -> backdropModifier
                rasterizeBackdropContent ->
                    backdropModifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                usesMochiGlass() -> backdropModifier.graphicsLayer()
                else -> backdropModifier
            }
        ) {
            if (!useLegacyTopBarBackdrop) pageBackground?.invoke(this)
            Box(
                if (bleedRailContent) Modifier.fillMaxSize()
                else Modifier.fillMaxSize().padding(start = railInset),
            ) {
                CompositionLocalProvider(LocalPageScroll provides scroll) { content(padding, scroll) }
            }
        }
    }
    overlay()
    }
    }
    }
}

@Composable
private fun ProgressiveTopBarMaterial(
    backdrop: MiuixBackdrop?,
    collapsedFraction: Float,
    tint: ComposeColor,
    progressiveBlurRadius: Float = PROGRESSIVE_TOP_BAR_BLUR_RADIUS,
    legacyBlurRadius: Dp = LEGACY_PROGRESSIVE_TOP_BAR_BLUR,
    legacyBackdrop: LayerBackdrop? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val advancedMaterial = LocalAdvancedMaterialEnabled.current
    val minimumContentHeightPx = with(density) { PROGRESSIVE_TOP_BAR_MINIMUM_CONTENT_HEIGHT.dp.roundToPx() }
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val foreground = subcompose("progressive-top-bar-foreground") {
            Box(Modifier.fillMaxWidth(), content = content)
        }.map { measurable -> measurable.measure(constraints.copy(minHeight = 0)) }
        val width = (foreground.maxOfOrNull { it.width } ?: constraints.minWidth)
            .coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = (foreground.maxOfOrNull { it.height } ?: constraints.minHeight)
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        // Extend only the Miuix material; keep the title-bar layout height unchanged.
        val baseMaterialHeight = height.coerceAtLeast(minimumContentHeightPx)
        val materialHeight = if (legacyBackdrop == null) {
            val factor = if (advancedMaterial) PROGRESSIVE_TOP_BAR_HEIGHT_FACTOR else SOLID_TOP_BAR_HEIGHT_FACTOR
            (baseMaterialHeight * factor).toInt()
        } else {
            baseMaterialHeight
        }
        val background = subcompose("progressive-top-bar-background") {
            if (legacyBackdrop != null) {
                LegacyProgressiveTopBarBackground(
                    backdrop = legacyBackdrop,
                    progress = collapsedFraction,
                    tint = tint,
                    blurRadius = legacyBlurRadius,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                ProgressiveTopBarBackground(
                    backdrop = backdrop,
                    progress = collapsedFraction,
                    tint = tint,
                    blurRadius = progressiveBlurRadius,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }.map { measurable -> measurable.measure(Constraints.fixed(width, materialHeight)) }
        layout(width, height) {
            background.forEach { it.placeRelative(0, 0) }
            foreground.forEach { it.placeRelative(0, 0) }
        }
    }
}

@Composable
private fun LegacyProgressiveTopBarBackground(
    backdrop: LayerBackdrop,
    progress: Float,
    tint: ComposeColor,
    blurRadius: Dp = LEGACY_PROGRESSIVE_TOP_BAR_BLUR,
    modifier: Modifier = Modifier,
) {
    if (progress <= 0f) return
    if (!LocalAdvancedMaterialEnabled.current) {
        Box(
            modifier.graphicsLayer { alpha = progress }.background(
                Brush.verticalGradient(
                    0f to tint,
                    0.62f to tint.copy(alpha = tint.alpha * 0.80f),
                    1f to tint.copy(alpha = 0f),
                ),
            ),
        )
        return
    }
    // 模糊亮带在横幅上方会切出一条硬边（截图里那条白带）。这里改成从屏幕顶端就开始的
    // 柔光渐变：顶端最强，向下连续衰减到 0，没有任何可见边界。
    Box(
        modifier.graphicsLayer { alpha = progress }.background(
            Brush.verticalGradient(
                0f to tint.copy(alpha = 0f),
                0.18f to tint.copy(alpha = 0.72f),
                0.36f to tint.copy(alpha = 0.60f),
                0.60f to tint.copy(alpha = 0.34f),
                0.82f to tint.copy(alpha = 0.12f),
                1f to tint.copy(alpha = 0f),
            ),
        ),
    )
}

@Composable
private fun ProgressiveTopBarBackground(
    backdrop: MiuixBackdrop?,
    progress: Float,
    tint: ComposeColor,
    blurRadius: Float = PROGRESSIVE_TOP_BAR_BLUR_RADIUS,
    modifier: Modifier = Modifier,
) {
    if (progress <= 0f) return
    if (!LocalAdvancedMaterialEnabled.current) {
        Box(modifier.graphicsLayer { alpha = progress }.background(tint))
        return
    }
    Box(modifier.graphicsLayer { alpha = progress }) {
        // 之前这里还画了一层 progressiveTextureBlur：它从 48% 高度才开始，
        // 在横幅上会直接切出一条白带（截图里的分界），只剩柔光渐变即可。
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to tint.copy(alpha = 0f),
                    0.16f to tint.copy(alpha = 0.70f),
                    0.36f to tint.copy(alpha = 0.56f),
                    0.56f to tint.copy(alpha = 0.34f),
                    0.76f to tint.copy(alpha = 0.14f),
                    1f to tint.copy(alpha = 0f),
                )
            )
        )
    }
}

private const val PROGRESSIVE_TOP_BAR_BLUR_RADIUS = 2.2f
private const val ONE_PROGRESSIVE_TOP_BAR_BLUR_RADIUS = 5f
private val LEGACY_PROGRESSIVE_TOP_BAR_BLUR = 5.dp
private val ONE_LEGACY_PROGRESSIVE_TOP_BAR_BLUR = 8.dp
private const val PROGRESSIVE_TOP_BAR_BLUR_FADE_START = 0.48f
private const val PROGRESSIVE_TOP_BAR_OVERLAY_ALPHA = 0.92f
private const val PROGRESSIVE_TOP_BAR_MINIMUM_CONTENT_HEIGHT = 56f
internal const val PROGRESSIVE_TOP_BAR_HEIGHT_FACTOR = 1.22f
internal const val SOLID_TOP_BAR_HEIGHT_FACTOR = PROGRESSIVE_TOP_BAR_HEIGHT_FACTOR * 0.88f
private const val TOP_BAR_MATERIAL_HEIGHT_FACTOR = 1.4926275f
private const val TOOLBAR_GLASS_SURFACE_ALPHA = .80f
internal val TOOLBAR_GLASS_BLUR_RADIUS = 1.dp
private val ONE_TOOLBAR_GLASS_BLUR_RADIUS = 6.dp
private val TOOLBAR_GLASS_LENS_HEIGHT = 16.dp
private val TOOLBAR_GLASS_LENS_AMOUNT = 32.dp

private const val PROGRESSIVE_BLUR_ALPHA_MASK_SHADER = """
uniform shader content;
uniform float2 size;
half4 main(float2 coord) {
    float blurAlpha = smoothstep(size.y, size.y * 0.5, coord.y);
    return content.eval(coord) * blurAlpha;
}
"""

private fun Modifier.expandDrawHeight(factor: Float) = layout { measurable, constraints ->
    val expandedHeight = (constraints.maxHeight * factor).toInt()
    val placeable = measurable.measure(constraints.copy(minHeight = expandedHeight, maxHeight = expandedHeight))
    layout(constraints.maxWidth, constraints.maxHeight) { placeable.placeRelative(0, 0) }
}

internal fun BackdropEffectScope.toolbarGlassLens(progress: Float = 0f) {
    val clampedProgress = progress.coerceIn(0f, 1f)
    lens(
        (TOOLBAR_GLASS_LENS_HEIGHT + 4.dp * clampedProgress).toPx(),
        (TOOLBAR_GLASS_LENS_AMOUNT + 8.dp * clampedProgress).toPx(),
        depthEffect = true,
        chromaticAberration = true,
    )
}

internal fun toolbarGlassHighlight(progress: Float = 0f): Highlight {
    val clampedProgress = progress.coerceIn(0f, 1f)
    return Highlight.Default.copy(
        width = .75.dp,
        blurRadius = .4.dp,
        alpha = .76f + clampedProgress * .24f,
    )
}

private val MaterialArrowBackIcon: ImageVector by lazy {
    ImageVector.Builder("M3ArrowBack", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(ComposeColor.Black)) {
            moveTo(20f, 11f)
            horizontalLineTo(7.83f)
            lineToRelative(5.59f, -5.59f)
            lineTo(12f, 4f)
            lineToRelative(-8f, 8f)
            lineToRelative(8f, 8f)
            lineToRelative(1.41f, -1.41f)
            lineTo(7.83f, 13f)
            horizontalLineTo(20f)
            verticalLineToRelative(-2f)
            close()
        }
    }.build()
}

@Composable
private fun GlassBackButton(backdrop: Backdrop?, collapsedFraction: Float, onClick: () -> Unit) {
    val useArrowBack = LocalAppUiStyle.current == AppUiStyle.MATERIAL
    GlassToolbarIconButton(
        icon = if (useArrowBack) MaterialArrowBackIcon else MiuixIcons.Symbol.ChevronBackward.toImageVector(),
        description = tr("\u8fd4\u56de", "\u8fd4\u56de"),
        onClick = onClick,
        backdrop = backdrop,
        collapsedFraction = collapsedFraction,
        containerPadding = PaddingValues(start = 8.dp),
        iconTranslationX = if (useArrowBack) 0.dp else -1.15.dp,
    )
}

@Composable
internal fun GlassToolbarIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    backdrop: Backdrop? = LocalToolbarBackdrop.current,
    collapsedFraction: Float = LocalToolbarCollapsed.current(),
    containerPadding: PaddingValues = PaddingValues(horizontal = 2.dp),
    iconTranslationX: Dp = 0.dp,
    surfaceAlpha: Float = TOOLBAR_GLASS_SURFACE_ALPHA,
    buttonSize: Dp = 46.dp,
    iconSize: Dp = 22.dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val uiStyle = LocalAppUiStyle.current
    val isOne = uiStyle == AppUiStyle.ONE
    val onePalette = if (isOne) rememberActiveOneUiPalette() else null
    val iconColor = if (isOne && onePalette != null) ComposeColor(onePalette.text) else MiuixTheme.colorScheme.onSurface
    if (uiStyle == AppUiStyle.MATERIAL) {
        MaterialExpressiveIconButton(
            icon = icon,
            description = description,
            onClick = onClick,
            modifier = modifier.padding(containerPadding),
            tonal = collapsedFraction > .15f,
            tint = iconColor,
            buttonSize = buttonSize,
            iconSize = iconSize,
        )
        return
    }
    val glassAlpha by animateFloatAsState(collapsedFraction, tween(180), label = "toolbarButtonGlassAlpha")
    val glassSurface = if (isOne && onePalette != null) ComposeColor(onePalette.background) else MiuixTheme.colorScheme.surface
    InteractiveToolbarGlass(
        modifier = modifier.padding(containerPadding).size(buttonSize),
        backdrop = backdrop,
        tint = glassSurface.copy(alpha = surfaceAlpha.coerceIn(0f, 1f)),
        glassAlpha = glassAlpha,
        blurRadius = if (isOne) ONE_TOOLBAR_GLASS_BLUR_RADIUS else TOOLBAR_GLASS_BLUR_RADIUS,
        refractionScale = if (isOne) 0f else 1f,
        onClick = onClick,
    ) {
        Image(icon, description,
            Modifier.size(iconSize).graphicsLayer { translationX = iconTranslationX.toPx() },
            colorFilter = ColorFilter.tint(iconColor))
    }
}
