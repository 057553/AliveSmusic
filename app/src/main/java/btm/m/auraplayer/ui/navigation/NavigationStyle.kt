// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.auraplayer.ui.navigation

enum class NavigationStyle(val preferenceValue: String, val displayName: String) {
    LIQUID_GLASS("liquid_glass", "液态玻璃底部导航栏"),
    HYPER_OS("hyper_os", "Alive 材质"),
    /** 流畅材质：纯色半透明、无实时模糊采样、无阴影/内晕光，页面转场也不做模糊。 */
    SMOOTH("smooth", "流畅材质"),
    HYPER_OS_FLOATING("hyper_os_floating", "HyperOS 悬浮导航栏"),
    HARMONY_OS_FLOATING("harmony_os_floating", "Harmony 悬浮导航栏"),
    MATERIAL("material", "Material 导航栏"),
    ONE("one", "One UI 导航栏"),
    SOFT_GLASS("soft_glass", "柔光玻璃导航栏"),
    COUI("coui", "ColorOS 胶囊导航栏"),
    ALIVE("alive", "Alive 活体玻璃导航栏");

    /** 只保留三套材质：Alive 材质（原 HyperOS 底部，内部值保持不变以兼容旧设置）、液态玻璃与流畅材质。 */
    val layoutStyle: NavigationStyle
        get() = when (this) {
            LIQUID_GLASS -> LIQUID_GLASS
            SMOOTH -> SMOOTH
            else -> HYPER_OS
        }

    internal val followsLiquidGlassVersion: Boolean
        get() = this == LIQUID_GLASS

    companion object {
        const val PREFERENCE_KEY = "nav_style"
        const val DEFAULT_VALUE = "hyper_os"

        /** 设置页只暴露这三套材质，顺序即展示顺序。 */
        val selectable: List<NavigationStyle> = listOf(HYPER_OS, LIQUID_GLASS, SMOOTH)

        @JvmStatic
        fun fromPreference(value: String?): NavigationStyle = when (value) {
            LIQUID_GLASS.preferenceValue -> LIQUID_GLASS
            SMOOTH.preferenceValue -> SMOOTH
            else -> HYPER_OS
        }
    }
}

enum class AppColorMode(val preferenceValue: String, val displayName: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色模式"),
    DARK("dark", "深色模式");

    companion object {
        const val DEFAULT_VALUE = "system"

        @JvmStatic
        fun fromPreference(value: String?): AppColorMode =
            entries.firstOrNull { it.preferenceValue == value } ?: SYSTEM
    }
}

enum class LabelMode(val preferenceValue: String, val displayName: String) {
    ICON_AND_TEXT("icon_and_text", "图标和文本"),
    ICON_ONLY("icon_only", "仅图标"),
    TEXT_ONLY("text_only", "仅文本");

    companion object {
        const val DEFAULT_VALUE = "icon_and_text"

        @JvmStatic
        fun fromPreference(value: String?): LabelMode =
            entries.firstOrNull { it.preferenceValue == value } ?: ICON_AND_TEXT
    }
}
