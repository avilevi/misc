'use strict';

const prisma = require('../lib/prisma');
const { logger } = require('../lib/log');
const { hub } = require('../websocket/hub');
const { CLOSE } = require('../websocket/protocol');
const audit = require('./audit');

const log = logger('devices');

/**
 * Find or create the Device row for a parent's phone.
 *
 * `installId` is a uuid the app generates once and keeps in DataStore. Without it, a
 * parent logging in on the same phone twice would mint a second Device row and the
 * family's device list would fill with duplicates.
 *
 * Shared by the REST login path and the WebSocket handshake so both converge on one row.
 */
async function upsertParentDevice(accountId, info = {}) {
  const installId = info.install_id || `install-${info.model || 'unknown'}`;

  return prisma.device.upsert({
    where: { accountId_installId: { accountId, installId } },
    update: {
      lastSeenAt: new Date(),
      appVersion: info.app_version ?? undefined,
      sdkInt: info.sdk_int ?? undefined,
      model: info.model ?? undefined,
    },
    create: {
      accountId,
      role: 'parent',
      label: info.label || info.model || 'Parent device',
      installId,
      platform: info.platform ?? 'android',
      appVersion: info.app_version ?? null,
      sdkInt: info.sdk_int ?? null,
      model: info.model ?? null,
      lastSeenAt: new Date(),
    },
  });
}

/** Every live device in a family, children first — the parent's device list. */
async function listForAccount(accountId) {
  const devices = await prisma.device.findMany({
    where: { accountId, revokedAt: null },
    orderBy: [{ role: 'asc' }, { createdAt: 'asc' }],
  });

  return devices.map((d) => ({
    device_id: d.id,
    role: d.role,
    label: d.label,
    online: hub.isOnline(d.id),
    // mic_ready is the difference between "ask to listen" and "waiting for a tap on
    // the child's phone" — the parent UI must branch on it rather than assume audio.
    mic_ready: d.micReady,
    mic_state: d.micState ?? null,
    call_capture: Boolean(d.callCapture),
    battery_pct: d.batteryPct,
    is_charging: d.isCharging,
    model: d.model,
    app_version: d.appVersion,
    last_seen_at: d.lastSeenAt ? d.lastSeenAt.getTime() : null,
    last_lat: d.lastLat,
    last_lon: d.lastLon,
    last_loc_at: d.lastLocAt ? d.lastLocAt.getTime() : null,
    created_at: d.createdAt.getTime(),
  }));
}

/**
 * Revoke a device: kill its token, drop its socket, end any audio it is part of.
 * The row survives (revokedAt is set) so its location history and audit trail remain —
 * deleting it would cascade those away.
 */
async function revoke(deviceId, { accountId, actor }) {
  const device = await prisma.device.findUnique({ where: { id: deviceId } });
  if (!device) return null;

  const updated = await prisma.device.update({
    where: { id: deviceId },
    data: { revokedAt: new Date(), tokenHash: null },
  });

  const conn = hub.get(deviceId);
  if (conn) {
    conn.close(CLOSE.REVOKED, 'device revoked');
    hub.unregister(conn, 'revoked');
  }
  hub.teardownAudioFor({ deviceId, closed: true, subscribers: new Set() });

  await audit.write({
    accountId,
    deviceId,
    actor,
    action: 'device.revoked',
    detail: { label: device.label, role: device.role },
  });

  log.info(`device ${deviceId} revoked`);
  return updated;
}

async function rename(deviceId, label, { accountId, actor }) {
  const updated = await prisma.device.update({ where: { id: deviceId }, data: { label } });
  await audit.write({ accountId, deviceId, actor, action: 'device.renamed', detail: { label } });
  return updated;
}

module.exports = { upsertParentDevice, listForAccount, revoke, rename };
