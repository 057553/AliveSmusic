// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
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

/**
 * 一镜展开的玻璃分两段：
 * - 实时模糊/折射/AGSL 只在紧凑阶段运行到 [MORPH_LIVE_GLASS_END]，避免全屏逐帧做重型 RenderEffect；
 * - 之后到完全展开由 [morphLiteGlassSurface] 接续：仍采样真实页面背景并叠加玻璃色洗、顶部高光、
 *   底部压暗与边缘光，保持玻璃观感，绝不切回纯色表面；最后才把不透明播放器底色交给外层。
 */
internal const val MORPH_LIVE_GLASS_END = 0.24f
internal const val MORPH_LITE_GLASS_START = 0.17f
/** 无法运行实时 AGSL 时，轻量采样玻璃从展开第一帧就接管，避免出现纯色空档。 */
internal const val MORPH_LITE_GLASS_FALLBACK_START = 0.002f

/**
 * 玻璃渲染档位：
 * - NONE：用户明确选择「流畅」纯色材质；
 * - REALTIME：支持 AGSL/高级材质，前段实时玻璃 + 后段轻量采样玻璃；
 * - LITE：无实时着色器时仍保留背景采样玻璃，只降级实时折射/模糊，绝不退回纯色。
 */
internal enum class GlassRenderTier { NONE, LITE, REALTIME }

internal fun glassRenderTier(style: String, advancedMaterial: Boolean, shaderSupported: Boolean): GlassRenderTier =
    when {
        style == NavigationStyle.SMOOTH.preferenceValue -> GlassRenderTier.NONE
        advancedMaterial && shaderSupported -> GlassRenderTier.REALTIME
        else -> GlassRenderTier.LITE
    }

/** 无实时着色器时的采样玻璃：仍从 backdrop 采样，再叠加半透明色洗与边缘光。 */
@Composable
private fun Modifier.sampledGlassFallback(
    backdrop: Backdrop,
    shape: Shape,
    tint: Color,
    style: String,
    dark: Boolean,
): Modifier {
    val material = rememberModuleNavigationMaterial(style)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val coordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val path = remember { Path() }
    val rimWidth = with(density) { 1.1.dp.toPx() }
    val alpha = material.alpha(if (style == NavigationStyle.SOFT_GLASS.preferenceValue) .36f else .44f).coerceIn(0f, 1f)
    val brush = remember(tint, alpha, dark) {
        Brush.verticalGradient(
            0f to tint.copy(alpha = (alpha + if (dark) .10f else .22f).coerceIn(0f, 1f)),
            0.42f to tint.copy(alpha = alpha),
            1f to tint.copy(alpha = (alpha + if (dark) .06f else .02f).coerceIn(0f, 1f)),
        )
    }
    val rimColor = Color.White.copy(alpha = if (dark) .34f else .72f)
    return this
        .onGloballyPositioned { coordinates.value = it }
        .drawBehind {
            val outline = shape.createOutline(size, direction, this)
            path.rewind()
            when (outline) {
                is Outline.Rectangle -> path.addRect(outline.rect)
                is Outline.Rounded -> path.addRoundRect(outline.roundRect)
                is Outline.Generic -> path.addPath(outline.path)
            }
            clipPath(path) {
                val coords = coordinates.value
                if (coords?.isAttached == true) {
                    with(backdrop) { drawBackdrop(density, coords, null) }
                }
                drawRect(brush = brush)
            }
            drawPath(path = path, color = rimColor, style = Stroke(width = rimWidth))
        }
}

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
    // 流畅材质：纯色半透明表面，无实时模糊采样、无阴影、无内晕光/高光/折射。
    if (style == NavigationStyle.SMOOTH.preferenceValue) {
        val container = MiuixTheme.colorScheme.surfaceContainer
        val base = settledBaseColor?.let { lerp(container, it, progress) } ?: container
        return background(base.copy(alpha = 0.88f), shape)
    }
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
        if (!LocalAdvancedMaterialEnabled.current || !isRuntimeShaderSupported()) {
            return sampledGlassFallback(backdrop, shape, base, style, dark)
        }
        // 实时柔光玻璃只在前段紧凑区域运行，后段由轻量玻璃接续。
        val material = rememberModuleNavigationMaterial(style)
        return softGlassSurface(
            backdrop, shape, fill = base, alpha = 1f,
            navigationMaterial = material,
            shadow = { Shadow.Default.copy(radius = 6.dp, alpha = .35f) },
            onDrawSurface = {
                drawRect(container.copy(alpha = material.alpha(.33f)))
            },
        )
    }
    if (style == NavigationStyle.HYPER_OS.preferenceValue) {
        val container = MiuixTheme.colorScheme.surfaceContainer
        val base = morphColor(container)
        if (settledBaseColor != null && (!LocalAdvancedMaterialEnabled.current ||
                navigationBackdrop == null || !isRuntimeShaderSupported())) {
            return sampledGlassFallback(backdrop, shape, base, style, dark)
        }
        // 实时超玻璃 + 内晕光只在前段运行；后段由轻量玻璃保留背景采样与高光，不再逐帧全屏重绘。
        val material = rememberModuleNavigationMaterial(style)
        return this.materialOptics(shape, material, dark).then(
            miuixHyperGlassSurface(
                backdrop = navigationBackdrop,
                shape = shape,
                material = GlassNavigationBarDefaults.material(),
                stroke = GlassNavigationBarDefaults.stroke().withNavigationHighlight(material),
                shadow = GlassShadows.Float.withMaterialShadow(material.shadowScale()),
                fill = container,
                alpha = 1f,
                navigationMaterial = material,
            ),
        )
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
    if (!LocalAdvancedMaterialEnabled.current || !isRuntimeShaderSupported()) {
        val fade = (1f - expansion).coerceIn(0f, 1f)
        val fallbackContainer = if (dark) Color(0xFF242424) else Color(0xFFF5F5F5)
        return this
            .shadow(
                elevation = (6 * fade).dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = .35f * fade),
                spotColor = Color.Black.copy(alpha = .35f * fade),
            )
            .then(sampledGlassFallback(backdrop, shape, morphColor(fallbackContainer), style, dark))
    }
    // Keep interpolating the backing color after the glass effects have faded out.
    val liquid = style == "liquid_glass"
    val harmony = style == "harmony_os_floating"
    val tint = if (liquid) (if (dark) Color(0xFF121212) else Color(0xFFFAFAFA)).copy(alpha = .4f)
        else if (dark) Color.Black.copy(alpha = if (harmony) .36f else .30f)
        else Color(0xFFF5F5F5).copy(alpha = if (harmony) .48f else .42f)
    val base = morphColor(tint.copy(alpha = 1f))
    if (progress >= .999f && settledBaseColor != null) {
        return background(base, shape)
    }
    val isMorphing = progress > .001f
    // 实时液态玻璃只在紧凑阶段执行；后段由轻量玻璃接续，避免全屏折射/模糊逐帧运行。
    val lensFade = (1f - progress / .12f).coerceIn(0f, 1f)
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
    }, highlight = {
        Highlight.Default.copy(alpha = material.light((if (dark) .78f else .96f) * if (harmony) .72f else 1f))
    }, shadow = {
        Shadow.Default.copy(radius = 6.dp, alpha = .35f)
    }, onDrawSurface = {
        drawRect(tint.copy(alpha = material.alpha(tint.alpha)))
    }, glassAlpha = 1f)
}

/**
 * 一镜展开后段的轻量玻璃表面：只从冻结的页面层做一次纹理采样，不再运行 AGSL 折射、全屏模糊
 * 或 24 层内晕光；叠加合成后的单层玻璃色洗/高光/压暗渐变、播放器底色渐入和边缘光。
 * 所有连续进度都在绘制阶段读取，组合期不随每一帧重组；路径与画笔跨帧复用，避免逐帧分配。
 */
@Composable
internal fun Modifier.morphLiteGlassSurface(
    progress: State<Float>,
    backdrop: Backdrop,
    shapeProvider: () -> Shape,
    settledBaseColor: Color,
    style: String,
    startProgress: Float = MORPH_LITE_GLASS_START,
): Modifier {
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val material = rememberModuleNavigationMaterial(style)
    val container = MiuixTheme.colorScheme.surfaceContainer
    val liquid = style == NavigationStyle.LIQUID_GLASS.preferenceValue
    val soft = style == NavigationStyle.SOFT_GLASS.preferenceValue
    val harmony = style == NavigationStyle.HARMONY_OS_FLOATING.preferenceValue
    val tint = remember(style, dark) {
        when {
            liquid -> if (dark) Color(0xFF121212) else Color(0xFFFAFAFA)
            harmony -> if (dark) Color.Black else Color(0xFFF5F5F5)
            soft -> container
            else -> container
        }
    }
    // 把原来的 wash + sheen 两层全屏渐变在组合期合成一张四段渐变，每帧只画一次。
    val glassBrush = remember(tint, material.opacity, liquid, soft, harmony, dark) {
        val baseAlpha = when {
            soft -> material.alpha(.36f)
            liquid -> material.alpha(if (dark) .40f else .44f)
            else -> material.alpha(if (dark) .54f else .58f)
        }
        val washTop = tint.copy(alpha = (baseAlpha * 1.05f).coerceIn(0f, 1f))
        val washMid = tint.copy(alpha = baseAlpha)
        val washBottom = tint.copy(alpha = (baseAlpha * 1.12f).coerceIn(0f, 1f))
        val washAt036 = lerp(washTop, washMid, 0.36f / 0.55f)
        val topSheen = when {
            liquid -> if (dark) .16f else .42f
            soft -> if (dark) .12f else .34f
            else -> if (dark) .12f else .30f
        }
        val bottomSheen = if (dark) .16f else .06f
        fun over(top: Color, bottom: Color): Color {
            val outA = top.alpha + bottom.alpha * (1f - top.alpha)
            if (outA <= 0.0001f) return Color.Transparent
            val inv = bottom.alpha * (1f - top.alpha)
            return Color(
                red = (top.red * top.alpha + bottom.red * inv) / outA,
                green = (top.green * top.alpha + bottom.green * inv) / outA,
                blue = (top.blue * top.alpha + bottom.blue * inv) / outA,
                alpha = outA,
            )
        }
        Brush.verticalGradient(
            0f to over(Color.White.copy(alpha = topSheen), washTop),
            0.36f to washAt036,
            0.55f to washMid,
            1f to over(Color.Black.copy(alpha = bottomSheen), washBottom),
        )
    }
    val rimBrush = remember {
        Brush.verticalGradient(
            0f to Color.White,
            0.45f to Color.White.copy(alpha = .42f),
            1f to Color.White.copy(alpha = .16f),
        )
    }
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val coordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val path = remember { Path() }
    val rimWidth = with(density) { 1.1.dp.toPx() }
    // 只在两段玻璃交叉淡出的短窗口内创建透明度离屏层；之后直接绘制，不再每帧合成整屏图层。
    val crossfading by remember(progress, startProgress) {
        derivedStateOf { progress.value < MORPH_LIVE_GLASS_END }
    }
    val fadeModifier = if (crossfading) {
        Modifier.graphicsLayer {
            val e = progress.value.coerceIn(0f, 1f)
            val span = (MORPH_LIVE_GLASS_END - startProgress).coerceAtLeast(0.001f)
            alpha = ((e - startProgress) / span).coerceIn(0f, 1f)
        }
    } else Modifier
    return this
        .onGloballyPositioned { coordinates.value = it }
        .then(fadeModifier)
        .drawBehind {
            val e = progress.value.coerceIn(0f, 1f)
            val outline = shapeProvider().createOutline(size, layoutDirection, this)
            path.rewind()
            when (outline) {
                is Outline.Rectangle -> path.addRect(outline.rect)
                is Outline.Rounded -> path.addRoundRect(outline.roundRect)
                is Outline.Generic -> path.addPath(outline.path)
            }
            val coords = coordinates.value
            clipPath(path) {
                if (coords?.isAttached == true) {
                    with(backdrop) { drawBackdrop(density, coords, null) }
                }
                drawRect(brush = glassBrush)
                val blend = ((e - MORPH_LITE_GLASS_START) / (1f - MORPH_LITE_GLASS_START))
                    .coerceIn(0f, 1f)
                val backingAlpha = (blend * blend * (3f - 2f * blend)).coerceIn(0f, 1f)
                if (backingAlpha > .001f) {
                    drawRect(color = settledBaseColor, alpha = backingAlpha)
                }
            }
            val light = material.light(if (dark) .82f else .96f)
            val rimAlpha = (light * (if (dark) .46f else .74f) * (1f - .18f * e)).coerceIn(0f, 1f)
            if (rimAlpha > .004f) {
                drawPath(path = path, brush = rimBrush, alpha = rimAlpha, style = Stroke(width = rimWidth))
            }
        }
}
