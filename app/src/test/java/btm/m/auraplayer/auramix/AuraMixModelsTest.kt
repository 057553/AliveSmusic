package btm.m.auraplayer.auramix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuraMixModelsTest {
    private fun feature(duration: Long, head: Long = 0, tail: Long = 0, confidence: Double = 1.0) =
        AudioFeatures(duration, head, duration - tail, head, tail, -14.0, -1.0, confidence)

    @Test fun smartUsesContentBoundaries() {
        val plan = TransitionPlanner.plan(AuraMixMode.SMART, 1200, feature(120000, tail = 400), feature(180000, head = 250))
        assertTrue(plan.enabled)
        assertTrue(plan.overlapMs in 240..1200)
    }

    @Test fun unknownOrShortTracksCut() {
        assertEquals(TransitionStrategy.CUT, TransitionPlanner.plan(AuraMixMode.SMART, 1000, null, feature(20000)).strategy)
        assertEquals(TransitionStrategy.CUT, TransitionPlanner.plan(AuraMixMode.SMART, 1000, feature(1000), feature(20000)).strategy)
    }

    @Test fun traditionalKeepsRequestedDuration() {
        val plan = TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 900, null, null)
        assertEquals(900, plan.overlapMs)
    }

    @Test fun customOverlapDurationsScalePlan() {
        // v91: user-selectable overlap window presets / custom range (3..12 s) reach the planner intact.
        assertEquals(4_000L, TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 4_000, null, null).overlapMs)
        assertEquals(8_000L, TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 8_000, null, null).overlapMs)
        val longPlan = TransitionPlanner.plan(AuraMixMode.SMART, 12_000, feature(240_000, tail = 2_000), feature(200_000, head = 1_500))
        assertTrue(longPlan.overlapMs in 240..12_000)
        assertEquals(12_000L, TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 20_000, null, null).overlapMs)
    }

    @Test fun equalPowerEndpointsAreStable() {
        val start = CrossfadeCurve.gains(0.0)
        val end = CrossfadeCurve.gains(1.0)
        assertEquals(1.0, start.first, .0001)
        assertEquals(0.0, start.second, .0001)
        assertEquals(0.0, end.first, .0001)
        assertEquals(1.0, end.second, .0001)
    }
}
