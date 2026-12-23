// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.launch
import btm.m.auraplayer.ui.LocalStaticAod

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
    val staticAod = LocalStaticAod.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && !staticAod) pressScale else 1f,
        animationSpec = if (staticAod) snap() else spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "playerPressScale",
    )
    val glow by animateFloatAsState(
        targetValue = if (pressed && !staticAod) 1f else 0f,
        animationSpec = if (staticAod) snap() else tween(150),
        label = "playerPressGlow",
    )
    return this
        .graphicsLayer {
            transformOrigin = TransformOrigin(0.5f, 0.5f)
            scaleX = scale
            scaleY = scale
        }
        .drawWithContent {
            if (!staticAod && glow > 0.01f) {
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
            if (!staticAod && glow > 0.01f) {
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

/**
 * 首页卡片按钮的按压反馈：pointerInput 直接跟踪按下（不经过 clickable 的按压判定延迟，
 * 快速点一下也会立刻响应），弹簧放大 + 白色高光闪光（画在内容之上，不被胶囊背景遮挡）。
 * 动画值只在绘制阶段读取，不触发逐帧重组。
 */
@Composable
internal fun Modifier.homePressBloom(
    glowColor: Color,
    pressScale: Float = 1.16f,
    flashAlpha: Float = 0.36f,
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val staticAod = LocalStaticAod.current
    val currentOnClick by rememberUpdatedState(onClick)
    val scale = remember { Animatable(1f) }
    val flash = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    return this
        .graphicsLayer {
            transformOrigin = TransformOrigin(0.5f, 0.5f)
            scaleX = scale.value
            scaleY = scale.value
        }
        .drawWithContent {
            drawContent()
            val f = flash.value
            if (!staticAod && f > 0.01f) {
                val radius = size.maxDimension * 0.78f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = flashAlpha * f),
                            glowColor.copy(alpha = 0.24f * f),
                            Color.Transparent,
                        ),
                        center = Offset(size.width / 2f, size.height / 2f),
                        radius = radius,
                    ),
                    radius = radius,
                )
            }
        }
        .pointerInput(enabled, staticAod) {
            if (!enabled) return@pointerInput
            detectTapGestures(
                onPress = {
                    if (!staticAod) {
                        scope.launch { scale.animateTo(pressScale, tween(80, easing = FastOutSlowInEasing)) }
                        scope.launch { flash.animateTo(1f, tween(60)) }
                    }
                    val released = tryAwaitRelease()
                    if (released) {
                        scope.launch {
                            if (!staticAod) {
                                // 快速点按也补足一次完整的「弹一下」，不会因为松手太快看不到反馈。
                                if (scale.value < pressScale * 0.86f) {
                                    scale.animateTo(pressScale, tween(55, easing = FastOutSlowInEasing))
                                }
                                launch { flash.animateTo(0f, tween(220)) }
                                scale.animateTo(
                                    1f,
                                    spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMediumLow,
                                    ),
                                )
                            }
                        }
                    } else {
                        scope.launch {
                            scale.animateTo(1f, tween(120))
                            flash.animateTo(0f, tween(120))
                        }
                    }
                },
                onTap = { currentOnClick() },
            )
        }
        .semantics(mergeDescendants = true) {
            role = Role.Button
            onClick {
                currentOnClick()
                true
            }
        }
}
