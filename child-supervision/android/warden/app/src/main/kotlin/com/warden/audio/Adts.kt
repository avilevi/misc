package com.warden.audio

/**
 * ADTS framing for AAC.
 *
 * MediaCodec emits raw AAC access units with no container, so each one needs a 7-byte
 * ADTS header prepended before anything can decode it — the Android decoder on the
 * parent's phone included.
 *
 * ADTS is worth the 25 lines because it makes the stream self-describing: sample rate,
 * channel count and frame length all travel with every frame. That is what lets the
 * server relay audio without understanding it, and what will let a browser decode the
 * same bytes later without a container format being invented for it.
 */
object Adts {

    const val HEADER_BYTES = 7

    /**
     * The ADTS `profile` field, which is **audioObjectType − 1**, not the object type.
     *
     * AAC-LC has audioObjectType 2, so the field is 1. Writing 2 — or writing 0 by
     * treating "LC" as the number 1 and subtracting one from it — produces a header that
     * names a different profile, and a decoder that either refuses the stream or plays it
     * at the wrong rate. This is the single easiest thing to get wrong in ADTS, which is
     * why it is spelled out rather than computed.
     */
    private const val ADTS_PROFILE_AAC_LC = 1

    /**
     * MPEG-4 sampling frequency indices. Table 1.18 in ISO/IEC 14496-3; the index travels
     * in the header rather than the rate itself.
     */
    private val SAMPLING_INDEX = mapOf(
        96000 to 0, 88200 to 1, 64000 to 2, 48000 to 3,
        44100 to 4, 32000 to 5, 24000 to 6, 22050 to 7,
        16000 to 8, 12000 to 9, 11025 to 10, 8000 to 11,
        7350 to 12,
    )

    /** Channel counts that fit in the 3-bit field without a program config element. */
    private const val MAX_INLINE_CHANNELS = 7

    fun samplingIndexFor(sampleRate: Int): Int? = SAMPLING_INDEX[sampleRate]

    /**
     * Prepend an ADTS header to [payload].
     *
     * Returns null when the parameters cannot be expressed, which is a programming error
     * rather than a runtime condition — the caller has already chosen a supported rate.
     */
    fun frame(payload: ByteArray, sampleRate: Int, channels: Int): ByteArray? {
        val samplingIndex = SAMPLING_INDEX[sampleRate] ?: return null
        if (channels < 1 || channels > MAX_INLINE_CHANNELS) return null

        val frameLength = HEADER_BYTES + payload.size
        // 13 bits of length; beyond this the header cannot describe the frame.
        if (frameLength > 0x1FFF) return null

        val out = ByteArray(frameLength)

        // ── Byte 0: syncword high nibble, MPEG-4, layer 00, no CRC ──────────────
        out[0] = 0xFF.toByte()

        // ── Byte 1: syncword low nibble, then ID=0, layer=00, protection_absent=1 ─
        out[1] = 0xF1.toByte()

        // ── Byte 2: profile(2) | samplingIndex(4) | private(1) | channelCfg high bit ─
        out[2] = ((ADTS_PROFILE_AAC_LC shl 6) or
            (samplingIndex shl 2) or
            ((channels shr 2) and 0x01)).toByte()

        // ── Byte 3: channelCfg low 2 bits | original(1) | home(1) |
        //            copyrightId(1) | copyrightStart(1) | frameLength high 2 bits ─────
        out[3] = (((channels and 0x03) shl 6) or
            ((frameLength shr 11) and 0x03)).toByte()

        // ── Byte 4: frameLength middle 8 bits ─────────────────────────────────────
        out[4] = ((frameLength shr 3) and 0xFF).toByte()

        // ── Byte 5: frameLength low 3 bits | buffer fullness high 5 bits ──────────
        // 0x7FF ("fullness not indicated") is the standard value for a live stream: the
        // bitrate is variable and no buffer model applies.
        out[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()

        // ── Byte 6: buffer fullness low 6 bits | raw data blocks = 0 ──────────────
        out[6] = 0xFC.toByte()

        System.arraycopy(payload, 0, out, HEADER_BYTES, payload.size)
        return out
    }

    /**
     * Read the frame length back out of a header.
     *
     * Exists so the framing can be verified by parsing it the way a decoder would, rather
     * than by comparing against a byte array someone transcribed once.
     */
    fun frameLengthOf(header: ByteArray): Int? {
        if (header.size < HEADER_BYTES) return null
        if (header[0].toInt() and 0xff != 0xFF) return null
        if (header[1].toInt() and 0xf0 != 0xf0) return null

        return ((header[3].toInt() and 0x03) shl 11) or
            ((header[4].toInt() and 0xff) shl 3) or
            ((header[5].toInt() and 0xe0) shr 5)
    }

    /** The sampling frequency index a header describes. */
    fun samplingIndexIn(header: ByteArray): Int? {
        if (header.size < HEADER_BYTES) return null
        return (header[2].toInt() and 0x3C) shr 2
    }

    /** The channel configuration a header describes. */
    fun channelsIn(header: ByteArray): Int? {
        if (header.size < HEADER_BYTES) return null
        return ((header[2].toInt() and 0x01) shl 2) or ((header[3].toInt() and 0xC0) shr 6)
    }

    /** The profile field a header carries, which is the object type minus one. */
    fun profileIn(header: ByteArray): Int? {
        if (header.size < HEADER_BYTES) return null
        return (header[2].toInt() and 0xC0) shr 6
    }

    /**
     * Strip the header, returning the raw AAC access unit.
     *
     * The decoder wants bare access units; ADTS is a transmission container and is not
     * part of the codec's input. Feeding a decoder the framed bytes produces either an
     * error or noise, depending on how forgiving it happens to be.
     *
     * Returns null when the frame does not describe itself consistently — a header whose
     * declared length disagrees with the buffer means the stream has lost sync, and
     * decoding the wrong bytes is worse than dropping one frame.
     */
    fun payloadOf(frame: ByteArray): ByteArray? {
        if (frame.size <= HEADER_BYTES) return null

        val declared = frameLengthOf(frame) ?: return null
        if (declared != frame.size) return null

        return frame.copyOfRange(HEADER_BYTES, frame.size)
    }

    /**
     * Build the AudioSpecificConfig a decoder needs as `csd-0`.
     *
     * Two bytes, laid out as:
     *
     *   audioObjectType        5 bits   (the ADTS profile + 1)
     *   samplingFrequencyIndex 4 bits
     *   channelConfiguration   4 bits
     *   GASpecificConfig       3 bits   (all zero: no frame-length flag, no core coder)
     *
     * Derived from the frame rather than passed in, so the decoder is configured from the
     * audio that is actually arriving. A mismatch between what the decoder was told and
     * what it is fed is the classic route to a stream that plays as noise.
     */
    fun audioSpecificConfig(frame: ByteArray): ByteArray? {
        val profile = profileIn(frame) ?: return null
        val samplingIndex = samplingIndexIn(frame) ?: return null
        val channels = channelsIn(frame) ?: return null
        if (channels == 0) return null

        // The object type is one more than the ADTS profile field.
        val audioObjectType = profile + 1
        if (audioObjectType > 31) return null

        return byteArrayOf(
            ((audioObjectType shl 3) or (samplingIndex shr 1)).toByte(),
            (((samplingIndex and 0x01) shl 7) or (channels shl 3)).toByte(),
        )
    }

    /** The sampling rate a config's index refers to, for configuring the output track. */
    fun sampleRateFor(index: Int): Int? =
        SAMPLING_INDEX.entries.firstOrNull { it.value == index }?.key

    /**
     * Build the AudioSpecificConfig from the parameters directly.
     *
     * The same bytes [audioSpecificConfig] derives from a frame, for when the parameters
     * are already known — which they are on the receiving side, where the child reports
     * its rate and channel count before the first frame arrives. Deriving it from a
     * synthetic frame would work and would be a strange thing to read.
     */
    fun audioSpecificConfig(sampleRate: Int, channels: Int): ByteArray? {
        val samplingIndex = SAMPLING_INDEX[sampleRate] ?: return null
        if (channels < 1 || channels > MAX_INLINE_CHANNELS) return null

        // objectType for AAC-LC is 2, and the five-bit field carries it directly.
        val audioObjectType = 2

        return byteArrayOf(
            ((audioObjectType shl 3) or (samplingIndex shr 1)).toByte(),
            (((samplingIndex and 0x01) shl 7) or (channels shl 3)).toByte(),
        )
    }
}
