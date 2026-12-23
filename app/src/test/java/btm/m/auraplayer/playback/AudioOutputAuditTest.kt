package btm.m.auraplayer.playback

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOutputAuditTest {
    @Test fun helperNeverTakesFocusAndAlwaysPlayOnlyDropsFocusRequest() {
        val main = audioFocusPlan(alwaysPlay = false, helper = false)
        assertTrue(main.requestFocus)
        assertTrue(main.handleBecomingNoisy)

        val always = audioFocusPlan(alwaysPlay = true, helper = false)
        assertFalse(always.requestFocus)
        // 即使不抢焦点，拔耳机仍要通过 noisy 广播暂停。
        assertTrue(always.handleBecomingNoisy)

        val helper = audioFocusPlan(alwaysPlay = false, helper = true)
        assertFalse(helper.requestFocus)
        assertFalse(helper.handleBecomingNoisy)
    }

    @Test fun outputPriorityPrefersExternalRoutesOverSpeaker() {
        assertEquals(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            selectPrimaryOutputType(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)),
        )
        assertEquals(
            AudioDeviceInfo.TYPE_USB_HEADSET,
            selectPrimaryOutputType(listOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)),
        )
        assertEquals(AudioDeviceInfo.TYPE_UNKNOWN, selectPrimaryOutputType(emptyList()))
    }
}
