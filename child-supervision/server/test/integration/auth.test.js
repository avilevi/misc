'use strict';

const { test, before, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');

const { startServer } = require('../helpers/server');
const { resetDatabase, disconnect } = require('../helpers/db');
const { Api } = require('../helpers/api');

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
});

const EMAIL = 'parent@test.local';
const PASSWORD = 'correct-horse-battery';

test('registration', async (t) => {
  await t.test('creates an account, a session and a parent device', async () => {
    const { status, body } = await api.post('/auth/register', {
      email: EMAIL,
      password: PASSWORD,
      display_name: 'Test Parent',
      device: { install_id: 'install-abc12345', label: 'Pixel', model: 'Pixel 8' },
    });

    assert.equal(status, 201);
    assert.ok(body.access_token, 'an access token is returned');
    assert.ok(body.refresh_token, 'a refresh token is returned');
    assert.equal(body.account.email, EMAIL);
    assert.equal(body.account.display_name, 'Test Parent');
    assert.ok(body.device_id, 'the parent phone gets a device row');
  });

  await t.test('refuses a duplicate email with a 409', async () => {
    await api.registerParent({ email: EMAIL });
    const { status, body } = await api.post('/auth/register', { email: EMAIL, password: PASSWORD });

    assert.equal(status, 409);
    assert.match(body.error, /already exists/i);
  });

  await t.test('treats email as case-insensitive', async () => {
    await api.registerParent({ email: 'Mixed@Test.Local' });

    const { status } = await api.post('/auth/register', {
      email: 'mixed@test.local',
      password: PASSWORD,
    });
    assert.equal(status, 409, 'the same address in different case is the same account');

    // And the original casing still logs in.
    const login = await api.post('/auth/login', { email: 'MIXED@TEST.LOCAL', password: PASSWORD });
    assert.equal(login.status, 200);
  });

  await t.test('rejects a password under the minimum length', async () => {
    const { status } = await api.post('/auth/register', { email: EMAIL, password: 'short' });
    assert.equal(status, 400);
  });

  await t.test('rejects a malformed email', async () => {
    const { status } = await api.post('/auth/register', {
      email: 'not-an-email',
      password: PASSWORD,
    });
    assert.equal(status, 400);
  });

  await t.test('reusing an install id does not create a second device', async () => {
    // This is what keeps a parent's device list from filling with duplicates every
    // time they log in again on the same phone.
    const first = await api.registerParent({ email: 'a@test.local', installId: 'same-install-id' });
    const second = await api.post('/auth/login', {
      email: 'a@test.local',
      password: PASSWORD,
      device: { install_id: 'same-install-id', model: 'Pixel 8' },
    });

    assert.equal(second.status, 200);
    assert.equal(second.body.device_id, first.device_id, 'the same phone, the same row');

    const devices = await api.get('/devices', { token: second.body.access_token });
    const parents = devices.body.devices.filter((d) => d.role === 'parent');
    assert.equal(parents.length, 1);
  });
});

test('login', async (t) => {
  await t.test('succeeds with the right password', async () => {
    await api.registerParent({ email: EMAIL });
    const { status, body } = await api.post('/auth/login', { email: EMAIL, password: PASSWORD });

    assert.equal(status, 200);
    assert.ok(body.access_token);
  });

  await t.test('gives the same message for a wrong password and an unknown email', async () => {
    // Anything else turns this endpoint into an account-enumeration oracle.
    await api.registerParent({ email: EMAIL });

    const wrongPassword = await api.post('/auth/login', { email: EMAIL, password: 'wrong-password' });
    const unknownEmail = await api.post('/auth/login', {
      email: 'nobody@test.local',
      password: PASSWORD,
    });

    assert.equal(wrongPassword.status, 401);
    assert.equal(unknownEmail.status, 401);
    assert.equal(
      wrongPassword.body.error,
      unknownEmail.body.error,
      'the two failures must be indistinguishable'
    );
  });
});

test('refresh tokens', async (t) => {
  await t.test('rotate, and the old one stops working', async () => {
    const parent = await api.registerParent({ email: EMAIL });

    const first = await api.post('/auth/refresh', { refresh_token: parent.refresh_token });
    assert.equal(first.status, 200);
    assert.ok(first.body.access_token);
    assert.notEqual(first.body.refresh_token, parent.refresh_token, 'a new token is issued');

    // Replaying the consumed token must fail, or a stolen token stays useful forever.
    const replay = await api.post('/auth/refresh', { refresh_token: parent.refresh_token });
    assert.equal(replay.status, 401);

    // And the rotated one still works.
    const second = await api.post('/auth/refresh', { refresh_token: first.body.refresh_token });
    assert.equal(second.status, 200);
  });

  await t.test('concurrent refreshes of one token produce exactly one session', async () => {
    // Two requests with the same token used to both succeed — each revoked the row and
    // minted a replacement, so a replay went unnoticed and the client came away with a
    // token the next rotation had already killed. On the phone this is what "session
    // expired" was made of: several clients racing to rotate, and the losers being told
    // their perfectly good session was over.
    const parent = await api.registerParent({ email: EMAIL });

    // Four rather than two: the read that finds the token and the claim on it are two
    // statements, and the requests have to actually overlap for the window to be open.
    const all = await Promise.all(
      Array.from({ length: 4 }, () =>
        api.post('/auth/refresh', { refresh_token: parent.refresh_token })
      )
    );

    const granted = all.filter((r) => r.status === 200);
    assert.equal(granted.length, 1, `exactly one request may spend the token, got ${all.map((r) => r.status)}`);
  });

  await t.test('rejects a made-up token', async () => {
    const { status } = await api.post('/auth/refresh', { refresh_token: 'x'.repeat(40) });
    assert.equal(status, 401);
  });

  await t.test('logout revokes the token', async () => {
    const parent = await api.registerParent({ email: EMAIL });

    const loggedOut = await api.post('/auth/logout', { refresh_token: parent.refresh_token });
    assert.equal(loggedOut.status, 204);

    const { status } = await api.post('/auth/refresh', { refresh_token: parent.refresh_token });
    assert.equal(status, 401);
  });
});

test('access control', async (t) => {
  await t.test('/me requires a token', async () => {
    assert.equal((await api.get('/auth/me')).status, 401);
    assert.equal((await api.get('/auth/me', { token: 'garbage' })).status, 401);
  });

  await t.test('/me returns the signed-in account', async () => {
    const parent = await api.registerParent({ email: EMAIL });
    const { status, body } = await api.get('/auth/me', { token: parent.access_token });

    assert.equal(status, 200);
    assert.equal(body.email, EMAIL);
    assert.equal(body.account_id, parent.account.account_id);
  });

  await t.test('a token signed with the wrong secret is rejected', async () => {
    // Guards the one thing that matters about JWT handling: the signature is checked.
    const jwt = require('jsonwebtoken');
    const forged = jwt.sign({ sub: '1', typ: 'access' }, 'not-the-real-secret', {
      expiresIn: '1h',
    });
    assert.equal((await api.get('/auth/me', { token: forged })).status, 401);
  });
});

test('naming yourself', async (t) => {
  await t.test('sets a display name', async () => {
    // The app only ever showed an email address, and a family is people.
    const parent = await api.registerParent({ email: EMAIL });
    const { status, body } = await api.patch(
      '/auth/me',
      { display_name: 'Ami' },
      { token: parent.access_token }
    );

    assert.equal(status, 200);
    assert.equal(body.display_name, 'Ami');

    const me = await api.get('/auth/me', { token: parent.access_token });
    assert.equal(me.body.display_name, 'Ami');
  });

  await t.test('trims surrounding space', async () => {
    const parent = await api.registerParent({ email: EMAIL });
    const { body } = await api.patch(
      '/auth/me',
      { display_name: '  Ami  ' },
      { token: parent.access_token }
    );
    assert.equal(body.display_name, 'Ami');
  });

  await t.test('an empty name clears it rather than being rejected', async () => {
    // "I would rather not have one" is a legitimate answer, and the clients fall back to
    // the email address.
    const parent = await api.registerParent({ email: EMAIL });
    await api.patch('/auth/me', { display_name: 'Ami' }, { token: parent.access_token });

    const { status, body } = await api.patch(
      '/auth/me',
      { display_name: '' },
      { token: parent.access_token }
    );

    assert.equal(status, 200);
    assert.equal(body.display_name, null);
  });

  await t.test('whitespace only is treated as empty', async () => {
    const parent = await api.registerParent({ email: EMAIL });
    const { body } = await api.patch(
      '/auth/me',
      { display_name: '   ' },
      { token: parent.access_token }
    );
    assert.equal(body.display_name, null);
  });

  await t.test('refuses an absurdly long name', async () => {
    const parent = await api.registerParent({ email: EMAIL });
    const { status } = await api.patch(
      '/auth/me',
      { display_name: 'x'.repeat(200) },
      { token: parent.access_token }
    );
    assert.equal(status, 400);
  });

  await t.test('requires authentication', async () => {
    assert.equal((await api.patch('/auth/me', { display_name: 'nobody' })).status, 401);
  });

  await t.test('cannot rename someone else', async () => {
    // Only ever yourself — the endpoint takes no account id, so there is nothing to
    // point at another account.
    const mine = await api.registerParent({ email: 'mine@test.local' });
    const theirs = await api.registerParent({ email: 'theirs@test.local' });

    await api.patch('/auth/me', { display_name: 'Mine' }, { token: mine.access_token });

    const theirAccount = await api.get('/auth/me', { token: theirs.access_token });
    assert.equal(theirAccount.body.display_name, null);
  });
});

test('health', async (t) => {
  await t.test('/readyz reports the database is reachable', async () => {
    const body = await api.health();
    assert.equal(body.ok, true);
    assert.equal(body.db, 'up');
  });
});
