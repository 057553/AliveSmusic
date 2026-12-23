package btm.m.auraplayer.ui.player

import btm.m.auraplayer.ui.navigation.NavigationStyle
import org.junit.Assert.assertEquals
import org.junit.Test

class GlassRenderTierTest {
    @Test fun smoothStaysOffAndGlassNeverFallsBackToSolid() {
        assertEquals(
            GlassRenderTier.NONE,
            glassRenderTier(NavigationStyle.SMOOTH.preferenceValue, advancedMaterial = true, shaderSupported = true),
        )
        assertEquals(
            GlassRenderTier.REALTIME,
            glassRenderTier(NavigationStyle.LIQUID_GLASS.preferenceValue, advancedMaterial = true, shaderSupported = true),
        )
        // 高级材质关闭或设备没有运行时着色器时，玻璃只能降到 LITE 采样档，不能变成纯色。
        assertEquals(
            GlassRenderTier.LITE,
            glassRenderTier(NavigationStyle.SOFT_GLASS.preferenceValue, advancedMaterial = true, shaderSupported = false),
        )
        assertEquals(
            GlassRenderTier.LITE,
            glassRenderTier(NavigationStyle.HYPER_OS.preferenceValue, advancedMaterial = false, shaderSupported = true),
        )
        assertEquals(
            GlassRenderTier.LITE,
            glassRenderTier(NavigationStyle.LIQUID_GLASS.preferenceValue, advancedMaterial = false, shaderSupported = false),
        )
    }
}
