// SPDX-License-Identifier: AGPL-3.0-or-later
// Alive material: HyperOS 骨架（模糊 / 着色 / 高光 / 阴影）+ COUI 呼吸（内晕 / 跟手光 / 融合 / 形变）。
package btm.m.auraplayer.ui.navigation.alive

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 节点在融合域里的角色。Content 永不参与融合，只画在内容面。 */
enum class AliveRole { Container, Selection, Action, Content }

/** 只有同层的表面才会融合；跨层只保留投影与遮挡关系。 */
enum class AliveElevation { Base, Raised, Overlay }

@Immutable
data class AliveFusionPolicy(
    /** 融合感应距离：间距小于它才开始长脖子。 */
    val range: Dp = 20.dp,
    /** 最大颈部厚度。 */
    val maxNeck: Dp = 16.dp,
    /** 断开距离：超过它脖子在 break 时间内淡出。 */
    val snapDistance: Dp = 30.dp,
    val maxNodes: Int = AliveShader.MAX_NODES,
    /** 跨角色（容器↔按钮）只在真正接触时才融合，保证底栏与搜索按钮之间留出 HyperOS 的缝隙。 */
    val contactRange: Dp = 3.dp,
    /** 选中滑块的颈部上限：滑块始终留在底栏内部，不把外轮廓顶出去。 */
    val selectionNeck: Dp = 2.dp,
    /** 跟手光向融合邻居的渗透上限。 */
    val lightBleed: Float = 0.35f,
) {
    companion object {
        val Default = AliveFusionPolicy()
    }
}

/**
 * Alive 材质参数。静息时接近 HyperOS 薄玻璃，触摸后叠加 COUI 的内晕与跟手光。
 * 所有强度都可以被 [AliveMaterialSettings] 的百分比覆盖。
 */
@Immutable
data class AliveMaterial(
    val blur: Dp = 14.dp,
    val vibrancy: Float = 1.12f,
    /** 着色强度倍率（0 关闭着色）。 */
    val tintScale: Float = 1f,
    /** 静息内晕 alpha。 */
    val glowAlpha: Float = 0.11f,
    /** 按下 / 拖动时的内晕 alpha。 */
    val glowPressedAlpha: Float = 0.20f,
    val glowWidth: Dp = 6.dp,
    val glowFalloff: Float = 2.4f,
    /** 跟手光峰值强度。 */
    val lightIntensity: Float = 0.45f,
    val lightRadius: Dp = 80.dp,
    val rimAlpha: Float = 0.55f,
    val rimWidth: Dp = 0.7.dp,
    /** 触摸侧的边缘光额外增强。 */
    val rimDirectionBoost: Float = 0.3f,
    /** 选中胶囊着色倍率。 */
    val chipAlpha: Float = 1f,
    /** 按住时表面放大的比例（触摸形变是变大，不是缩小）。底栏不使用。 */
    val pressGrowth: Float = 0.05f,
    /** 老版 shader 凹陷位移，保留字段但已停用。 */
    val warp: Dp = 2.5.dp,
    val warpSigma: Dp = 40.dp,
    val shadowAlpha: Float = 1f,
    val shadowSoft: Dp = 12.dp,
    val shadowOffsetY: Dp = 4.dp,
    val dither: Float = 0.012f,
    val breathing: Boolean = true,
) {
    companion object {
        val Default = AliveMaterial()
    }
}

/** 持久化的百分比参数，100 表示设计稿默认值。 */
@Immutable
data class AliveMaterialSettings(
    val blur: Int = 100,
    val tint: Int = 100,
    val glow: Int = 100,
    val light: Int = 100,
    val rim: Int = 100,
    val fusion: Int = 100,
    val warp: Int = 100,
    val chip: Int = 100,
    val shadow: Int = 100,
    val breathing: Boolean = true,
    /** 全局开关：让应用内的玻璃组件也走 Alive 材质。 */
    val globalEnabled: Boolean = false,
) {
    fun normalized() = copy(
        blur = blur.coerceIn(0, 200),
        tint = tint.coerceIn(0, 200),
        glow = glow.coerceIn(0, 300),
        light = light.coerceIn(0, 200),
        rim = rim.coerceIn(0, 200),
        fusion = fusion.coerceIn(0, 200),
        warp = warp.coerceIn(0, 300),
        chip = chip.coerceIn(0, 300),
        shadow = shadow.coerceIn(0, 200),
    )

    private fun Float.percent(value: Int): Float = this * value / 100f

    fun material(): AliveMaterial {
        val base = AliveMaterial.Default
        val s = normalized()
        return base.copy(
            blur = base.blur * (s.blur / 100f),
            tintScale = 1f.percent(s.tint),
            glowAlpha = base.glowAlpha.percent(s.glow),
            glowPressedAlpha = base.glowPressedAlpha.percent(s.glow),
            lightIntensity = base.lightIntensity.percent(s.light),
            rimAlpha = base.rimAlpha.percent(s.rim),
            chipAlpha = 1f.percent(s.chip),
            pressGrowth = base.pressGrowth * (s.warp / 100f),
            warp = base.warp * (s.warp / 100f),
            shadowAlpha = 1f.percent(s.shadow),
            breathing = s.breathing,
        )
    }

    fun policy(): AliveFusionPolicy {
        val base = AliveFusionPolicy.Default
        val s = normalized()
        return base.copy(maxNeck = base.maxNeck * (s.fusion / 100f))
    }
}

/** 容器着色：HyperOS 的薄雾 + 少量强调色。 */
internal fun aliveContainerTint(dark: Boolean, accent: Color, scale: Float): Color {
    val base = if (dark) Color(0xFF1A1A1C) else Color(0xFFFFFFFF)
    val tinted = lerp(base, accent, if (dark) 0.06f else 0.03f)
    return tinted.copy(alpha = ((if (dark) 0.30f else 0.20f) * scale).coerceIn(0f, 1f))
}

/** 选中胶囊着色：浅色黑 14% / 深色白 22%。 */
internal fun aliveChipTint(dark: Boolean, scale: Float): Color =
    if (dark) Color.White.copy(alpha = (0.22f * scale).coerceIn(0f, 1f))
    else Color.Black.copy(alpha = (0.12f * scale).coerceIn(0f, 1f))

internal fun aliveRimColor(dark: Boolean): Color =
    if (dark) Color.White.copy(alpha = 0.38f) else Color.White.copy(alpha = 0.55f)

/** 内晕光：白光，只沿材质内缘走一圈。 */
internal fun aliveGlowColor(): Color = Color.White

/** 跟手光：白光，压在手指附近的材质内侧。 */
internal fun aliveLightColor(dark: Boolean): Color = Color.White.copy(alpha = if (dark) 0.55f else 0.65f)
