package btm.m.auraplayer.auramix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class WsolaTempoAlignerTest {
    private fun headBuffer(signal: DoubleArray, sr: Int = 48_000): AuraMixHeadBuffer {
        val bb = ByteBuffer.allocateDirect(signal.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in signal) bb.putShort((v * 32767.0).roundToInt().toShort())
        bb.flip()
        val buf = AuraMixHeadBuffer(sr, 1, signal.size + 16)
        buf.append(bb)
        buf.markClosed()
        return buf
    }

    @Test
    fun eligibleOnlyInNarrowBand() {
        assertEquals(0.0, WsolaTempoAligner.eligibleScale(500.0, 500.0), 0.0001)
        assertEquals(0.0, WsolaTempoAligner.eligibleScale(500.0, 540.0), 0.0001)
        val s = WsolaTempoAligner.eligibleScale(500.0, 480.0)
        assertEquals(1.0417, s, 0.001)
    }

    @Test
    fun stretchesSinusoidWithContinuityAndUnityGain() {
        val sr = 48_000
        val frames = sr * 4
        val freq = 220.0
        val tone = DoubleArray(frames) { 0.5 * sin(2.0 * PI * freq * it / sr) }
        val src = headBuffer(tone)
        val scale = 1.04
        val res = WsolaTempoAligner.alignToEnd(src, 0, frames, scale, sr, 1)
        assertNotNull(res)
        val r = res!!
        assertEquals(frames, r.buffer.frames)
        var peakTail = 0.0
        for (i in frames - sr / 2 until frames) peakTail = maxOf(peakTail, abs(r.buffer.rawSample(i, 0)))
        assert(peakTail > 0.35) { "tail too quiet: $peakTail" }
        // End-anchored + OLA-normalised: the final 100 ms keeps the source level (no tail dip).
        var sumSq = 0.0
        for (i in frames - sr / 10 until frames) {
            val v = r.buffer.rawSample(i, 0)
            sumSq += v * v
        }
        val tailRms = kotlin.math.sqrt(sumSq / (sr / 10))
        assert(tailRms > 0.25) { "tail RMS dipped: $tailRms" }
        // No click at the stretch seam: adjacent sample delta stays small for 220 Hz @ 0.5 amp.
        var maxDelta = 0.0
        for (i in 1 until frames) {
            val d = abs(r.buffer.rawSample(i, 0) - r.buffer.rawSample(i - 1, 0))
            if (d > maxDelta) maxDelta = d
        }
        assert(maxDelta < 0.09) { "discontinuity detected: $maxDelta" }
    }

    @Test
    fun alignsStereoIntroAndKeepsBothChannelsAudible() {
        val sr = 48_000
        val frames = sr * 6
        val bb = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val l = 0.4 * sin(2.0 * PI * 110.0 * i / sr)
            val r = 0.4 * sin(2.0 * PI * 110.0 * i / sr + 0.6)
            bb.putShort((l * 32767.0).roundToInt().toShort())
            bb.putShort((r * 32767.0).roundToInt().toShort())
        }
        bb.flip()
        val src = AuraMixHeadBuffer(sr, 2, frames + 16)
        src.append(bb)
        src.markClosed()
        val res = WsolaTempoAligner.alignToEnd(src, 0, frames, 1.05, sr, 2)
        assertNotNull(res)
        val r = res!!
        assertEquals(frames, r.buffer.frames)
        var sumL = 0.0
        var sumR = 0.0
        for (i in frames - sr / 2 until frames) {
            sumL += r.buffer.rawSample(i, 0).let { it * it }
            sumR += r.buffer.rawSample(i, 1).let { it * it }
        }
        assert(kotlin.math.sqrt(sumL / (sr / 2)) > 0.2) { "left tail quiet" }
        assert(kotlin.math.sqrt(sumR / (sr / 2)) > 0.2) { "right tail quiet" }
    }

    @Test
    fun rejectsOutOfBandOrTooShort() {
        val sr = 48_000
        val src = headBuffer(DoubleArray(sr * 2) { 0.3 * sin(it * 0.05) })
        assertNull(WsolaTempoAligner.alignToEnd(src, 0, sr * 2, 1.2, sr, 1))
        assertNull(WsolaTempoAligner.alignToEnd(src, 0, 100, 1.04, sr, 1))
        assertNull(WsolaTempoAligner.alignToEnd(src, 0, sr * 3, 1.04, sr, 1))
    }
}