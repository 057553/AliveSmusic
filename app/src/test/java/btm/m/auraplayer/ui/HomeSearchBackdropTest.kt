// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import btm.m.auraplayer.data.SearchSettingsConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSearchBackdropTest {
    @Test
    fun darkeningRangesFromTheOriginalTintToOpaqueBlack() {
        assertEquals(
            Color.Black.copy(alpha = 30 / 100f).compositeOver(Color.White.copy(alpha = .26f)),
            searchBackgroundTint(Color.White, SearchSettingsConfig()),
        )
        val clearBackground = SearchSettingsConfig(fullScreenOpacityPercent = -100)
        assertEquals(
            Color.Black.copy(alpha = .5f),
            searchBackgroundTint(Color.White, clearBackground.copy(fullScreenDarkenPercent = 50)),
        )
        assertEquals(
            Color.Black,
            searchBackgroundTint(Color.White, clearBackground.copy(fullScreenDarkenPercent = 100)),
        )
    }

    @Test
    fun backgroundOpacityInterpolatesThroughTheDefault() {
        assertEquals(0f, searchBackgroundOpacity(-100), .0001f)
        assertEquals(.13f, searchBackgroundOpacity(-50), .0001f)
        assertEquals(.26f, searchBackgroundOpacity(0), .0001f)
        assertEquals(.63f, searchBackgroundOpacity(50), .0001f)
        assertEquals(1f, searchBackgroundOpacity(100), .0001f)
    }

    @Test
    fun blurStrengthInterpolatesThroughTheDefault() {
        assertEquals(0f, SearchSettingsConfig(fullScreenBlurPercent = -100).fullScreenBlurScale, .0001f)
        assertEquals(.5f, SearchSettingsConfig(fullScreenBlurPercent = -50).fullScreenBlurScale, .0001f)
        assertEquals(1f, SearchSettingsConfig().fullScreenBlurScale, .0001f)
        assertEquals(1.5f, SearchSettingsConfig(fullScreenBlurPercent = 50).fullScreenBlurScale, .0001f)
        assertEquals(2f, SearchSettingsConfig(fullScreenBlurPercent = 100).fullScreenBlurScale, .0001f)
    }
}
