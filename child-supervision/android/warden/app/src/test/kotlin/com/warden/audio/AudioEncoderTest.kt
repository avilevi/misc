package com.warden.audio

import android.media.MediaFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Choosing and using an encoder.
 *
 * The decision matters more than it looks: the CDD mandates Opus and AAC encoding, but
 * "mandated by the spec" and "present in MediaCodec on this particular phone" are
 * different claims, and the difference is discovered on a child's device. So the choice
 * is a pure function of what the device actually advertises, and it is tested.
 */
class AudioEncoderTest {

    @Test
    fun `AAC is chosen when the device advertises it`() {
        val choice = CodecProbe.choose(setOf(MediaFormat.MIMETYPE_AUDIO_AAC, "audio/opus"))

        assertEquals(AudioFrame.Codec.AAC_ADTS, choice.codecId)
        assertFalse("AAC is the cheap option, not the fallback", choice.unoptimised)
    }

    @Test
    fun `raw PCM is chosen when there is no AAC encoder`() {
        // Eight times the data, but it always works — and a listener told the stream is
        // unoptimised is better served than one who gets silence.
        val choice = CodecProbe.choose(setOf(MediaFormat.MIMETYPE_AUDIO_OPUS))

        assertEquals(AudioFrame.Codec.PCM_S16LE, choice.codecId)
        assertTrue(choice.unoptimised)
    }

    @Test
    fun `a device advertising nothing still gets a working path`() {
        // The fallback needs no codec at all, which is the point of it existing.
        val choice = CodecProbe.choose(emptySet())

        assertEquals(AudioFrame.Codec.PCM_S16LE, choice.codecId)
        assertEquals(null, choice.mime)
    }

    @Test
    fun `the mime match ignores case`() {
        // Codec lists are not consistent about it between vendors.
        assertEquals(AudioFrame.Codec.AAC_ADTS, CodecProbe.choose(setOf("AUDIO/MP4A-LATM")).codecId)
        assertEquals(AudioFrame.Codec.AAC_ADTS, CodecProbe.choose(setOf("Audio/Mp4a-Latm")).codecId)
    }

    @Test
    fun `Opus alone is not treated as a reason to skip AAC`() {
        // Opus is CDD-mandated and still not preferred here: MediaCodec's Opus encoder has
        // a history of csd-0 and frame-size quirks on OEM builds, and the AAC path is the
        // one every voice recorder on the platform has exercised for a decade.
        val choice = CodecProbe.choose(setOf(MediaFormat.MIMETYPE_AUDIO_OPUS, "audio/raw"))

        assertEquals(AudioFrame.Codec.PCM_S16LE, choice.codecId)
    }

    @Test
    fun `the PCM encoder passes samples through unchanged`() {
        // The fallback must not quietly transform anything — a listener hearing
        // rearranged samples would have no way to tell.
        val encoder = PcmEncoder(16_000)
        val pcm = ByteArray(512) { (it % 251).toByte() }

        val frames = encoder.encode(pcm, pcm.size)

        assertEquals(1, frames.size)
        assertArrayEquals(pcm, frames.single())
        assertEquals(AudioFrame.Codec.PCM_S16LE, encoder.codecId)
        assertTrue(encoder.unoptimised)
    }

    @Test
    fun `the PCM encoder copies rather than aliasing`() {
        // The capture loop reuses one buffer for every read. Returning it directly would
        // mean the frame sent is whatever the next read happens to put there.
        val encoder = PcmEncoder(16_000)
        val buffer = byteArrayOf(1, 2, 3, 4, 5, 6)

        val frame = encoder.encode(buffer, 4).single()
        buffer.fill(99)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4), frame)
    }

    @Test
    fun `the PCM encoder honours a partial block`() {
        // A read can come up short at the end of a session; sending the whole buffer
        // would append stale bytes from the previous read.
        val encoder = PcmEncoder(16_000)
        val buffer = ByteArray(1024) { 7 }

        assertEquals(10, encoder.encode(buffer, 10).single().size)
    }
}
