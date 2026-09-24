'use strict';

const prisma = require('../lib/prisma');
const config = require('../config');
const { logger } = require('../lib/log');

const log = logger('retention');

const HOUR_MS = 3600 * 1000;

// Deleted in bounded batches. A single unbounded DELETE over months of location rows
// would hold locks long enough to stall live ingest on a small box.
const BATCH = 5000;

function olderThan(days) {
  return new Date(Date.now() - days * 24 * HOUR_MS);
}

/**
 * Prune data that has outlived its usefulness.
 *
 * `Location` is by far the biggest table — one child at a 30s interval is ~2900 rows a
 * day — so it is pruned first and most aggressively. `AuditLog` is kept far longer
 * because it is the record of who did what to whose phone.
 *
 * Nothing here touches `AudioSession` audio, because no audio is ever stored.
 */
async function sweep() {
  const results = {};

  try {
    results.locations = await deleteBatched(
      (ids) => prisma.location.deleteMany({ where: { id: { in: ids } } }),
      () =>
        prisma.location.findMany({
          where: { capturedAt: { lt: olderThan(config.locationRetentionDays) } },
          select: { id: true },
          take: BATCH,
        })
    );

    results.commands = await prisma.command.deleteMany({
      where: {
        status: { in: ['acked', 'failed', 'expired', 'cancelled'] },
        createdAt: { lt: olderThan(config.commandRetentionDays) },
      },
    });

    results.pairingCodes = await prisma.pairingCode.deleteMany({
      where: { expiresAt: { lt: olderThan(1) } },
    });

    results.audioSessions = await prisma.audioSession.deleteMany({
      where: { startedAt: { lt: olderThan(config.commandRetentionDays) } },
    });

    results.refreshTokens = await prisma.refreshToken.deleteMany({
      where: { expiresAt: { lt: new Date() } },
    });

    results.auditLogs = await prisma.auditLog.deleteMany({
      where: { createdAt: { lt: olderThan(config.auditRetentionDays) } },
    });

    const total = Object.values(results).reduce((n, r) => n + (r?.count ?? 0), 0);
    if (total > 0) {
      log.info(
        `swept ${total} rows — ` +
          Object.entries(results)
            .filter(([, r]) => r?.count)
            .map(([k, r]) => `${k}:${r.count}`)
            .join(' ')
      );
    }
  } catch (e) {
    log.error(`retention sweep failed: ${e.message}`, e);
  }

  return results;
}

/**
 * Delete matching rows a batch at a time until the query comes back empty.
 * Capped so one sweep can't run unbounded on a very large backlog — the next hourly
 * pass continues where this one stopped.
 */
async function deleteBatched(deleteFn, selectFn, maxBatches = 20) {
  let total = 0;
  for (let i = 0; i < maxBatches; i++) {
    const rows = await selectFn();
    if (rows.length === 0) break;
    const res = await deleteFn(rows.map((r) => r.id));
    total += res.count;
    if (rows.length < BATCH) break;
  }
  return { count: total };
}

/** Run the sweep hourly. Unref'd so it never holds the process open on shutdown. */
function start() {
  const timer = setInterval(() => {
    sweep().catch((e) => log.error(`sweep threw: ${e.message}`, e));
  }, HOUR_MS);
  timer.unref?.();
  log.info(
    `retention running hourly — locations ${config.locationRetentionDays}d, ` +
      `commands ${config.commandRetentionDays}d, audit ${config.auditRetentionDays}d`
  );
  return timer;
}

module.exports = { sweep, start };
