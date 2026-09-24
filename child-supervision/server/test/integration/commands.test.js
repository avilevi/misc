'use strict';

const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');

const { startServer } = require('../helpers/server');
const { resetDatabase, disconnect, prisma } = require('../helpers/db');
const { Api } = require('../helpers/api');
const { TestSocket } = require('../helpers/ws');
const { resetAllLimiters } = require('../../src/middleware/rateLimit');
const commands = require('../../src/services/commands');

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

const RINGER_SET_MODE = 'ringer.set_mode';

test('dispatching to an offline device', async (t) => {
  await t.test('is accepted and left pending rather than failing', async () => {
    // The parent should not have to know or care whether the phone is reachable. The
    // command is queued and rides out on the child's next connect.
    const family = await api.family();

    const { status, body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    assert.equal(status, 202);
    assert.equal(body.status, 'pending');
    assert.ok(body.command_id);
  });

  await t.test('is delivered in the handshake when the device connects', async () => {
    const family = await api.family();

    const { body: queued } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'vibrate' } },
      { token: family.token }
    );

    const child = await TestSocket.open(server.wsUrl);
    const ack = await child.hello(family.childToken, 'child');

    assert.ok(Array.isArray(ack.pending_commands));
    assert.equal(ack.pending_commands.length, 1);

    const delivered = ack.pending_commands[0];
    assert.equal(delivered.command_id, queued.command_id);
    assert.equal(delivered.type, RINGER_SET_MODE);
    assert.equal(delivered.args.mode, 'vibrate');

    // Claiming them on delivery means they are not handed out twice.
    const row = await prisma.command.findUnique({ where: { id: queued.command_id } });
    assert.equal(row.status, 'sent');

    child.close();
  });

  await t.test('an expired command is not delivered at all', async () => {
    // Otherwise a phone that was offline for an hour would suddenly go silent.
    const family = await api.family();

    await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    await prisma.command.updateMany({ data: { expiresAt: new Date(Date.now() - 1000) } });

    const child = await TestSocket.open(server.wsUrl);
    const ack = await child.hello(family.childToken, 'child');

    assert.equal(ack.pending_commands.length, 0);
    child.close();
  });
});

test('dispatching to a connected device', async (t) => {
  await t.test('is marked sent and arrives over the socket', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'normal' } },
      { token: family.token }
    );

    assert.equal(body.status, 'sent');

    const pushed = await child.next('command');
    assert.equal(pushed.d.command_id, body.command_id);
    assert.equal(pushed.d.type, RINGER_SET_MODE);

    child.close();
  });

  await t.test('the child\'s ack is recorded', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    await child.next('command');
    child.send('command_ack', {
      command_id: body.command_id,
      status: 'ok',
      result: { applied: true },
    });

    // Wait for the server to have processed it.
    await new Promise((r) => setTimeout(r, 200));

    const row = await prisma.command.findUnique({ where: { id: body.command_id } });
    assert.equal(row.status, 'acked');
    assert.ok(row.ackedAt);
    assert.deepEqual(row.result, { applied: true });

    child.close();
  });

  await t.test('a failure ack is recorded with the reason', async () => {
    const family = await api.family();
    const child = await TestSocket.open(server.wsUrl);
    await child.hello(family.childToken, 'child');

    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    await child.next('command');
    child.send('command_ack', {
      command_id: body.command_id,
      status: 'error',
      error: 'notification policy access not granted',
    });

    await new Promise((r) => setTimeout(r, 200));

    const row = await prisma.command.findUnique({ where: { id: body.command_id } });
    assert.equal(row.status, 'failed');
    assert.match(row.error, /notification policy/);

    child.close();
  });
});

test('the microphone gate', async (t) => {
  await t.test('audio.start on a device without the microphone is flagged, not silently queued', async () => {
    // After a reboot the child loses the microphone type and cannot get it back without
    // a tap. A parent asking to listen needs to be told that, not left with silence.
    const family = await api.family();

    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: 'audio.start', args: {} },
      { token: family.token }
    );

    assert.equal(body.status, 'pending');
    assert.equal(body.mic_blocked, true);
  });

  await t.test('is not flagged once the device reports mic_ready', async () => {
    const family = await api.family();

    // Simulate the child having armed its service.
    await prisma.device.update({
      where: { id: family.childDeviceId },
      data: { micReady: true },
    });

    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: 'audio.start', args: {} },
      { token: family.token }
    );

    assert.equal(body.mic_blocked, false);
  });

  await t.test('commands that do not need the microphone are never blocked', async () => {
    const family = await api.family();
    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    assert.equal(body.mic_blocked, false, 'the ringer does not need a microphone');
  });
});

test('expiry', async (t) => {
  await t.test('marks stale commands expired', async () => {
    const family = await api.family();
    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    await prisma.command.update({
      where: { id: body.command_id },
      data: { expiresAt: new Date(Date.now() - 1000) },
    });

    const reaped = await commands.reapExpired();
    assert.ok(reaped >= 1);

    const row = await prisma.command.findUnique({ where: { id: body.command_id } });
    assert.equal(row.status, 'expired');
  });

  await t.test('leaves still-valid commands alone', async () => {
    const family = await api.family();
    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    await commands.reapExpired();

    const row = await prisma.command.findUnique({ where: { id: body.command_id } });
    assert.notEqual(row.status, 'expired');
  });

  await t.test('a late ack cannot resurrect an expired command', async () => {
    // The parent would otherwise see a ringer change land minutes after they gave up
    // on it, which is worse than seeing it fail.
    const family = await api.family();
    const { body } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    await prisma.command.update({
      where: { id: body.command_id },
      data: { status: 'expired' },
    });

    await commands.ack(body.command_id, 'ok', { applied: true }, null);

    const row = await prisma.command.findUnique({ where: { id: body.command_id } });
    assert.equal(row.status, 'expired', 'it stays expired');
  });
});

test('validation and isolation', async (t) => {
  await t.test('rejects a command type that is not in the whitelist', async () => {
    const family = await api.family();
    const { status } = await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: 'device.reboot' },
      { token: family.token }
    );
    assert.equal(status, 400);
  });

  await t.test('refuses to command another family\'s device', async () => {
    const mine = await api.family();
    const theirs = await api.family();

    const { status } = await api.post(
      '/commands',
      { device_id: theirs.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: mine.token }
    );
    assert.equal(status, 404);
  });

  await t.test('refuses to command a parent device', async () => {
    const family = await api.family();
    const { status, body } = await api.post(
      '/commands',
      { device_id: family.parentDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );
    assert.equal(status, 400);
    assert.match(body.error, /child devices only/i);
  });

  await t.test('requires authentication', async () => {
    const family = await api.family();
    const { status } = await api.post('/commands', {
      device_id: family.childDeviceId,
      type: RINGER_SET_MODE,
    });
    assert.equal(status, 401);
  });
});

test('history', async (t) => {
  await t.test('records every dispatch, newest first', async () => {
    const family = await api.family();

    for (const mode of ['silent', 'vibrate', 'normal']) {
      await api.post(
        '/commands',
        { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode } },
        { token: family.token }
      );
    }

    const { body } = await api.get(`/devices/${family.childDeviceId}/commands`, {
      token: family.token,
    });

    assert.equal(body.commands.length, 3);
    assert.equal(body.commands[0].args.mode, 'normal', 'newest first');
    assert.equal(body.commands[2].args.mode, 'silent');
  });

  await t.test('writes an audit entry for each one', async () => {
    // The audit log is the record of who did what to whose phone.
    const family = await api.family();
    await api.post(
      '/commands',
      { device_id: family.childDeviceId, type: RINGER_SET_MODE, args: { mode: 'silent' } },
      { token: family.token }
    );

    const { body } = await api.get('/devices/audit', { token: family.token });
    const entry = body.entries.find((e) => e.action === `command.${RINGER_SET_MODE}`);

    assert.ok(entry, 'the command appears in the audit log');
    assert.equal(entry.device_id, family.childDeviceId);
  });
});
