// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.navigation.NavigationMaterial

/**
 * 材质光学层：贴着完整组件外轮廓的白色内晕光，以及按住时跟随手指的白光。
 * 它画在组件内容之上，但强度很低，只负责把材质边缘和触摸位置点亮。
 */
@Composable
internal fun Modifier.materialOptics(
    shape: Shape,
    material: NavigationMaterial,
    dark: Boolean,
    innerGlow: Boolean = true,
    followLight: Boolean = true,
): Modifier {
    if ((!innerGlow || material.innerGlow <= 0) && (!followLight || material.followLight <= 0)) return this
    val touching = remember { mutableStateOf(false) }
    val touchPosition = remember { mutableStateOf(Offset.Zero) }
    val pointer = if (followLight && material.followLight > 0) {
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touching.value = true
                touchPosition.value = down.position
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        touchPosition.value = change.position
                        if (!change.pressed) break
                    }
                } finally {
                    touching.value = false
                }
            }
        }
    } else {
        Modifier
    }
    return this.then(pointer).drawWithContent {
        drawContent()
        val path = outlinePath(shape)
        if (innerGlow) {
            drawMaterialInnerGlow(path, material.innerGlowScale(), dark, material.innerGlowRangeScale())
        }
        if (followLight && touching.value) {
            drawMaterialFollowLight(path, touchPosition.value, material.followLight / 100f, dark)
        }
    }
}

/** Press feedback for the round material buttons: 1.1x scale with a soft spring. */
@Composable
internal fun Modifier.pressScale(
    pressedScale: Float = 1.1f,
    shadowElevation: Dp = 0.dp,
    shape: Shape = CircleShape,
): Modifier {
    val pressed = remember { mutableStateOf(false) }
    val progress by animateFloatAsState(
        targetValue = if (pressed.value) 1f else 0f,
        animationSpec = spring(stiffness = 700f, dampingRatio = .72f),
        label = "materialPressScale",
    )
    return this
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pressed.value = true
                try {
                    waitForUpOrCancellation(PointerEventPass.Initial)
                } finally {
                    pressed.value = false
                }
            }
        }
        .graphicsLayer {
            val scale = 1f + (pressedScale - 1f) * progress
            scaleX = scale
            scaleY = scale
            if (shadowElevation > 0.dp) {
                this.shape = shape
                clip = false
                this.shadowElevation = shadowElevation.toPx() * progress
                ambientShadowColor = Color.Black
                spotShadowColor = Color.Black
            }
        }
}

internal fun DrawScope.outlinePath(shape: Shape): Path {
    val outline = shape.createOutline(size, layoutDirection, this)
    return Path().apply {
        when (outline) {
            is Outline.Rectangle -> addRect(outline.rect)
            is Outline.Rounded -> addRoundRect(outline.roundRect)
            is Outline.Generic -> addPath(outline.path)
        }
    }
}

/**
 * 白色内晕光：用多层由宽到窄的半透明描边叠出柔和渐变，只保留形状内侧。
 * 不依赖 BlurMaskFilter（硬件画布上可能被忽略而变成一圈硬白边）。
 */
internal fun DrawScope.drawMaterialInnerGlow(
    path: Path,
    scale: Float,
    dark: Boolean,
    rangeScale: Float = 1f,
) {
    if (scale <= 0f || rangeScale <= 0f) return
    // 1.0.50 recipe restored: soft stacked strokes plus a white rim that only
    // appears at the top of the range.
    val peak = ((if (dark) .22f else .24f) * scale * (1f + .55f * (scale - 1f) / 2f))
        .coerceIn(0f, 1f)
    if (peak <= .003f) return
    val baseDepth = (minOf(size.width, size.height) * .17f)
        .coerceIn(5.dp.toPx(), 11.dp.toPx())
    val maxDepth = minOf(size.width, size.height) * .45f
    val depth = (baseDepth * rangeScale).coerceIn(0f, maxDepth)
    if (depth <= .1f) return
    val steps = 24
    val weightSum = (steps * (steps + 1) / 2f)
    clipPath(path) {
        for (i in steps downTo 1) {
            val inner = depth * i / steps
            val alpha = peak * (steps - i + 1) / weightSum
            drawPath(
                path = path,
                color = Color.White.copy(alpha = alpha),
                style = Stroke(width = inner * 2f),
            )
        }
        val rim = (scale - 2f).coerceIn(0f, 1f)
        if (rim > 0f && depth > 0f) {
            drawPath(
                path = path,
                color = Color.White.copy(alpha = rim),
                style = Stroke(width = 1.2.dp.toPx()),
            )
        }
    }
}

/** 跟手光：手指附近的一团白光，裁在形状内。 */
internal fun DrawScope.drawMaterialFollowLight(path: Path, center: Offset, scale: Float, dark: Boolean) {
    if (scale <= 0f) return
    val peak = ((if (dark) .13f else .17f) * scale).coerceIn(0f, .34f)
    if (peak <= .003f) return
    val radius = (minOf(size.width, size.height) * .7f)
        .coerceIn(28.dp.toPx(), 84.dp.toPx())
    clipPath(path) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = peak),
                    Color.White.copy(alpha = peak * .32f),
                    Color.Transparent,
                ),
                center = center,
                radius = radius,
            ),
            radius = radius,
            center = center,
        )
    }
}
