// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.ui.auraTabImageVector
import btm.m.auraplayer.ui.drawMaterialFollowLight
import btm.m.auraplayer.ui.drawMaterialInnerGlow
import btm.m.auraplayer.ui.materialOptics
import btm.m.auraplayer.ui.pressScale
import btm.m.auraplayer.ui.rememberKyantBackdropFromMiuix
import btm.m.auraplayer.ui.rememberModuleNavigationMaterial
import btm.m.auraplayer.ui.softGlassSurface
import btm.m.auraplayer.ui.tr
import btm.m.auraplayer.ui.translucentHyperGlass
import btm.m.auraplayer.ui.withMaterialShadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

private val emptyIcon = ImageVector.Builder("Empty", 24.dp, 24.dp, 24f, 24f).build()

internal fun EdgeStroke.withNavigationHighlight(material: NavigationMaterial): EdgeStroke? {
    if (material.highlight == 0) return null
    val scale = material.highlight / 100f
    return copy(
        color = color.copy(alpha = material.light(color.alpha)),
        primary = primary.copy(intensity = primary.intensity * scale),
        secondary = secondary.copy(intensity = secondary.intensity * scale),
    )
}

@Composable
internal fun HyperOsGlassNavigation(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    labelMode: LabelMode,
    height: Dp,
    backdrop: Backdrop?,
    accent: Color,
    modifier: Modifier = Modifier,
    /**
     * 图标额外旋转角度。平板 Rail 把整条底栏立起来 90°，图标在这里转 -90° 抵消，
     * 屏幕上保持正向；滑块、拖拽、跟手光仍是同一份实现，不做任何简化。
     */
    iconRotation: Float = 0f,
    /**
     * 只画「图标 + 滑块」，不画底材。平板 Rail 用一层自己竖着画的玻璃当外壳，
     * 里面的底栏要是再画一层玻璃，就会把外壳的采样（竖着的那块背景）盖掉，
     * 露出旋转坐标系里错位的采样结果。
     */
    transparentSurface: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    if (tabIds.isEmpty()) return
    val view = LocalView.current
    val recipe = rememberModuleNavigationMaterial(NavigationStyle.HYPER_OS.preferenceValue)
    val items = remember(tabIds, labels, labelMode) {
        tabIds.mapIndexed { index, id ->
            GlassNavigationItem(
                icon = if (labelMode == LabelMode.TEXT_ONLY) emptyIcon else auraTabImageVector(id),
                label = labels[index].takeUnless { labelMode == LabelMode.ICON_ONLY },
                contentDescription = labels[index],
            )
        }
    }
    val density = LocalDensity.current
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val labelSize = with(density) {
        if (fontScale >= 1.6f) GlassNavigationBarDefaults.LargeLabelSize.toSp()
        else GlassNavigationBarDefaults.LabelSize.toSp()
    }
    val contentStart = with(density) { GlassNavigationBarDefaults.ContentPaddingHorizontal.toPx() }
    val contentInset = with(density) { GlassNavigationBarDefaults.ContentPaddingHorizontal.toPx() }
    val overhang = with(density) { GlassNavigationBarDefaults.IndicatorOverhang.toPx() }
    var barWidth by remember { mutableIntStateOf(0) }
    val slotWidth = ((barWidth - contentStart - contentInset).coerceAtLeast(0f) / tabIds.size)
    fun centerOf(index: Int): Float =
        contentStart + (index.coerceIn(0, tabIds.lastIndex) + .5f) * slotWidth
    fun indexAt(x: Float): Int =
        (((x - contentStart) / slotWidth.coerceAtLeast(1f)).toInt()).coerceIn(0, tabIds.lastIndex)

    val indicatorCenter = remember { Animatable(0f) }
    var initialized by remember { mutableStateOf(false) }
    var touching by remember { mutableStateOf(false) }
    var touch by remember { mutableStateOf(Offset.Zero) }
    var pressedIndex by remember { mutableIntStateOf(-1) }
    var pendingCenter by remember { mutableStateOf<Float?>(null) }
    val navSpring = spring<Float>(dampingRatio = .82f, stiffness = 420f)
    val glowProgress by animateFloatAsState(
        targetValue = if (touching) 1f else 0f,
        animationSpec = tween(durationMillis = if (touching) 90 else 180),
        label = "navigationFollowLight",
    )

    LaunchedEffect(pendingCenter) {
        pendingCenter?.let {
            indicatorCenter.snapTo(it)
            pendingCenter = null
        }
    }

    LaunchedEffect(selectedIndex, barWidth, tabIds.size, touching, pendingCenter) {
        if (barWidth <= 0 || touching || pendingCenter != null) return@LaunchedEffect
        val target = centerOf(selectedIndex)
        if (!initialized) {
            indicatorCenter.snapTo(target)
            initialized = true
        } else {
            indicatorCenter.animateTo(target, navSpring)
        }
    }

    val activeCenter = when {
        touching -> touch.x
        pendingCenter != null -> pendingCenter!!
        else -> indicatorCenter.value
    }
    val unselectedColor = MiuixTheme.colorScheme.onBackground.copy(alpha = .72f)

    Box(
        modifier = modifier
            .onSizeChanged { barWidth = it.width }
            .pointerInput(tabIds.size, barWidth, slotWidth) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    touching = true
                    pendingCenter = null
                    touch = down.position
                    pressedIndex = indexAt(down.position.x)
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            touch = change.position
                            pressedIndex = indexAt(change.position.x)
                            if (!change.pressed) break
                        }
                    } finally {
                        pressedIndex = -1
                        if (barWidth > 0) {
                            pendingCenter = touch.x.coerceIn(0f, barWidth.toFloat())
                        }
                        touching = false
                    }
                }
            },
    ) {
        if (!transparentSurface) {
            // 底栏胶囊投影：用少量静态圆角矩形叠出柔和落影，随材质面板的“阴影”强度缩放。
            // 不再依赖会随可透明玻璃层一起被裁掉的内部阴影，也不会在页面滚动时重复触发 RenderEffect。
            val shadowScale = recipe.shadowScale()
            if (shadowScale > .01f) {
                Canvas(Modifier.matchParentSize().clearAndSetSemantics {}) {
                    val maxSpread = 7.dp.toPx() * (.68f + .32f * shadowScale.coerceIn(0f, 2f))
                    val baseAlpha = (if (dark) .22f else .10f) * shadowScale.coerceIn(0f, 1.4f)
                    val yOffset = 1.5.dp.toPx()
                    val steps = 6
                    for (i in steps downTo 1) {
                        val t = i / steps.toFloat()
                        val spread = maxSpread * t
                        drawRoundRect(
                            color = Color.Black.copy(alpha = baseAlpha * ((1f - t) * .32f + .03f)),
                            topLeft = Offset(-spread, -spread + yOffset),
                            size = Size(size.width + spread * 2f, size.height + spread * 2f),
                            cornerRadius = CornerRadius(size.height / 2f + spread),
                        )
                    }
                }
            }
        }
        GlassNavigationBar(
            items = items,
            selectedIndex = selectedIndex,
            onSelect = {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onSelect(it)
            },
            backdrop = backdrop,
            modifier = Modifier.fillMaxWidth(),
            defaultWindowInsetsPadding = false,
            height = height,
            material = if (transparentSurface) {
                GlassNavigationBarDefaults.material().let { base ->
                    base.copy(
                        blurRadius = 0.dp,
                        first = base.first.copy(color = Color.Transparent),
                        second = base.second?.copy(color = Color.Transparent),
                        third = base.third?.copy(color = Color.Transparent),
                    )
                }
            } else {
                GlassNavigationBarDefaults.material().translucentHyperGlass(recipe)
            },
            stroke = if (transparentSurface) null else GlassNavigationBarDefaults.stroke().withNavigationHighlight(recipe),
            selectedColor = Color.Transparent,
            unselectedColor = Color.Transparent,
            // 阴影改由上面的 sibling Canvas 统一绘制，避免和内部阴影重复叠加或受透明图层裁切。
            shadow = null,
        )

        // Restore the inner rim light that the Miuix bar does not know about.
        Canvas(Modifier.matchParentSize().clearAndSetSemantics {}) {
            val barPath = Path().apply {
                addRoundRect(
                    RoundRect(
                        0f,
                        0f,
                        size.width,
                        size.height,
                        CornerRadius(size.height / 2f),
                    ),
                )
            }
            drawMaterialInnerGlow(
                path = barPath,
                scale = recipe.innerGlowScale(),
                dark = dark,
                rangeScale = recipe.innerGlowRangeScale(),
            )
        }

        // Only the slider carries the touch light; the bar itself stays calm.
        Canvas(Modifier.matchParentSize().clearAndSetSemantics {}) {
            if (glowProgress <= .01f || recipe.followLight <= 0 || slotWidth <= 0f) return@Canvas
            val indicatorWidth = slotWidth + overhang * 2f
            val left = (activeCenter - indicatorWidth / 2f)
                .coerceIn(0f, (size.width - indicatorWidth).coerceAtLeast(0f))
            val top = with(density) { GlassNavigationBarDefaults.IndicatorPaddingVertical.toPx() }
            val bottom = (size.height - top).coerceAtLeast(top + 1f)
            val path = Path().apply {
                addRoundRect(
                    RoundRect(
                        left,
                        top,
                        (left + indicatorWidth).coerceAtMost(size.width),
                        bottom,
                        CornerRadius((bottom - top) / 2f),
                    ),
                )
            }
            drawMaterialFollowLight(
                path = path,
                center = touch,
                scale = (recipe.followLight / 100f) * 1.4f * glowProgress,
                dark = dark,
            )
        }

        // Keep Miuix's bar, indicator motion and drag behavior, but draw the icon/label
        // colors ourselves so they can blend live under the moving capsule.
        Row(
            modifier = Modifier
                .matchParentSize()
                .padding(horizontal = GlassNavigationBarDefaults.ContentPaddingHorizontal)
                .clearAndSetSemantics {},
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabIds.forEachIndexed { index, id ->
                val itemCenter = centerOf(index)
                val coverage = if (slotWidth <= 0f) 0f else {
                    (1f - abs(activeCenter - itemCenter) / slotWidth).coerceIn(0f, 1f)
                }
                val eased = coverage * coverage * (3f - 2f * coverage)
                val tint = lerp(unselectedColor, accent, eased)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(
                            horizontal = GlassNavigationBarDefaults.IndicatorOverhang,
                            vertical = GlassNavigationBarDefaults.ContentPaddingVertical,
                        )
                        .alpha(if (touching && pressedIndex == index) GlassNavigationBarDefaults.PressedAlpha else 1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(GlassNavigationBarDefaults.LabelSpacing),
                    ) {
                        if (labelMode != LabelMode.TEXT_ONLY) {
                            Icon(
                                auraTabImageVector(id),
                                null,
                                Modifier
                                    .size(GlassNavigationBarDefaults.IconSize)
                                    .then(
                                        if (iconRotation == 0f) Modifier
                                        else Modifier.graphicsLayer { rotationZ = iconRotation },
                                    ),
                                tint = tint,
                            )
                        }
                        if (labelMode != LabelMode.ICON_ONLY) {
                            Text(
                                text = labels[index],
                                color = tint,
                                style = MiuixTheme.textStyles.footnote2.copy(fontSize = labelSize),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HyperOsGlassSearchButton(
    backdrop: Backdrop?,
    size: Dp,
    closeProgress: Float,
    modifier: Modifier,
    enabled: Boolean,
    motionAlpha: Float,
    motionBlur: Dp,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val recipe = rememberModuleNavigationMaterial(NavigationStyle.HYPER_OS.preferenceValue)
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val color = MiuixTheme.colorScheme.onBackground
    val iconSize = GlassNavigationBarDefaults.IconSize
    val iconBlur = (sin(PI.toFloat() * closeProgress).coerceAtLeast(0f) * 5f).dp
    GlassIconButton(
        onClick = {
            if (enabled) {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onClick()
            }
        },
        modifier = modifier
            .pressScale(1.1f, shadowElevation = 8.dp)
            .graphicsLayer { alpha = motionAlpha }
            .blur(motionBlur, edgeTreatment = BlurredEdgeTreatment.Unbounded)
            .then(if (enabled) Modifier else Modifier.clearAndSetSemantics {})
            .materialOptics(CircleShape, recipe, dark, innerGlow = false),
        inheritTopBarMaterial = false,
        backdrop = backdrop,
        material = GlassNavigationBarDefaults.material().translucentHyperGlass(recipe),
        size = size,
        fill = MiuixTheme.colorScheme.surfaceContainer,
        stroke = GlassNavigationBarDefaults.stroke().takeIf { backdrop != null }?.withNavigationHighlight(recipe),
        shadow = GlassShadows.Float.takeIf { backdrop != null }?.withMaterialShadow(recipe.shadowScale()),
    ) {
        Canvas(Modifier.fillMaxSize().clearAndSetSemantics {}) {
            val canvasWidth = this.size.width
            val canvasHeight = this.size.height
            val path = Path().apply {
                addOval(Rect(0f, 0f, canvasWidth, canvasHeight))
            }
            drawMaterialInnerGlow(
                path = path,
                scale = recipe.innerGlowScale(),
                dark = dark,
                rangeScale = recipe.innerGlowRangeScale(),
            )
        }
        val closing = closeProgress >= .5f
        Icon(
            MiuixIcons.Symbol.Search.toImageVector(),
            if (closing) null else tr("category_search_open", "搜索音乐"),
            Modifier.size(iconSize).graphicsLayer { alpha = 1f - closeProgress }.blur(iconBlur),
            tint = color,
        )
        if (closeProgress > 0f) {
            Icon(
                MiuixIcons.Symbol.Close1.toImageVector(),
                if (closing) tr("category_search_close", "关闭搜索") else null,
                Modifier.size(iconSize).graphicsLayer { alpha = closeProgress }.blur(iconBlur),
                tint = color,
            )
        }
    }
}
