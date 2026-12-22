package btm.m.auraplayer.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerRefreshRateTest {
    @Test fun sceneTargetsMapToDistinctRefreshPolicies() {
        assertEquals(10f, playerRefreshTargetForScene(PlayerRefreshScene.SIMULATED_AOD, 120f)!!, 0.001f)
        assertEquals(30f, playerRefreshTargetForScene(PlayerRefreshScene.IMMERSIVE_LOW_POWER, 120f)!!, 0.001f)
        assertEquals(120f, playerRefreshTargetForScene(PlayerRefreshScene.IMMERSIVE, 120f)!!, 0.001f)
        assertEquals(90f, playerRefreshTargetForScene(PlayerRefreshScene.IMMERSIVE, 90f)!!, 0.001f)
        assertEquals(60f, playerRefreshTargetForScene(PlayerRefreshScene.LYRICS_IDLE, 120f)!!, 0.001f)
        assertEquals(60f, playerRefreshTargetForScene(PlayerRefreshScene.LANDSCAPE_IDLE, 120f)!!, 0.001f)
        assertNull(playerRefreshTargetForScene(PlayerRefreshScene.ACTIVE, 120f))
    }
}
