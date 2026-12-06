'use strict';

const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');

const { startServer } = require('../helpers/server');
const { resetDatabase, disconnect, prisma } = require('../helpers/db');
const { Api } = require('../helpers/api');
const { TestSocket } = require('../helpers/ws');
const { resetAllLimiters } = require('../../src/middleware/rateLimit');
const { CLOSE } = require('../../src/websocket/protocol');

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
});

test('the handshake', async (t) => {
  await t.test('a child device gets its settings and role back', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);

    const ack = await child.hello(family.childToken, 'child', {
      app_version: '1.0.0',
      sdk_int: 34,
      model: 'Pixel 7a',
      battery_pct: 80,
      mic_ready: true,
    });

    assert.equal(ack.device_id, family.childDeviceId);
    assert.equal(ack.role, 'child');
    assert.equal(ack.account_id, family.accountId);
    assert.ok(ack.server_time > 0);
    assert.equal(ack.heartbeat_interval_s, 25, 'the client needs to know the cadence');
    assert.ok(ack.settings, 'settings are server-authoritative so they can be retuned');
    assert.equal(ack.settings.location_interval_sec, 30);

    child.close();
  });

  await t.test('the reported capability is persisted', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child', {
      mic_ready: true,
      mic_state: 'in_call',
      call_capture: true,
      battery_pct: 66,
    });

    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.equal(device.micReady, true);
    assert.equal(device.micState, 'in_call');
    assert.equal(device.callCapture, true);
    assert.equal(device.batteryPct, 66);
    assert.ok(device.lastSeenAt);

    child.close();
  });

  await t.test('a parent reuses the device row its login created', async () => {
    // Both halves send the same install_id, so the handshake must attach to the row
    // REST registration already made.
    //
    // This was a real bug: the Android client sent no install_id in `hello`, so the
    // server fell back to a model-derived id, failed to match, and minted a second
    // device row for the same phone. It showed up on the admin page as a parent whose
    // S23 appeared twice — and the only reason it was visible at all is that the page
    // lists devices per family.
    const installId = 'stable-install-abc123';
    const parent = await api.registerParent({ email: 'dup@test.local', installId });

    const socket = await TestSocket.open(server.wsUrl);
    const ack = await socket.hello(parent.access_token, 'parent', { install_id: installId });

    assert.equal(
      ack.device_id,
      parent.device_id,
      'the handshake reused the login device row instead of creating a new one'
    );

    const devices = await prisma.device.findMany({
      where: { accountId: parent.account.account_id, role: 'parent' },
    });
    assert.equal(devices.length, 1, `expected one parent device, found ${devices.length}`);

    socket.close();
  });

  await t.test('a parent gets the family snapshot', async () => {
    const family = await api.family();
    const parent = await TestSocket.open(server.wsUrl);

    const ack = await parent.hello(family.token, 'parent', { install_id: 'parent-install-1' });

    assert.equal(ack.role, 'parent');
    assert.ok(Array.isArray(ack.peers));
    assert.ok(
      ack.peers.some((p) => p.device_id === family.childDeviceId),
      'the child is visible in the snapshot'
    );
    assert.equal(ack.settings, null, 'settings are a child-device concern');

    parent.close();
  });

  await t.test('a child reporting a null battery still connects', async () => {
    // The Android client writes JSON nulls for readings it could not take. If those
    // failed validation the phone could not connect at all because it could not read
    // its own battery level — the worst possible failure mode.
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);

    const ack = await child.hello(family.childToken, 'child', {
      battery_pct: null,
      is_charging: null,
      screen_on: null,
      fgs_types: null,
    });

    assert.equal(ack.device_id, family.childDeviceId);
    child.close();
  });
});

test('authentication failures', async (t) => {
  await t.test('a bad device token closes with 4401', async () => {
    const socket = await TestSocket.open(server.wsUrl);
    socket.send('hello', { token: 'x'.repeat(40), role: 'child' });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
    assert.match(closed.reason, /invalid device token/i);
  });

  await t.test('a parent access token claiming the child role is rejected', async () => {
    // Role is chosen by the client, so the server must not trust it. A parent JWT has
    // no device token hash to match, so it cannot become a child device.
    const family = await api.family();
    const socket = await TestSocket.open(server.wsUrl);
    socket.send('hello', { token: family.token, role: 'child' });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
  });

  await t.test('a garbage parent token is rejected', async () => {
    const socket = await TestSocket.open(server.wsUrl);
    socket.send('hello', { token: 'not-a-jwt', role: 'parent' });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
  });

  await t.test('an EXPIRED parent token is rejected with 4401', async () => {
    // The single most likely rejection in normal use. A parent's access token lasts 30
    // minutes, so every reconnect after a night away presents an expired one.
    //
    // This pins the server half of a contract the Android client depends on: 4401 means
    // "refresh and try again", and getting a different code would send the app down the
    // wrong branch — which is exactly how it ended up retrying a dead credential
    // forever instead of refreshing.
    const jwt = require('jsonwebtoken');
    const config = require('../../src/config');

    const expired = jwt.sign(
      { sub: '1', typ: 'access', email: 'parent@test.local' },
      config.jwtSecret,
      { expiresIn: '-1h' }
    );

    const socket = await TestSocket.open(server.wsUrl);
    socket.send('hello', { token: expired, role: 'parent' });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
    assert.match(closed.reason, /expired|invalid/i);
  });

  await t.test('a token signed for the wrong purpose is rejected', async () => {
    // `typ` is checked, so a token minted for something else cannot be replayed as an
    // access token.
    const jwt = require('jsonwebtoken');
    const config = require('../../src/config');

    const wrongType = jwt.sign({ sub: '1', typ: 'refresh' }, config.jwtSecret, {
      expiresIn: '1h',
    });

    const socket = await TestSocket.open(server.wsUrl);
    socket.send('hello', { token: wrongType, role: 'parent' });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
  });

  await t.test('a revoked device cannot connect', async () => {
    const family = await api.family();
    const code = await api.createCode(family.token);
    await api.pairChild(code.code);
    await api.delete(`/devices/${family.childDeviceId}`, { token: family.token });

    const socket = await TestSocket.open(server.wsUrl);
    socket.send('hello', { token: family.childToken, role: 'child' });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
  });

  await t.test('a socket that never says hello is closed with 4408', async () => {
    const socket = await TestSocket.open(server.wsUrl);
    const closed = await socket.waitForClose(8000);
    assert.equal(closed.code, CLOSE.NO_HELLO);
  });

  await t.test('a first message that is not hello is refused', async () => {
    const socket = await TestSocket.open(server.wsUrl);
    socket.send('location', { captured_at: Date.now(), lat: 32, lon: 34 });

    const closed = await socket.waitForClose();
    assert.equal(closed.code, CLOSE.AUTH_FAILED);
  });
});

test('presence', async (t) => {
  await t.test('a parent is told when a child comes online', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'presence-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    const event = await parent.next('peer_status');
    assert.equal(event.d.event, 'online');
    assert.equal(event.d.device_id, family.childDeviceId);

    parent.close();
    child.close();
  });

  await t.test('and when it goes offline', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'presence-parent-2' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');
    await parent.next('peer_status'); // the online event

    child.close();

    const offline = await parent.next('peer_status');
    assert.equal(offline.d.event, 'offline');
    assert.equal(offline.d.device_id, family.childDeviceId);

    parent.close();
  });

  await t.test('a state change is pushed to the parent', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'state-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');
    await parent.next('peer_status');

    child.send('state', { battery_pct: 15, is_charging: false });

    const update = await parent.next('peer_status');
    assert.equal(update.d.event, 'state');
    assert.equal(update.d.device.battery_pct, 15);

    parent.close();
    child.close();
  });

  await t.test('a microphone state change is pushed and persisted', async () => {
    // The parent's Listen button depends on this arriving live: a call that starts
    // while the screen is open must not leave the button claiming the mic is free.
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'mic-state-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child', {
      mic_ready: true,
      mic_state: 'free',
      call_capture: false,
    });
    await parent.next('peer_status');

    child.send('state', { mic_state: 'in_call', call_capture: true });

    const update = await parent.next('peer_status');
    assert.equal(update.d.event, 'state');
    assert.equal(update.d.device.mic_state, 'in_call');
    assert.equal(update.d.device.call_capture, true);

    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.equal(device.micState, 'in_call');
    assert.equal(device.callCapture, true);

    parent.close();
    child.close();
  });
});

test('location over the socket', async (t) => {
  await t.test('a single fix is stored and pushed to the parent', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'loc-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');
    await parent.next('peer_status');

    const capturedAt = Date.now() - 1000;
    child.send('location', { captured_at: capturedAt, lat: 32.0853, lon: 34.7818, accuracy_m: 8 });

    const pushed = await parent.next('peer_status');
    assert.equal(pushed.d.device.last_lat, 32.0853);

    const count = await prisma.location.count({ where: { deviceId: family.childDeviceId } });
    assert.equal(count, 1);

    parent.close();
    child.close();
  });

  await t.test('a batch is stored and the parent is told once', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'batch-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');
    await parent.next('peer_status');

    const now = Date.now();
    child.send('location_batch', {
      points: [
        { captured_at: now - 60_000, lat: 32.0, lon: 34.0 },
        { captured_at: now - 30_000, lat: 32.1, lon: 34.1 },
        { captured_at: now - 1_000, lat: 32.2, lon: 34.2 },
      ],
    });

    const pushed = await parent.next('peer_status');
    assert.equal(pushed.d.device.last_lat, 32.2, 'the newest point becomes the current position');
    assert.equal(await prisma.location.count({ where: { deviceId: family.childDeviceId } }), 3);

    parent.close();
    child.close();
  });
});

test('commands over the socket', async (t) => {
  await t.test('a parent command reaches the child and the outcome comes back', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'cmd-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');
    await parent.next('peer_status');

    parent.send('command', {
      device_id: family.childDeviceId,
      type: 'ringer.set_mode',
      args: { mode: 'silent' },
    });

    const dispatched = await parent.next('command_result');
    assert.equal(dispatched.d.status, 'sent');

    const delivered = await child.next('command');
    assert.equal(delivered.d.type, 'ringer.set_mode');
    assert.equal(delivered.d.args.mode, 'silent');

    child.send('command_ack', {
      command_id: delivered.d.command_id,
      status: 'ok',
      result: { applied: true },
    });

    const outcome = await parent.next('command_result');
    assert.equal(outcome.d.command_id, delivered.d.command_id);
    assert.equal(outcome.d.status, 'acked');

    parent.close();
    child.close();
  });

  await t.test('a parent cannot command another family\'s child', async () => {
    const mine = await api.family();
    const theirs = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(mine.token, 'parent', { install_id: 'cross-parent' });

    parent.send('command', {
      device_id: theirs.childDeviceId,
      type: 'ringer.set_mode',
      args: { mode: 'silent' },
    });

    const error = await parent.next('error');
    assert.equal(error.d.code, 'not_found');

    parent.close();
  });
});

test('connection handling', async (t) => {
  await t.test('a second connection supersedes the first', async () => {
    // The phone reconnected, perhaps because the old socket is a zombie. Keeping the
    // newest is the behaviour that makes that self-heal.
    const family = await api.family();

    const first = await TestSocket.open(server.wsUrl);
    await first.hello(family.childToken, 'child');

    const second = await TestSocket.open(server.wsUrl);
    await second.hello(family.childToken, 'child');

    const closed = await first.waitForClose();
    assert.equal(closed.code, CLOSE.SUPERSEDED);

    // And the surviving connection still works.
    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.ok(device.lastSeenAt);

    second.close();
  });

  await t.test('an unknown message type gets an error but keeps the socket', async () => {
    // Forward compatibility: a newer client talking to an older server degrades
    // instead of dying.
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    child.send('something.from.the.future', { hello: true });

    const error = await child.next('error');
    assert.equal(error.d.code, 'unsupported_type');
    assert.equal(error.d.fatal, false);
    assert.equal(child.closed, false, 'the socket survives');

    // And it is still usable.
    child.send('state', { battery_pct: 50 });
    await new Promise((r) => setTimeout(r, 150));
    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.equal(device.batteryPct, 50);

    child.close();
  });

  await t.test('a misdirected message type is refused', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    // A child sending `command` would be a privilege escalation if it were accepted.
    child.send('command', { device_id: family.parentDeviceId, type: 'ringer.set_mode' });

    const error = await child.next('error');
    assert.equal(error.d.code, 'unsupported_type');
    assert.equal(child.closed, false);

    child.close();
  });

  await t.test('an app-level ping is answered with a pong', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    const sent = Date.now();
    const reply = await child.request('ping', { ts: sent }, 'pong');

    assert.equal(reply.d.ts, sent, 'the client\'s own timestamp comes back so it can measure RTT');

    child.close();
  });

  await t.test('closing one device leaves the other connected', async () => {
    const family = await api.family();

    const parent = await TestSocket.open(server.wsUrl);
    await parent.hello(family.token, 'parent', { install_id: 'independent-parent' });

    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');
    await parent.next('peer_status');

    child.close();
    await parent.next('peer_status'); // the offline notice

    assert.equal(parent.closed, false, 'the parent socket is unaffected');

    parent.close();
  });
});
