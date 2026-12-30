package io.github.trvny.wambridge.mobile

import java.io.BufferedInputStream

/** A `fLaC` + STREAMINFO header built from the first frame of a stream that has none. */
internal class RebuiltFlacHeader(
    val bytes: ByteArray,
    val blockSize: Int,
    val sampleRate: Int,
    val channels: Int,
    val bits: Int,
)

/**
 * Neutron serves one continuous FLAC stream and sends `fLaC` + STREAMINFO only at its start. A connection
 * made later begins with a bare frame, which the M5 cannot decode: it reads about 1.1 MB, resets and
 * reconnects for ever (measured on the speaker, 29.12.2026). Neutron's frame headers state rate, channels
 * and bit depth, so the missing header can be rebuilt. A frame that leaves one of them to STREAMINFO passes
 * through untouched.
 */
internal object FlacStreamHeader {
    /** The longest possible frame header. */
    const val PEEK_BYTES = 16

    fun isPresent(head: ByteArray): Boolean =
        head.size >= MARKER.size && MARKER.indices.all { head[it] == MARKER[it] }

    /** The first bytes of [input], which stay unread. Waits for [PEEK_BYTES] or the end of the stream. */
    fun peek(input: BufferedInputStream): ByteArray {
        input.mark(PEEK_BYTES)
        val head = ByteArray(PEEK_BYTES)
        var size = 0
        while (size < head.size) {
            val count = input.read(head, size, head.size - size)
            if (count < 0) break
            size += count
        }
        input.reset()
        return head.copyOf(size)
    }

    /** Null unless [head] starts with a frame header whose CRC holds and which describes itself fully. */
    fun rebuild(head: ByteArray): RebuiltFlacHeader? {
        val frame = Reader(head)
        val sync = frame.next() ?: return null
        val strategy = frame.next() ?: return null
        if (sync != 0xFF || (strategy != 0xF8 && strategy != 0xF9)) return null
        val codes = frame.next() ?: return null
        val layout = frame.next() ?: return null
        val blockCode = codes shr 4
        val rateCode = codes and 15
        val assignment = layout shr 4
        val bits = BIT_DEPTHS[(layout shr 1) and 7]
        if (blockCode == 0 || assignment > 10 || bits == 0 || layout and 1 != 0) return null
        if (!frame.skipNumber()) return null
        val blockSize = when (blockCode) {
            1 -> 192
            in 2..5 -> 576 shl (blockCode - 2)
            6 -> (frame.next() ?: return null) + 1
            7 -> (frame.next16() ?: return null) + 1
            else -> 256 shl (blockCode - 8)
        }
        // 65536 does not fit the 16-bit STREAMINFO field, and FLAC forbids it.
        if (blockSize > MAX_BLOCK) return null
        val sampleRate = when (rateCode) {
            in 1..11 -> SAMPLE_RATES[rateCode]
            12 -> (frame.next() ?: return null) * 1000
            13 -> frame.next16() ?: return null
            14 -> (frame.next16() ?: return null) * 10
            else -> return null
        }
        val length = frame.position
        val crc = frame.next() ?: return null
        if (sampleRate == 0 || crc != crc8(head, length)) return null
        val channels = if (assignment >= 8) 2 else assignment + 1
        // An explicit size can be a short last frame, and variable blocking has no single size.
        val fixed = strategy == 0xF8 && blockCode != 6 && blockCode != 7
        val bytes = streamInfo(
            if (fixed) blockSize else MIN_BLOCK,
            if (fixed) blockSize else MAX_BLOCK,
            sampleRate,
            channels,
            bits,
        )
        return RebuiltFlacHeader(bytes, blockSize, sampleRate, channels, bits)
    }

    /** Frame sizes, total samples and MD5 stay zero: unknown. */
    private fun streamInfo(minBlock: Int, maxBlock: Int, rate: Int, channels: Int, bits: Int): ByteArray {
        val bytes = ByteArray(HEADER_BYTES)
        MARKER.copyInto(bytes)
        bytes[4] = 0x80.toByte() // last metadata block, type STREAMINFO
        bytes[7] = STREAMINFO_BYTES.toByte()
        bytes[8] = (minBlock shr 8).toByte()
        bytes[9] = minBlock.toByte()
        bytes[10] = (maxBlock shr 8).toByte()
        bytes[11] = maxBlock.toByte()
        val packed = (rate.toLong() shl 44) or ((channels - 1).toLong() shl 41) or ((bits - 1).toLong() shl 36)
        for (index in 0 until 8) bytes[18 + index] = (packed shr (56 - 8 * index)).toByte()
        return bytes
    }

    fun crc8(data: ByteArray, length: Int): Int {
        var crc = 0
        for (index in 0 until length) {
            crc = crc xor (data[index].toInt() and 255)
            repeat(8) { crc = (if (crc and 0x80 != 0) (crc shl 1) xor 0x07 else crc shl 1) and 0xFF }
        }
        return crc
    }

    private class Reader(private val data: ByteArray) {
        var position = 0
            private set

        fun next(): Int? = if (position < data.size) data[position++].toInt() and 255 else null

        fun next16(): Int? {
            val high = next() ?: return null
            val low = next() ?: return null
            return (high shl 8) or low
        }

        /** The frame or sample number, coded like UTF-8 in up to seven bytes. */
        fun skipNumber(): Boolean {
            val lead = next() ?: return false
            val ones = Integer.numberOfLeadingZeros(lead.inv() and 0xFF) - 24
            if (ones == 0) return true
            if (ones == 1 || ones > 7) return false
            repeat(ones - 1) {
                val byte = next() ?: return false
                if (byte and 0xC0 != 0x80) return false
            }
            return true
        }
    }

    private const val STREAMINFO_BYTES = 34
    private const val HEADER_BYTES = 8 + STREAMINFO_BYTES
    private const val MIN_BLOCK = 16
    private const val MAX_BLOCK = 65_535
    private val MARKER = "fLaC".toByteArray(Charsets.US_ASCII)
    private val SAMPLE_RATES =
        intArrayOf(0, 88_200, 176_400, 192_000, 8_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000)
    private val BIT_DEPTHS = intArrayOf(0, 8, 12, 0, 16, 20, 24, 32)
}
