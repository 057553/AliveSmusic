// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween

/**
 * 集中动效参数表（借鉴 PEACE-MUSIC 的 MotionSpecs）。
 *
 * 这里只收拢「同一个弹簧指纹在多处重复出现」的规格，数值与迁移前的内联参数逐位一致，
 * 迁移本身不改变任何时长、回弹或缓动，因此不会影响帧率与手感。
 * 使用泛型工厂而不是常量，是为了让 Compose 按调用点期望类型（Float / Dp / IntSize / IntOffset…）
 * 自动推断出 SpringSpec<T> 或 TweenSpec<T>，避免为每种类型各写一份常量。
 */
internal object AuraMotion {
    /** 面板 / 侧栏内容的进出手感：轻微回弹，适合容器尺寸与滑入动画。 */
    fun <T> standard(): SpringSpec<T> = spring(dampingRatio = StandardDamping, stiffness = StandardStiffness)

    /** 拖拽松手后的归位弹簧：比 standard 更硬一点，回中更快。 */
    fun <T> settle(): SpringSpec<T> = spring(dampingRatio = SettleDamping, stiffness = SettleStiffness)

    /** 拖拽跟手回弹：更弹、更快，用于跟手拖到一半松开的复位。 */
    fun <T> snappy(): SpringSpec<T> = spring(dampingRatio = SnappyDamping, stiffness = SnappyStiffness)

    /** 底部面板 / 弹出条的入场弹簧。 */
    fun <T> sheet(): SpringSpec<T> = spring(dampingRatio = SheetDamping, stiffness = SheetStiffness)

    /** 通用短补间淡入：220ms，标准减速曲线。 */
    fun <T> quickFade(): TweenSpec<T> = tween(durationMillis = QuickFadeMs, easing = FastOutSlowInEasing)

    const val StandardDamping = 0.86f
    const val StandardStiffness = 280f
    const val SettleDamping = 0.86f
    const val SettleStiffness = 420f
    const val SnappyDamping = 0.84f
    const val SnappyStiffness = 420f
    const val SheetDamping = 0.82f
    const val SheetStiffness = 460f
    const val QuickFadeMs = 220
}