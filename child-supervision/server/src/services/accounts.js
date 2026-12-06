'use strict';

const bcrypt = require('bcryptjs');
const prisma = require('../lib/prisma');
const config = require('../config');
const { logger } = require('../lib/log');
const { signAccessToken, accessTtlSeconds } = require('../lib/jwt');
const { mintDeviceToken, sha256 } = require('../lib/tokens');
const { httpError } = require('../lib/http');
const devices = require('./devices');

const log = logger('accounts');

const BCRYPT_ROUNDS = 12;

// Deliberately generic — the response is identical whether the email is unknown or the
// password is wrong, so this endpoint can't be used to enumerate registered accounts.
const BAD_CREDENTIALS = 'Email or password is incorrect.';

function normalizeEmail(email) {
  return String(email || '').trim().toLowerCase();
}

/**
 * Create a refresh token row. The raw value goes to the client once; only its sha256
 * is stored, so reading the database doesn't yield anything replayable.
 *
 * Takes a transaction client so registration can create the account, the device and
 * the token atomically.
 */
async function createRefreshToken(tx, accountId, { deviceId = null, userAgent = null } = {}) {
  const raw = mintDeviceToken();
  const expiresAt = new Date(Date.now() + config.refreshTtlDays * 24 * 3600 * 1000);

  await tx.refreshToken.create({
    data: { accountId, deviceId, tokenHash: sha256(raw), expiresAt, userAgent },
  });

  return { token: raw, expiresAt };
}

function sessionResponse(account, device, refreshToken) {
  return {
    access_token: signAccessToken(account),
    refresh_token: refreshToken.token,
    token_type: 'Bearer',
    expires_in: accessTtlSeconds(),
    account: {
      account_id: account.id,
      email: account.email,
      display_name: account.displayName,
    },
    device_id: device?.id ?? null,
  };
}

/**
 * Register a parent account.
 *
 * Account, parent device and refresh token are created in one transaction: if any step
 * fails the whole thing rolls back. Without that, a failure after the account insert
 * would strand an account with no session, and the user's retry would be rejected with
 * "email already exists" — which is a confusing dead end.
 */
async function register({ email, password, displayName, device }) {
  const normalized = normalizeEmail(email);

  const existing = await prisma.account.findUnique({ where: { email: normalized } });
  if (existing) throw httpError(409, 'An account with that email already exists.');

  const passwordHash = await bcrypt.hash(password, BCRYPT_ROUNDS);

  const { account, parentDevice, refreshToken } = await prisma.$transaction(async (tx) => {
    const created = await tx.account.create({
      data: { email: normalized, passwordHash, displayName: displayName || null },
    });

    // Inlined rather than calling devices.upsertParentDevice so it joins this
    // transaction — that helper is shared with the WebSocket handshake, which has no
    // transaction of its own.
    const installId = device?.install_id || `install-${device?.model || 'unknown'}`;
    const parent = await tx.device.upsert({
      where: { accountId_installId: { accountId: created.id, installId } },
      update: { lastSeenAt: new Date() },
      create: {
        accountId: created.id,
        role: 'parent',
        label: device?.label || device?.model || 'Parent device',
        installId,
        platform: device?.platform ?? 'android',
        appVersion: device?.app_version ?? null,
        sdkInt: device?.sdk_int ?? null,
        model: device?.model ?? null,
        lastSeenAt: new Date(),
      },
    });

    const token = await createRefreshToken(tx, created.id, {
      deviceId: parent.id,
      userAgent: device?.user_agent ?? null,
    });

    return { account: created, parentDevice: parent, refreshToken: token };
  });

  log.info(`registered account ${account.id}`);
  return sessionResponse(account, parentDevice, refreshToken);
}

async function login({ email, password, device }) {
  const normalized = normalizeEmail(email);
  const account = await prisma.account.findUnique({ where: { email: normalized } });

  // Compare against a dummy hash when the account is missing, so response time doesn't
  // reveal whether the email exists.
  const hash =
    account?.passwordHash ?? '$2a$12$invalidinvalidinvalidinvalidinvalidinvalidinvalidinvaliduu';
  const ok = await bcrypt.compare(password, hash);

  if (!account || !ok) throw httpError(401, BAD_CREDENTIALS);

  const parentDevice = await devices.upsertParentDevice(account.id, device);
  const refreshToken = await createRefreshToken(prisma, account.id, {
    deviceId: parentDevice.id,
    userAgent: device?.user_agent ?? null,
  });

  log.info(`login for account ${account.id}`);
  return sessionResponse(account, parentDevice, refreshToken);
}

/**
 * Rotate a refresh token: the old row is revoked in the same transaction that creates
 * the new one, so a token can't be replayed after use.
 */
async function refresh({ refreshToken: rawToken }) {
  const row = await prisma.refreshToken.findUnique({
    where: { tokenHash: sha256(rawToken) },
    include: { account: true },
  });

  if (!row || row.revokedAt || row.expiresAt < new Date()) {
    throw httpError(401, 'Session expired. Please sign in again.');
  }

  const device = row.deviceId
    ? await prisma.device.findUnique({ where: { id: row.deviceId } })
    : null;

  const rotated = await prisma.$transaction(async (tx) => {
    // Claimed conditionally, because the read above is not enough on its own: two
    // refreshes arriving together both see an unrevoked row, and both mint a new token
    // — a replayed refresh token that goes unnoticed. The parent app was doing this to
    // itself, several clients racing to rotate the same token, and the losers were left
    // holding one the server had already revoked.
    const claimed = await tx.refreshToken.updateMany({
      where: { id: row.id, revokedAt: null },
      data: { revokedAt: new Date() },
    });
    if (claimed.count === 0) return null;

    // Opportunistically clear this account's other expired rows.
    await tx.refreshToken.deleteMany({
      where: { accountId: row.accountId, expiresAt: { lt: new Date() } },
    });
    return createRefreshToken(tx, row.accountId, {
      deviceId: row.deviceId,
      userAgent: row.userAgent,
    });
  });

  // The token was spent by whichever request got there first.
  if (!rotated) throw httpError(401, 'Session expired. Please sign in again.');

  return sessionResponse(row.account, device, rotated);
}

/**
 * Mint a session for a secondary parent client — the Wear OS watch app.
 *
 * The watch presents a short-lived *access* token that the phone handed it over the
 * Wearable Data Layer. It never receives the phone's refresh token: refresh tokens are
 * single-use and rotation revokes the previous one, so two clients sharing one would
 * invalidate each other on every refresh, and the phone's ApiClient mutex cannot
 * serialise across devices. Here the watch gets its own refresh token and rotates it
 * independently.
 *
 * The device row is keyed on the watch's own install id, so re-pairing updates the same
 * row instead of adding another device to the family every time.
 */
async function watchSession({ account, device }) {
  const watchDevice = await devices.upsertParentDevice(account.id, {
    ...device,
    platform: 'wear',
    label: device?.label || device?.model || 'Warden watch',
  });

  const refreshToken = await createRefreshToken(prisma, account.id, {
    deviceId: watchDevice.id,
    userAgent: device?.user_agent ?? null,
  });

  log.info(`watch session for account ${account.id} (${watchDevice.id})`);
  return sessionResponse(account, watchDevice, refreshToken);
}

/** Idempotent — logging out twice is not an error. */
async function logout({ refreshToken: rawToken }) {
  if (!rawToken) return;
  await prisma.refreshToken
    .update({ where: { tokenHash: sha256(rawToken) }, data: { revokedAt: new Date() } })
    .catch(() => {});
}

module.exports = { register, login, refresh, logout, watchSession };
