// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.data.AppGlassMaterial
import btm.m.auraplayer.ui.navigation.NavigationMaterial
import btm.m.auraplayer.ui.navigation.alive.aliveSurface
import btm.m.auraplayer.ui.navigation.alive.rememberAliveMaterialSettings
import btm.m.auraplayer.data.LiquidGlassVersion
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.progressiveTextureBlur
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbar
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbarDefaults
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.GlassMaterial
import top.yukonga.miuix.kmp.material.GlassShadow
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.min

internal val LocalAppGlassMaterial = staticCompositionLocalOf { AppGlassMaterial.GLASS }
internal val LocalLiquidGlassVersion = staticCompositionLocalOf { LiquidGlassVersion.V26 }

/** 材质家族：Alive 复用液态玻璃的组件分支，纯色复用 Hyper Glass 的纯色回退。 */
internal val AppGlassMaterial.renderFamily: AppGlassMaterial
    get() = when (this) {
        AppGlassMaterial.ALIVE -> AppGlassMaterial.GLASS
        AppGlassMaterial.SOLID -> AppGlassMaterial.HYPER_GLASS
        else -> this
    }

@Composable
@ReadOnlyComposable
internal fun usesHyperGlass(): Boolean = LocalAppGlassMaterial.current.renderFamily == AppGlassMaterial.HYPER_GLASS

@Composable
@ReadOnlyComposable
internal fun usesSoftGlass(): Boolean = LocalAppGlassMaterial.current.renderFamily == AppGlassMaterial.SOFT_GLASS

@Composable
@ReadOnlyComposable
internal fun usesAliveGlass(): Boolean = LocalAppGlassMaterial.current == AppGlassMaterial.ALIVE

@Composable
@ReadOnlyComposable
internal fun usesSolidGlass(): Boolean = LocalAppGlassMaterial.current == AppGlassMaterial.SOLID

internal fun AppGlassMaterial.label(): String = when (this) {
    AppGlassMaterial.GLASS -> tr("app_glass_material_glass", "Liquid Glass")
    AppGlassMaterial.HYPER_GLASS -> tr("app_glass_material_hyper", "Hyper Glass")
    AppGlassMaterial.SOFT_GLASS -> tr("app_glass_material_soft", "柔光玻璃")
    AppGlassMaterial.ALIVE -> tr("alive_material_title", "Alive 材质")
    AppGlassMaterial.SOLID -> tr("search_material_solid", "纯色")
}

@Composable
@ReadOnlyComposable
internal fun usesMochiGlass(followAppGlassMaterial: Boolean = true): Boolean =
    (!followAppGlassMaterial || LocalAppGlassMaterial.current == AppGlassMaterial.GLASS) &&
        LocalLiquidGlassVersion.current == LiquidGlassVersion.V27 &&
        LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()

/** Reuse the content recording and its coordinates, with MIUIX owning the material render. */
private class MiuixBackdropSource(private val source: Backdrop) : MiuixBackdrop {
    override val isCoordinatesDependent: Boolean get() = source.isCoordinatesDependent

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
        downscaleFactor: Float,
    ) {
        val sampleScale = 1f / downscaleFactor.coerceAtLeast(1f)
        scale(sampleScale, pivot = Offset.Zero) {
            with(source) { drawBackdrop(density, coordinates, layerBlock) }
        }
    }
}

/** Reuses Aura's Kyant backdrop with the MIUIX texture-blur renderer. */
@Composable
internal fun rememberMiuixBackdropSource(backdrop: Backdrop): MiuixBackdrop =
    remember(backdrop) { MiuixBackdropSource(backdrop) }

@Composable
internal fun Modifier.hyperGlassProgressiveBlur(
    backdrop: Backdrop,
    blurRadius: Dp,
    startFraction: Float,
): Modifier {
    if (!LocalAdvancedMaterialEnabled.current || !isRuntimeShaderSupported()) return this
    val source = remember(backdrop) { MiuixBackdropSource(backdrop) }
    val radius = with(androidx.compose.ui.platform.LocalDensity.current) { blurRadius.toPx() }
    return progressiveTextureBlur(
        backdrop = source,
        shape = RectangleShape,
        blurRadius = radius,
        gradient = ProgressiveBlur.Top.copy(startFraction = startFraction),
    )
}

@Composable
internal fun GlassMaterial.translucentHyperGlass(navigationMaterial: NavigationMaterial? = null): GlassMaterial =
    remember(this, navigationMaterial?.blur, navigationMaterial?.opacity) {
        fun Color.translucent() = copy(alpha = navigationMaterial?.alpha(alpha * .5f) ?: alpha * .5f)
        copy(
            blurRadius = blurRadius * (.5f * (navigationMaterial?.blur ?: 100) / 100f),
            first = first.copy(color = first.color.translucent()),
            second = second?.let { it.copy(color = it.color.translucent()) },
            third = third?.let { it.copy(color = it.color.translucent()) },
        )
    }

/** 取形状的主圆角（像素）。圆形与胶囊取短边一半。 */
internal fun Shape.aliveCornerRadiusPx(size: Size, density: Density): Float = when (this) {
    CircleShape -> min(size.width, size.height) / 2f
    is CornerBasedShape -> topStart.toPx(size, density)
    else -> 0f
}

/** 材质选择 Alive 时，玻璃表面改走 Alive 单表面渲染。 */
@Composable
internal fun Modifier.aliveAwareGlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    fill: Color,
    modifier: Modifier = Modifier,
): Modifier? {
    val settings = rememberAliveMaterialSettings()
    if (!usesAliveGlass()) return null
    val density = androidx.compose.ui.platform.LocalDensity.current
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    return modifier.aliveSurface(
        backdrop = backdrop,
        shape = shape,
        radius = { size -> shape.aliveCornerRadiusPx(size, density) },
        dark = dark,
        accent = MiuixTheme.colorScheme.primary,
        material = settings.material(),
        fallback = fill,
    )
}

@Composable
internal fun Modifier.hyperGlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    material: GlassMaterial = GlassFloatingToolbarDefaults.material(),
    stroke: EdgeStroke? = GlassFloatingToolbarDefaults.stroke(),
    shadow: GlassShadow? = GlassShadows.Regular,
    fill: Color = GlassFloatingToolbarDefaults.fill(),
    alpha: Float = 1f,
): Modifier {
    aliveAwareGlassSurface(backdrop, shape, fill, this)?.let { return it }
    val source = if (backdrop != null && LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()) {
        remember(backdrop) { MiuixBackdropSource(backdrop) }
    } else null
    return miuixHyperGlassSurface(source, shape, material, stroke, shadow, fill, alpha)
}

@Composable
internal fun Modifier.miuixHyperGlassSurface(
    backdrop: MiuixBackdrop?,
    shape: Shape,
    material: GlassMaterial = GlassFloatingToolbarDefaults.material(),
    stroke: EdgeStroke? = GlassFloatingToolbarDefaults.stroke(),
    shadow: GlassShadow? = GlassShadows.Regular,
    fill: Color = GlassFloatingToolbarDefaults.fill(),
    alpha: Float = 1f,
    navigationMaterial: NavigationMaterial? = null,
): Modifier {
    val glassShape = remember(shape) {
        when (shape) {
            is GlassShape -> shape
            is CornerBasedShape -> GlassShape(shape.topStart, shape.topEnd, shape.bottomEnd, shape.bottomStart)
            RectangleShape -> GlassShape(0.dp)
            else -> GlassShape(CornerSize(50), CornerSize(50), CornerSize(50), CornerSize(50))
        }
    }
    if (usesSolidGlass()) return background(fill.copy(alpha = 1f), shape)
    if (!LocalAdvancedMaterialEnabled.current || backdrop == null || !isRuntimeShaderSupported()) {
        return background(fill.copy(alpha = alpha), shape)
    }
    return glassPanel(
        backdrop = backdrop,
        shape = glassShape,
        material = material.translucentHyperGlass(navigationMaterial),
        stroke = stroke,
        shadow = shadow,
        alpha = alpha,
        shading = false,
        fallback = Modifier.background(fill.copy(alpha = 1f), shape),
    )
}

@Composable
internal fun Modifier.drawAppGlassBackdrop(
    backdrop: Backdrop,
    shape: () -> Shape,
    effects: BackdropEffectScope.() -> Unit,
    highlight: (() -> Highlight?)? = { Highlight.Default },
    shadow: (() -> Shadow?)? = { Shadow.Default },
    innerShadow: (() -> InnerShadow?)? = null,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
): Modifier {
    val aliveSettings = rememberAliveMaterialSettings()
    if (usesAliveGlass()) {
        val aliveOutline = shape()
        val density = androidx.compose.ui.platform.LocalDensity.current
        val aliveDark = MiuixTheme.colorScheme.surface.luminance() < .5f
        return aliveSurface(
            backdrop = backdrop,
            shape = aliveOutline,
            radius = { size -> aliveOutline.aliveCornerRadiusPx(size, density) },
            dark = aliveDark,
            accent = MiuixTheme.colorScheme.primary,
            material = aliveSettings.material(),
            fallback = MiuixTheme.colorScheme.surfaceContainer,
        )
    }
    if (usesSolidGlass()) {
        val solidOutline = shape()
        return background(MiuixTheme.colorScheme.surfaceContainer, solidOutline)
            .clip(solidOutline)
            .drawBehind { onDrawSurface?.invoke(this) }
    }
    if (!usesHyperGlass()) {
        return drawLiquidGlassBackdrop(
            backdrop = backdrop,
            shape = shape,
            effects = effects,
            highlight = highlight,
            shadow = shadow,
            innerShadow = innerShadow,
            layerBlock = layerBlock,
            onDrawSurface = onDrawSurface,
        )
    }
    val outline = shape()
    return this
        .then(if (layerBlock != null) Modifier.graphicsLayer(layerBlock) else Modifier)
        .hyperGlassSurface(backdrop, outline, shadow = if (shadow == null) null else GlassShadows.Regular)
}

/** Small controls retain their readability tint above the MIUIX surface. */
@Composable
internal fun Modifier.drawAppGlassPlainBackdrop(
    backdrop: Backdrop,
    shape: () -> Shape,
    effects: BackdropEffectScope.() -> Unit,
    onDrawSurface: DrawScope.() -> Unit,
): Modifier {
    val aliveSettings = rememberAliveMaterialSettings()
    if (usesAliveGlass()) {
        val aliveOutline = shape()
        val density = androidx.compose.ui.platform.LocalDensity.current
        val aliveDark = MiuixTheme.colorScheme.surface.luminance() < .5f
        return aliveSurface(
            backdrop = backdrop,
            shape = aliveOutline,
            radius = { size -> aliveOutline.aliveCornerRadiusPx(size, density) },
            dark = aliveDark,
            accent = MiuixTheme.colorScheme.primary,
            material = aliveSettings.material(),
            fallback = MiuixTheme.colorScheme.surfaceContainer,
        ).clip(aliveOutline).drawBehind(onDrawSurface)
    }
    if (usesSolidGlass()) {
        val solidOutline = shape()
        return background(MiuixTheme.colorScheme.surfaceContainer, solidOutline)
            .clip(solidOutline)
            .drawBehind(onDrawSurface)
    }
    if (usesSoftGlass()) {
        return softGlassSurface(backdrop, shape(), highlight = false, shadow = null, onDrawSurface = onDrawSurface)
    }
    if (!usesHyperGlass()) {
        if (usesMochiGlass()) return mochiGlassBackdrop(backdrop, shape(), onDrawSurface = onDrawSurface)
        return drawPlainBackdrop(backdrop = backdrop, shape = shape, effects = effects, onDrawSurface = onDrawSurface)
    }
    val outline = shape()
    return hyperGlassSurface(backdrop, outline, stroke = null, shadow = null)
        .clip(outline)
        .drawBehind(onDrawSurface)
}

@Composable
internal fun rememberMiuixBackdropFromKyant(backdrop: Backdrop?): MiuixBackdrop? =
    if (backdrop != null && LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()) {
        remember(backdrop) { MiuixBackdropSource(backdrop) }
    } else null

/** Capsule GlassFloatingToolbar that adapts to Backdrop and Liquid Glass / Hyper Glass / UI styles. */
@Composable
internal fun AuraCapsuleGlassFloatingToolbar(
    modifier: Modifier = Modifier,
    backdrop: Backdrop? = LocalToolbarBackdrop.current,
    outSidePadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable () -> Unit,
) {
    val capsuleShape = remember {
        GlassShape(CornerSize(50), CornerSize(50), CornerSize(50), CornerSize(50))
    }
    if (usesHyperGlass() && !usesSolidGlass()) {
        GlassFloatingToolbar(
            modifier = modifier,
            backdrop = rememberMiuixBackdropFromKyant(backdrop),
            cornerRadius = GlassFloatingToolbarDefaults.CornerRadius,
            shape = capsuleShape,
            outSidePadding = outSidePadding,
            material = GlassFloatingToolbarDefaults.material().translucentHyperGlass(),
            stroke = GlassFloatingToolbarDefaults.stroke(),
            shadow = GlassShadows.Regular,
            fill = GlassFloatingToolbarDefaults.fill(),
            content = content,
        )
    } else {
        GlassFloatingToolbar(
            modifier = modifier.glassMenuSurface(backdrop, CircleShape),
            backdrop = null,
            cornerRadius = GlassFloatingToolbarDefaults.CornerRadius,
            shape = capsuleShape,
            outSidePadding = outSidePadding,
            fill = Color.Transparent,
            stroke = null,
            shadow = null,
            content = content,
        )
    }
}
