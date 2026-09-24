'use strict';

const prisma = require('../lib/prisma');
const { logger } = require('../lib/log');

const log = logger('audit');

/**
 * Append an audit row. Every remote action against a child device goes through here —
 * this is the record of who did what to whose phone, and it is intentionally
 * append-only.
 *
 * Never throws: an audit failure must not fail the action it is describing, or a
 * transient DB hiccup would turn a working ringer command into an error.
 */
async function write({ accountId, deviceId, actor, action, detail = {} }) {
  try {
    await prisma.auditLog.create({
      data: { accountId: accountId ?? null, deviceId: deviceId ?? null, actor, action, detail },
    });
  } catch (e) {
    log.warn(`failed to write audit row for ${action}: ${e.message}`);
  }
}

/** Recent entries for a family, newest first — surfaced in the parent settings screen. */
async function tail(accountId, limit = 50) {
  return prisma.auditLog.findMany({
    where: { accountId },
    orderBy: { createdAt: 'desc' },
    take: Math.min(limit, 200),
  });
}

module.exports = { write, tail };
