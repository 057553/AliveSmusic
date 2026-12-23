package btm.m.auraplayer.auramix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class VocalBridgeComposerTest {
    private val sr = 48_000

    private fun pcmBuffer(ms: Long, channels: Int, sample: (frame: Int, ch: Int) -> Double): AuraMixHeadBuffer {
        val frames = (ms * sr / 1000L).toInt()
        val bb = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            for (c in 0 until channels) {
                val v = (sample(i, c).coerceIn(-0.95, 0.95) * 32767.0).roundToInt()
                bb.putShort(v.toShort())
            }
        }
        bb.flip()
        val buf = AuraMixHeadBuffer(sr, channels, frames + 16)
        buf.append(bb)
        buf.markClosed()
        return buf
    }

    private fun tone(freq: Double, amp: Double, t: Double): Double = amp * sin(2.0 * PI * freq * t)

    @Test fun bridgeKeepsBothSeamsAndNeverSilencesTheMiddle() {
        val channels = 2
        val aStartMs = 1_000L
        val bridgeMs = 6_000L
        val a = pcmBuffer(8_000L, channels) { i, c ->
            val t = i.toDouble() / sr
            val bass = tone(95.0 + 12.0 * c, 0.20, t)
            val mid = tone(330.0 + 70.0 * c, 0.18, t) + tone(660.0 + 90.0 * c, 0.08, t)
            bass + mid
        }
        val b = pcmBuffer(bridgeMs, channels) { i, c ->
            val t = i.toDouble() / sr
            tone(392.0 + 60.0 * c, 0.20, t) + tone(784.0 + 40.0 * c, 0.10, t) + tone(55.0, 0.12, t)
        }
        val out = VocalBridgeComposer.compose(
            aBuffer = a,
            aWindowStartMs = 0L,
            aStartMs = aStartMs,
            bBuffer = b,
            bStartMs = 0L,
            durationMs = bridgeMs,
            beatMs = 600.0,
            bMixGain = 1.0,
            beatOffsetMs = 0.0,
            aMixGain = 1.0,
            callResponse = false,
            aBeatMs = 600.0,
            aBeatOffsetMs = 120.0,
            bBeatMs = 600.0,
            bBeatOffsetMs = 80.0,
        )
        assertNotNull(out)
        val frames = (bridgeMs * sr / 1000L).toInt()
        assertEquals(frames, out!!.frames)
        val aOffset = (aStartMs * sr / 1000L).toInt()
        for (c in 0 until channels) {
            // Start: A untouched (sample-continuous with the live main player).
            assertTrue(abs(out.rawSample(0, c) - a.rawSample(aOffset, c)) < 0.001)
            // End: exact raw B at the same timeline/gain (sample-continuous with the helper).
            assertTrue(abs(out.rawSample(frames - 1, c) - b.rawSample(frames - 1, c)) < 0.001)
        }
        // No dead zone in the arranged middle.
        for (sec in 1..5) {
            val from = sec * sr
            val to = (sec + 1) * sr
            var sum = 0.0
            for (i in from until minOf(to, out.frames)) {
                val v = out.rawSample(i, 0)
                sum += v * v
            }
            val rms = kotlin.math.sqrt(sum / (to - from))
            assertTrue("middle at ${sec}s too quiet: rms=$rms", rms > 0.05)
        }
    }

    @Test fun tailSettlesBridgeTrimToNormalHelperGain() {
        val a = pcmBuffer(6_000L, 1) { i, _ ->
            val t = i.toDouble() / sr
            tone(110.0, 0.20, t)
        }
        val b = pcmBuffer(5_000L, 1) { i, _ ->
            val t = i.toDouble() / sr
            tone(440.0, 0.20, t)
        }
        val out = VocalBridgeComposer.compose(
            aBuffer = a,
            aWindowStartMs = 0L,
            aStartMs = 1_000L,
            bBuffer = b,
            bStartMs = 0L,
            durationMs = 5_000L,
            beatMs = 500.0,
            bMixGain = 1.20,
            bSettleGain = 0.90,
        )
        assertNotNull(out)
        val frames = 5_000 * sr / 1000
        // Last 200 ms is pure raw B and must already be at the settled normal helper gain.
        assertTrue(abs(out!!.rawSample(frames - 1, 0) - b.rawSample(frames - 1, 0) * 0.90) < 0.002)
        val earlier = frames - (2_200 * sr / 1000)
        assertTrue("pre-settle region should remain at bridge trim", out.rawSample(earlier, 0) != 0.0)
    }

    @Test fun incompatibleCallResponseBridgeStaysContinuous() {
        val a = pcmBuffer(7_000L, 1) { i, _ ->
            val t = i.toDouble() / sr
            tone(110.0, 0.22, t) + tone(440.0, 0.16, t)
        }
        val b = pcmBuffer(5_000L, 1) { i, _ ->
            val t = i.toDouble() / sr
            tone(523.25, 0.20, t) + tone(1046.5, 0.10, t)
        }
        val out = VocalBridgeComposer.compose(
            aBuffer = a,
            aWindowStartMs = 1_000L,
            aStartMs = 1_500L,
            bBuffer = b,
            bStartMs = 0L,
            durationMs = 5_000L,
            beatMs = 500.0,
            bMixGain = 0.9,
            beatOffsetMs = 30.0,
            aMixGain = 1.0,
            callResponse = true,
            aBeatMs = 500.0,
            aBeatOffsetMs = 50.0,
            bBeatMs = 500.0,
            bBeatOffsetMs = 30.0,
        )
        assertNotNull(out)
        val frames = 5_000 * sr / 1000
        assertEquals(frames, out!!.frames)
        val aOffset = 500 * sr / 1000
        assertTrue(abs(out.rawSample(0, 0) - a.rawSample(aOffset, 0)) < 0.001)
        assertTrue(abs(out.rawSample(frames - 1, 0) - b.rawSample(frames - 1, 0) * 0.9) < 0.001)
    }
}