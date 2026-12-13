// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.navigation.NavigationMaterial
import com.haooz.softglass.GlassMaterialLevel
import com.haooz.softglass.GlassPreset
import com.haooz.softglass.backdrop.GlassBackdrop
import com.haooz.softglass.backdrop.GlassEffectScope
import com.haooz.softglass.backdrop.drawBackdrop
import com.haooz.softglass.backdrop.effects.blur
import com.haooz.softglass.backdrop.effects.runtimeShaderEffect
import com.haooz.softglass.backdrop.shadow.Shadow as SoftShadow
import com.haooz.softglass.chromeStyle
import com.haooz.softglass.glass.BrightTone
import com.haooz.softglass.glass.NoneFill
import com.haooz.softglass.glass.SOFT_GLASS_LIVE_SHADER
import com.haooz.softglass.glass.applySoftGlassLive
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.RoundedRectangularShape
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.blur.textureBlur

/** 柔光玻璃的唯一参数源：由 HyperOS 底部的材质条目注入。 */
internal val LocalSoftGlassNavigationMaterial = staticCompositionLocalOf { NavigationMaterial() }

@Composable
internal fun Modifier.softGlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    fill: Color = MiuixTheme.colorScheme.surfaceContainer,
    thick: Boolean = false,
    alpha: Float = 1f,
    highlight: Boolean = true,
    shadow: (() -> Shadow?)? = { Shadow.Default },
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    dark: Boolean = MiuixTheme.colorScheme.surface.luminance() < .5f,
    navigationMaterial: NavigationMaterial = LocalSoftGlassNavigationMaterial.current,
    opticsInnerGlow: Boolean = true,
    opticsFollowLight: Boolean = true,
): Modifier {
    if (backdrop == null || !LocalAdvancedMaterialEnabled.current || !isRuntimeShaderSupported()) {
        val positioned = if (layerBlock == null) this else graphicsLayer(layerBlock)
        return positioned.background(fill.copy(alpha = alpha), shape)
    }
    // Sample the existing Compose recording instead of adding a second recording of the page.
    val source = remember(backdrop) {
        object : GlassBackdrop {
            override val isCoordinatesDependent: Boolean get() = backdrop.isCoordinatesDependent

            override fun DrawScope.drawBackdrop(
                density: Density,
                coordinates: LayoutCoordinates?,
                layerBlock: (GraphicsLayerScope.() -> Unit)?,
            ) {
                if (isCoordinatesDependent && coordinates?.isAttached != true) return
                with(backdrop) { drawBackdrop(density, coordinates, layerBlock) }
            }
        }
    }
    val blurScale = navigationMaterial.blur / 100f
    val refractionScale = navigationMaterial.refraction / 100f
    val effects: GlassEffectScope.() -> Unit = remember(dark, thick, alpha, highlight, blurScale, refractionScale) {
        val preset = GlassPreset.Default.chromeStyle(
            level = GlassMaterialLevel.SOFT,
            isDark = dark,
            // Keep the sampled backdrop as the color source. A fixed BarFill or
            // CustomizeFill masks the content-aware color mix inside SoftGlass.
            fill = NoneFill,
            tone = BrightTone,
        )
        val style = preset.copy(
            // SoftGlass samples contentBig from the backdrop for its color mix.
            // These values keep that sample visible while retaining the edge tint.
            alpha = (alpha * 0.78f).coerceIn(0f, 0.86f),
            thickness = 144f,
            refractionScale = 1.3f * refractionScale,
            smallBlurRadius = preset.smallBlurRadius * blurScale,
            bigBlurRadius = preset.bigBlurRadius * blurScale,
            innerColorMix = 0.68f,
            bodyDensity = 0.62f,
            bgColorSaturation = 0.42f,
            bgColorBrightness = 0.015f,
            saturation = 1.45f,
            brightness = 0.02f,
            edgeHighlight = highlight,
        )
        val applyEffects: GlassEffectScope.() -> Unit = {
            if (size.isSpecified && size.minDimension > 0f) {
                val radius = cornerRadiusPx()
                if (blurScale > 0f) blur((if (thick) 12.dp else 6.dp).toPx() * blurScale)
                runtimeShaderEffect("AuraSoftGlass", SOFT_GLASS_LIVE_SHADER, "content") {
                    applySoftGlassLive(style, size.width, size.height, padding, radius, density)
                }
            }
        }
        applyEffects
    }
    val shadowScale = navigationMaterial.shadowScale()
    val surfaceShadow = shadow?.invoke()
    val tintAlpha = navigationMaterial.alpha(if (thick) .24f else if (dark) .18f else .22f)
    val baseSurface: DrawScope.() -> Unit = onDrawSurface ?: remember(fill, tintAlpha, alpha) {
        { drawRect(fill.copy(alpha = tintAlpha * alpha)) }
    }
    // Draw the inner glow as part of the glass surface, above the backdrop but below the
    // component's children. Relying on a modifier outside the glass layer can be covered by
    // some render paths, which is why search surfaces previously looked like plain outlines.
    val surface: DrawScope.() -> Unit = {
        baseSurface()
        if (opticsInnerGlow) {
            drawMaterialInnerGlow(
                path = outlinePath(shape),
                scale = navigationMaterial.innerGlowScale(),
                dark = dark,
                rangeScale = navigationMaterial.innerGlowRangeScale(),
            )
        }
    }
    val miuixBlurRadius = if (thick) 5.2f else 4.2f
    val miuixBlur = if (blurScale == 0f) Modifier else Modifier.textureBlur(
        backdrop = rememberMiuixBackdropSource(backdrop),
        shape = shape,
        blurRadius = miuixBlurRadius * blurScale,
        noiseCoefficient = 0f,
    )
    return this
        .materialSurfaceShadow(shape, surfaceShadow, shadowScale)
        .materialOptics(
            shape = shape,
            material = navigationMaterial,
            dark = dark,
            innerGlow = false,
            followLight = opticsFollowLight,
        )
        .then(miuixBlur)
        .then(drawBackdrop(
            backdrop = source,
            shape = { shape },
            effects = effects,
            shadow = null,
            layerBlock = layerBlock,
            onDrawSurface = surface,
        ))
}

private fun GlassEffectScope.cornerRadiusPx(): Float = when (val outlineShape = shape) {
    is RoundedRectangularShape -> outlineShape.corners(size, layoutDirection, this).let {
        minOf(it.topLeft, it.topRight, it.bottomLeft, it.bottomRight)
    }
    is CornerBasedShape -> with(outlineShape) {
        minOf(topStart.toPx(size, this@cornerRadiusPx), topEnd.toPx(size, this@cornerRadiusPx),
            bottomStart.toPx(size, this@cornerRadiusPx), bottomEnd.toPx(size, this@cornerRadiusPx))
    }
    else -> (outlineShape.createOutline(size, layoutDirection, this) as? Outline.Rounded)?.roundRect?.let {
        minOf(it.topLeftCornerRadius.x, it.topRightCornerRadius.x, it.bottomLeftCornerRadius.x, it.bottomRightCornerRadius.x)
    } ?: 0f
}
