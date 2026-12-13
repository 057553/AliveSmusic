// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.itos.coui.backdrop.CouiBackdrop
import com.itos.coui.backdrop.drawCouiBackdrop
import com.itos.coui.effect.rememberCouiSpotlight
import com.itos.coui.effect.SpotlightPreset
import com.itos.coui.motion.couiPressMotion
import com.itos.coui.motion.couiTouchMotion
import com.itos.coui.motion.rememberCouiPressMotion
import com.itos.coui.motion.rememberCouiTouchMotion

/**
 * ColorOS 样式的安全镀铬层：复用宿主离屏背景做采样玻璃，叠加 COUI 按压弹簧、拖拽形变和指尖聚光。
 * 不启用 COUI 材质 SDF / 投影 / 融球管线，因此三个镀铬表面（底栏胶囊、搜索钮、迷你播放器）材质一致，
 * 也不会在静止时被融球连成一片；组件宽高和位置保持不变。
 */
val LocalCouiChromeBackdrop = staticCompositionLocalOf<CouiBackdrop?> { null }

@Composable
internal fun Modifier.couiChromeSurface(
    shape: Shape,
    dark: Boolean,
    interactive: Boolean = true,
): Modifier {
    val backdrop = LocalCouiChromeBackdrop.current
    if (backdrop == null || Build.VERSION.SDK_INT < 34) return this
    val motion = rememberCouiTouchMotion(interactive)
    val press = rememberCouiPressMotion()
    val (lightInput, drawLight) = rememberCouiSpotlight(
        interactive = interactive,
        preset = SpotlightPreset.OpaqueSmall2,
        dark = dark,
        color = Color.White,
    )
    val blurPx = with(LocalDensity.current) { 20.dp.toPx() }
    val surfaceTint = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f)
    return this
        .graphicsLayer {
            translationX = motion.translationX.value
            translationY = motion.translationY.value
            scaleX = motion.scaleX.value + press.scale.value - 1f
            scaleY = motion.scaleY.value + press.scale.value - 1f
        }
        .then(
            if (interactive) Modifier
                .couiTouchMotion(motion, true)
                .couiPressMotion(press, true)
                .then(lightInput)
            else Modifier,
        )
        .drawCouiBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = { blur(blurPx) },
            onDrawSurface = { drawRect(surfaceTint) },
        )
        .clip(shape)
        .drawBehind { drawLight?.invoke(this) }
}
