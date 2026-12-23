package btm.m.auraplayer.playback

import btm.m.auraplayer.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueHistoryPolicyTest {
    private fun song(id: Long) = Song(id = id, title = "t$id", artist = "a", album = "", uri = "u$id")

    @Test fun previousRestartsPastThresholdThenFallsBackToQueueAndHistory() {
        assertEquals(PreviousTrackAction.RESTART_CURRENT, previousTrackAction(5_000L, true, true))
        assertEquals(PreviousTrackAction.PREVIOUS_ITEM, previousTrackAction(1_000L, true, true))
        assertEquals(PreviousTrackAction.HISTORY, previousTrackAction(1_000L, false, true))
        assertEquals(PreviousTrackAction.RESTART_CURRENT, previousTrackAction(0L, false, false))
    }

    @Test fun previousSwitchOffAlwaysJumpsToPreviousOrHistory() {
        assertEquals(PreviousTrackAction.PREVIOUS_ITEM, previousTrackAction(20_000L, true, true, restartCurrentOnPrevious = false))
        assertEquals(PreviousTrackAction.HISTORY, previousTrackAction(20_000L, false, true, restartCurrentOnPrevious = false))
        assertEquals(PreviousTrackAction.RESTART_CURRENT, previousTrackAction(20_000L, false, false, restartCurrentOnPrevious = false))
    }

    @Test fun historyCandidateSkipsCurrentAndSongsAlreadyInQueue() {
        val history = listOf(song(3), song(2), song(1))
        val queueKeys = setOf(song(1).key, song(2).key)
        assertEquals(3L, pickHistoryCandidate(history, queueKeys, currentKey = song(2).key)?.id)
        assertNull(pickHistoryCandidate(history, queueKeys + song(3).key, currentKey = song(2).key))
    }
}
