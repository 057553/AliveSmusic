package btm.m.auraplayer.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessDeathRecoveryPolicyTest {
    @Test fun restoreIndexAndPositionAreClamped() {
        assertEquals(0, sanitizeRestoreIndex(-3, 0))
        assertEquals(9, sanitizeRestoreIndex(99, 10))
        assertEquals(4, sanitizeRestoreIndex(4, 10))
        assertEquals(0L, sanitizeRestorePosition(-1L, 100_000L))
        assertEquals(0L, sanitizeRestorePosition(99_500L, 100_000L))
        assertEquals(55_000L, sanitizeRestorePosition(55_000L, 100_000L))
        assertEquals(55_000L, sanitizeRestorePosition(55_000L, 0L))
    }

    @Test fun persistsOnlyWhilePlayingAndAtInterval() {
        assertFalse(shouldPersistPlaybackPosition(10_000L, 6_000L, isPlaying = false))
        assertFalse(shouldPersistPlaybackPosition(10_999L, 6_000L, isPlaying = true))
        assertTrue(shouldPersistPlaybackPosition(11_000L, 6_000L, isPlaying = true))
    }
}
