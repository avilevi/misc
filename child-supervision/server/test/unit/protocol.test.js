'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');

const { parseInbound, out, deviceView, C2S, COMMANDS, CLOSE } = require('../../src/websocket/protocol');

/** Build a wire frame. */
function frame(type, data, extra = {}) {
  return JSON.stringify({ v: 1, t: type, id: 'test-id', ts: Date.now(), d: data, ...extra });
}

const validPoint = {
  captured_at: Date.now() - 1000,
  lat: 32.0853,
  lon: 34.7818,
  accuracy_m: 10,
};

test('envelope handling', async (t) => {
  await t.test('rejects a frame that is not JSON', () => {
    const result = parseInbound('not json at all', 'child');
    assert.equal(result.ok, false);
    assert.equal(result.code, 'bad_json');
    assert.equal(result.fatal, false, 'malformed input must not kill the socket');
  });

  await t.test('rejects a frame with no type', () => {
    const result = parseInbound(JSON.stringify({ d: {} }), 'child');
    assert.equal(result.ok, false);
    assert.equal(result.code, 'bad_envelope');
  });

  await t.test('accepts a well-formed frame', () => {
    const result = parseInbound(frame(C2S.LOCATION, validPoint), 'child');
    assert.equal(result.ok, true);
    assert.equal(result.payload.lat, validPoint.lat);
  });
});

test('unknown and misdirected types', async (t) => {
  await t.test('an unknown type is survivable, not fatal', () => {
    // Forward compatibility: a newer client must not be able to break an older server
    // by sending something it has not heard of.
    const result = parseInbound(frame('something.new', {}), 'child');
    assert.equal(result.ok, false);
    assert.equal(result.code, 'unsupported_type');
    assert.equal(result.fatal, false);
    assert.equal(result.replyTo, 'test-id', 'the error should correlate to the sender');
  });

  await t.test("a type belonging to the other role is rejected", () => {
    // This is a real boundary: a child device sending `command` would otherwise be
    // able to issue commands.
    const asChild = parseInbound(frame(C2S.COMMAND, { device_id: 'x' }), 'child');
    assert.equal(asChild.ok, false);

    const asParent = parseInbound(frame(C2S.LOCATION, validPoint), 'parent');
    assert.equal(asParent.ok, false);
    assert.equal(asParent.code, 'unsupported_type');
  });
});

test('hello validation', async (t) => {
  await t.test('a child hello requires a token and the right role', () => {
    assert.equal(parseInbound(frame(C2S.HELLO, { token: 'x'.repeat(20), role: 'child' }), 'child').ok, true);

    const short = parseInbound(frame(C2S.HELLO, { token: 'short', role: 'child' }), 'child');
    assert.equal(short.ok, false, 'a token under 16 chars is a mistake, not a credential');

    const wrongRole = parseInbound(frame(C2S.HELLO, { token: 'x'.repeat(20), role: 'parent' }), 'child');
    assert.equal(wrongRole.ok, false);
  });

  await t.test('a child hello may report the live microphone state', () => {
    const ok = parseInbound(
      frame(C2S.HELLO, {
        token: 'x'.repeat(20),
        role: 'child',
        mic_state: 'in_call',
        call_capture: true,
      }),
      'child'
    );
    assert.equal(ok.ok, true);

    const invented = parseInbound(
      frame(C2S.HELLO, { token: 'x'.repeat(20), role: 'child', mic_state: 'ringing' }),
      'child'
    );
    assert.equal(invented.ok, false, 'only the three documented states are meaningful');
  });
});

test('location validation', async (t) => {
  await t.test('accepts a plausible fix', () => {
    assert.equal(parseInbound(frame(C2S.LOCATION, validPoint), 'child').ok, true);
  });

  await t.test('rejects coordinates outside the possible range', () => {
    assert.equal(parseInbound(frame(C2S.LOCATION, { ...validPoint, lat: 91 }), 'child').ok, false);
    assert.equal(parseInbound(frame(C2S.LOCATION, { ...validPoint, lat: -91 }), 'child').ok, false);
    assert.equal(parseInbound(frame(C2S.LOCATION, { ...validPoint, lon: 181 }), 'child').ok, false);
    assert.equal(parseInbound(frame(C2S.LOCATION, { ...validPoint, lon: -181 }), 'child').ok, false);
  });

  await t.test('rejects a clock that cannot be right', () => {
    // A phone with a badly wrong clock would otherwise corrupt the ordering of the
    // whole trail, which is what the parent reads.
    const tooOld = { ...validPoint, captured_at: Date.now() - 30 * 24 * 3600 * 1000 };
    assert.equal(parseInbound(frame(C2S.LOCATION, tooOld), 'child').ok, false);

    const tooNew = { ...validPoint, captured_at: Date.now() + 60 * 60 * 1000 };
    assert.equal(parseInbound(frame(C2S.LOCATION, tooNew), 'child').ok, false);
  });

  await t.test('caps a batch so one frame cannot force an unbounded write', () => {
    const points = Array.from({ length: 501 }, () => validPoint);
    const result = parseInbound(frame(C2S.LOCATION_BATCH, { points }), 'child');
    assert.equal(result.ok, false);

    const ok = Array.from({ length: 500 }, () => validPoint);
    assert.equal(parseInbound(frame(C2S.LOCATION_BATCH, { points: ok }), 'child').ok, true);
  });

  await t.test('rejects an empty batch', () => {
    assert.equal(parseInbound(frame(C2S.LOCATION_BATCH, { points: [] }), 'child').ok, false);
  });

  await t.test('rejects an absurd accuracy value', () => {
    assert.equal(
      parseInbound(frame(C2S.LOCATION, { ...validPoint, accuracy_m: -1 }), 'child').ok,
      false
    );
    assert.equal(
      parseInbound(frame(C2S.LOCATION, { ...validPoint, accuracy_m: 999_999 }), 'child').ok,
      false
    );
  });
});

test('state and ack validation', async (t) => {
  await t.test('an empty state update is rejected', () => {
    // It would be a message that says nothing and costs a round trip.
    assert.equal(parseInbound(frame(C2S.STATE, {}), 'child').ok, false);
    assert.equal(parseInbound(frame(C2S.STATE, { battery_pct: 50 }), 'child').ok, true);
  });

  await t.test('a state update may carry the live microphone state', () => {
    assert.equal(
      parseInbound(frame(C2S.STATE, { mic_state: 'in_call', call_capture: true }), 'child').ok,
      true
    );
    assert.equal(
      parseInbound(frame(C2S.STATE, { mic_state: 'free' }), 'child').ok,
      true
    );
    assert.equal(
      parseInbound(frame(C2S.STATE, { mic_state: 'talking' }), 'child').ok,
      false
    );
    assert.equal(
      parseInbound(frame(C2S.STATE, { call_capture: 'yes' }), 'child').ok,
      false
    );
  });

  await t.test('audio_stop accepts the call reasons and the parent-stop echo', () => {
    // parent_stop is what the child sends when the server ends a session; it
    // used to fall outside the enum and be rejected as a bad payload.
    for (const reason of [
      'child_stop',
      'error',
      'permission_lost',
      'timeout',
      'in_call',
      'mic_busy',
      'call_blocked',
      'mic_muted',
      'parent_stop',
    ]) {
      assert.equal(
        parseInbound(frame(C2S.AUDIO_STOP, { session_id: 1, reason }), 'child').ok,
        true,
        `reason ${reason} should be accepted`
      );
    }

    assert.equal(
      parseInbound(frame(C2S.AUDIO_STOP, { session_id: 1, reason: 'bored' }), 'child').ok,
      false
    );
  });

  await t.test('command_ack requires a status from the allowed set', () => {
    const base = { command_id: 'abc' };
    assert.equal(parseInbound(frame(C2S.COMMAND_ACK, { ...base, status: 'ok' }), 'child').ok, true);
    assert.equal(
      parseInbound(frame(C2S.COMMAND_ACK, { ...base, status: 'error', error: 'nope' }), 'child').ok,
      true
    );
    assert.equal(parseInbound(frame(C2S.COMMAND_ACK, { ...base, status: 'maybe' }), 'child').ok, false);
    assert.equal(parseInbound(frame(C2S.COMMAND_ACK, { status: 'ok' }), 'child').ok, false);
  });
});

// A well-formed v4 UUID. Zod enforces the RFC 4122 version and variant bits, which
// Prisma's `@default(uuid())` always satisfies — but a hand-written all-zeros UUID does
// not, and using one here would make these tests fail for the wrong reason.
const VALID_DEVICE_UUID = '11111111-1111-4111-8111-111111111111';

test('command type whitelist', async (t) => {
  await t.test('accepts known commands and rejects invented ones', () => {
    const ok = parseInbound(
      frame(C2S.COMMAND, {
        device_id: VALID_DEVICE_UUID,
        type: 'ringer.set_mode',
        args: { mode: 'silent' },
      }),
      'parent'
    );
    assert.equal(ok.ok, true, ok.message);

    const invented = parseInbound(
      frame(C2S.COMMAND, {
        device_id: VALID_DEVICE_UUID,
        type: 'device.reboot',
      }),
      'parent'
    );
    assert.equal(invented.ok, false, 'a command type not in the whitelist must not parse');
    assert.match(invented.message, /type/, 'and it should be the type that is rejected');
  });

  await t.test('rejects a device_id that is not a UUID', () => {
    const result = parseInbound(
      frame(C2S.COMMAND, { device_id: 'not-a-uuid', type: 'ringer.set_mode' }),
      'parent'
    );
    assert.equal(result.ok, false);
    assert.match(result.message, /device_id/);
  });

  await t.test('the whitelist covers every documented command', () => {
    // Guards against a command being added to the docs and the client but not to the
    // schema, which would make it silently unusable.
    for (const type of Object.values(COMMANDS)) {
      const result = parseInbound(
        frame(C2S.COMMAND, { device_id: VALID_DEVICE_UUID, type }),
        'parent'
      );
      assert.equal(result.ok, true, `${type} should be an accepted command type`);
    }
  });
});

test('outbound builders', async (t) => {
  await t.test('every frame carries a consistent envelope', () => {
    const message = out.error('code', 'message');
    assert.equal(message.v, 1);
    assert.equal(message.t, 'error');
    assert.ok(message.id, 'outbound frames need their own id for correlation');
    assert.ok(message.ts > 0);
    assert.equal(message.d.code, 'code');
  });

  await t.test('reply_to is carried through when supplied', () => {
    assert.equal(out.pong({ ts: 1 }, 'originating-id').reply_to, 'originating-id');
    assert.equal(out.pong({ ts: 1 }).reply_to, null);
  });

  await t.test('close codes stay in the private-use range', () => {
    for (const [name, code] of Object.entries(CLOSE)) {
      if (name === 'SERVER_ERROR') continue; // 1011 is a legitimate standard code
      assert.ok(code >= 4000 && code <= 4999, `${name}=${code} must be in the 4xxx range`);
    }
  });
});

test('deviceView', async (t) => {
  await t.test('converts dates to epoch millis and defaults the nullable fields', () => {
    const view = deviceView(
      {
        id: 'device-1',
        role: 'child',
        label: 'Phone',
        micReady: true,
        micState: 'in_call',
        callCapture: true,
        batteryPct: null,
        isCharging: null,
        lastSeenAt: new Date(1_700_000_000_000),
        lastLat: 32.1,
        lastLon: 34.8,
        lastLocAt: new Date(1_700_000_001_000),
      },
      true
    );

    assert.equal(view.device_id, 'device-1');
    assert.equal(view.online, true);
    assert.equal(view.mic_ready, true);
    assert.equal(view.mic_state, 'in_call');
    assert.equal(view.call_capture, true);
    assert.equal(view.battery_pct, null);
    assert.equal(view.last_seen_at, 1_700_000_000_000);
    assert.equal(view.last_loc_at, 1_700_000_001_000);
  });

  await t.test('reports an unset last-seen as null rather than the epoch', () => {
    const view = deviceView(
      { id: 'd', role: 'child', label: 'x', micReady: false, lastSeenAt: null, lastLocAt: null },
      false
    );
    assert.equal(view.last_seen_at, null);
    assert.equal(view.last_loc_at, null);
    assert.equal(view.online, false);
    assert.equal(view.mic_state, null, 'an older child reports no state');
    assert.equal(view.call_capture, false);
  });
});
