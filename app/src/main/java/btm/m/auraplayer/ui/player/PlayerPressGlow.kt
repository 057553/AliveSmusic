// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Replaces the circular ripple with a press scale-up plus a HYPER-style bloom:
 * a soft accent halo behind the control and a white core glow over it.
 */
@Composable
internal fun Modifier.playerHyperPress(
    interactionSource: MutableInteractionSource,
    glowColor: Color,
    pressScale: Float = 1.15f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "playerPressScale",
    )
    val glow by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(150),
        label = "playerPressGlow",
    )
    return this
        .graphicsLayer {
            transformOrigin = TransformOrigin(0.5f, 0.5f)
            scaleX = scale
            scaleY = scale
        }
        .drawWithContent {
            if (glow > 0.01f) {
                val haloRadius = size.minDimension * 0.95f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            glowColor.copy(alpha = 0.55f * glow),
                            glowColor.copy(alpha = 0.20f * glow),
                            Color.Transparent,
                        ),
                        center = Offset(size.width / 2f, size.height / 2f),
                        radius = haloRadius,
                    ),
                    radius = haloRadius,
                )
            }
            drawContent()
            if (glow > 0.01f) {
                val coreRadius = size.minDimension * 0.62f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.30f * glow),
                            Color.White.copy(alpha = 0.10f * glow),
                            Color.Transparent,
                        ),
                        center = Offset(size.width / 2f, size.height / 2f),
                        radius = coreRadius,
                    ),
                    radius = coreRadius,
                )
            }
        }
}
