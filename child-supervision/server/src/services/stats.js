'use strict';

const prisma = require('../lib/prisma');
const { hub } = require('../websocket/hub');
const { FGS_TYPE_NAMES } = require('../lib/fgsTypes');

const startedAt = Date.now();

/**
 * Everything the admin page shows, in one pass.
 *
 * Read-only and deliberately unoptimised in places: this is a page one person looks at
 * occasionally, and a handful of extra queries is a better trade than a schema bent
 * around a dashboard nobody loads in a loop.
 */
async function collect() {
  const [
    accounts,
    devices,
    locationAgg,
    commandGroups,
    audioSessions,
    pairingCodes,
    auditRecent,
  ] = await Promise.all([
    prisma.account.findMany({ orderBy: { id: 'asc' } }),

    prisma.device.findMany({
      orderBy: [{ accountId: 'asc' }, { role: 'asc' }, { createdAt: 'asc' }],
      include: { settings: true },
    }),

    prisma.location.aggregate({
      _count: { _all: true },
      _min: { capturedAt: true },
      _max: { capturedAt: true },
    }),

    prisma.command.groupBy({ by: ['status'], _count: { _all: true } }),

    prisma.audioSession.findMany({
      orderBy: { startedAt: 'desc' },
      take: 10,
      select: {
        shortId: true,
        childDeviceId: true,
        codec: true,
        startedAt: true,
        endedAt: true,
        endReason: true,
        bytesUplink: true,
        framesUplink: true,
      },
    }),

    prisma.pairingCode.findMany({
      where: { redeemedAt: null, expiresAt: { gt: new Date() } },
      select: { code: true, accountId: true, labelHint: true, expiresAt: true },
    }),

    prisma.auditLog.findMany({
      orderBy: { createdAt: 'desc' },
      take: 25,
      select: { id: true, accountId: true, deviceId: true, actor: true, action: true, detail: true, createdAt: true },
    }),
  ]);

  const byId = new Map(devices.map((d) => [d.id, d]));

  // ── Per-family ────────────────────────────────────────────────────────────
  const families = accounts.map((account) => {
    const own = devices.filter((d) => d.accountId === account.id);

    return {
      accountId: account.id,
      email: account.email,
      displayName: account.displayName,
      createdAt: account.createdAt.getTime(),
      parents: own.filter((d) => d.role === 'parent').map((d) => deviceView(d, byId)),
      children: own.filter((d) => d.role === 'child').map((d) => deviceView(d, byId)),
      pendingCodes: pairingCodes
        .filter((c) => c.accountId === account.id)
        .map((c) => ({ code: c.code, labelHint: c.labelHint, expiresAt: c.expiresAt.getTime() })),
      onlineCount: own.filter((d) => hub.isOnline(d.id)).length,
    };
  });

  // Orphaned devices — a device whose account is gone should be impossible given the
  // cascade, but showing it beats silently dropping it from a count.
  const accountedFor = new Set(devices.map((d) => d.id));
  const orphanConnections = [...hub.byDevice.keys()].filter((id) => !accountedFor.has(id));

  const commandCounts = Object.fromEntries(
    commandGroups.map((g) => [g.status, g._count._all])
  );

  return {
    generatedAt: Date.now(),
    server: {
      uptimeMs: Date.now() - startedAt,
      processUptimeMs: Math.round(process.uptime() * 1000),
      nodeVersion: process.version,
      env: process.env.NODE_ENV || 'development',
      connections: hub.stats().connections,
      activeAudioSessions: hub.stats().audioSessions,
    },
    totals: {
      families: accounts.length,
      devices: devices.length,
      parents: devices.filter((d) => d.role === 'parent').length,
      children: devices.filter((d) => d.role === 'child').length,
      online: devices.filter((d) => hub.isOnline(d.id)).length,
      // The number that actually matters operationally: children with no way to listen
      // in, because nobody has tapped "restore listening" since the last reboot.
      micReady: devices.filter((d) => d.role === 'child' && d.micReady).length,
      revoked: devices.filter((d) => d.revokedAt).length,
      locations: locationAgg._count._all,
      locationsOldest: locationAgg._min.capturedAt?.getTime() ?? null,
      locationsNewest: locationAgg._max.capturedAt?.getTime() ?? null,
      commands: commandCounts,
      commandsTotal: Object.values(commandCounts).reduce((a, b) => a + b, 0),
    },
    families,
    audioSessions: audioSessions.map((s) => ({
      shortId: s.shortId,
      childDeviceId: s.childDeviceId,
      childLabel: byId.get(s.childDeviceId)?.label ?? '(unknown)',
      codec: s.codec,
      startedAt: s.startedAt.getTime(),
      endedAt: s.endedAt?.getTime() ?? null,
      endReason: s.endReason,
      bytesUplink: Number(s.bytesUplink),
      framesUplink: Number(s.framesUplink),
      live: hub.audioSessions.has(s.shortId),
    })),
    audit: auditRecent.map((a) => ({
      id: Number(a.id),
      accountId: a.accountId,
      deviceId: a.deviceId,
      actor: a.actor,
      action: a.action,
      detail: a.detail,
      createdAt: a.createdAt.getTime(),
    })),
    orphanConnections,
  };
}

function deviceView(d, byId) {
  const online = hub.isOnline(d.id);

  return {
    deviceId: d.id,
    label: d.label,
    online,
    micReady: d.micReady,
    micState: d.micState ?? null,
    callCapture: Boolean(d.callCapture),
    fgsTypes: d.fgsTypes,
    fgsTypeNames: FGS_TYPE_NAMES(d.fgsTypes ?? 0),
    batteryPct: d.batteryPct,
    isCharging: d.isCharging,
    screenOn: d.screenOn,
    model: d.model,
    appVersion: d.appVersion,
    sdkInt: d.sdkInt,
    lastSeenAt: d.lastSeenAt?.getTime() ?? null,
    lastLat: d.lastLat,
    lastLon: d.lastLon,
    lastLocAt: d.lastLocAt?.getTime() ?? null,
    createdAt: d.createdAt.getTime(),
    revokedAt: d.revokedAt?.getTime() ?? null,
    settings: d.settings
      ? {
          locationIntervalSec: d.settings.locationIntervalSec,
          locationMinDistanceM: d.settings.locationMinDistanceM,
          audioAllowed: d.settings.audioAllowed,
          audioMaxSessionSec: d.settings.audioMaxSessionSec,
        }
      : null,
    // Surfaced because it is the single most useful thing to know about a child device:
    // whether a parent asking to listen would work right now. A busy microphone is
    // only a blocker when the call-capture capability is absent.
    listeningAvailable:
      d.role === 'child' &&
      d.micReady &&
      online &&
      (!['in_call', 'in_use'].includes(d.micState) || Boolean(d.callCapture)),
  };
}

module.exports = { collect, startedAt };
