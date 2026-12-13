// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.DEFAULT_MATERIAL_EXPRESSIVE_SEED
import btm.m.auraplayer.ui.LocalAdvancedMaterialEnabled
import btm.m.auraplayer.ui.LocalAuraExpressiveScheme
import btm.m.auraplayer.ui.rememberAuraExpressiveScheme
import btm.m.auraplayer.ui.rememberModuleNavigationMaterial
import btm.m.auraplayer.ui.miuixHyperGlassSurface
import btm.m.auraplayer.ui.materialOptics
import btm.m.auraplayer.ui.withMaterialShadow
import btm.m.auraplayer.ui.drawLiquidGlassBackdrop
import btm.m.auraplayer.ui.navigation.LocalCouiChromeBackdrop
import btm.m.auraplayer.ui.navigation.NavigationStyle
import btm.m.auraplayer.ui.navigation.couiChromeSurface
import btm.m.auraplayer.ui.navigation.withNavigationHighlight
import btm.m.auraplayer.ui.softGlassSurface
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** One recipe for the real mini player and the material settings preview. */
@Composable
internal fun Modifier.miniPlayerMaterial(
    backdrop: Backdrop,
    style: String,
    shape: Shape,
    expansion: Float = 0f,
    settledBaseColor: Color? = null,
    navigationBackdrop: MiuixBackdrop? = null,
): Modifier {
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val progress = expansion.coerceIn(0f, 1f)
    if (style == NavigationStyle.COUI.preferenceValue && android.os.Build.VERSION.SDK_INT >= 34 &&
        LocalCouiChromeBackdrop.current != null
    ) {
        // ColorOS 样式：迷你播放器与底栏共用同一套采样玻璃 + 按压/聚光，尺寸和位置不动。
        return couiChromeSurface(shape, dark, interactive = false)
    }
    val navigation = NavigationStyle.fromPreference(style)
    fun morphColor(miniColor: Color): Color = settledBaseColor?.let { lerp(miniColor, it, progress) } ?: miniColor
    if (style == NavigationStyle.SOFT_GLASS.preferenceValue) {
        val container = MiuixTheme.colorScheme.surfaceContainer
        val base = morphColor(container)
        if (!LocalAdvancedMaterialEnabled.current || !isRuntimeShaderSupported() ||
            (progress >= .24f && settledBaseColor != null)
        ) {
            return background(base, shape)
        }
        val glassAlpha = (1f - progress / .24f).coerceIn(0f, 1f)
        val material = rememberModuleNavigationMaterial(style)
        return softGlassSurface(
            backdrop, shape, fill = base, alpha = glassAlpha,
            navigationMaterial = material,
            shadow = { Shadow.Default.copy(radius = 6.dp, alpha = .35f * glassAlpha) },
            onDrawSurface = {
                drawRect(container.copy(alpha = material.alpha(.33f) * glassAlpha))
                if (settledBaseColor != null) drawRect(base.copy(alpha = 1f - glassAlpha))
            },
        )
    }
    if (style == NavigationStyle.HYPER_OS.preferenceValue) {
        val backingAlpha = (progress / .24f).coerceIn(0f, 1f)
        val container = MiuixTheme.colorScheme.surfaceContainer
        val base = morphColor(container)
        if (backingAlpha >= 1f && settledBaseColor != null) return background(base, shape)
        if (settledBaseColor != null && (!LocalAdvancedMaterialEnabled.current ||
                navigationBackdrop == null || !isRuntimeShaderSupported())) {
            return background(base, shape)
        }
        val backing = if (settledBaseColor == null) Modifier else Modifier.background(base.copy(alpha = backingAlpha), shape)
        val material = rememberModuleNavigationMaterial(style)
        return this.materialOptics(shape, material, dark).then(
            miuixHyperGlassSurface(
                backdrop = navigationBackdrop,
                shape = shape,
                material = GlassNavigationBarDefaults.material(),
                stroke = GlassNavigationBarDefaults.stroke().withNavigationHighlight(material),
                shadow = GlassShadows.Float.withMaterialShadow(material.shadowScale()),
                fill = container,
                alpha = 1f - backingAlpha,
                navigationMaterial = material,
            ),
        ).then(backing)
    }
    val chromeStyle = btm.m.auraplayer.ui.resolveBottomBarChromeUiStyle(style)
    if (chromeStyle == btm.m.auraplayer.ui.AppUiStyle.MATERIAL) {
        val expressive = LocalAuraExpressiveScheme.current ?: rememberAuraExpressiveScheme(DEFAULT_MATERIAL_EXPRESSIVE_SEED, dark)
        val fade = (1f - expansion).coerceIn(0f, 1f)
        val container = expressive.surfaceContainerHigh
        return this
            .shadow(
                elevation = (6 * fade).dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = (if (dark) .45f else .18f) * fade),
                spotColor = Color.Black.copy(alpha = (if (dark) .45f else .18f) * fade),
            )
            .background(morphColor(container), shape)
            .border(BorderStroke(1.dp, expressive.outlineVariant.copy(alpha = (if (dark) .32f else .5f) * fade)), shape)
    }
    if (chromeStyle == btm.m.auraplayer.ui.AppUiStyle.ONE) {
        val onePalette = btm.m.auraplayer.ui.rememberActiveOneUiPalette()
        val fade = (1f - expansion).coerceIn(0f, 1f)
        val container = Color(onePalette.card)
        return this
            .shadow(
                elevation = (6 * fade).dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = (if (dark) .48f else .14f) * fade),
                spotColor = Color.Black.copy(alpha = (if (dark) .48f else .14f) * fade),
            )
            .background(morphColor(container), shape)
            .border(BorderStroke(0.75.dp, Color(onePalette.divider).copy(alpha = fade)), shape)
    }
    if (!LocalAdvancedMaterialEnabled.current) {
        val fade = (1f - expansion).coerceIn(0f, 1f)
        val solidContainer = if (dark) Color(0xFF242424) else Color(0xFFF5F5F5)
        return this
            .shadow(
                elevation = (6 * fade).dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = .35f * fade),
                spotColor = Color.Black.copy(alpha = .35f * fade),
            )
            .background(morphColor(solidContainer), shape)
    }
    // Keep interpolating the backing color after the glass effects have faded out.
    val liquid = style == "liquid_glass"
    val harmony = style == "harmony_os_floating"
    val tint = if (liquid) (if (dark) Color(0xFF121212) else Color(0xFFFAFAFA)).copy(alpha = .4f)
        else if (dark) Color.Black.copy(alpha = if (harmony) .36f else .30f)
        else Color(0xFFF5F5F5).copy(alpha = if (harmony) .48f else .42f)
    val base = morphColor(tint.copy(alpha = 1f))
    if (progress >= .24f && settledBaseColor != null) {
        return background(base, shape)
    }
    val isMorphing = progress > .001f
    val glassFade = (1f - progress / .24f).coerceIn(0f, 1f)
    val lensFade = (1f - progress / .12f).coerceIn(0f, 1f)
    val backingAlpha = if (settledBaseColor != null) (progress / .24f).coerceIn(0f, 1f) else 0f
    val material = rememberModuleNavigationMaterial(style)
    return drawLiquidGlassBackdrop(backdrop = backdrop, shape = { shape }, followAppGlassMaterial = false,
        useMochi = navigation.followsLiquidGlassVersion, effects = {
        vibrancy()
        blur(playerMiniBlurRadius(style, material.blur).toPx())
        if (lensFade > .01f) {
            val chromatic = !isMorphing && (material.dispersion ?: false)
            if (liquid) {
                lens(
                    24.dp.toPx() * material.thickness / 100f * lensFade,
                    24.dp.toPx() * material.refraction / 100f * lensFade,
                    chromaticAberration = chromatic,
                )
            } else {
                lens(
                    16.dp.toPx() * material.thickness / 100f * lensFade,
                    32.dp.toPx() * material.refraction / 100f * lensFade,
                    depthEffect = !isMorphing,
                    chromaticAberration = chromatic,
                )
            }
        }
    }, highlight = if (glassFade > .01f) ({
        Highlight.Default.copy(alpha = material.light((if (dark) .78f else .96f) * if (harmony) .72f else 1f) * glassFade)
    }) else null,
        shadow = if (glassFade > .01f) ({
            Shadow.Default.copy(radius = 6.dp, alpha = .35f * glassFade)
        }) else null,
        onDrawSurface = {
            if (glassFade > .001f) drawRect(tint.copy(alpha = material.alpha(tint.alpha) * glassFade))
            if (settledBaseColor != null && backingAlpha > .001f) drawRect(base.copy(alpha = backingAlpha))
        }, glassAlpha = glassFade)
}
