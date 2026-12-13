// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation.alive

import android.graphics.BlurMaskFilter
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Alive 光学层：直接叠在现成的 HyperOS 玻璃组件上，不改它们的布局、模糊、着色与滑块动效。
 *
 * - 常驻白色内晕：沿圆角内缘一圈模糊白光，静息就在，按下更亮
 * - 内缘高光：贴边一根细白线，把材质边界定住
 * - 跟手光：按住时在手指位置起一团柔光
 * - 触摸形变：按住整体放大（[pressGrowth]），底栏传 0 就完全不形变
 * - 橡皮筋：横向拖动时前缘被拉出去，松手弹簧回弹
 */
@Composable
internal fun Modifier.aliveOptics(
    radius: Dp,
    material: AliveMaterial,
    dark: Boolean,
    pressGrowth: Float = 0f,
    rubberBand: Boolean = false,
): Modifier {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val radiusPx = with(density) { radius.toPx() }
    val glowWidthPx = with(density) { material.glowWidth.toPx() }
    val rimWidthPx = with(density) { material.rimWidth.toPx() }
    val lightRadiusPx = with(density) { material.lightRadius.toPx() }
    val maxStretchPx = with(density) { 12.dp.toPx() }

    var stretch by remember { mutableFloatStateOf(0f) }
    val press = remember { Animatable(0f) }
    var pressed by remember { mutableStateOf(false) }
    var pressPosition by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(pressed) {
        press.animateTo(if (pressed) 1f else 0f, aliveSpring(0.18f, 0.20f))
    }

    return this
        .pointerInput(rubberBand, maxStretchPx) {
            if (!rubberBand) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val anchor = down.position.x
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    stretch = ((change.position.x - anchor) * 0.45f).coerceIn(-maxStretchPx, maxStretchPx)
                }
                // 松手回弹：bounce 0.24 会轻微过冲，就是橡皮筋的手感。
                scope.launch {
                    animate(
                        initialValue = stretch,
                        targetValue = 0f,
                        animationSpec = aliveSpring(0.46f, 0.24f),
                    ) { value, _ -> stretch = value }
                }
            }
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pressPosition = down.position
                pressed = true
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    pressPosition = change.position
                    if (!change.pressed) break
                }
                pressed = false
            }
        }
        .graphicsLayer {
            val pull = stretch
            val grow = 1f + pressGrowth * press.value
            scaleX = grow * (1f + abs(pull) / size.width.coerceAtLeast(1f))
            scaleY = grow
            // 往右拉时钉住左缘，只让前缘伸出去；反方向同理。
            transformOrigin = TransformOrigin(if (pull >= 0f) 0f else 1f, 0.5f)
        }
        .drawWithContent {
            drawContent()
            val corner = CornerRadius(radiusPx, radiusPx)
            val path = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, corner)) }
            clipPath(path) {
                val pressedAmount = press.value
                val base = material.glowAlpha +
                    (material.glowPressedAlpha - material.glowAlpha) * pressedAmount
                // 浅色玻璃本身就是白的，白内晕要更高的比例才读得出来。
                val glowAlpha = (base * if (dark) 1.2f else 1.6f).coerceIn(0f, 0.55f)
                drawIntoCanvas { canvas ->
                    val paint = android.graphics.Paint().apply {
                        color = android.graphics.Color.WHITE
                        alpha = (glowAlpha * 255f).toInt().coerceIn(0, 255)
                        style = android.graphics.Paint.Style.STROKE
                        strokeWidth = glowWidthPx * 2f
                        isAntiAlias = true
                        maskFilter = BlurMaskFilter(glowWidthPx * 0.7f, BlurMaskFilter.Blur.NORMAL)
                    }
                    canvas.nativeCanvas.drawRoundRect(
                        0f,
                        0f,
                        size.width,
                        size.height,
                        radiusPx,
                        radiusPx,
                        paint,
                    )
                }
                // 内缘高光：一根贴边的细白线，把材质边界定住。
                drawRoundRect(
                    color = Color.White.copy(
                        alpha = (material.rimAlpha * (if (dark) 0.75f else 0.9f)).coerceIn(0f, 1f),
                    ),
                    size = size,
                    cornerRadius = corner,
                    style = Stroke(width = rimWidthPx * 2f),
                )
                // 跟手光：按住才有，跟着手指走。
                val lightAlpha = 0.14f * pressedAmount * (material.lightIntensity / 0.45f)
                if (lightAlpha > 0.002f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color.White.copy(alpha = lightAlpha.coerceIn(0f, 0.5f)),
                                Color.Transparent,
                            ),
                            center = pressPosition,
                            radius = lightRadiusPx,
                        ),
                        radius = lightRadiusPx,
                        center = pressPosition,
                    )
                }
            }
        }
}
