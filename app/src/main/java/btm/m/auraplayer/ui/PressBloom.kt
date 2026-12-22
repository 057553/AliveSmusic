// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.snap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.foundation.shape.CircleShape

/** 封面模拟 AOD：关闭所有按压/发光类动效。 */
val LocalStaticAod = compositionLocalOf { false }

/**
 * 与搜索页关闭按钮一致的按压反馈：放大到 [scaleUp] 再回弹 + 内部白色光晕。
 * 光晕被裁到按钮形状里，所以圆按钮和胶囊按钮都不会露出方块底。
 */
@Composable
internal fun Modifier.pressBloom(
    interactionSource: MutableInteractionSource,
    shape: Shape = CircleShape,
    glowColor: Color = Color.White,
    glowAlpha: Float = 0.30f,
    scaleUp: Float = 1.10f,
): Modifier {
    val staticAod = LocalStaticAod.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && !staticAod) scaleUp else 1f,
        animationSpec = if (staticAod) snap() else spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "pressBloomScale",
    )
    val glow by animateFloatAsState(
        targetValue = if (pressed && !staticAod) 1f else 0f,
        animationSpec = if (staticAod) snap() else tween(140),
        label = "pressBloomGlow",
    )
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clip(shape)
        .drawWithContent {
            drawContent()
            if (!staticAod && glow > 0.01f) {
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(
                            glowColor.copy(alpha = glowAlpha * glow),
                            glowColor.copy(alpha = glowAlpha * 0.35f * glow),
                            Color.Transparent,
                        ),
                        center = Offset(size.width / 2f, size.height / 2f),
                        radius = size.maxDimension * 0.72f,
                    ),
                )
            }
        }
}

/** 统一的按压缩放：列表行、筛选 tab 等大块可点击区域只做轻微回弹，不铺光晕。 */
@Composable
internal fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = .97f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "pressScale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 与 [pressScale] 完全一致的按压弹簧（同样的 spring、同样的回弹曲线），
 * 区别是把缩放放到 draw 阶段用 canvas 变换完成，不为每个列表行创建离屏图层。
 * 长列表滚动时可以省掉每行一个 RenderNode 的合成开销，视觉上完全一致。
 */
@Composable
internal fun Modifier.pressScaleInDraw(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = .97f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScaleState = animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "pressScaleInDraw",
    )
    return drawWithContent {
        // 只在 draw 阶段读动画值，避免按压期间每帧重组整行。
        val value = pressScaleState.value
        if (value == 1f) {
            drawContent()
        } else {
            scale(value, value, pivot = center) {
                this@drawWithContent.drawContent()
            }
        }
    }
}

/** 只补内部光晕，用于本身已经有缩放动效的玻璃按钮，避免重复缩放。 */
@Composable
internal fun Modifier.pressGlow(
    interactionSource: MutableInteractionSource,
    shape: Shape = CircleShape,
    glowColor: Color = Color.White,
    glowAlpha: Float = 0.26f,
): Modifier {
    val staticAod = LocalStaticAod.current
    val pressed by interactionSource.collectIsPressedAsState()
    val glow by animateFloatAsState(
        targetValue = if (pressed && !staticAod) 1f else 0f,
        animationSpec = if (staticAod) snap() else tween(140),
        label = "pressGlow",
    )
    return this
        .clip(shape)
        .drawWithContent {
            drawContent()
            if (!staticAod && glow > 0.01f) {
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(
                            glowColor.copy(alpha = glowAlpha * glow),
                            Color.Transparent,
                        ),
                        center = Offset(size.width / 2f, size.height / 2f),
                        radius = size.maxDimension * 0.7f,
                    ),
                )
            }
        }
}
