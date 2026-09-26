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

    // ── The decode side ───────────────────────────────────────────────────────

    @Test
    fun `stripping the header returns exactly the payload`() {
        // The decoder wants bare access units. Handing it the framed bytes produces an
        // error at best and noise at worst, depending on how forgiving it is.
        val payload = ByteArray(48) { (it * 3).toByte() }
        val framed = Adts.frame(payload, 16000, 1)!!

        assertArrayEquals(payload, Adts.payloadOf(framed))
    }

    @Test
    fun `a frame whose declared length disagrees with the buffer is refused`() {
        // The stream has lost sync. Decoding the wrong bytes is worse than dropping one
        // frame, so this returns null rather than guessing.
        val framed = Adts.frame(ByteArray(20), 16000, 1)!!

        assertNull(Adts.payloadOf(framed.copyOf(framed.size - 1)))       // truncated
        assertNull(Adts.payloadOf(framed + ByteArray(5)))                // trailing junk
        assertNull(Adts.payloadOf(ByteArray(Adts.HEADER_BYTES)))         // header only
    }

    @Test
    fun `the audio specific config matches the well-known values`() {
        // 0x1210 is the published AudioSpecificConfig for AAC-LC, 44.1 kHz, stereo —
        // worth checking against because it is the vector every reference uses, and a
        // wrong config makes a decoder produce noise rather than an error.
        val stereo = Adts.frame(
            ByteArray(4), sampleRate = 44100, channels = 2,
        )!!
        assertArrayEquals(byteArrayOf(0x12, 0x10), Adts.audioSpecificConfig(stereo))

        // And this project's own case: AAC-LC, 16 kHz, mono.
        //   objectType 2 -> 5 bits 00010
        //   index      8 -> 4 bits 1000
        //   channels   1 -> 4 bits 0001
        //   GA config  3 bits 000
        val mono = Adts.frame(ByteArray(4), sampleRate = 16000, channels = 1)!!
        assertArrayEquals(byteArrayOf(0x14, 0x08), Adts.audioSpecificConfig(mono))
    }

    @Test
    fun `the config names the object type, not the profile field`() {
        // The inverse of the packing mistake: profile 1 means objectType 2, so the top
        // five bits are 00010. Using 1 directly there names a different profile.
        val framed = Adts.frame(ByteArray(4), 16000, 1)!!
        val config = Adts.audioSpecificConfig(framed)!!

        val objectType = (config[0].toInt() and 0xF8) shr 3
        assertEquals(2, objectType)
    }

    @Test
    fun `the config and the header agree on rate and channels`() {
        // The decoder is configured from the frame, so if these ever disagreed the audio
        // would be decoded at the wrong speed.
        for (rate in listOf(8000, 16000, 22050, 44100, 48000)) {
            for (channels in listOf(1, 2)) {
                val framed = Adts.frame(ByteArray(4), rate, channels)!!
                val config = Adts.audioSpecificConfig(framed)!!

                val index = ((config[0].toInt() and 0x07) shl 1) or ((config[1].toInt() and 0x80) shr 7)
                val chan = (config[1].toInt() and 0x78) shr 3

                assertEquals("rate index for $rate", Adts.samplingIndexFor(rate), index)
                assertEquals("channels for $channels", channels, chan)
                assertEquals("rate round-trip", rate, Adts.sampleRateFor(index))
            }
        }
    }

    @Test
    fun `a header with no channel configuration yields no config`() {
        // Channel configuration 0 means the layout is described by a program config
        // element, which this does not parse. Better to refuse than to claim a layout.
        val header = Adts.frame(ByteArray(4), 16000, 1)!!
        header[2] = (header[2].toInt() and 0xFE).toByte()   // clear the high channel bit
        header[3] = (header[3].toInt() and 0x3F).toByte()   // clear the low two

        assertNull(Adts.audioSpecificConfig(header))
    }

    @Test
    fun `a config too short to read yields nothing`() {
        assertNull(Adts.audioSpecificConfig(ByteArray(3)))
        assertNull(Adts.payloadOf(ByteArray(3)))
    }

    @Test
    fun `both ways of building the config agree`() {
        // The parent builds it from the rate and channel count the child reported; the
        // frame-derived path is what the tests can check against a known vector. If these
        // ever diverged, the decoder would be configured for something other than the
        // stream arriving — which decodes to noise, not to an error.
        for (rate in listOf(8000, 16000, 22050, 32000, 44100, 48000)) {
            for (channels in 1..2) {
                val fromParams = Adts.audioSpecificConfig(rate, channels)
                val fromFrame = Adts.audioSpecificConfig(Adts.frame(ByteArray(4), rate, channels)!!)

                assertArrayEquals(
                    "config mismatch at $rate Hz / $channels ch",
                    fromFrame,
                    fromParams,
                )
            }
        }
    }

    @Test
    fun `building the config from impossible parameters is refused`() {
        // A rate AAC cannot express, or a channel layout it cannot describe inline. Better
        // to refuse than to configure a decoder that plays noise.
        assertNull(Adts.audioSpecificConfig(12345, 1))
        assertNull(Adts.audioSpecificConfig(16000, 0))
        assertNull(Adts.audioSpecificConfig(16000, 9))
    }

    @Test
    fun `the config a decoder is given describes the frames it will receive`() {
        // The property that matters end to end: whatever the child encodes at, the header
        // on its frames and the config the parent derives agree on rate and channels.
        val config = Adts.audioSpecificConfig(16000, 1)!!
        val index = ((config[0].toInt() and 0x07) shl 1) or ((config[1].toInt() and 0x80) shr 7)

        assertEquals(16000, Adts.sampleRateFor(index))
        assertEquals(8, index)
    }

    @Test
    fun `packing then stripping is a round trip`() {
        // The two halves of the format have to agree, and they are used on different
        // phones by different code paths.
        for (size in listOf(1, 2, 7, 64, 255, 1024)) {
            val payload = ByteArray(size) { (it % 127).toByte() }
            val framed = Adts.frame(payload, 16000, 1)!!

            assertArrayEquals("size $size", payload, Adts.payloadOf(framed))
        }
    }
}
