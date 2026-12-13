// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation.alive

import android.graphics.BlurMaskFilter
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastRoundToInt
import btm.m.auraplayer.ui.auraTabImageVector
import btm.m.auraplayer.ui.drawAppGlassBackdrop
import btm.m.auraplayer.ui.navigation.LabelMode
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs

/**
 * HyperOS 底部导航栏的逐行移植（度量、指示器跟手、边缘挤压、按压缩放全部对齐
 * `GlassNavigationBar`），只把材质换成 Alive、把指示器换成带内晕光的滑块。
 *
 * - 指示器：按住即吸附到该格，拖动时跟手（同格拖尾 4×位移、跨格换边），松手从当前位置与速度落位；
 *   两端由 `aliveIndicatorBounds` 逐帧夹紧，不会越出胶囊。
 * - 图标：`ColorProducer` 在绘制期读指示器实时中心，按距离插值成蓝色，不触发重组。
 */
@Composable
internal fun AliveNavBar(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    labelMode: LabelMode,
    height: Dp,
    backdrop: Backdrop?,
    accent: Color,
    dark: Boolean,
    material: AliveMaterial,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit,
) {
    if (tabIds.isEmpty()) return
    val density = LocalDensity.current
    val view = LocalView.current
    val count = tabIds.size
    val index = selectedIndex.coerceIn(0, tabIds.lastIndex)
    val shape = RoundedCornerShape(percent = 50)
    val showIcons = labelMode != LabelMode.TEXT_ONLY
    val showLabels = labelMode != LabelMode.ICON_ONLY
    val unselectedColor = MiuixTheme.colorScheme.onBackground
    val labelSize = with(density) { 11.dp.toSp() }

    val contentStart = with(density) { AliveNavMetrics.ContentPaddingHorizontal.toPx() }
    val contentInset = contentStart
    val overhang = with(density) { AliveNavMetrics.IndicatorOverhang.toPx() }
    val barWidthState = remember { mutableIntStateOf(0) }
    val pressedIndexState = remember { mutableIntStateOf(-1) }
    val dragging = remember { mutableStateOf(false) }
    var settleGeneration by remember { mutableIntStateOf(0) }
    var touchPosition by remember { mutableStateOf(Offset.Zero) }
    var holding by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val left = remember { Animatable(0f) }
    val right = remember { Animatable(0f) }
    val onSelectState by rememberUpdatedState(onSelect)

    fun animateIndicator(
        newLeft: Float,
        newRight: Float,
        leftSpring: SpringSpec<Float> = aliveEdgeSpring(newLeft <= left.value),
        rightSpring: SpringSpec<Float> = aliveEdgeSpring(newLeft > left.value),
    ) {
        if (left.targetValue == newLeft && right.targetValue == newRight) return
        scope.launch { left.animateTo(newLeft, leftSpring) }
        scope.launch { right.animateTo(newRight, rightSpring) }
    }

    LaunchedEffect(index, settleGeneration, count, contentStart, contentInset, overhang) {
        snapshotFlow { barWidthState.intValue }.collect { width ->
            if (dragging.value) return@collect
            if (width <= contentStart + contentInset) return@collect
            val slot = ((width - contentStart - contentInset) / count).coerceAtLeast(0f)
            val targetLeft = contentStart - overhang + index * slot
            val targetRight = contentStart + overhang + (index + 1) * slot
            if (right.value <= left.value) {
                left.snapTo(targetLeft)
                right.snapTo(targetRight)
            } else {
                animateIndicator(targetLeft, targetRight)
            }
        }
    }

    val chipPressed by remember { computedStateOf { pressedIndexState.intValue >= 0 } }

    Box(
        modifier = modifier
            .heightIn(min = height)
            .then(
                if (backdrop != null) {
                    Modifier.drawAppGlassBackdrop(
                        backdrop = backdrop,
                        shape = { shape },
                        effects = {
                            blur(with(density) { material.blur.toPx() })
                            colorControls(brightness = 1f, contrast = 1.02f, saturation = material.vibrancy)
                        },
                    )
                } else {
                    Modifier.clip(shape).background(MiuixTheme.colorScheme.surfaceContainer)
                },
            )
            .onSizeChanged { barWidthState.intValue = it.width }
            .pointerInput(count, contentStart, contentInset, overhang) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val selectionWidth = size.width.toFloat()
                    if (selectionWidth <= contentStart + contentInset) return@awaitEachGesture
                    val slot = (selectionWidth - contentStart - contentInset) / count
                    fun indexAt(x: Float): Int =
                        ((x - contentStart) / slot).toInt().coerceIn(0, count - 1)

                    val minLeft = contentStart - overhang
                    val downX = down.position.x
                    var selectionX = downX
                    var current = indexAt(downX)
                    pressedIndexState.intValue = current
                    dragging.value = true
                    holding = true
                    touchPosition = down.position
                    val pressedLeft = minLeft + current * slot
                    animateIndicator(pressedLeft, pressedLeft + slot + overhang * 2f)
                    var grabOffset = Float.NaN
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed) break
                            touchPosition = change.position
                            if (!change.pressed) {
                                if (change.changedToUp()) {
                                    selectionX += change.position.x - change.previousPosition.x
                                    val target = indexAt(selectionX)
                                    view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                    onSelectState(target)
                                    change.consume()
                                }
                                break
                            }
                            val width = size.width.toFloat()
                            val chipW = ((width - contentStart - contentInset) / count).coerceAtLeast(0f) +
                                overhang * 2f
                            // 略微越过两端，让渲染层在边缘被挤压（与 HyperOS 一致）。
                            val travelStart = contentStart - contentInset
                            val maxLeft = (width - chipW).coerceAtLeast(travelStart)
                            val x = change.position.x
                            val delta = change.position.x - change.previousPosition.x
                            selectionX += delta
                            if (grabOffset.isNaN()) {
                                if (abs(selectionX - downX) < viewConfiguration.touchSlop) {
                                    pressedIndexState.intValue = indexAt(selectionX)
                                    continue
                                }
                                grabOffset = downX - pressedLeft
                            }
                            val chipLeft = (x - grabOffset).coerceIn(travelStart, maxLeft)
                            val next = indexAt(selectionX)
                            val target = aliveDragTarget(
                                chipLeft, chipW, travelStart, width, delta, next != current,
                            )
                            animateIndicator(target.left, target.right, target.leftSpring, target.rightSpring)
                            current = next
                            pressedIndexState.intValue = next
                            change.consume()
                        }
                    } finally {
                        pressedIndexState.intValue = -1
                        dragging.value = false
                        holding = false
                        settleGeneration++
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val pillShape = RoundedCornerShape(percent = 50)
        val pillHeightPx = with(density) { (height - AliveNavMetrics.IndicatorPaddingVertical * 2).toPx() }
        val pressScale = alivePressScale(pillHeightPx, density.density)
        var indicatorStart by remember { mutableFloatStateOf(0f) }
        val scale by animateFloatAsState(
            targetValue = if (chipPressed) pressScale else 1f,
            animationSpec = if (chipPressed) aliveSpring(0.15f, 0.01f) else aliveSpring(0.3f, 0.01f),
            label = "alivePillPress",
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = AliveNavMetrics.IndicatorPaddingVertical)
                .layout { measurable, constraints ->
                    val bounds = if (right.value <= left.value && constraints.maxWidth > contentStart + contentInset) {
                        val slot = ((constraints.maxWidth - contentStart - contentInset) / count)
                            .coerceAtLeast(0f)
                        aliveIndicatorBounds(
                            contentStart - overhang + index * slot,
                            contentStart + overhang + (index + 1) * slot,
                            constraints.maxWidth.toFloat(),
                            contentStart - overhang,
                            contentInset - overhang,
                        )
                    } else {
                        aliveIndicatorBounds(
                            left.value,
                            right.value,
                            constraints.maxWidth.toFloat(),
                            contentStart - overhang,
                            contentInset - overhang,
                        )
                    }
                    val start = bounds.x.fastRoundToInt()
                    indicatorStart = start.toFloat()
                    val width = (bounds.y.fastRoundToInt() - start).coerceAtLeast(0)
                    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                    layout(constraints.maxWidth, placeable.height) {
                        placeable.placeRelative(IntOffset(start, 0))
                    }
                }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(pillShape)
                .drawBehind {
                    val glow = with(density) { minOf(material.glowWidth, 3.dp).toPx() }
                    drawAlivePill(
                        fill = aliveChipTint(dark, material.chipAlpha),
                        glowWidthPx = glow,
                        glowAlpha = material.rimAlpha * (if (dark) .5f else .68f),
                        rimWidthPx = with(density) { material.rimWidth.toPx() },
                        rimAlpha = material.rimAlpha * (if (dark) .3f else .42f),
                        followBrush = if (holding) {
                            val local = Offset(
                                touchPosition.x - indicatorStart,
                                touchPosition.y - with(density) { AliveNavMetrics.IndicatorPaddingVertical.toPx() },
                            )
                            val radius = with(density) { 90.dp.toPx() }
                            val peak = (.5f * material.lightIntensity).coerceIn(.08f, .4f)
                            Brush.radialGradient(
                                colors = listOf(
                                    accent.copy(alpha = peak),
                                    accent.copy(alpha = peak * .4f),
                                    Color.Transparent,
                                ),
                                center = local,
                                radius = radius,
                            )
                        } else {
                            null
                        },
                    )
                },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .padding(horizontal = AliveNavMetrics.ContentPaddingHorizontal),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val pressedIndexProvider = remember { { pressedIndexState.intValue } }
            tabIds.forEachIndexed { position, id ->
                key(id) {
                    AliveNavItem(
                        id = id,
                        label = labels.getOrNull(position),
                        position = position,
                        count = count,
                        selected = position == index,
                        pressedIndexProvider = pressedIndexProvider,
                        leftProvider = { left.value },
                        rightProvider = { right.value },
                        barWidthProvider = { barWidthState.intValue },
                        contentStart = contentStart,
                        selectedColor = accent,
                        unselectedColor = unselectedColor,
                        showIcon = showIcons,
                        showLabel = showLabels,
                        labelSize = labelSize,
                        height = height,
                        onSelect = onSelectState,
                    )
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.AliveNavItem(
    id: Int,
    label: String?,
    position: Int,
    count: Int,
    selected: Boolean,
    pressedIndexProvider: () -> Int,
    leftProvider: () -> Float,
    rightProvider: () -> Float,
    barWidthProvider: () -> Int,
    contentStart: Float,
    selectedColor: Color,
    unselectedColor: Color,
    showIcon: Boolean,
    showLabel: Boolean,
    labelSize: androidx.compose.ui.unit.TextUnit,
    height: Dp,
    onSelect: (Int) -> Unit,
) {
    val isPressed by remember(position) { computedStateOf { pressedIndexProvider() == position } }
    val pressAlpha by animateFloatAsState(
        targetValue = if (isPressed) .6f else 1f,
        animationSpec = aliveSpring(0.2f, .1f),
        label = "aliveNavPress",
    )
    fun tintAt(): Color {
        val barWidth = barWidthProvider().toFloat()
        val usable = barWidth - contentStart * 2f
        if (usable <= 0f) return unselectedColor
        val slot = usable / count
        val center = (leftProvider() + rightProvider()) / 2f
        val itemCenter = contentStart + (position + .5f) * slot
        val near = (1f - abs(itemCenter - center) / slot.coerceAtLeast(1f)).coerceIn(0f, 1f)
        return lerp(unselectedColor, selectedColor, near)
    }
    // 绘制期读滑块位置：图标不重组，颜色逐帧跟手。
    val tintProducer = remember { ColorProducer { tintAt() } }
    val labelTint by remember { androidx.compose.runtime.derivedStateOf { tintAt() } }
    val painter = rememberVectorPainter(auraTabImageVector(id))

    Box(
        modifier = Modifier
            .weight(1f)
            .heightIn(min = height)
            .graphicsLayer { alpha = pressAlpha }
            .padding(
                horizontal = AliveNavMetrics.IndicatorOverhang,
                vertical = AliveNavMetrics.ContentPaddingVertical,
            )
            .semantics(mergeDescendants = true) {
                role = Role.Tab
                this.selected = selected
                (label)?.let { contentDescription = it }
                onClick {
                    onSelect(position)
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AliveNavMetrics.LabelSpacing),
        ) {
            if (showIcon) {
                Icon(
                    painter = painter,
                    tint = tintProducer,
                    contentDescription = null,
                    modifier = Modifier.size(AliveNavMetrics.IconSize),
                )
            }
            if (showLabel && label != null) {
                BasicText(
                    text = label,
                    style = TextStyle(
                        color = labelTint,
                        fontSize = labelSize,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** `glassPressScale`：按 10dp 内缩换算，最小 0.9。 */
private fun alivePressScale(shorterSidePx: Float, density: Float): Float = if (shorterSidePx <= 0f) {
    1f
} else {
    maxOf((shorterSidePx - 10f * density) / shorterSidePx, .9f)
}

internal object AliveNavMetrics {
    val IconSize: Dp = 25.dp
    val ContentPaddingVertical: Dp = 6.dp
    val LabelSpacing: Dp = 0.dp
    val IndicatorPaddingVertical: Dp = 3.dp
    val ContentPaddingHorizontal: Dp = 8.dp
    val IndicatorOverhang: Dp = 5.dp
}

internal fun aliveEdgeSpring(leading: Boolean): SpringSpec<Float> =
    if (leading) aliveSpring(0.4f, .3f) else aliveSpring(0.5f, .25f)

private val aliveFollowSpring: SpringSpec<Float> = aliveSpring(0.15f, 0f)

private class AliveDragTarget(
    val left: Float,
    val right: Float,
    val following: Boolean,
    val movingRight: Boolean,
) {
    val leftSpring: SpringSpec<Float>
        get() = if (following) aliveFollowSpring else aliveEdgeSpring(!movingRight)
    val rightSpring: SpringSpec<Float>
        get() = if (following) aliveFollowSpring else aliveEdgeSpring(movingRight)
}

/** 同格拖尾 4×位移、上限 60px；跨格取消拖尾并换边，等价于 `navigationDragTarget`。 */
private fun aliveDragTarget(
    left: Float,
    width: Float,
    minLeft: Float,
    maxRight: Float,
    delta: Float,
    changedItem: Boolean,
): AliveDragTarget {
    val start = left.coerceIn(minLeft, (maxRight - width).coerceAtLeast(minLeft))
    val end = start + width
    val trail = if (changedItem) 0f else (abs(delta) * 4f).coerceAtMost(60f)
    return AliveDragTarget(
        left = if (delta > 0f && end < maxRight) start - trail else start,
        right = if (delta < 0f && start > minLeft) end + trail else end,
        following = !changedItem,
        movingRight = delta > 0f,
    )
}

/** 逐帧把滑块两端夹在首尾两格内，不会越出胶囊。 */
private fun aliveIndicatorBounds(
    left: Float,
    right: Float,
    containerWidth: Float,
    inset: Float,
    endInset: Float = inset,
): Offset {
    val min = inset.coerceIn(0f, containerWidth.coerceAtLeast(0f) / 2f)
    val max = (containerWidth - endInset.coerceAtLeast(0f)).coerceAtLeast(min)
    val start = left.coerceIn(min, max)
    return Offset(start, right.coerceIn(start, max))
}

/** 滑块本体：填充 + 贴边白内晕 + 细高光 + 蓝色跟手光（只在这一层裁切内显示）。 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAlivePill(
    fill: Color,
    glowWidthPx: Float,
    glowAlpha: Float,
    rimWidthPx: Float,
    rimAlpha: Float,
    followBrush: Brush?,
) {
    drawRect(fill)
    followBrush?.let { drawRect(brush = it) }
    val radius = size.height / 2f
    val glow = glowWidthPx.coerceAtLeast(1f)
    val inset = glow * .5f
    val path = Path().apply {
        addRoundRect(
            RoundRect(
                inset, inset, size.width - inset, size.height - inset,
                CornerRadius(radius - inset, radius - inset),
            ),
        )
    }
    clipPath(path) {
        drawIntoCanvas { canvas ->
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.WHITE
                alpha = (glowAlpha.coerceIn(0f, 1f) * 255f).toInt()
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = glow * 2.4f
                isAntiAlias = true
                maskFilter = BlurMaskFilter(glow * .9f, BlurMaskFilter.Blur.NORMAL)
            }
            canvas.nativeCanvas.drawRoundRect(
                glow * 1.2f, glow * 1.2f,
                size.width - glow * 1.2f, size.height - glow * 1.2f,
                radius, radius, paint,
            )
        }
    }
    val stroke = rimWidthPx.coerceAtLeast(.5f)
    drawRoundRect(
        color = Color.White.copy(alpha = rimAlpha.coerceIn(0f, 1f)),
        size = Size(size.width - stroke, size.height - stroke),
        topLeft = Offset(stroke / 2f, stroke / 2f),
        cornerRadius = CornerRadius(radius, radius),
        style = Stroke(width = stroke),
    )
}

/** 底栏与搜索球之间的液桥：两端钻进胶囊下面，只在缝隙里露出一段。 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAliveBridge(
    x1: Float,
    x2: Float,
    centerY: Float,
    halfFrom: Float,
    halfTo: Float,
    color: Color,
) {
    if (x2 <= x1) return
    val mid = (x1 + x2) / 2f
    val waist = minOf(halfFrom, halfTo) * .58f
    val path = Path().apply {
        moveTo(x1, centerY - halfFrom)
        cubicTo(mid, centerY - halfFrom, mid, centerY - waist, x2, centerY - halfTo)
        lineTo(x2, centerY + halfTo)
        cubicTo(mid, centerY + waist, mid, centerY + halfFrom, x1, centerY + halfFrom)
        close()
    }
    drawIntoCanvas { canvas ->
        val paint = android.graphics.Paint().apply {
            this.color = android.graphics.Color.argb(
                (color.alpha * 255f).toInt().coerceIn(0, 255),
                (color.red * 255f).toInt().coerceIn(0, 255),
                (color.green * 255f).toInt().coerceIn(0, 255),
                (color.blue * 255f).toInt().coerceIn(0, 255),
            )
            isAntiAlias = true
            style = android.graphics.Paint.Style.FILL
            maskFilter = BlurMaskFilter(4f, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.nativeCanvas.drawPath(path.asAndroidPath(), paint)
    }
}
