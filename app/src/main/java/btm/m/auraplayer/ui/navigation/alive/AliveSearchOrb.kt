// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation.alive

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.drawAppGlassBackdrop
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls

/**
 * Alive 搜索按钮：与底栏同一套材质（模糊/着色/内晕光都由 Alive 全局材质给出），
 * 按压按 `glassPressScale` 缩小，和底栏之间由液桥缝合。
 */
@Composable
internal fun AliveSearchOrb(
    diameter: Dp,
    backdrop: Backdrop?,
    accent: Color,
    dark: Boolean,
    material: AliveMaterial,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val shape = RoundedCornerShape(percent = 50)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val diameterPx = with(density) { diameter.toPx() }
    val pressScale = if (diameterPx > 0f) {
        maxOf((diameterPx - 10f * density.density) / diameterPx, .9f)
    } else {
        1f
    }
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressScale else 1f,
        animationSpec = if (pressed) aliveSpring(0.15f, 0.01f) else aliveSpring(0.3f, 0.01f),
        label = "aliveSearchPress",
    )

    Box(
        modifier
            .size(diameter)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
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
                    Modifier.clip(shape).background(top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.surfaceContainer)
                },
            )
            .clip(shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        icon()
    }
}
