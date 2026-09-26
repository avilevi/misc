package com.warden.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The binary audio frame header. Mirrors `lib/audioFrame.js` on the server, which parses
 * exactly this and forwards the payload untouched.
 *
 *   0    1    kind         0x01 = audio
 *   1    1    direction    0x01 uplink (child→server), 0x02 downlink
 *   2    1    codec        0x01 OPUS, 0x02 AAC_ADTS, 0x03 PCM_S16LE
 *   3    1    flags        bit0 MARK_START, bit1 MARK_END, bit2 DISCONTINUITY
 *   4    4    session_id   uint32, server-assigned
 *   8    4    seq          uint32, monotonic per session per direction
 *   12   8    capture_ms   uint64 epoch ms
 *   20   …    payload      one codec frame
 *
 * The server never decodes the payload — that is what keeps it free of any audio codec —
 * so this header is the only thing the two ends have to agree on exactly. Kept as a pure
 * object, and tested, because a mismatch here fails as silence rather than as an error.
 */
object AudioFrame {

    const val HEADER_BYTES = 20

    const val KIND_AUDIO = 0x01

    const val DIRECTION_UPLINK = 0x01
    const val DIRECTION_DOWNLINK = 0x02

    object Codec {
        const val OPUS = 0x01
        const val AAC_ADTS = 0x02
        const val PCM_S16LE = 0x03

        fun nameOf(id: Int): String = when (id) {
            OPUS -> "opus"
            AAC_ADTS -> "aac_adts"
            PCM_S16LE -> "pcm_s16le"
            else -> "unknown"
        }

        fun idOf(name: String): Int = when (name.lowercase()) {
            "opus" -> OPUS
            "aac_adts" -> AAC_ADTS
            "pcm_s16le" -> PCM_S16LE
            else -> throw IllegalArgumentException("unknown codec: $name")
        }
    }

    object Flags {
        const val MARK_START = 0x01
        const val MARK_END = 0x02
        const val DISCONTINUITY = 0x04
    }

    /**
     * Build a frame.
     *
     * Big-endian throughout, matching the server's Buffer reads.
     */
    fun pack(
        codec: Int,
        sessionId: Int,
        seq: Int,
        captureMs: Long,
        payload: ByteArray,
        direction: Int = DIRECTION_UPLINK,
        flags: Int = 0,
    ): ByteArray {
        val out = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.put(KIND_AUDIO.toByte())
        out.put(direction.toByte())
        out.put(codec.toByte())
        out.put(flags.toByte())
        out.putInt(sessionId)
        out.putInt(seq)
        out.putLong(captureMs)
        out.put(payload)
        return out.array()
    }

    /** A parsed frame, or null if the buffer is not one. */
    data class Parsed(
        val direction: Int,
        val codec: Int,
        val flags: Int,
        val sessionId: Int,
        val seq: Int,
        val captureMs: Long,
        val payload: ByteArray,
    ) {
        // ByteArray in a data class means the generated equals/hashCode compare
        // references. Spelled out so an identity comparison cannot quietly pass a test.
        override fun equals(other: Any?): Boolean {
            if (other !is Parsed) return false
            return direction == other.direction && codec == other.codec && flags == other.flags &&
                sessionId == other.sessionId && seq == other.seq && captureMs == other.captureMs &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = payload.contentHashCode() * 31 + sessionId
    }

    /**
     * Parse a frame received from the server.
     *
     * Returns null rather than throwing — this runs on a phone that is playing audio, and
     * a malformed frame should drop one sound, not the session.
     */
    fun parse(buf: ByteArray): Parsed? {
        if (buf.size < HEADER_BYTES) return null
        if (buf[0].toInt() and 0xff != KIND_AUDIO) return null

        val inBuf = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
        inBuf.position(1)
        val direction = inBuf.get().toInt() and 0xff
        val codec = inBuf.get().toInt() and 0xff
        val flags = inBuf.get().toInt() and 0xff
        val sessionId = inBuf.int
        val seq = inBuf.int
        val captureMs = inBuf.long
        val payload = ByteArray(buf.size - HEADER_BYTES)
        inBuf.get(payload)

        return Parsed(direction, codec, flags, sessionId, seq, captureMs, payload)
    }

    /**
     * Whether [seq] continues from [previousSeq].
     *
     * The transport is TCP, so a gap cannot come from the network — it means the sender
     * dropped a frame because it could not keep up. Worth knowing rather than smoothing
     * over, since it is the difference between "the room was quiet" and "we lost audio".
     */
    fun continuesFrom(previousSeq: Int?, seq: Int): Boolean {
        if (previousSeq == null) return true
        return seq == (previousSeq + 1)
    }
}
