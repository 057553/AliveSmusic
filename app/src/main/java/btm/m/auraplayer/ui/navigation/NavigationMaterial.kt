package btm.m.auraplayer.ui.navigation

import kotlin.math.roundToInt

internal const val MAX_NAVIGATION_MATERIAL_BLUR = 300
internal const val MAX_NAVIGATION_MATERIAL_OPACITY = 250

/** Shared recipe multipliers; 100 preserves the renderer's original per-style defaults. */
data class NavigationMaterial(
    val blur: Int = 100,
    val opacity: Int = 100,
    val refraction: Int = 100,
    val thickness: Int = 100,
    val highlight: Int = 100,
    val dispersion: Boolean? = null,
    val selectionOpacity: Int = 100,
    val pressBoost: Int = 100,
    /** 内缘白光强度；0 关闭，100 为默认，300 可到纯白。独立于高光。 */
    val innerGlow: Int = 100,
    /** 内晕光向内的扩散范围；100 为默认，200 为两倍。 */
    val innerGlowRange: Int = 100,
    /** 选中滑块跟手光强度；0 关闭。 */
    val followLight: Int = 100,
    /** 材质阴影强度；0 关闭，100 为默认。 */
    val shadow: Int = 100,
) {
    fun normalized() = copy(blur = blur.coerceIn(0, MAX_NAVIGATION_MATERIAL_BLUR), opacity = opacity.coerceIn(0, MAX_NAVIGATION_MATERIAL_OPACITY),
        refraction = refraction.coerceIn(0, 200), thickness = thickness.coerceIn(0, 200),
        highlight = highlight.coerceIn(0, 200), selectionOpacity = selectionOpacity.coerceIn(0, 300), pressBoost = pressBoost.coerceIn(0, 200),
        innerGlow = innerGlow.coerceIn(0, 300), innerGlowRange = innerGlowRange.coerceIn(0, 200),
        followLight = followLight.coerceIn(0, 200),
        shadow = shadow.coerceIn(0, 200))
    /** 内晕光独立强度：100 为默认，300 可达到纯白边缘。 */
    fun innerGlowScale(): Float = innerGlow / 100f
    fun innerGlowRangeScale(): Float = innerGlowRange / 100f
    fun shadowScale(): Float = (shadow / 100f).coerceIn(0f, 2f)
    fun alpha(original: Float): Float = (original * opacity / 100f).coerceIn(0f, 1f)
    fun light(original: Float): Float = (original * highlight / 100f).coerceIn(0f, 1f)

    internal fun withTranslucencyPosition(position: Int, defaults: NavigationMaterial): NavigationMaterial = copy(
        blur = interpolateMaterialDensity(position, defaults.blur, MAX_NAVIGATION_MATERIAL_BLUR),
        opacity = interpolateMaterialDensity(position, defaults.opacity, MAX_NAVIGATION_MATERIAL_OPACITY),
    )

    internal fun translucencyPosition(defaults: NavigationMaterial): Int {
        val density = backgroundDensity()
        val defaultDensity = defaults.backgroundDensity()
        val position = if (density <= defaultDensity) {
            50f * density / defaultDensity
        } else {
            50f + 50f * (density - defaultDensity) / (1f - defaultDensity)
        }
        return position.roundToInt().coerceIn(0, 100)
    }

    // Weight the two controls equally after normalizing their different ranges.
    private fun backgroundDensity(): Float =
        (blur.toFloat() / MAX_NAVIGATION_MATERIAL_BLUR + opacity.toFloat() / MAX_NAVIGATION_MATERIAL_OPACITY) / 2f
}

// The center reproduces the active style's default material values.
private fun interpolateMaterialDensity(position: Int, default: Int, max: Int): Int {
    val progress = position.coerceIn(0, 100) / 50f
    return if (progress <= 1f) (default * progress).roundToInt()
    else (default + (max - default) * (progress - 1f)).roundToInt()
}

object NavigationMaterialSettings {
    const val PREFIX = "navigation_material_"
    const val KEY_FOLLOW = "navigation_material_use_global"
    const val KEY_MODULE = "${PREFIX}module_enabled"
    const val PREVIEW_FILE = "navigation_material/preview.jpg"
    /** 只保留两套材质：HyperOS 底部（兼柔光玻璃）与液态玻璃。 */
    val styles = listOf(
        NavigationStyle.HYPER_OS,
        NavigationStyle.LIQUID_GLASS,
    )
    private val fields = listOf(
        "blur", "opacity", "refraction", "thickness", "highlight", "dispersion",
        "selection_opacity", "press_boost", "inner_glow", "inner_glow_range", "follow_light", "shadow",
    )
    fun defaults(style: NavigationStyle): NavigationMaterial = when (style) {
        NavigationStyle.HYPER_OS_FLOATING -> NavigationMaterial(
            blur = 244, opacity = 42, refraction = 0, thickness = 0,
            highlight = 160, selectionOpacity = 169, dispersion = false,
        )
        NavigationStyle.HARMONY_OS_FLOATING -> NavigationMaterial(
            blur = 160, opacity = 110, refraction = 61, thickness = 140,
            highlight = 155, dispersion = true,
        )
        // HyperOS 底部接管柔光玻璃：沿用原柔光玻璃的选中块浓度。
        NavigationStyle.HYPER_OS -> NavigationMaterial(selectionOpacity = 169)
        // ColorOS 胶囊：比 HyperOS 悬浮更实一点、高光更弱，选中块更明显
        // 流畅材质：固定纯色半透明配方，关闭模糊、折射、高光、内晕光、跟手光与阴影。
        NavigationStyle.SMOOTH -> NavigationMaterial(
            blur = 0, opacity = 100, refraction = 0, thickness = 0, highlight = 0,
            selectionOpacity = 100, pressBoost = 0, innerGlow = 0, innerGlowRange = 0,
            followLight = 0, shadow = 0,
        )
        NavigationStyle.COUI -> NavigationMaterial(
            blur = 200, opacity = 70, refraction = 40, thickness = 90,
            highlight = 120, selectionOpacity = 190, dispersion = false,
        )
        else -> NavigationMaterial()
    }
}
