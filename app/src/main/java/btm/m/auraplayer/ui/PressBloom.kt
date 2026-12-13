// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.CircleShape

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
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) scaleUp else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "pressBloomScale",
    )
    val glow by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(140),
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
            if (glow > 0.01f) {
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

/** 只补内部光晕，用于本身已经有缩放动效的玻璃按钮，避免重复缩放。 */
@Composable
internal fun Modifier.pressGlow(
    interactionSource: MutableInteractionSource,
    shape: Shape = CircleShape,
    glowColor: Color = Color.White,
    glowAlpha: Float = 0.26f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val glow by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(140),
        label = "pressGlow",
    )
    return this
        .clip(shape)
        .drawWithContent {
            drawContent()
            if (glow > 0.01f) {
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
