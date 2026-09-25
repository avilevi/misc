'use strict';

/**
 * The binary audio frame header. Mirrors `AudioFrame.kt` on the Android side.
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
 * Fixed-width big-endian, so the server never has to parse the payload — it reads
 * twenty bytes, checks them, and forwards. That is what keeps this process free of any
 * audio codec, which in turn is what lets the browser-decode question be settled later
 * instead of now.
 */

const HEADER_BYTES = 20;

const KIND_AUDIO = 0x01;

const DIRECTION_UPLINK = 0x01;
const DIRECTION_DOWNLINK = 0x02;

const CODEC = {
  OPUS: 0x01,
  AAC_ADTS: 0x02,
  PCM_S16LE: 0x03,
};

const CODEC_NAMES = {
  [CODEC.OPUS]: 'opus',
  [CODEC.AAC_ADTS]: 'aac_adts',
  [CODEC.PCM_S16LE]: 'pcm_s16le',
};

const FLAG = {
  MARK_START: 0x01,
  MARK_END: 0x02,
  DISCONTINUITY: 0x04,
};

/** One codec frame is small; anything larger is a broken or hostile client. */
const MAX_PAYLOAD_BYTES = 16 * 1024;

/**
 * Parse and validate a header.
 *
 * Returns `{ ok: true, header, payload }` or `{ ok: false, reason }`. Never throws — a
 * malformed frame from a phone on a flaky connection must not be able to take the relay
 * down.
 */
function parse(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < HEADER_BYTES) {
    return { ok: false, reason: 'shorter than the header' };
  }

  const kind = buf.readUInt8(0);
  if (kind !== KIND_AUDIO) return { ok: false, reason: `unknown kind 0x${kind.toString(16)}` };

  const direction = buf.readUInt8(1);
  if (direction !== DIRECTION_UPLINK && direction !== DIRECTION_DOWNLINK) {
    return { ok: false, reason: `unknown direction 0x${direction.toString(16)}` };
  }

  const codec = buf.readUInt8(2);
  if (!CODEC_NAMES[codec]) return { ok: false, reason: `unknown codec 0x${codec.toString(16)}` };

  const payloadLength = buf.length - HEADER_BYTES;
  if (payloadLength === 0) return { ok: false, reason: 'no payload' };
  if (payloadLength > MAX_PAYLOAD_BYTES) {
    return { ok: false, reason: `payload of ${payloadLength} bytes is too large` };
  }

  return {
    ok: true,
    header: {
      kind,
      direction,
      codec,
      codecName: CODEC_NAMES[codec],
      flags: buf.readUInt8(3),
      sessionId: buf.readUInt32BE(4),
      seq: buf.readUInt32BE(8),
      captureMs: Number(buf.readBigUInt64BE(12)),
    },
    payload: buf.subarray(HEADER_BYTES),
  };
}

/**
 * Build a header. The server only ever does this to flip the direction byte when
 * forwarding an uplink frame to listeners — it relays the payload untouched rather than
 * re-encoding, so this is deliberately not a general-purpose packer.
 */
function withDirection(buf, direction) {
  if (buf.length < HEADER_BYTES) return buf;
  const copy = Buffer.from(buf);
  copy.writeUInt8(direction, 1);
  return copy;
}

/**
 * Whether a sequence number continues from the previous one.
 *
 * Gaps mean frames were lost — which matters because the transport is TCP, so a gap
 * cannot come from the network. It means the *client* dropped a frame, usually because
 * it could not keep up, and the listener should be told rather than left to hear a
 * glitch.
 */
function continuesFrom(previousSeq, seq) {
  if (previousSeq === null || previousSeq === undefined) return true;
  return seq === (previousSeq + 1) >>> 0;
}

module.exports = {
  HEADER_BYTES,
  KIND_AUDIO,
  DIRECTION_UPLINK,
  DIRECTION_DOWNLINK,
  CODEC,
  CODEC_NAMES,
  FLAG,
  MAX_PAYLOAD_BYTES,
  parse,
  withDirection,
  continuesFrom,
};
