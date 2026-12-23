package btm.m.auraplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheGovernanceTest {
    @Test fun trimPlanEscalatesWithPressure() {
        val low = memoryTrimPlan(MemoryPressure.RUNNING_LOW)
        assertFalse(low.clearImageMemory)
        assertTrue(low.clearLlmMemory)
        assertFalse(low.persistPlaybackBlocking)

        val hidden = memoryTrimPlan(MemoryPressure.UI_HIDDEN)
        assertTrue(hidden.clearImageMemory)
        assertTrue(hidden.snapshotPlayback)
        assertFalse(hidden.clearLlmMemory)

        val complete = memoryTrimPlan(MemoryPressure.COMPLETE)
        assertTrue(complete.persistPlaybackBlocking)
        assertTrue(complete.trimSpatialCoverMemory)
    }

    @Test fun versionChangeTriggersDerivedCacheReset() {
        assertNull(appCacheResetPlan(lastVersionCode = 0, currentVersionCode = 3000203))
        assertNull(appCacheResetPlan(lastVersionCode = 3000203, currentVersionCode = 3000203))
        val plan = appCacheResetPlan(lastVersionCode = 3000202, currentVersionCode = 3000203)
        assertNotNull(plan)
        assertTrue(plan!!.clearCloudMetadata)
        assertTrue(plan.clearArtworkDisk)
        assertTrue(plan.clearSpatialCover)
        assertFalse(plan.clearSingTemps.not())
    }
}
