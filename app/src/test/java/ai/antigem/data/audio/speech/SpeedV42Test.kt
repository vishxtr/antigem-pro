package ai.antigem.data.audio.speech

import ai.antigem.data.pro.TinyAsrEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpeedV42Test {

    private fun buildWav(
        audioFormat: Int = 1,
        channels: Int = 1,
        sampleRate: Int = 24_000,
        bitsPerSample: Int = 16,
        pcmBytes: ByteArray = ByteArray(480),
        extraChunk: ByteArray? = null
    ): ByteArray {
        val extraSize = extraChunk?.let { 8 + it.size + (it.size and 1) } ?: 0
        val totalSize = 12 + 24 + extraSize + 8 + pcmBytes.size
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(totalSize - 8)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(audioFormat.toShort())
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * channels * (bitsPerSample / 8))
        buf.putShort((channels * (bitsPerSample / 8)).toShort())
        buf.putShort(bitsPerSample.toShort())
        if (extraChunk != null) {
            buf.put("JUNK".toByteArray())
            buf.putInt(extraChunk.size)
            buf.put(extraChunk)
            if ((extraChunk.size and 1) == 1) buf.put(0.toByte())
        }
        buf.put("data".toByteArray())
        buf.putInt(pcmBytes.size)
        buf.put(pcmBytes)
        return buf.array()
    }

    @Test
    fun parsePcm16WavHeader_parsesStandardAndExtraChunkWavs() {
        val std = buildWav(channels = 1, sampleRate = 24_000, pcmBytes = ByteArray(48_000))
        val h1 = parsePcm16WavHeader(std)
        assertNotNull(h1)
        assertEquals(24_000, h1!!.sampleRate)
        assertEquals(1, h1.channels)
        assertEquals(44, h1.dataOffset)
        assertEquals(48_000, h1.dataLength)
        assertEquals(1_000, h1.durationMs)

        val withJunk = buildWav(
            channels = 2,
            sampleRate = 16_000,
            pcmBytes = ByteArray(6_400),
            extraChunk = byteArrayOf(1, 2, 3)
        )
        val h2 = parsePcm16WavHeader(withJunk)
        assertNotNull(h2)
        assertEquals(16_000, h2!!.sampleRate)
        assertEquals(2, h2.channels)
        assertEquals(6_400, h2.dataLength)
        assertEquals(100, h2.durationMs)
    }

    @Test
    fun parsePcm16WavHeader_rejectsInvalidOrCompressedFormats() {
        assertNull(parsePcm16WavHeader(ByteArray(10)))
        assertNull(parsePcm16WavHeader(ByteArray(64)))
        assertNull(parsePcm16WavHeader(buildWav(audioFormat = 3)))
        assertNull(parsePcm16WavHeader(buildWav(bitsPerSample = 24)))
        assertNull(parsePcm16WavHeader(buildWav(channels = 4)))
        assertNull(parsePcm16WavHeader(buildWav(pcmBytes = ByteArray(0))))
    }

    @Test
    fun sanitizePcmInPlace_mutatesInPlaceWithoutAllocating() {
        val input = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1.5f, 0.25f, 2.0f)
        val out = TinyAsrEngine.sanitizePcmInPlace(input)
        assertSame(input, out)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, -1f, 0.25f, 1f), out, 1e-6f)

        val empty = FloatArray(0)
        assertSame(empty, TinyAsrEngine.sanitizePcmInPlace(empty))
    }
}
