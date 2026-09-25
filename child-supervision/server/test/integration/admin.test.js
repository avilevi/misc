'use strict';

const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');

const { startServer } = require('../helpers/server');
const { resetDatabase, disconnect } = require('../helpers/db');
const { Api } = require('../helpers/api');
const { resetAllLimiters } = require('../../src/middleware/rateLimit');

let server;
let api;

const USER = 'admin-test-user';
const PASSWORD = 'admin-test-password';

// The route reads process.env per request, so these can be toggled mid-test. Set
// explicitly rather than relying on whatever .env happens to hold, so this file is
// self-contained on a fresh clone.
const saved = { user: process.env.ADMIN_USER, password: process.env.ADMIN_PASSWORD };

before(async () => {
  process.env.ADMIN_USER = USER;
  process.env.ADMIN_PASSWORD = PASSWORD;
  server = await startServer();
  api = new Api(server.url);
});

after(async () => {
  await server.close();
  await disconnect();
  if (saved.user === undefined) delete process.env.ADMIN_USER;
  else process.env.ADMIN_USER = saved.user;
  if (saved.password === undefined) delete process.env.ADMIN_PASSWORD;
  else process.env.ADMIN_PASSWORD = saved.password;
});

beforeEach(async () => {
  await resetDatabase();
  resetAllLimiters();
});

function basic(user, password) {
  return 'Basic ' + Buffer.from(`${user}:${password}`).toString('base64');
}

async function getAdmin(path = '', { user = USER, password = PASSWORD, raw = false } = {}) {
  const response = await fetch(`${server.url}/admin${path}`, {
    headers: user === null ? {} : { Authorization: basic(user, password) },
  });
  return {
    status: response.status,
    headers: response.headers,
    body: raw ? await response.text() : await response.json().catch(() => null),
    text: () => response.text(),
  };
}

test('access control', async (t) => {
  await t.test('refuses without credentials', async () => {
    const { status, headers } = await getAdmin('', { user: null });
    assert.equal(status, 401);
    assert.match(
      headers.get('www-authenticate') ?? '',
      /Basic/,
      'the browser needs to be told to prompt'
    );
  });

  await t.test('refuses a wrong password', async () => {
    assert.equal((await getAdmin('', { password: 'nope' })).status, 401);
  });

  await t.test('refuses a wrong username', async () => {
    assert.equal((await getAdmin('', { user: 'someone-else' })).status, 401);
  });

  await t.test('refuses a malformed authorization header', async () => {
    const response = await fetch(`${server.url}/admin`, {
      headers: { Authorization: 'Basic not-base64-at-all!!' },
    });
    assert.equal(response.status, 401);
  });

  await t.test('the password is not accepted as the username', async () => {
    // Guards against a parsing slip where the two halves get compared against the
    // wrong expected value.
    assert.equal((await getAdmin('', { user: PASSWORD, password: PASSWORD })).status, 401);
  });

  await t.test('accepts the right credentials', async () => {
    const response = await fetch(`${server.url}/admin`, {
      headers: { Authorization: basic(USER, PASSWORD) },
    });
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type') ?? '', /text\/html/);
  });
});

test('fails closed when unconfigured', async (t) => {
  await t.test('is disabled entirely without ADMIN_USER and ADMIN_PASSWORD', async () => {
    // The most sensitive view in the system. A missing password must mean "nobody can
    // see this", never "everybody can".
    delete process.env.ADMIN_USER;
    delete process.env.ADMIN_PASSWORD;

    try {
      const { status } = await getAdmin();
      assert.equal(status, 503, 'disabled, not open');

      const health = await getAdmin('/health');
      assert.equal(health.body.enabled, false);

      // And the JSON endpoint is closed too, not just the page.
      assert.equal((await getAdmin('/api/stats')).status, 503);
    } finally {
      process.env.ADMIN_USER = USER;
      process.env.ADMIN_PASSWORD = PASSWORD;
    }
  });

  await t.test('is enabled again once they are restored', async () => {
    assert.equal((await getAdmin('/health')).body.enabled, true);
  });
});

test('the page itself', async (t) => {
  await t.test('renders without any data', async () => {
    const response = await fetch(`${server.url}/admin`, {
      headers: { Authorization: basic(USER, PASSWORD) },
    });
    const html = await response.text();

    assert.equal(response.status, 200);
    assert.ok(html.includes('Warden admin'));
    assert.ok(html.includes('No families registered yet'));
  });

  await t.test('lists families, parents and children', async () => {
    const family = await api.family();
    await api.patch(`/devices/${family.childDeviceId}`, { label: 'Daniel' }, { token: family.token });

    const response = await fetch(`${server.url}/admin`, {
      headers: { Authorization: basic(USER, PASSWORD) },
    });
    const html = await response.text();

    assert.ok(html.includes(family.email), 'the parent account is listed');
    assert.ok(html.includes('Daniel'), 'the child device by its label');
    assert.ok(html.includes('account ' + family.accountId));
  });

  await t.test('escapes user-supplied labels', async () => {
    // A parent can rename a phone to anything, including markup. This page renders it.
    const family = await api.family();
    const nasty = '<script>alert(1)</script>';
    await api.patch(`/devices/${family.childDeviceId}`, { label: nasty }, { token: family.token });

    const response = await fetch(`${server.url}/admin`, {
      headers: { Authorization: basic(USER, PASSWORD) },
    });
    const html = await response.text();

    assert.ok(!html.includes(nasty), 'the raw markup must not appear');
    assert.ok(html.includes('&lt;script&gt;'), 'it should be escaped instead');
  });

  await t.test('is not cached', async () => {
    // It shows live connection state; a cached copy would be actively misleading.
    const response = await fetch(`${server.url}/admin`, {
      headers: { Authorization: basic(USER, PASSWORD) },
    });
    assert.match(response.headers.get('cache-control') ?? '', /no-store/);
  });
});

test('the json endpoint', async (t) => {
  await t.test('reports the totals and per-family detail', async () => {
    const family = await api.family();
    const { status, body } = await getAdmin('/api/stats');

    assert.equal(status, 200);
    assert.equal(body.totals.families, 1);
    assert.equal(body.totals.devices, 2);
    assert.equal(body.totals.children, 1);
    assert.equal(body.totals.parents, 1);

    const only = body.families[0];
    assert.equal(only.accountId, family.accountId);
    assert.equal(only.children.length, 1);
    assert.equal(only.parents.length, 1);
    assert.equal(only.children[0].deviceId, family.childDeviceId);

    // The field a person actually needs: whether listening would work right now.
    assert.equal(typeof only.children[0].listeningAvailable, 'boolean');
    assert.equal(only.children[0].listeningAvailable, false, 'not online, so not available');
  });

  await t.test('decodes the foreground-service type bitmask', async () => {
    const family = await api.family();

    const socket = await require('../helpers/ws').TestSocket.open(server.wsUrl);
    await socket.hello(family.childToken, 'child', { mic_ready: true, fgs_types: 0x40000088 });
    socket.close();
    await new Promise((r) => setTimeout(r, 150));

    const { body } = await getAdmin('/api/stats');
    const child = body.families[0].children[0];

    assert.deepEqual(child.fgsTypeNames, ['location', 'microphone', 'specialUse']);
    assert.equal(child.micReady, true);
  });

  await t.test('counts a device that is online', async () => {
    const family = await api.family();
    const socket = await require('../helpers/ws').TestSocket.open(server.wsUrl);
    await socket.hello(family.childToken, 'child');

    const { body } = await getAdmin('/api/stats');
    assert.equal(body.totals.online, 1);
    assert.equal(body.families[0].children[0].online, true);

    socket.close();
  });

  await t.test('never exposes a credential', async () => {
    // The page holds a lot of sensitive data; a device token or password hash in the
    // response would be the worst possible leak.
    const family = await api.family();
    const { body } = await getAdmin('/api/stats');
    const json = JSON.stringify(body);

    assert.ok(!json.includes(family.childToken), 'the raw device token must not appear');
    assert.ok(!json.includes(family.refreshToken), 'nor the refresh token');
    assert.ok(!json.toLowerCase().includes('tokenhash'), 'nor any token hash field');
    assert.ok(!json.toLowerCase().includes('passwordhash'));
  });
});
