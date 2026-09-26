package com.warden.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The ADTS framing.
 *
 * A wrong header here does not throw — it produces a decoder that refuses the stream, or
 * plays it at the wrong rate, or plays noise. The bit layout is fixed by the spec, so
 * these tests check against headers worked out by hand from that layout rather than
 * against whatever the code happens to emit.
 *
 * The reference values below are the well-known ADTS headers for those parameters; if the
 * formula drifts, they stop matching.
 */
class AdtsTest {

    @Test
    fun `the sampling index table matches the spec`() {
        // Table 1.18 in ISO/IEC 14496-3. Getting one of these wrong shifts every other
        // entry and the decoder plays at the wrong speed.
        assertEquals(0, Adts.samplingIndexFor(96000))
        assertEquals(4, Adts.samplingIndexFor(44100))
        assertEquals(7, Adts.samplingIndexFor(22050))
        assertEquals(8, Adts.samplingIndexFor(16000))
        assertEquals(11, Adts.samplingIndexFor(8000))
    }

    @Test
    fun `an unsupported rate is reported rather than guessed`() {
        // Quietly picking the nearest index would produce audio at the wrong pitch, which
        // is worse than refusing to start.
        assertNull(Adts.samplingIndexFor(12345))
        assertNull(Adts.frame(ByteArray(4), sampleRate = 12345, channels = 1))
    }

    @Test
    fun `the 16 kHz mono header is byte-for-byte what the spec describes`() {
        // Worked out from the layout:
        //   syncword 0xFFF, MPEG-4, layer 00, no CRC        -> FF F1
        //   profile 1 (AAC-LC), sfi 8 (16 kHz), mono        -> 0x60
        //   channel config 1, frame length 17 (7 + 10)      -> 0x40 0x02
        //   buffer fullness 0x7FF, one raw block            -> 0x3F 0xFC
        val frame = Adts.frame(ByteArray(10), sampleRate = 16000, channels = 1)!!

        assertArrayEquals(
            byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(), 0x60.toByte(), 0x40.toByte(),
                0x02.toByte(), 0x3F.toByte(), 0xFC.toByte(),
            ),
            frame.copyOfRange(0, Adts.HEADER_BYTES),
        )
    }

    @Test
    fun `the profile field is the object type minus one, not the object type`() {
        // The easiest thing in ADTS to get wrong. AAC-LC is audioObjectType 2, so the
        // two-bit field carries 1. Writing 2 overflows into the sampling index and
        // produces a header that names a rate four steps away.
        val frame = Adts.frame(ByteArray(4), sampleRate = 16000, channels = 1)!!
        val profile = (frame[2].toInt() and 0xC0) shr 6

        assertEquals(1, profile)
        assertEquals("the sampling index must be intact", 8, Adts.samplingIndexIn(frame))
    }

    @Test
    fun `the header round-trips through a decoder's reading of it`() {
        for (rate in listOf(8000, 16000, 22050, 44100, 48000)) {
            for (channels in listOf(1, 2)) {
                val payload = ByteArray(37)
                val frame = Adts.frame(payload, rate, channels)!!

                assertEquals(
                    "frame length for $rate Hz / $channels ch",
                    Adts.HEADER_BYTES + payload.size,
                    Adts.frameLengthOf(frame),
                )
                assertEquals(
                    "sampling index for $rate Hz",
                    Adts.samplingIndexFor(rate),
                    Adts.samplingIndexIn(frame),
                )
                assertEquals("channels for $channels", channels, Adts.channelsIn(frame))
            }
        }
    }

    @Test
    fun `the payload is copied through untouched`() {
        val payload = ByteArray(64) { (it * 7).toByte() }
        val frame = Adts.frame(payload, 16000, 1)!!

        assertArrayEquals(payload, frame.copyOfRange(Adts.HEADER_BYTES, frame.size))
    }

    @Test
    fun `the syncword survives every parameter combination`() {
        // A decoder finds the start of a frame by the syncword. If it is wrong the stream
        // is not merely wrong, it is unfindable.
        for (rate in listOf(8000, 16000, 32000, 44100, 48000)) {
            for (channels in 1..7) {
                val frame = Adts.frame(ByteArray(8), rate, channels)!!
                assertEquals("syncword for $rate/$channels", 0xFF, frame[0].toInt() and 0xff)
                assertEquals("syncword low", 0xF0, frame[1].toInt() and 0xf0)
            }
        }
    }

    @Test
    fun `the buffer fullness field says not-indicated`() {
        // 0x7FF is the standard value for a live stream with no buffer model. Anything
        // else invites a decoder to wait for data that will never arrive.
        val frame = Adts.frame(ByteArray(8), 16000, 1)!!

        val fullness = ((frame[5].toInt() and 0x1F) shl 6) or ((frame[6].toInt() and 0xFC) shr 2)
        assertEquals(0x7FF, fullness)
    }

    @Test
    fun `the raw data blocks field is zero`() {
        // One AAC frame per ADTS frame. Anything else means a decoder looks for more
        // frames than were sent.
        val frame = Adts.frame(ByteArray(8), 16000, 1)!!
        assertEquals(0, frame[6].toInt() and 0x03)
    }

    @Test
    fun `an impossible channel count is refused`() {
        // The field is three bits; 8 and above cannot be expressed without a program
        // config element, which this does not emit.
        assertNull(Adts.frame(ByteArray(8), 16000, 0))
        assertNull(Adts.frame(ByteArray(8), 16000, 8))
    }

    @Test
    fun `a frame too large for the length field is refused`() {
        // 13 bits of length, so anything past 8191 must be rejected rather than silently
        // truncated — a truncated header describes a frame that does not exist.
        assertNull(Adts.frame(ByteArray(0x1FFF), 16000, 1))
        assertEquals(0x1FFF, Adts.frame(ByteArray(0x1FFF - Adts.HEADER_BYTES), 16000, 1)!!.size)
    }

    @Test
    fun `a non-ADTS buffer is not parsed as one`() {
        assertNull(Adts.frameLengthOf(ByteArray(3)))
        assertNull(Adts.frameLengthOf(ByteArray(7)))               // zero syncword
        assertNull(Adts.frameLengthOf(byteArrayOf(0xFF.toByte(), 0x00, 0, 0, 0, 0, 0)))
    }
}
