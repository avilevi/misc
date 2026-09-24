'use strict';

const prisma = require('../lib/prisma');
const config = require('../config');
const { logger } = require('../lib/log');
const { out, COMMANDS } = require('../websocket/protocol');
const { hub } = require('../websocket/hub');
const audit = require('./audit');

const log = logger('commands');

// Commands that are meaningless without the child's mic foreground service holding
// the microphone type. Asking for these on a device that lost it after a reboot would
// otherwise look like a silent failure to the parent.
const REQUIRES_MIC = new Set([COMMANDS.AUDIO_START]);

/**
 * Create a command and try to deliver it.
 *
 * The offline story is deliberately about six lines: if the child isn't connected the
 * row simply stays `pending`, and `deliverPending` hands it over inside `hello_ack` on
 * the child's next connect. Both paths end in the same `command_ack`, so the device
 * doesn't need to know which one it was.
 */
async function createAndDispatch({ childDeviceId, issuedByDeviceId, type, args = {}, accountId }) {
  const child = await prisma.device.findUnique({ where: { id: childDeviceId } });
  if (!child) throw Object.assign(new Error('unknown device'), { status: 404 });
  if (child.revokedAt) throw Object.assign(new Error('device is revoked'), { status: 410 });

  const expiresAt = new Date(Date.now() + config.commandTtlSec * 1000);

  const command = await prisma.command.create({
    data: {
      deviceId: childDeviceId,
      issuedBy: issuedByDeviceId ?? null,
      type,
      args,
      status: 'pending',
      expiresAt,
    },
  });

  await audit.write({
    accountId,
    deviceId: childDeviceId,
    actor: `parent:${issuedByDeviceId ?? 'unknown'}`,
    action: `command.${type}`,
    detail: { command_id: command.id, args },
  });

  const micBlocked = REQUIRES_MIC.has(type) && !child.micReady;
  if (micBlocked) {
    // Tell the child to raise its "tap to restore listening" notification, and leave
    // the command pending — it becomes deliverable the moment the service is re-armed.
    hub.sendToDevice(childDeviceId, out.rearmRequest({ reason: 'audio_unavailable' }));
    log.info(`command ${type} waiting on mic re-arm for ${childDeviceId}`);
  }

  const delivered = hub.sendToDevice(
    childDeviceId,
    out.command({
      command_id: command.id,
      type,
      args,
      expires_at: expiresAt.getTime(),
    })
  );

  if (delivered) {
    await prisma.command.update({
      where: { id: command.id },
      data: { status: 'sent', sentAt: new Date() },
    });
  }

  return { ...command, status: delivered ? 'sent' : 'pending', mic_blocked: micBlocked };
}

/**
 * Hand a reconnecting child everything still pending. Called from the hello handshake,
 * so a command issued while the phone was offline lands within seconds of it waking.
 */
async function pendingFor(deviceId) {
  const rows = await prisma.command.findMany({
    where: { deviceId, status: 'pending', expiresAt: { gt: new Date() } },
    orderBy: { createdAt: 'asc' },
    take: 50,
  });

  if (rows.length === 0) return [];

  await prisma.command.updateMany({
    where: { id: { in: rows.map((r) => r.id) } },
    data: { status: 'sent', sentAt: new Date() },
  });

  return rows.map((r) => ({
    command_id: r.id,
    type: r.type,
    args: r.args,
    expires_at: r.expiresAt.getTime(),
  }));
}

/** Record the child's outcome. Idempotent — a redelivered command may ack twice. */
async function ack(commandId, status, result, error) {
  const existing = await prisma.command.findUnique({ where: { id: commandId } });
  if (!existing) {
    log.warn(`ack for unknown command ${commandId}`);
    return null;
  }

  // Don't let a late ack resurrect a command that already expired — the parent UI
  // would show a stale ringer change landing minutes after it was abandoned.
  if (existing.status === 'expired' || existing.status === 'cancelled') {
    log.debug(`ignoring ack for ${existing.status} command ${commandId}`);
    return existing;
  }

  const updated = await prisma.command.update({
    where: { id: commandId },
    data: {
      status: status === 'ok' ? 'acked' : 'failed',
      ackedAt: new Date(),
      result: result ?? undefined,
      error: error ?? null,
    },
  });

  // Mirror the outcome to every parent in the family, not just the one who issued it,
  // so a second parent's screen stays truthful.
  const device = await prisma.device.findUnique({ where: { id: existing.deviceId } });
  if (device) {
    hub.broadcastToAccount(device.accountId, out.commandResult({
      command_id: updated.id,
      device_id: existing.deviceId,
      type: existing.type,
      status: updated.status,
      result: updated.result ?? null,
      error: updated.error ?? null,
    }));
  }

  return updated;
}

/**
 * Expire commands that were never delivered in time and tell the child to stand down.
 *
 * Without the `command_cancel`, a phone that reconnects an hour later would apply a
 * ringer command the parent issued and forgot about — the phone would just go silent
 * at a random moment.
 */
async function reapExpired() {
  const stale = await prisma.command.findMany({
    where: { status: { in: ['pending', 'sent'] }, expiresAt: { lt: new Date() } },
    select: { id: true, deviceId: true, type: true },
    take: 200,
  });

  if (stale.length === 0) return 0;

  await prisma.command.updateMany({
    where: { id: { in: stale.map((c) => c.id) } },
    data: { status: 'expired' },
  });

  for (const c of stale) {
    hub.sendToDevice(c.deviceId, out.commandCancel({ command_id: c.id }));
  }

  log.info(`expired ${stale.length} commands`);
  return stale.length;
}

/** Recent command history for a device — the parent detail screen's log. */
async function recent(deviceId, limit = 50) {
  return prisma.command.findMany({
    where: { deviceId },
    orderBy: { createdAt: 'desc' },
    take: Math.min(limit, 200),
  });
}

module.exports = { createAndDispatch, pendingFor, ack, reapExpired, recent, REQUIRES_MIC };
