package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.FilterInputStream

class FlacStreamHeaderTest {
    /** Captured from Neutron mid-stream: frame 126, 1152 samples, 44.1 kHz, mid/side, 24 bit. */
    private val captured = bytes(0xFF, 0xF8, 0x39, 0xAC, 0x7E, 0xC8, 0x12, 0x03, 0xCD, 0x5F, 0x4E, 0x05)

    @Test
    fun aBareFrameGetsTheHeaderTheSpeakerAccepted() {
        val header = requireNotNull(FlacStreamHeader.rebuild(captured))
        assertEquals(1152, header.blockSize)
        assertEquals(44_100, header.sampleRate)
        assertEquals(2, header.channels)
        assertEquals(24, header.bits)
        val expected = bytes(
            0x66, 0x4C, 0x61, 0x43, 0x80, 0x00, 0x00, 0x22,
            0x04, 0x80, 0x04, 0x80, 0, 0, 0, 0, 0, 0,
            0x0A, 0xC4, 0x43, 0x70, 0, 0, 0, 0,
        ) + ByteArray(16)
        assertArrayEquals(expected, header.bytes)
    }

    @Test
    fun aStreamThatHasItsHeaderIsLeftAlone() {
        val stream = "fLaC".toByteArray() + bytes(0, 0, 0, 34)
        assertTrue(FlacStreamHeader.isPresent(stream))
        assertNull(FlacStreamHeader.rebuild(stream))
        assertFalse(FlacStreamHeader.isPresent(captured))
    }

    @Test
    fun aBrokenOrShortFrameHeaderIsNotTrusted() {
        assertNull(FlacStreamHeader.rebuild(captured.copyOf().also { it[5] = 0 }))
        assertNull(FlacStreamHeader.rebuild(captured.copyOf(5)))
        assertNull(FlacStreamHeader.rebuild(ByteArray(0)))
        // Rate code 0 and bit depth code 0 both point at the STREAMINFO that is missing.
        assertNull(FlacStreamHeader.rebuild(frame(0x30, 0xAC, 0x00)))
        assertNull(FlacStreamHeader.rebuild(frame(0x39, 0xA0, 0x00)))
    }

    @Test
    fun explicitSizesAndRatesAreReadAfterTheFrameNumber() {
        // Two-byte frame number, 16-bit block size, rate in kHz.
        val header = requireNotNull(FlacStreamHeader.rebuild(frame(0x7C, 0x18, 0xC2, 0x80, 0x0F, 0xFF, 48)))
        assertEquals(4096, header.blockSize)
        assertEquals(48_000, header.sampleRate)
        assertEquals(16, header.bytes[9].toInt())
    }

    @Test
    fun aBlockSizeThatStreamInfoCannotHoldIsNotTrusted() {
        assertNull(FlacStreamHeader.rebuild(frame(0x79, 0x18, 0x00, 0xFF, 0xFF)))
        val largest = requireNotNull(FlacStreamHeader.rebuild(frame(0x79, 0x18, 0x00, 0xFF, 0xFE)))
        assertEquals(65_535, largest.blockSize)
    }

    @Test
    fun peekingSurvivesShortReadsAndConsumesNothing() {
        val data = ByteArray(100) { it.toByte() }
        val trickle = object : FilterInputStream(ByteArrayInputStream(data)) {
            override fun read(target: ByteArray, offset: Int, length: Int) =
                super.read(target, offset, minOf(length, 1))
        }
        val input = BufferedInputStream(trickle, 64)
        assertArrayEquals(data.copyOf(FlacStreamHeader.PEEK_BYTES), FlacStreamHeader.peek(input))
        assertArrayEquals(data, input.readBytes())
    }

    private fun frame(codes: Int, layout: Int, vararg rest: Int): ByteArray {
        val head = bytes(0xFF, 0xF8, codes, layout, *rest)
        return head + FlacStreamHeader.crc8(head, head.size).toByte()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
