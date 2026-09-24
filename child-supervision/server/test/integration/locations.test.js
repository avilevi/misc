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

const point = (overrides = {}) => ({
  captured_at: Date.now(),
  lat: 32.0853,
  lon: 34.7818,
  accuracy_m: 10,
  ...overrides,
});

test('uploading over HTTP', async (t) => {
  await t.test('accepts a batch from a paired device', async () => {
    const family = await api.family();
    const { status, body } = await api.post(
      '/locations',
      { points: [point(), point({ captured_at: Date.now() - 1000 })] },
      { deviceToken: family.childToken }
    );

    assert.equal(status, 200);
    assert.equal(body.accepted, 2);
    assert.equal(body.received, 2);
  });

  await t.test('requires a device token', async () => {
    const { status } = await api.post('/locations', { points: [point()] });
    assert.equal(status, 401);
  });

  await t.test('rejects a token that is not a child device', async () => {
    const family = await api.family();
    // The parent's access token is not a device token and must not work here.
    const { status } = await api.post(
      '/locations',
      { points: [point()] },
      { headers: { 'X-Device-Token': family.token } }
    );
    assert.equal(status, 401);
  });

  await t.test('validates coordinates', async () => {
    const family = await api.family();
    for (const bad of [{ lat: 91 }, { lat: -91 }, { lon: 181 }, { lon: -181 }]) {
      const { status } = await api.post(
        '/locations',
        { points: [point(bad)] },
        { deviceToken: family.childToken }
      );
      assert.equal(status, 400, `${JSON.stringify(bad)} should be rejected`);
    }
  });

  await t.test('rejects an empty batch', async () => {
    const family = await api.family();
    const { status } = await api.post(
      '/locations',
      { points: [] },
      { deviceToken: family.childToken }
    );
    assert.equal(status, 400);
  });
});

test('deduplication', async (t) => {
  await t.test('a replayed batch inserts nothing the second time', async () => {
    // This is the property the whole outbox design rests on: the child's queue is
    // flushed again after every reconnect, so a batch WILL be sent more than once.
    // Without the unique constraint a flaky connection would multiply every point.
    const family = await api.family();
    const batch = { points: [point(), point({ captured_at: Date.now() - 5000 })] };

    const first = await api.post('/locations', batch, { deviceToken: family.childToken });
    assert.equal(first.body.accepted, 2);

    const second = await api.post('/locations', batch, { deviceToken: family.childToken });
    assert.equal(second.body.accepted, 0, 'nothing new was written');
    assert.equal(second.body.received, 2, 'but the request was still well-formed');

    const count = await prisma.location.count({ where: { deviceId: family.childDeviceId } });
    assert.equal(count, 2, 'exactly two rows exist');
  });

  await t.test('a partial replay only inserts the genuinely new points', async () => {
    const family = await api.family();
    const t0 = Date.now() - 10_000;

    await api.post(
      '/locations',
      { points: [point({ captured_at: t0 }), point({ captured_at: t0 + 1000 })] },
      { deviceToken: family.childToken }
    );

    // The overlap is the common case after a dropped connection.
    const replay = await api.post(
      '/locations',
      { points: [point({ captured_at: t0 + 1000 }), point({ captured_at: t0 + 2000 })] },
      { deviceToken: family.childToken }
    );

    assert.equal(replay.body.accepted, 1);
    assert.equal(await prisma.location.count({ where: { deviceId: family.childDeviceId } }), 3);
  });
});

test('the device denormalisation', async (t) => {
  await t.test('tracks the most recently captured fix, not the last received', async () => {
    // A queued point can arrive after a fresher one. The parent's list must show where
    // the phone actually is, not where it was when the queue was written.
    const family = await api.family();
    const now = Date.now();

    await api.post(
      '/locations',
      { points: [point({ captured_at: now, lat: 40, lon: 40 })] },
      { deviceToken: family.childToken }
    );

    // An older point arrives afterwards.
    await api.post(
      '/locations',
      { points: [point({ captured_at: now - 60_000, lat: 10, lon: 10 })] },
      { deviceToken: family.childToken }
    );

    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.equal(device.lastLat, 40, 'the newer fix wins');
    assert.equal(device.lastLon, 40);
  });

  await t.test('records the battery reported with the fix', async () => {
    const family = await api.family();
    await api.post(
      '/locations',
      { points: [point({ battery_pct: 42, is_charging: true })] },
      { deviceToken: family.childToken }
    );

    const device = await prisma.device.findUnique({ where: { id: family.childDeviceId } });
    assert.equal(device.batteryPct, 42);
    assert.equal(device.isCharging, true);

    const { body } = await api.get('/devices', { token: family.token });
    const child = body.devices.find((d) => d.role === 'child');
    assert.equal(child.battery_pct, 42);
  });
});

test('reading history', async (t) => {
  await t.test('returns points newest first', async () => {
    const family = await api.family();
    const base = Date.now() - 60_000;

    await api.post(
      '/locations',
      {
        points: [0, 1, 2].map((i) => point({ captured_at: base + i * 1000, lat: 32 + i })),
      },
      { deviceToken: family.childToken }
    );

    const { status, body } = await api.get(`/devices/${family.childDeviceId}/locations`, {
      token: family.token,
    });

    assert.equal(status, 200);
    assert.equal(body.points.length, 3);
    // The map draws a trail oldest-to-newest, so the API contract is documented as
    // newest-first and the client reverses it.
    assert.ok(body.points[0].captured_at > body.points[1].captured_at);
  });

  await t.test('honours a since filter', async () => {
    const family = await api.family();
    const base = Date.now() - 3600_000;

    await api.post(
      '/locations',
      { points: [point({ captured_at: base }), point({ captured_at: base + 1800_000 })] },
      { deviceToken: family.childToken }
    );

    const { body } = await api.get(
      `/devices/${family.childDeviceId}/locations?since=${base + 900_000}`,
      { token: family.token }
    );

    assert.equal(body.points.length, 1);
  });

  await t.test('caps the number of points returned', async () => {
    const family = await api.family();
    const base = Date.now() - 60_000;
    const points = Array.from({ length: 50 }, (_, i) => point({ captured_at: base + i * 100 }));

    await api.post('/locations', { points }, { deviceToken: family.childToken });

    const { body } = await api.get(
      `/devices/${family.childDeviceId}/locations?limit=10`,
      { token: family.token }
    );
    assert.equal(body.points.length, 10);
  });

  await t.test('a family cannot read another family\'s history', async () => {
    const mine = await api.family();
    const theirs = await api.family();

    await api.post('/locations', { points: [point()] }, { deviceToken: theirs.childToken });

    const { status } = await api.get(`/devices/${theirs.childDeviceId}/locations`, {
      token: mine.token,
    });
    assert.equal(status, 404);
  });
});
