package ai.antigem.data.jarvis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrTranscriberV40Test {

    @Test
    fun preRollBuffer_preservesChronologicalOrderAcrossWrap() {
        val buf = TinyAsrTranscriber.PcmPreRollBuffer(capacity = 5)
        buf.push(floatArrayOf(1f, 2f, 3f), 3)
        buf.push(floatArrayOf(4f, 5f, 6f, 7f), 4)
        assertEquals(5, buf.size)
        val dst = FloatArray(5)
        val drained = buf.drainInto(dst, 0)
        assertEquals(5, drained)
        assertEquals(0, buf.size)
        assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f, 7f), dst, 1e-6f)
    }

    @Test
    fun preRollBuffer_handlesChunkLargerThanCapacity() {
        val buf = TinyAsrTranscriber.PcmPreRollBuffer(capacity = 4)
        buf.push(floatArrayOf(10f, 20f, 30f, 40f, 50f, 60f), 6)
        val dst = FloatArray(4)
        assertEquals(4, buf.drainInto(dst, 0))
        assertArrayEquals(floatArrayOf(30f, 40f, 50f, 60f), dst, 1e-6f)
    }

    @Test
    fun preRollBuffer_handlesPartialDstRoom() {
        val buf = TinyAsrTranscriber.PcmPreRollBuffer(capacity = 4)
        buf.push(floatArrayOf(1f, 2f, 3f, 4f), 4)
        val dst = FloatArray(4)
        assertEquals(2, buf.drainInto(dst, 2))
        assertArrayEquals(floatArrayOf(0f, 0f, 3f, 4f), dst, 1e-6f)
        assertEquals(0, buf.size)
    }

    @Test
    fun adaptiveVad_handlesQuietNoisyAndInvalidInputs() {
        assertEquals(
            TinyAsrTranscriber.MIN_SPEECH_RMS_THRESHOLD,
            TinyAsrTranscriber.adaptiveThreshold(TinyAsrTranscriber.MIN_NOISE_FLOOR),
            1e-6f
        )
        assertTrue(TinyAsrTranscriber.adaptiveThreshold(0.02f) > 0.05f)
        val safeNaN = TinyAsrTranscriber.updateNoiseFloor(Float.NaN, 0.01f)
        assertTrue(safeNaN in TinyAsrTranscriber.MIN_NOISE_FLOOR..TinyAsrTranscriber.MAX_NOISE_FLOOR)
        val safeInf = TinyAsrTranscriber.updateNoiseFloor(0.01f, Float.POSITIVE_INFINITY)
        assertEquals(0.01f, safeInf, 1e-6f)
        val safeNeg = TinyAsrTranscriber.updateNoiseFloor(0.01f, -5f)
        assertEquals(0.01f, safeNeg, 1e-6f)
    }

    @Test
    fun computeRms_and_pcm16ToFloat_areFiniteAndBounded() {
        val rms = TinyAsrTranscriber.computeRms(floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, 0.5f, -0.5f))
        assertTrue(rms.isFinite() && rms > 0.3f && rms < 0.4f)
        assertEquals(0f, TinyAsrTranscriber.computeRms(FloatArray(0)), 0f)

        val src = shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE)
        val dst = FloatArray(3)
        TinyAsrTranscriber.pcm16ToFloat(src, 3, dst)
        assertEquals(-1f, dst[0], 1e-6f)
        assertEquals(0f, dst[1], 1e-6f)
        assertTrue(dst[2] > 0.99f && dst[2] <= 1f)
    }

    @Test
    fun lowLatencyConstants_matchExpectedTargets() {
        assertEquals(640, TinyAsrTranscriber.CHUNK_SAMPLES)
        assertEquals(550L, TinyAsrTranscriber.END_SILENCE_MS)
        assertEquals(3_840, TinyAsrTranscriber.PRE_ROLL_SAMPLES)
    }
}
