'use strict';

const prisma = require('../lib/prisma');
const config = require('../config');
const { logger } = require('../lib/log');
const { generatePairingCode, normalizePairingCode, mintDeviceToken, sha256 } = require('../lib/tokens');
const audit = require('./audit');

const log = logger('pairing');

const MAX_FAILED_ATTEMPTS = 5;

/**
 * Mint a single-use enrolment code. The parent reads this off their own screen and
 * types it into the child's phone — which is the actual ceremony, since the parent is
 * holding both devices during setup.
 */
async function createCode({ accountId, createdByDeviceId = null, labelHint = null }) {
  const expiresAt = new Date(Date.now() + config.pairingCodeTtlMin * 60 * 1000);

  // Retry on the vanishingly unlikely collision rather than surfacing a 500.
  for (let attempt = 0; attempt < 5; attempt++) {
    const code = generatePairingCode();
    try {
      await prisma.pairingCode.create({
        data: { code, accountId, createdByDeviceId, labelHint, expiresAt },
      });
      log.info(`issued pairing code for account ${accountId}, expires ${expiresAt.toISOString()}`);
      return { code, expires_at: expiresAt.getTime() };
    } catch (e) {
      if (e.code !== 'P2002') throw e; // P2002 = unique violation, i.e. collision
    }
  }
  throw new Error('could not allocate a pairing code');
}

/** Poll target for the parent's "waiting for child…" screen. */
async function status(code, accountId) {
  const normalized = normalizePairingCode(code);
  if (!normalized) return { status: 'invalid' };

  const row = await prisma.pairingCode.findUnique({
    where: { code: normalized },
    include: { redeemedBy: false },
  });
  if (!row || row.accountId !== accountId) return { status: 'invalid' };
  if (row.redeemedAt) {
    const device = row.redeemedByDeviceId
      ? await prisma.device.findUnique({ where: { id: row.redeemedByDeviceId } })
      : null;
    return {
      status: 'redeemed',
      device: device ? { device_id: device.id, label: device.label, model: device.model } : null,
    };
  }
  if (row.expiresAt < new Date()) return { status: 'expired' };
  return { status: 'pending', expires_at: row.expiresAt.getTime() };
}

/**
 * Redeem a code on the child's phone.
 *
 * Returns the raw device token, which is the only time it ever exists in a response —
 * the server keeps just its sha256. The child has no account and cannot log in; this
 * token IS its identity.
 */
async function redeem({ code, device = {} }) {
  const normalized = normalizePairingCode(code);
  if (!normalized) {
    throw Object.assign(new Error('That code is not in the right format.'), { status: 400 });
  }

  const row = await prisma.pairingCode.findUnique({ where: { code: normalized } });
  if (!row) {
    throw Object.assign(new Error('That code was not recognised.'), { status: 404 });
  }
  if (row.redeemedAt) {
    throw Object.assign(new Error('That code has already been used.'), { status: 409 });
  }
  if (row.expiresAt < new Date()) {
    throw Object.assign(new Error('That code has expired. Ask for a new one.'), { status: 410 });
  }
  if (row.failedAttempts >= MAX_FAILED_ATTEMPTS) {
    throw Object.assign(new Error('Too many attempts. Ask for a new code.'), { status: 429 });
  }

  const rawToken = mintDeviceToken();

  const deviceRow = await prisma.$transaction(async (tx) => {
    const created = await tx.device.create({
      data: {
        accountId: row.accountId,
        role: 'child',
        label: device.label || row.labelHint || device.model || 'Child device',
        tokenHash: sha256(rawToken),
        platform: device.platform ?? 'android',
        appVersion: device.app_version ?? null,
        sdkInt: device.sdk_int ?? null,
        model: device.model ?? null,
      },
    });

    await tx.pairingCode.update({
      where: { code: normalized },
      data: { redeemedAt: new Date(), redeemedByDeviceId: created.id },
    });

    // Defaults live server-side so the parent can retune reporting rate later without
    // shipping an app update.
    await tx.deviceSetting.create({ data: { deviceId: created.id } });

    return created;
  });

  await audit.write({
    accountId: row.accountId,
    deviceId: deviceRow.id,
    actor: 'server',
    action: 'device.paired',
    detail: { label: deviceRow.label, model: deviceRow.model },
  });

  log.info(`device ${deviceRow.id} paired into account ${row.accountId}`);
  return { device: deviceRow, token: rawToken };
}

/** Record a failed lookup so a code can't be brute-forced within its 15-minute window. */
async function noteFailedAttempt(code) {
  const normalized = normalizePairingCode(code);
  if (!normalized) return;
  await prisma.pairingCode
    .update({ where: { code: normalized }, data: { failedAttempts: { increment: 1 } } })
    .catch(() => {
      /* code doesn't exist — nothing to increment */
    });
}

module.exports = { createCode, status, redeem, noteFailedAttempt, MAX_FAILED_ATTEMPTS };
