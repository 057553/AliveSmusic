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
    content: @Composable (PaddingValues, ScrollBehavior) -> Unit,
) {
    val scroll = MiuixScrollBehavior()
    val railInset = LocalRailContentInset.current
    val uiStyle = LocalAppUiStyle.current
    val isOne = uiStyle == AppUiStyle.ONE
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
    val toolbarCollapse = remember(scroll) {
        {
            // 没有大标题时（沉浸式首页、歌单详情页）顶栏高度等于收起高度，
            // collapsedFraction 会退化成 0/0 = NaN。NaN 会让顶栏材质以「全不透明」绘制，
            // 在横幅上方盖出一块浅色带，看起来就像横幅与背景的过渡方向反了。
            val fraction = scroll.state.collapsedFraction
            if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        }
    }
    val recordedBackdropProgress = if (progressiveRecording != null) {
        animateFloatAsState(toolbarCollapse(), tween(280, easing = FastOutSlowInEasing), label = "topBarMaterialProgress")
    } else null
    val recordProgressiveBackdrop = !useLegacyTopBarBackdrop && uiStyle != AppUiStyle.MATERIAL &&
        LocalAdvancedMaterialEnabled.current && (recordedBackdropProgress?.value ?: 0f) > 0f
    val provideScope: @Composable (@Composable () -> Unit) -> Unit = { inner ->
        if (couiBackdrop != null) ProvideCouiBackdrop(couiBackdrop, inner) else inner()
    }
    CompositionLocalProvider(
        LocalToolbarBackdrop provides backdrop,
        LocalToolbarCollapsed provides toolbarCollapse,
        LocalDialogBackdrop provides backdrop,
        LocalAuraCouiBackdrop provides couiBackdrop,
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
            val collapsedFraction = toolbarCollapse()
            // A shared recording needs no page-body update when the toolbar collapses.
            val topBarMaterialProgress by recordedBackdropProgress ?: animateFloatAsState(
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
                    if (compactTopBar) {
                        Row(
                            modifier = Modifier
                                .windowInsetsPadding(WindowInsets.statusBars)
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(backdrop, 1f, it) }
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
                            actions()
                        }
                    } else {
                        Box(Modifier.fillMaxWidth()) {
                            TopAppBar(
                                title = "",
                                largeTitle = if (showLargeTitle) title else "",
                                color = ComposeColor.Transparent,
                                scrollBehavior = scroll,
                                navigationIcon = {
                                    navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(backdrop, collapsedFraction, it) }
                                },
                                actions = { actions() },
                            )
                            Box(Modifier.matchParentSize()) {
                                if (showLargeTitle && onLargeTitleClick != null && collapsedFraction < 1f / 3f) {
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
                    header()
                }
            } else {
            ProgressiveTopBarMaterial(
                backdrop = progressiveBackdrop,
                collapsedFraction = topBarMaterialProgress,
                tint = materialTint,
                progressiveBlurRadius = if (isOne) ONE_PROGRESSIVE_TOP_BAR_BLUR_RADIUS else PROGRESSIVE_TOP_BAR_BLUR_RADIUS,
                legacyBlurRadius = if (isOne) ONE_LEGACY_PROGRESSIVE_TOP_BAR_BLUR else LEGACY_PROGRESSIVE_TOP_BAR_BLUR,
                legacyBackdrop = if (useLegacyTopBarBackdrop) pageBackground?.let { backdrop } else null,
            ) {
                Column(Modifier.fillMaxWidth().padding(start = railInset)) {
                    if (compactTopBar) {
                        val compactTitle = if (title.length > 26) title.take(26) + "…" else title
                        SmallTopAppBar(
                            title = compactTitle,
                            scrollBehavior = scroll,
                            color = ComposeColor.Transparent,
                            navigationIcon = {
                                navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(backdrop, 1f, it) }
                            },
                            actions = {
                                actions()
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxWidth()) {
                            TopAppBar(
                                title = "",
                                largeTitle = if (showLargeTitle) title else "",
                                color = ComposeColor.Transparent,
                                scrollBehavior = scroll,
                                navigationIcon = {
                                    navigationIcon?.invoke() ?: onBack?.let { GlassBackButton(backdrop, collapsedFraction, it) }
                                },
                                actions = {
                                actions()
                                },
                            )
                            // Overlay the collapsed title without contributing another row's height.
                            Box(Modifier.matchParentSize()) {
                                if (showLargeTitle && onLargeTitleClick != null && collapsedFraction < 1f / 3f) {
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
                    header()
                }
            }
            }
        }
    ) { padding ->
        // Legacy pages already record their background above. A LayerBackdrop must
        // have a single writer; recording content into it too includes its readers.
        val baseContentModifier = Modifier.fillMaxSize().then(
            if (useLegacyTopBarBackdrop && pageBackground != null) Modifier else Modifier.layerBackdrop(backdrop)
        )
        val contentModifier = if (couiBackdrop != null) baseContentModifier.couiBackdrop(couiBackdrop) else baseContentModifier
        val backdropModifier = if (recordProgressiveBackdrop && progressiveRecording != null) contentModifier.miuixLayerBackdrop(progressiveRecording)
            else contentModifier
        Box(
            // Both the toolbar glass and the scroll-edge blur read the same list and artwork.
            when {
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

private const val PROGRESSIVE_TOP_BAR_BLUR_RADIUS = 3.6f
private const val ONE_PROGRESSIVE_TOP_BAR_BLUR_RADIUS = 10f
private val LEGACY_PROGRESSIVE_TOP_BAR_BLUR = 8.dp
private val ONE_LEGACY_PROGRESSIVE_TOP_BAR_BLUR = 16.dp
private const val PROGRESSIVE_TOP_BAR_BLUR_FADE_START = 0.48f
private const val PROGRESSIVE_TOP_BAR_OVERLAY_ALPHA = 0.92f
private const val PROGRESSIVE_TOP_BAR_MINIMUM_CONTENT_HEIGHT = 56f
internal const val PROGRESSIVE_TOP_BAR_HEIGHT_FACTOR = 1.22f
internal const val SOLID_TOP_BAR_HEIGHT_FACTOR = PROGRESSIVE_TOP_BAR_HEIGHT_FACTOR * 0.88f
private const val TOP_BAR_MATERIAL_HEIGHT_FACTOR = 1.4926275f
private const val TOOLBAR_GLASS_SURFACE_ALPHA = .80f
internal val TOOLBAR_GLASS_BLUR_RADIUS = 2.dp
private val ONE_TOOLBAR_GLASS_BLUR_RADIUS = 12.dp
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
private fun GlassBackButton(backdrop: LayerBackdrop, collapsedFraction: Float, onClick: () -> Unit) {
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
            modifier = Modifier.padding(containerPadding),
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
        modifier = Modifier.padding(containerPadding).size(buttonSize),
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
