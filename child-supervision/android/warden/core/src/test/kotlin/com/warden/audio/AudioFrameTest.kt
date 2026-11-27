package com.warden.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The binary frame header.
 *
 * This is the only thing the phone and the server have to agree on byte for byte — the
 * server reads twenty bytes and forwards the rest without ever decoding it. A
 * disagreement here does not produce an error anywhere; it produces silence, or audio
 * filed under the wrong session.
 *
 * The byte expectations below are written out rather than derived, so they pin the wire
 * format instead of restating the implementation.
 */
class AudioFrameTest {

    @Test
    fun `packs the header exactly as the server reads it`() {
        val frame = AudioFrame.pack(
            codec = AudioFrame.Codec.AAC_ADTS,
            sessionId = 0x01020304,
            seq = 0x00000005,
            captureMs = 1_700_000_000_123L,
            payload = byteArrayOf(1, 2, 3, 4),
        )

        assertEquals(24, frame.size) // 20 header + 4 payload
        assertEquals(0x01, frame[0].toInt())            // kind: audio
        assertEquals(0x01, frame[1].toInt())            // direction: uplink
        assertEquals(0x02, frame[2].toInt())            // codec: aac_adts
        assertEquals(0x00, frame[3].toInt())            // no flags
        // Big-endian from here, which is what Buffer.readUInt32BE on the server expects.
        assertArrayEquals(
            byteArrayOf(0x01, 0x02, 0x03, 0x04),
            frame.copyOfRange(4, 8),
        )
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x05),
            frame.copyOfRange(8, 12),
        )
        // 1_700_000_000_123 = 0x0000018BCFE5687B
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x00, 0x01, 0x8B.toByte(),
                0xCF.toByte(), 0xE5.toByte(), 0x68, 0x7B,
            ),
            frame.copyOfRange(12, 20),
        )
    }

    @Test
    fun `the payload is appended untouched`() {
        val payload = ByteArray(100) { (it * 3).toByte() }
        val frame = AudioFrame.pack(AudioFrame.Codec.PCM_S16LE, 1, 1, 0, payload)

        assertArrayEquals(payload, frame.copyOfRange(AudioFrame.HEADER_BYTES, frame.size))
    }

    @Test
    fun `round-trips every field`() {
        val payload = byteArrayOf(9, 8, 7, 6, 5)
        val packed = AudioFrame.pack(
            codec = AudioFrame.Codec.OPUS,
            sessionId = 4242,
            seq = 7,
            captureMs = 1_790_000_000_000L,
            payload = payload,
            direction = AudioFrame.DIRECTION_DOWNLINK,
            flags = AudioFrame.Flags.MARK_START,
        )

        val parsed = AudioFrame.parse(packed)!!
        assertEquals(AudioFrame.DIRECTION_DOWNLINK, parsed.direction)
        assertEquals(AudioFrame.Codec.OPUS, parsed.codec)
        assertEquals(AudioFrame.Flags.MARK_START, parsed.flags)
        assertEquals(4242, parsed.sessionId)
        assertEquals(7, parsed.seq)
        assertEquals(1_790_000_000_000L, parsed.captureMs)
        assertArrayEquals(payload, parsed.payload)
    }

    @Test
    fun `a large capture timestamp survives`() {
        // Epoch milliseconds are around 1.8e12 — comfortably inside a signed 64-bit, but
        // the field is unsigned, so a sign-extension slip would show up as a negative
        // timestamp and a listener would think the audio was captured in 1969.
        val parsed = AudioFrame.parse(
            AudioFrame.pack(AudioFrame.Codec.AAC_ADTS, 1, 1, 9_999_999_999_999L, byteArrayOf(1))
        )!!
        assertEquals(9_999_999_999_999L, parsed.captureMs)
    }

    @Test
    fun `the session id ranges the server allocates all survive`() {
        // shortIds are positive int32. If packing used a signed byte somewhere, the high
        // values would come back negative and every frame would be filed under a session
        // that does not exist.
        for (id in listOf(1, 255, 256, 65535, 65536, 1_073_741_823)) {
            val parsed = AudioFrame.parse(
                AudioFrame.pack(AudioFrame.Codec.AAC_ADTS, id, 1, 0, byteArrayOf(1))
            )!!
            assertEquals("session id $id", id, parsed.sessionId)
        }
    }

    @Test
    fun `a malformed frame parses to null rather than throwing`() {
        // This runs while audio is playing. A bad frame should drop one sound, not the
        // session, and certainly not crash the phone.
        assertNull(AudioFrame.parse(ByteArray(0)))
        assertNull(AudioFrame.parse(ByteArray(19)))
        assertNull(AudioFrame.parse(ByteArray(20)))            // wrong kind byte (zero)
    }

    @Test
    fun `a header with no payload still parses`() {
        // Unlike the server, which rejects it — this side is a consumer, and a frame that
        // decodes to nothing is harmless.
        val parsed = AudioFrame.parse(
            AudioFrame.pack(AudioFrame.Codec.AAC_ADTS, 5, 1, 0, ByteArray(0))
        )!!
        assertEquals(0, parsed.payload.size)
    }

    @Test
    fun `codec ids round-trip both ways`() {
        for (name in listOf("opus", "aac_adts", "pcm_s16le")) {
            assertEquals(name, AudioFrame.Codec.nameOf(AudioFrame.Codec.idOf(name)))
        }
        assertEquals("unknown", AudioFrame.Codec.nameOf(0x7f))
    }

    @Test
    fun `sequence continuity detects a gap`() {
        assertTrue(AudioFrame.continuesFrom(null, 99))
        assertTrue(AudioFrame.continuesFrom(1, 2))
        assertFalse(AudioFrame.continuesFrom(1, 3))
        assertFalse(AudioFrame.continuesFrom(1, 1))
    }

    @Test
    fun `the sequence wraps rather than reporting a gap`() {
        // A long session reaches this, and reporting a spurious discontinuity once every
        // four billion frames would be a puzzle for whoever found it in a log.
        assertTrue(AudioFrame.continuesFrom(Int.MAX_VALUE, Int.MIN_VALUE))
    }

    @Test
    fun `equality compares payload contents, not references`() {
        // A data class holding a ByteArray compares references by default, which would
        // let an identity comparison quietly pass a test that should have failed.
        val a = AudioFrame.parse(AudioFrame.pack(AudioFrame.Codec.OPUS, 1, 1, 0, byteArrayOf(1, 2)))!!
        val b = AudioFrame.parse(AudioFrame.pack(AudioFrame.Codec.OPUS, 1, 1, 0, byteArrayOf(1, 2)))!!
        val c = AudioFrame.parse(AudioFrame.pack(AudioFrame.Codec.OPUS, 1, 1, 0, byteArrayOf(1, 3)))!!

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == c)
    }
}
