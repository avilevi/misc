'use strict';

const prisma = require('../lib/prisma');
const { logger } = require('../lib/log');

const log = logger('locations');

/**
 * Store a batch of fixes from a child device and refresh its denormalised last-known
 * position.
 *
 * Dedupe is handled entirely by the `@@unique([deviceId, capturedAt])` constraint via
 * `skipDuplicates` (Prisma emits ON CONFLICT DO NOTHING). That matters because the
 * child's outbox replays its whole queue after every reconnect — without it, a flaky
 * connection would multiply every point.
 *
 * Returns the number of rows actually inserted, which is what the caller logs.
 */
async function ingest(deviceId, points) {
  if (!points || points.length === 0) return 0;

  const rows = points.map((p) => ({
    deviceId,
    capturedAt: new Date(p.captured_at),
    lat: p.lat,
    lon: p.lon,
    accuracyM: p.accuracy_m ?? null,
    altitudeM: p.altitude_m ?? null,
    speedMps: p.speed_mps ?? null,
    bearingDeg: p.bearing_deg ?? null,
    provider: p.provider ?? null,
    batteryPct: p.battery_pct ?? null,
    isCharging: p.is_charging ?? null,
  }));

  const result = await prisma.location.createMany({ data: rows, skipDuplicates: true });

  // Only move the denormalised pointer forward. A batch can arrive out of order (an
  // old queued point flushed after a fresh one), and lastLat should reflect the most
  // recently *captured* fix, not the most recently received.
  const newest = rows.reduce((a, b) => (b.capturedAt > a.capturedAt ? b : a));

  const device = await prisma.device.findUnique({ where: { id: deviceId } });
  const shouldAdvance = !device?.lastLocAt || newest.capturedAt >= device.lastLocAt;

  const updated = await prisma.device.update({
    where: { id: deviceId },
    data: {
      lastSeenAt: new Date(),
      ...(shouldAdvance
        ? { lastLat: newest.lat, lastLon: newest.lon, lastLocAt: newest.capturedAt }
        : {}),
      ...(newest.batteryPct != null ? { batteryPct: newest.batteryPct } : {}),
      ...(newest.isCharging != null ? { isCharging: newest.isCharging } : {}),
    },
  });

  log.debug(`ingested ${result.count}/${rows.length} points from ${deviceId}`);
  return { count: result.count, device: updated };
}

/**
 * History for a parent view. `since` is a lower bound on capturedAt so the common case
 * (the map refetching after a state nudge) reads a short window.
 */
async function history(deviceId, { since, until, limit = 1000 } = {}) {
  return prisma.location.findMany({
    where: {
      deviceId,
      ...(since || until
        ? {
            capturedAt: {
              ...(since ? { gte: new Date(since) } : {}),
              ...(until ? { lte: new Date(until) } : {}),
            },
          }
        : {}),
    },
    orderBy: { capturedAt: 'desc' },
    take: Math.min(limit, 5000),
    select: {
      capturedAt: true,
      lat: true,
      lon: true,
      accuracyM: true,
      speedMps: true,
      bearingDeg: true,
      batteryPct: true,
      isCharging: true,
    },
  });
}

module.exports = { ingest, history };
