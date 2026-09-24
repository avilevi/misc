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
  // Rate limiters are per-process and this file shares one, so a test that
  // deliberately exhausts a bucket would otherwise 429 every test after it.
  resetAllLimiters();
});

test('issuing a code', async (t) => {
  await t.test('returns a well-formed code with an expiry', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { status, body } = await api.post(
      '/pairing/codes',
      { label_hint: "Daniel's phone" },
      { token: parent.access_token }
    );

    assert.equal(status, 201);
    assert.match(body.code, /^[0-9A-Z]{4}-[0-9A-Z]{4}$/);
    assert.ok(body.expires_at > Date.now(), 'expiry must be in the future');
    assert.ok(
      body.expires_at <= Date.now() + 16 * 60 * 1000,
      'and within the 15-minute TTL'
    );
  });

  await t.test('requires authentication', async () => {
    const { status } = await api.post('/pairing/codes', {});
    assert.equal(status, 401);
  });
});

test('redeeming a code', async (t) => {
  await t.test('creates a child device and returns its token exactly once', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token, 'Child phone');

    const { status, body } = await api.post('/pairing/redeem', {
      code,
      device: { label: 'Child phone', model: 'Pixel 7a', sdk_int: 34 },
    });

    assert.equal(status, 201);
    assert.ok(body.device_id);
    assert.ok(body.device_token && body.device_token.length >= 40);
    assert.equal(body.account_id, parent.account.account_id, 'the child joins the parent family');
    assert.equal(body.label, 'Child phone');
  });

  await t.test('the raw token is never stored — only its hash', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token);
    const { body } = await api.post('/pairing/redeem', { code });

    const device = await prisma.device.findUnique({ where: { id: body.device_id } });

    // Reading the database must yield nothing replayable as a credential.
    assert.ok(device.tokenHash, 'a hash is stored');
    assert.notEqual(device.tokenHash, body.device_token);
    assert.equal(device.tokenHash.length, 64, 'sha256 hex');
    assert.ok(!device.tokenHash.includes(body.device_token));
  });

  await t.test('is single-use', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token);

    assert.equal((await api.post('/pairing/redeem', { code })).status, 201);

    const second = await api.post('/pairing/redeem', { code });
    assert.equal(second.status, 409);
    assert.match(second.body.error, /already been used/i);
  });

  await t.test('accepts the code typed in any reasonable way', async () => {
    // The parent reads this off their own screen and types it into a different phone,
    // so case, spacing and the dash all have to be forgiving. Each variant needs its
    // own code, because redeeming burns the one it used.
    const parent = await api.registerParent({ email: 'p@test.local' });

    const variants = [
      (c) => c.toLowerCase(),
      (c) => c.replace('-', ''),
      (c) => c.replace('-', ' '),
      (c) => `  ${c}  `,
    ];

    for (const shape of variants) {
      const { code } = await api.createCode(parent.access_token);
      const typed = shape(code);

      const { status, body } = await api.post('/pairing/redeem', { code: typed });
      assert.equal(status, 201, `"${typed}" should have redeemed, got ${status} ${body?.error}`);
    }
  });

  await t.test('rejects a code that is far too short to be one', async () => {
    // Caught by the request schema before it reaches the database.
    assert.equal((await api.post('/pairing/redeem', { code: 'ABC' })).status, 400);
  });

  await t.test('rejects a code that is the wrong shape', async () => {
    // Long enough to pass the schema, but not a possible code — so this exercises the
    // service's own normalisation rather than the request validator.
    const { status, body } = await api.post('/pairing/redeem', { code: '!!!!!!!!' });
    assert.equal(status, 400);
    assert.match(body.error, /format/i);
  });

  await t.test('rejects a code that does not exist', async () => {
    const { status } = await api.post('/pairing/redeem', { code: 'ZZZZ-ZZZZ' });
    assert.equal(status, 404);
  });

  await t.test('rejects an expired code', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token);

    // Move the expiry into the past rather than waiting 15 minutes.
    await prisma.pairingCode.update({
      where: { code },
      data: { expiresAt: new Date(Date.now() - 1000) },
    });

    const { status, body } = await api.post('/pairing/redeem', { code });
    assert.equal(status, 410);
    assert.match(body.error, /expired/i);
  });

  await t.test('throttles repeated guesses', async () => {
    // This is the control that actually protects the endpoint. A per-code attempt
    // counter cannot: a wrong guess names a code that does not exist, so there is no
    // row to charge it to. (See the schema comment on PairingCode.)
    const responses = [];
    for (let i = 0; i < 21; i++) {
      responses.push((await api.post('/pairing/redeem', { code: 'ZZZZ-ZZZZ' })).status);
    }

    assert.equal(responses[0], 404, 'early guesses are answered normally');
    assert.equal(responses[20], 429, 'the request past the limit is refused');
    assert.ok(
      responses.filter((s) => s === 429).length >= 1,
      'and the throttle engages rather than the endpoint answering forever'
    );
  });

  await t.test('a throttled caller is told when to come back', async () => {
    for (let i = 0; i < 21; i++) {
      await api.post('/pairing/redeem', { code: 'ZZZZ-ZZZZ' });
    }

    const response = await fetch(`${server.url}/api/v1/pairing/redeem`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code: 'ZZZZ-ZZZZ' }),
    });

    assert.equal(response.status, 429);
    assert.ok(response.headers.get('retry-after'), 'a Retry-After header is set');
  });

  await t.test('an in-progress pairing is not disturbed by the throttle', async () => {
    // Guards against the limiter being so tight it breaks the legitimate flow: a parent
    // and child pairing normally uses two requests.
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token);
    const { status } = await api.post('/pairing/redeem', { code });

    assert.equal(status, 201);
  });
});

test('pairing status polling', async (t) => {
  await t.test('reports pending, then redeemed', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token, 'Child phone');

    const pending = await api.get(`/pairing/codes/${code}`, { token: parent.access_token });
    assert.equal(pending.status, 200);
    assert.equal(pending.body.status, 'pending');

    await api.post('/pairing/redeem', { code, device: { label: 'Child phone' } });

    const redeemed = await api.get(`/pairing/codes/${code}`, { token: parent.access_token });
    assert.equal(redeemed.body.status, 'redeemed');
    assert.equal(redeemed.body.device.label, 'Child phone');
  });

  await t.test('will not reveal another family\'s code', async () => {
    const mine = await api.registerParent({ email: 'mine@test.local' });
    const theirs = await api.registerParent({ email: 'theirs@test.local' });
    const { code } = await api.createCode(theirs.access_token);

    const { body } = await api.get(`/pairing/codes/${code}`, { token: mine.access_token });
    assert.equal(body.status, 'invalid', 'not "pending" — that would confirm the code exists');
  });
});

test('the paired device is registered correctly', async (t) => {
  await t.test('with role child, no user account, and default settings', async () => {
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token);
    const { body } = await api.post('/pairing/redeem', { code, device: { model: 'Pixel 7a' } });

    const device = await prisma.device.findUnique({
      where: { id: body.device_id },
      include: { settings: true },
    });

    assert.equal(device.role, 'child');
    assert.equal(device.accountId, parent.account.account_id);
    assert.equal(device.revokedAt, null);
    assert.ok(device.settings, 'a settings row is created so reporting rate is tunable remotely');
    assert.equal(device.settings.locationIntervalSec, 30);
  });

  await t.test('the child has no way to log in', async () => {
    // A child device is a device, not an account. There is deliberately no credential a
    // child could type into another handset.
    const parent = await api.registerParent({ email: 'p@test.local' });
    const { code } = await api.createCode(parent.access_token);
    await api.post('/pairing/redeem', { code });

    const accounts = await prisma.account.findMany();
    assert.equal(accounts.length, 1, 'only the parent has an account');
  });
});
