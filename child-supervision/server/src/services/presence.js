'use strict';

const prisma = require('../lib/prisma');
const { logger } = require('../lib/log');
const { hub } = require('../websocket/hub');

const log = logger('presence');

/**
 * Presence is derived from live connections, not from a heartbeat table — "online"
 * means there is an entry in the hub, full stop. `lastSeenAt` is the durable residue
 * so the parent can still render "last seen 12 minutes ago" for an offline phone.
 */
function isOnline(deviceId) {
  return hub.isOnline(deviceId);
}

async function touch(deviceId) {
  try {
    await prisma.device.update({
      where: { id: deviceId },
      data: { lastSeenAt: new Date() },
    });
  } catch (e) {
    log.warn(`could not touch presence for ${deviceId}: ${e.message}`);
  }
}

/**
 * Snapshot of every device in a family, for `hello_ack` and `presence_query`.
 * Reads the denormalised columns on Device, so it's one query regardless of how much
 * location history exists.
 */
async function snapshot(accountId) {
  const devices = await prisma.device.findMany({
    where: { accountId, revokedAt: null },
    orderBy: [{ role: 'asc' }, { createdAt: 'asc' }],
  });

  return devices.map((d) => ({
    device_id: d.id,
    role: d.role,
    label: d.label,
    online: isOnline(d.id),
    mic_ready: d.micReady,
    mic_state: d.micState ?? null,
    call_capture: Boolean(d.callCapture),
    battery_pct: d.batteryPct,
    is_charging: d.isCharging,
    last_seen_at: d.lastSeenAt ? d.lastSeenAt.getTime() : null,
    last_lat: d.lastLat,
    last_lon: d.lastLon,
    last_loc_at: d.lastLocAt ? d.lastLocAt.getTime() : null,
  }));
}

module.exports = { isOnline, touch, snapshot };
