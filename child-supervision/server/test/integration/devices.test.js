'use strict';

const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');

const { startServer } = require('../helpers/server');
const { resetDatabase, disconnect, prisma } = require('../helpers/db');
const { Api } = require('../helpers/api');
const { resetAllLimiters } = require('../../src/middleware/rateLimit');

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

test('listing devices', async (t) => {
  await t.test('shows the parent phone and every paired child', async () => {
    const family = await api.family();
    const { status, body } = await api.get('/devices', { token: family.token });

    assert.equal(status, 200);
    assert.equal(body.devices.length, 2);

    const child = body.devices.find((d) => d.role === 'child');
    const parent = body.devices.find((d) => d.role === 'parent');

    assert.ok(child, 'the child device is listed');
    assert.ok(parent, 'and so is the parent phone that registered');
    assert.equal(child.device_id, family.childDeviceId);
  });

  await t.test('reports a child that has never connected as offline with no fix', async () => {
    const family = await api.family();
    const { body } = await api.get('/devices', { token: family.token });
    const child = body.devices.find((d) => d.role === 'child');

    assert.equal(child.online, false);
    assert.equal(child.last_lat, null);
    assert.equal(child.last_loc_at, null);
    assert.equal(child.mic_ready, false, 'a device that has never armed cannot hold the microphone');
  });

  await t.test('requires authentication', async () => {
    assert.equal((await api.get('/devices')).status, 401);
  });
});

test('reading one device', async (t) => {
  await t.test('returns the full detail for an owned device', async () => {
    const family = await api.family();
    const { status, body } = await api.get(`/devices/${family.childDeviceId}`, {
      token: family.token,
    });

    assert.equal(status, 200);
    assert.equal(body.device_id, family.childDeviceId);
    assert.equal(body.role, 'child');
    assert.equal(typeof body.mic_ready, 'boolean');
  });
});

test('renaming', async (t) => {
  await t.test('updates the label', async () => {
    const family = await api.family();
    const { status, body } = await api.patch(
      `/devices/${family.childDeviceId}`,
      { label: 'Daniel' },
      { token: family.token }
    );

    assert.equal(status, 200);
    assert.equal(body.label, 'Daniel');

    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.equal(device.label, 'Daniel');
  });

  await t.test('rejects an empty label', async () => {
    const family = await api.family();
    const { status } = await api.patch(
      `/devices/${family.childDeviceId}`,
      { label: '' },
      { token: family.token }
    );
    assert.equal(status, 400);
  });
});

test('revoking', async (t) => {
  await t.test('removes the device from the list and kills its token', async () => {
    // A revoked device must stop being able to report anything — that is the whole
    // point of revocation, and the token is the only thing it has.
    const family = await api.family();

    // A second child, so the "last child" guard does not block this.
    const code = await api.createCode(family.token);
    await api.pairChild(code.code);

    const { status } = await api.delete(`/devices/${family.childDeviceId}`, {
      token: family.token,
    });
    assert.equal(status, 204);

    const after = await api.get('/devices', { token: family.token });
    assert.ok(
      !after.body.devices.some((d) => d.device_id === family.childDeviceId),
      'the revoked device is gone from the list'
    );

    // Its token no longer uploads anything.
    const upload = await api.post(
      '/locations',
      { points: [{ captured_at: Date.now(), lat: 32, lon: 34 }] },
      { deviceToken: family.childToken }
    );
    assert.equal(upload.status, 401, 'a revoked token is rejected');
  });

  await t.test('clears the token hash rather than leaving it usable', async () => {
    const family = await api.family();
    const code = await api.createCode(family.token);
    await api.pairChild(code.code);

    await api.delete(`/devices/${family.childDeviceId}`, { token: family.token });

    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.ok(device.revokedAt, 'the row survives so its history does');
    assert.equal(device.tokenHash, null, 'but the credential is gone');
  });

  await t.test('allows removing the only child device', async () => {
    // This used to be refused, which blocked the most ordinary reason to remove a phone
    // at all: the child got a new one. Preventing a mis-tap is the client's job, with a
    // confirmation that names the device — in front of a person, not in front of a
    // correct request.
    const family = await api.family();
    const { status } = await api.delete(`/devices/${family.childDeviceId}`, {
      token: family.token,
    });

    assert.equal(status, 204);

    const after = await api.get('/devices', { token: family.token });
    assert.equal(
      after.body.devices.filter((d) => d.role === 'child').length,
      0,
      'the family is left with no child device, as asked',
    );
  });

  await t.test('allows an unpaired parent phone to be removed', async () => {
    // A parent who reinstalled the app leaves a stale device row behind; clearing it
    // should not be blocked by the child guard.
    const family = await api.family();
    const devices = await api.get('/devices', { token: family.token });
    const parent = devices.body.devices.find((d) => d.role === 'parent');

    const { status } = await api.delete(`/devices/${parent.device_id}`, { token: family.token });
    assert.equal(status, 204);
  });
});

test('family isolation', async (t) => {
  await t.test('one family cannot read another family\'s device', async () => {
    const mine = await api.family();
    const theirs = await api.family();

    const read = await api.get(`/devices/${theirs.childDeviceId}`, { token: mine.token });
    assert.equal(read.status, 404, 'not 403 — the existence of the device is not confirmed');

    const rename = await api.patch(
      `/devices/${theirs.childDeviceId}`,
      { label: 'pwned' },
      { token: mine.token }
    );
    assert.equal(rename.status, 404);

    const revoke = await api.delete(`/devices/${theirs.childDeviceId}`, { token: mine.token });
    assert.equal(revoke.status, 404);

    // And the other family's device is untouched.
    const theirsAfter = await prisma.device.findUnique({ where: { id: theirs.childDeviceId } });
    assert.equal(theirsAfter.revokedAt, null);
  });

  await t.test('a family only ever sees its own devices', async () => {
    const mine = await api.family();
    await api.family();
    await api.family();

    const { body } = await api.get('/devices', { token: mine.token });
    const ids = body.devices.map((d) => d.device_id);

    assert.equal(body.devices.length, 2);
    assert.ok(ids.includes(mine.childDeviceId));
    assert.ok(ids.includes(mine.parentDeviceId));
  });
});
