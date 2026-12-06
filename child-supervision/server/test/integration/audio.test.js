'use strict';

const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');

const { startServer } = require('../helpers/server');
const { resetDatabase, resetHub, disconnect, prisma } = require('../helpers/db');
const { Api } = require('../helpers/api');
const { TestSocket } = require('../helpers/ws');
const { resetAllLimiters } = require('../../src/middleware/rateLimit');
const frame = require('../../src/lib/audioFrame');
const { hub } = require('../../src/websocket/hub');

let server;
let api;

before(async () => {
  server = await startServer();
  api = new Api(server.url);
});

after(async () => {
  await server.close();
  await disconnect();
});

beforeEach(async () => {
  await resetDatabase();
  resetAllLimiters();
  // The hub is a module singleton shared by every test in this file. Audio sessions in
  // particular outlive a socket close by a tick, so without this a session from a
  // previous test is still in the map when the next one counts them.
  resetHub();
});

/** A family with the child connected and reporting that it can listen. */
async function listeningFamily({ micReady = true } = {}) {
  const family = await api.family();

  // The parent needs a socket too — a session is subscribed to the connection that
  // asked for it.
  const parent = await TestSocket.open(server.wsUrl);
  await parent.hello(family.token, 'parent', { install_id: family.installId });

  const child = await TestSocket.open(server.wsUrl);
  await child.hello(family.childToken, 'child', { mic_ready: micReady, fgs_types: 0x40000088 });

  return { ...family, parent, child };
}

/** Ask to listen and await the server's answer. */
async function requestListen(parent, childDeviceId) {
  parent.send('command', {
    device_id: childDeviceId,
    type: 'audio.start',
    args: {},
  });

  // Either an audio_ready (a session exists) or an error explaining why not.
  const message = await Promise.race([
    parent.next('audio_ready'),
    parent.next('error'),
  ]);
  return message;
}

function audioFrame({ sessionId, seq = 1, payload = Buffer.from([1, 2, 3, 4]) }) {
  const header = Buffer.alloc(frame.HEADER_BYTES);
  header.writeUInt8(frame.KIND_AUDIO, 0);
  header.writeUInt8(frame.DIRECTION_UPLINK, 1);
  header.writeUInt8(frame.CODEC.AAC_ADTS, 2);
  header.writeUInt8(0, 3);
  header.writeUInt32BE(sessionId, 4);
  header.writeUInt32BE(seq, 8);
  header.writeBigUInt64BE(BigInt(Date.now()), 12);
  return Buffer.concat([header, payload]);
}

// ── Refusals ─────────────────────────────────────────────────────────────────

test('starting a session', async (t) => {
  await t.test('is refused when the phone cannot hold the microphone', async () => {
    // The state after a reboot. Starting anyway would produce a session that never
    // yields audio, and a parent staring at a spinner — so it is refused with the
    // reason, and the phone is nudged to raise the prompt that fixes it.
    const family = await listeningFamily({ micReady: false });

    const answer = await requestListen(family.parent, family.childDeviceId);

    assert.equal(answer.t, 'error');
    assert.match(answer.d.message, /one tap/i);

    const nudge = await family.child.next('rearm_request');
    assert.ok(nudge, 'the child should be told to raise its restore prompt');

    family.parent.close();
    family.child.close();
  });

  await t.test('is refused when the phone is offline', async () => {
    const family = await api.family();
    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: `offline-${Date.now()}` });

    const answer = await requestListen(parent, family.childDeviceId);

    assert.equal(answer.t, 'error');
    assert.match(answer.d.message, /not connected/i);

    parent.close();
  });

  await t.test('is refused when the family has turned it off for that device', async () => {
    const family = await listeningFamily();
    await prisma.deviceSetting.update({
      where: { deviceId: family.childDeviceId },
      data: { audioAllowed: false },
    });

    const answer = await requestListen(family.parent, family.childDeviceId);

    assert.equal(answer.t, 'error');
    assert.match(answer.d.message, /turned off/i);

    family.parent.close();
    family.child.close();
  });

  await t.test('is refused for a device in another family', async () => {
    const mine = await listeningFamily();
    const theirs = await api.family();

    mine.parent.send('command', {
      device_id: theirs.childDeviceId,
      type: 'audio.start',
      args: {},
    });

    const answer = await mine.parent.next('error');
    assert.match(answer.d.message, /no such device/i);

    mine.parent.close();
    mine.child.close();
  });
});

// ── The happy path ───────────────────────────────────────────────────────────

test('once started', async (t) => {
  await t.test('the child is asked to capture, and told which codecs are acceptable', async () => {
    const family = await listeningFamily();
    const answer = await requestListen(family.parent, family.childDeviceId);

    assert.equal(answer.t, 'audio_ready');
    const sessionId = answer.d.session_id;
    assert.ok(sessionId > 0, 'a session id is allocated');

    const request = await family.child.next('audio_request');
    assert.equal(request.d.session_id, sessionId);
    assert.equal(request.d.sample_rate, 16000);
    assert.equal(request.d.channels, 1);
    assert.deepEqual(request.d.codec_preference, ['aac_adts', 'opus', 'pcm_s16le']);

    family.parent.close();
    family.child.close();
  });

  await t.test('a row records who started it, for the audit trail', async () => {
    const family = await listeningFamily();
    const answer = await requestListen(family.parent, family.childDeviceId);

    const row = await prisma.audioSession.findUnique({
      where: { shortId: answer.d.session_id },
    });

    assert.equal(row.childDeviceId, family.childDeviceId);
    assert.equal(row.startedBy, family.parentDeviceId);
    assert.equal(row.endedAt, null);
    assert.equal(row.codec, 'pending', 'until the child reports what it settled on');

    family.parent.close();
    family.child.close();
  });

  await t.test('the codec the child chose is recorded and relayed', async () => {
    const family = await listeningFamily();
    const answer = await requestListen(family.parent, family.childDeviceId);
    const sessionId = answer.d.session_id;

    await family.child.next('audio_request');
    family.child.send('audio_ready', {
      session_id: sessionId,
      codec: 'aac_adts',
      sample_rate: 16000,
      channels: 1,
    });

    const ready = await family.parent.next('audio_ready');
    assert.equal(ready.d.codec, 'aac_adts');
    assert.equal(ready.d.session_id, sessionId);

    const row = await prisma.audioSession.findUnique({ where: { shortId: sessionId } });
    assert.equal(row.codec, 'aac_adts');

    family.parent.close();
    family.child.close();
  });
});

test('one capture, many listeners', async (t) => {
  await t.test('a second parent joins rather than starting a second capture', async () => {
    // Two AudioRecord instances on one microphone would give each parent a different
    // half of the room while both believed they were hearing all of it.
    const family = await listeningFamily();

    const first = await requestListen(family.parent, family.childDeviceId);
    assert.equal(first.d.joining, false);
    const sessionId = first.d.session_id;
    await family.child.next('audio_request');

    // A second parent connection in the same family.
    const second = await TestSocket.open(server.wsUrl);
    await second.hello(family.token, 'parent', { install_id: `second-${Date.now()}` });

    const joined = await requestListen(second, family.childDeviceId);

    assert.equal(joined.t, 'audio_ready');
    assert.equal(joined.d.session_id, sessionId, 'the same session');
    assert.equal(joined.d.joining, true);

    // And only one request ever reached the child.
    await new Promise((r) => setTimeout(r, 150));
    assert.equal(hub.audioSessions.size, 1);

    family.parent.close();
    second.close();
    family.child.close();
  });

  await t.test('both listeners receive the same frames', async () => {
    const family = await listeningFamily();
    const first = await requestListen(family.parent, family.childDeviceId);
    await family.child.next('audio_request');

    const second = await TestSocket.open(server.wsUrl);
    await second.hello(family.token, 'parent', { install_id: `second-${Date.now()}` });
    await requestListen(second, family.childDeviceId);

    family.child.sendBinary(audioFrame({ sessionId: first.d.session_id, seq: 1 }));

    const forFirst = await family.parent.nextBinary();
    const forSecond = await second.nextBinary();

    assert.ok(forFirst.length > frame.HEADER_BYTES);
    assert.deepEqual(forFirst, forSecond, 'both listeners hear the same thing');

    family.parent.close();
    second.close();
    family.child.close();
  });
});

// ── The relay itself ─────────────────────────────────────────────────────────

test('the relay', async (t) => {
  await t.test('forwards the payload untouched and flips the direction byte', async () => {
    // Byte-for-byte forwarding is what keeps the server codec-free, and the direction
    // flip is how a listener can tell an uplink frame from its own echo.
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    const payload = Buffer.from([0xaa, 0xbb, 0xcc, 0xdd, 0xee]);
    family.child.sendBinary(audioFrame({ sessionId, seq: 1, payload }));

    const received = await family.parent.nextBinary();
    const parsed = frame.parse(received);

    assert.equal(parsed.ok, true);
    assert.equal(parsed.header.direction, frame.DIRECTION_DOWNLINK);
    assert.equal(parsed.header.sessionId, sessionId);
    assert.deepEqual(parsed.payload, payload, 'the audio bytes are identical');

    family.parent.close();
    family.child.close();
  });

  await t.test('drops a malformed frame without ending the session', async () => {
    // A phone on a bad connection can produce a torn frame. One lost frame is much
    // better than a lost session.
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    family.child.sendBinary(Buffer.from([1, 2, 3])); // far too short
    family.child.sendBinary(audioFrame({ sessionId, seq: 1, payload: Buffer.from([9, 9]) }));

    const received = await family.parent.nextBinary();
    assert.deepEqual(frame.parse(received).payload, Buffer.from([9, 9]));

    family.parent.close();
    family.child.close();
  });

  await t.test('ignores a frame for a session that is not live', async () => {
    const family = await listeningFamily();
    await requestListen(family.parent, family.childDeviceId);
    await family.child.next('audio_request');

    family.child.sendBinary(audioFrame({ sessionId: 999_999, seq: 1 }));
    await new Promise((r) => setTimeout(r, 200));

    assert.equal(family.parent.bufferedBinaryCount(), 0);

    family.parent.close();
    family.child.close();
  });

  await t.test('ignores binary from a parent', async () => {
    const family = await listeningFamily();
    await requestListen(family.parent, family.childDeviceId);
    await family.child.next('audio_request');

    family.parent.sendBinary(audioFrame({ sessionId: 1, seq: 1 }));
    await new Promise((r) => setTimeout(r, 200));

    // A parent sending binary is confused or probing; neither is worth a reply, and
    // either way it must not reach the child.
    assert.equal(family.child.bufferedBinaryCount(), 0);

    family.parent.close();
    family.child.close();
  });
});

// ── Ending ───────────────────────────────────────────────────────────────────

test('ending a session', async (t) => {
  await t.test('a parent stop reaches the child and records the session', async () => {
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    family.child.sendBinary(audioFrame({ sessionId, seq: 1, payload: Buffer.from([1, 2, 3]) }));
    await family.parent.nextBinary();

    family.parent.send('command', {
      device_id: family.childDeviceId,
      type: 'audio.stop',
      args: { session_id: sessionId },
    });

    const stop = await family.child.next('audio_stop');
    assert.equal(stop.d.session_id, sessionId);
    assert.equal(stop.d.reason, 'parent_stop');

    await new Promise((r) => setTimeout(r, 200));
    const row = await prisma.audioSession.findUnique({ where: { shortId: sessionId } });
    assert.ok(row.endedAt, 'the end is recorded');
    assert.equal(row.endReason, 'parent_stop');
    assert.ok(Number(row.bytesUplink) > 0, 'and how much was relayed');

    family.parent.close();
    family.child.close();
  });

  await t.test('a child refusal carries a microphone reason to the parent', async () => {
    // The child is authoritative about the microphone: it can find a call (or
    // another app) holding it after the server has already created the session.
    // The reason must reach the parent and be stored, because "the session ended"
    // with no reason is exactly the silent failure this fixes.
    for (const reason of ['in_call', 'mic_busy', 'call_blocked']) {
      const family = await listeningFamily();
      const started = await requestListen(family.parent, family.childDeviceId);
      const sessionId = started.d.session_id;
      await family.child.next('audio_request');

      family.child.send('audio_stop', { session_id: sessionId, reason });

      const stop = await family.parent.next('audio_stop');
      assert.equal(stop.d.session_id, sessionId);
      assert.equal(stop.d.reason, reason);

      await new Promise((r) => setTimeout(r, 150));
      const row = await prisma.audioSession.findUnique({ where: { shortId: sessionId } });
      assert.ok(row.endedAt, `${reason}: the end is recorded`);
      assert.equal(row.endReason, reason);

      family.parent.close();
      family.child.close();
    }
  });

  await t.test('the child going away ends it for everyone', async () => {
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    family.child.close();

    const stop = await family.parent.next('audio_stop');
    assert.equal(stop.d.session_id, sessionId);
    assert.equal(stop.d.reason, 'disconnect');

    await new Promise((r) => setTimeout(r, 200));
    const row = await prisma.audioSession.findUnique({ where: { shortId: sessionId } });
    assert.equal(row.endReason, 'disconnect');

    family.parent.close();
  });

  await t.test('one listener leaving does not end it for the other', async () => {
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    const second = await TestSocket.open(server.wsUrl);
    await second.hello(family.token, 'parent', { install_id: `second-${Date.now()}` });
    await requestListen(second, family.childDeviceId);

    await second.close();
    await new Promise((r) => setTimeout(r, 200));

    assert.ok(hub.audioSessions.has(sessionId), 'the session survives one listener leaving');

    family.child.sendBinary(audioFrame({ sessionId, seq: 1 }));
    const received = await family.parent.nextBinary();
    assert.ok(received.length > 0, 'and the remaining listener still hears audio');

    family.parent.close();
    family.child.close();
  });
});

// ── Caps and bookkeeping ─────────────────────────────────────────────────────

test('session limits', async (t) => {
  await t.test('a session past its cap is closed', async () => {
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    // Reach into the session rather than waiting five minutes.
    hub.audioSessions.get(sessionId).deadline = Date.now() - 1;
    hub.expireAudioSessions();

    const stop = await family.child.next('audio_stop');
    assert.equal(stop.d.reason, 'timeout');

    await new Promise((r) => setTimeout(r, 200));
    const row = await prisma.audioSession.findUnique({ where: { shortId: sessionId } });
    assert.equal(row.endReason, 'timeout');

    family.parent.close();
    family.child.close();
  });

  await t.test('the cap comes from the device settings', async () => {
    const family = await listeningFamily();
    await prisma.deviceSetting.update({
      where: { deviceId: family.childDeviceId },
      data: { audioMaxSessionSec: 45 },
    });

    const started = await requestListen(family.parent, family.childDeviceId);
    const session = hub.audioSessions.get(started.d.session_id);

    const remainingMs = session.deadline - Date.now();
    assert.ok(
      remainingMs > 40_000 && remainingMs <= 45_000,
      `expected roughly 45s, got ${Math.round(remainingMs / 1000)}s`
    );

    family.parent.close();
    family.child.close();
  });

  await t.test('no audio is ever retained, only the frame count', async () => {
    // The single most important property of the design, asserted rather than assumed.
    const family = await listeningFamily();
    const started = await requestListen(family.parent, family.childDeviceId);
    const sessionId = started.d.session_id;
    await family.child.next('audio_request');

    const payload = Buffer.from('this should not be stored anywhere', 'utf8');
    family.child.sendBinary(audioFrame({ sessionId, seq: 1, payload }));
    await family.parent.nextBinary();

    family.parent.send('command', {
      device_id: family.childDeviceId,
      type: 'audio.stop',
      args: { session_id: sessionId },
    });
    await family.child.next('audio_stop');
    await new Promise((r) => setTimeout(r, 200));

    const row = await prisma.audioSession.findUnique({ where: { shortId: sessionId } });
    const asText = JSON.stringify(row, (k, v) => (typeof v === 'bigint' ? Number(v) : v));

    assert.ok(!asText.includes('should not be stored'), 'the audio must not appear in the row');
    assert.equal(row.framesUplink, 1n);
    assert.equal(row.bytesUplink, BigInt(payload.length));

    family.parent.close();
    family.child.close();
  });
});

test('the audit trail', async (t) => {
  await t.test('records who listened to which device', async () => {
    // "Who listened to my child" is the question this table exists to answer.
    const family = await listeningFamily();
    await requestListen(family.parent, family.childDeviceId);
    await family.child.next('audio_request');

    const { body } = await api.get('/devices/audit', { token: family.token });
    const entry = body.entries.find((e) => e.action === 'audio.start');

    assert.ok(entry, 'starting a listen session is in the audit log');
    assert.equal(entry.device_id, family.childDeviceId);
    assert.match(entry.actor, /^parent:/);

    family.parent.close();
    family.child.close();
  });
});
