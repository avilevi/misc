'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');

const frame = require('../../src/lib/audioFrame');

/** Build a well-formed frame, with overrides for the fields under test. */
function build({
  kind = frame.KIND_AUDIO,
  direction = frame.DIRECTION_UPLINK,
  codec = frame.CODEC.AAC_ADTS,
  flags = 0,
  sessionId = 42,
  seq = 1,
  captureMs = 1_700_000_000_000,
  payload = Buffer.from([1, 2, 3, 4]),
} = {}) {
  const header = Buffer.alloc(frame.HEADER_BYTES);
  header.writeUInt8(kind, 0);
  header.writeUInt8(direction, 1);
  header.writeUInt8(codec, 2);
  header.writeUInt8(flags, 3);
  header.writeUInt32BE(sessionId, 4);
  header.writeUInt32BE(seq, 8);
  header.writeBigUInt64BE(BigInt(captureMs), 12);
  return Buffer.concat([header, payload]);
}

test('a well-formed frame', async (t) => {
  await t.test('parses every field', () => {
    const result = frame.parse(build({ sessionId: 7, seq: 99, flags: frame.FLAG.MARK_START }));

    assert.equal(result.ok, true);
    assert.equal(result.header.sessionId, 7);
    assert.equal(result.header.seq, 99);
    assert.equal(result.header.codecName, 'aac_adts');
    assert.equal(result.header.captureMs, 1_700_000_000_000);
    assert.equal(result.header.flags & frame.FLAG.MARK_START, frame.FLAG.MARK_START);
  });

  await t.test('hands back the payload untouched', () => {
    // The server relays bytes rather than decoding them, and that property is what keeps
    // it free of any codec dependency. If parsing ever started rewriting the payload,
    // the browser-decode question would stop being deferrable.
    const payload = Buffer.from([0xde, 0xad, 0xbe, 0xef, 0x00, 0xff]);
    const result = frame.parse(build({ payload }));

    assert.deepEqual(result.payload, payload);
  });

  await t.test('reports the capture timestamp as a plain number', () => {
    // BigInt would leak into anything that compares it with Date.now().
    const result = frame.parse(build({ captureMs: 1_790_000_000_123 }));
    assert.equal(typeof result.header.captureMs, 'number');
    assert.equal(result.header.captureMs, 1_790_000_000_123);
  });

  await t.test('accepts a payload at the size limit', () => {
    const payload = Buffer.alloc(frame.MAX_PAYLOAD_BYTES, 7);
    assert.equal(frame.parse(build({ payload })).ok, true);
  });
});

test('malformed frames', async (t) => {
  await t.test('rejects anything shorter than the header', () => {
    for (const length of [0, 1, 19]) {
      const result = frame.parse(Buffer.alloc(length));
      assert.equal(result.ok, false);
      assert.match(result.reason, /shorter than the header/);
    }
  });

  await t.test('rejects a non-Buffer', () => {
    assert.equal(frame.parse(null).ok, false);
    assert.equal(frame.parse('not a buffer').ok, false);
    assert.equal(frame.parse(undefined).ok, false);
  });

  await t.test('rejects a header with no payload', () => {
    // A frame carrying nothing is a signal the client is confused, not an empty sound.
    const result = frame.parse(build({ payload: Buffer.alloc(0) }));
    assert.equal(result.ok, false);
    assert.match(result.reason, /no payload/);
  });

  await t.test('rejects a payload past the limit', () => {
    // One frame is milliseconds of audio. Anything far larger is a broken or hostile
    // client, and forwarding it would push the cost onto every listener.
    const huge = Buffer.alloc(frame.MAX_PAYLOAD_BYTES + 1, 0);
    const result = frame.parse(build({ payload: huge }));
    assert.equal(result.ok, false);
    assert.match(result.reason, /too large/);
  });

  await t.test('rejects an unknown kind, direction or codec', () => {
    assert.equal(frame.parse(build({ kind: 0x09 })).ok, false);
    assert.equal(frame.parse(build({ direction: 0x09 })).ok, false);
    assert.equal(frame.parse(build({ codec: 0x09 })).ok, false);
  });

  await t.test('accepts a downlink direction as well as uplink', () => {
    // The server flips this byte when forwarding, and a listener's copy is still a
    // valid frame.
    assert.equal(frame.parse(build({ direction: frame.DIRECTION_DOWNLINK })).ok, true);
  });
});

test('direction flipping', async (t) => {
  await t.test('changes only the direction byte', () => {
    const original = build({ direction: frame.DIRECTION_UPLINK });
    const forwarded = frame.withDirection(original, frame.DIRECTION_DOWNLINK);

    assert.equal(forwarded.readUInt8(1), frame.DIRECTION_DOWNLINK);
    assert.deepEqual(forwarded.subarray(0, 1), original.subarray(0, 1));
    assert.deepEqual(forwarded.subarray(2), original.subarray(2));
  });

  await t.test('leaves the original alone', () => {
    // A shared buffer mutated in place would corrupt the copy still being read.
    const original = build();
    frame.withDirection(original, frame.DIRECTION_DOWNLINK);
    assert.equal(original.readUInt8(1), frame.DIRECTION_UPLINK);
  });

  await t.test('is a no-op on something too short to be a frame', () => {
    const tiny = Buffer.from([1, 2]);
    assert.deepEqual(frame.withDirection(tiny, frame.DIRECTION_DOWNLINK), tiny);
  });
});

test('the shared format with the Android client', async (t) => {
  // Nothing type-checks this boundary — the phone writes bytes and this server reads
  // them, and a disagreement produces silence rather than an error anywhere. So the
  // exact vector the Kotlin `AudioFrameTest` asserts is checked here too.
  //
  // Produced by:
  //   AudioFrame.pack(codec = AAC_ADTS, sessionId = 0x01020304, seq = 5,
  //                   captureMs = 1_700_000_000_123, payload = [1, 2, 3, 4])
  // If either side's layout drifts, one of the two tests stops matching.
  const fromKotlin = Buffer.from([
    0x01, 0x01, 0x02, 0x00, // kind, direction(uplink), codec(aac_adts), flags
    0x01, 0x02, 0x03, 0x04, // session_id 0x01020304
    0x00, 0x00, 0x00, 0x05, // seq 5
    0x00, 0x00, 0x01, 0x8b, 0xcf, 0xe5, 0x68, 0x7b, // capture_ms
    0x01, 0x02, 0x03, 0x04, // payload
  ]);

  await t.test('the server reads exactly what the phone wrote', () => {
    const result = frame.parse(fromKotlin);

    assert.equal(result.ok, true, result.reason);
    assert.equal(result.header.direction, frame.DIRECTION_UPLINK);
    assert.equal(result.header.codecName, 'aac_adts');
    assert.equal(result.header.sessionId, 0x01020304);
    assert.equal(result.header.seq, 5);
    assert.equal(result.header.captureMs, 1_700_000_000_123);
    assert.deepEqual(result.payload, Buffer.from([1, 2, 3, 4]));
  });

  await t.test('and the vector is the full frame, header included', () => {
    // Guards against the vector being quietly shortened to just the payload, which
    // would make the assertions above pass for the wrong reason.
    assert.equal(fromKotlin.length, frame.HEADER_BYTES + 4);
  });

  await t.test('a session id above the signed 16-bit range survives', () => {
    // The Android side allocates across the whole positive int32 range. A sign slip
    // anywhere would file frames under a session that does not exist.
    for (const id of [1, 255, 256, 65535, 65536, 1_073_741_823]) {
      const buf = Buffer.from(fromKotlin);
      buf.writeUInt32BE(id, 4);
      assert.equal(frame.parse(buf).header.sessionId, id);
    }
  });
});

test('sequence continuity', async (t) => {
  await t.test('the first frame is always a continuation', () => {
    assert.equal(frame.continuesFrom(null, 5), true);
    assert.equal(frame.continuesFrom(undefined, 5), true);
  });

  await t.test('detects an increment', () => {
    assert.equal(frame.continuesFrom(5, 6), true);
    assert.equal(frame.continuesFrom(0, 1), true);
  });

  await t.test('detects a gap', () => {
    // The transport is TCP, so a gap cannot come from the network — it means the child
    // dropped a frame because it could not keep up. Worth surfacing rather than hiding.
    assert.equal(frame.continuesFrom(5, 7), false);
    assert.equal(frame.continuesFrom(5, 5), false);
    assert.equal(frame.continuesFrom(5, 4), false);
  });

  await t.test('wraps at the end of the uint32 range', () => {
    // A long session will reach this, and treating the wrap as a gap would report a
    // glitch once every ~4 billion frames.
    assert.equal(frame.continuesFrom(0xffffffff, 0), true);
  });
});
