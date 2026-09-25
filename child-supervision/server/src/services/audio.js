'use strict';

const crypto = require('crypto');
const prisma = require('../lib/prisma');
const config = require('../config');
const { logger } = require('../lib/log');
const { httpError } = require('../lib/http');
const { out, COMMANDS } = require('../websocket/protocol');
const { hub } = require('../websocket/hub');
const audit = require('./audit');

const log = logger('audio');

/**
 * Listen-in sessions.
 *
 * ## One capture, many listeners
 *
 * A session belongs to the *child device*, not to the parent who asked for it. If a
 * second parent taps Listen while a session is live, they subscribe to the existing one.
 * Starting a second capture would mean two `AudioRecord` instances competing for the
 * microphone — and, worse, two parents hearing different things while both believe they
 * are hearing the room.
 *
 * ## Nothing is stored
 *
 * `AudioSession` rows are metadata: who listened, to which device, for how long, and how
 * much was relayed. The audio itself is forwarded frame by frame and discarded. There is
 * no recording path, and no buffer that could become one.
 */

/** shortId is INT4 in Postgres, so it must stay below 2^31. */
const MAX_SHORT_ID = 0x7fffffff;

function mintShortId() {
  return crypto.randomInt(1, MAX_SHORT_ID);
}

/**
 * Bounds on the session, from the device's own settings so a parent can retune without
 * an app update.
 */
async function limitsFor(deviceId) {
  const settings = await prisma.deviceSetting.findUnique({ where: { deviceId } });
  return {
    audioAllowed: settings?.audioAllowed ?? true,
    maxSessionSec: settings?.audioMaxSessionSec ?? config.audioMaxSessionSec,
  };
}

/**
 * Start listening, or join a session already in progress.
 *
 * Returns `{ shortId, codec, joined, subscriberCount }`.
 */
async function startSession({ childDevice, startedByDeviceId, accountId }) {
  if (childDevice.revokedAt) throw httpError(410, 'This device was removed from the family.');
  if (!hub.isOnline(childDevice.id)) {
    throw httpError(409, 'That phone is not connected right now.');
  }

  const limits = await limitsFor(childDevice.id);
  if (!limits.audioAllowed) {
    throw httpError(403, 'Listening is turned off for this device.');
  }

  // Already listening? Join rather than starting a second capture.
  const existing = [...hub.audioSessions.values()].find(
    (s) => s.childDeviceId === childDevice.id
  );
  if (existing) {
    log.info(`session ${existing.shortId} already live for ${childDevice.id} — joining`);
    return { shortId: existing.shortId, codec: existing.codec, joined: true };
  }

  // The microphone foreground-service type is what makes listening possible at all, and
  // it is lost on every reboot until someone taps. Say so rather than starting a session
  // that will never produce audio.
  if (!childDevice.micReady) {
    // Nudge the phone to raise its "restore listening" prompt, so the tap the parent is
    // about to be told about is actually available to them.
    hub.sendToDevice(childDevice.id, out.rearmRequest({ reason: 'audio_unavailable' }));
    throw httpError(
      409,
      'Listening is unavailable on that phone. It needs one tap on the notification there — Android requires it after a restart.'
    );
  }

  // Retry on the vanishingly unlikely collision with a live session rather than a 500.
  let shortId = null;
  for (let attempt = 0; attempt < 5; attempt++) {
    const candidate = mintShortId();
    if (hub.audioSessions.has(candidate)) continue;

    try {
      await prisma.audioSession.create({
        data: {
          shortId: candidate,
          childDeviceId: childDevice.id,
          startedBy: startedByDeviceId ?? null,
          codec: 'pending',
          sampleRate: 16000,
        },
      });
      shortId = candidate;
      break;
    } catch (e) {
      if (e.code !== 'P2002') throw e; // unique violation → try another id
    }
  }
  if (shortId === null) throw httpError(500, 'Could not allocate an audio session.');

  const session = hub.openAudioSession({
    shortId,
    childDeviceId: childDevice.id,
    accountId,
    codec: 'pending',
  });
  session.maxSessionSec = limits.maxSessionSec;
  session.deadline = Date.now() + limits.maxSessionSec * 1000;

  const delivered = hub.sendToDevice(
    childDevice.id,
    out.audioRequest({
      session_id: shortId,
      // Ordered preference. The child probes what its encoder actually supports and
      // falls back down this list — MediaCodec's AAC path is exercised by every voice
      // recorder on the platform, so it leads.
      codec_preference: ['aac_adts', 'opus', 'pcm_s16le'],
      sample_rate: 16000,
      channels: 1,
      frame_ms: 64,
      max_kbps: 32,
      expires_at: Date.now() + 10_000,
    })
  );

  if (!delivered) {
    // The device dropped between the online check and here.
    await endSession(shortId, 'disconnect');
    throw httpError(409, 'That phone disconnected. Try again.');
  }

  await audit.write({
    accountId,
    deviceId: childDevice.id,
    actor: `parent:${startedByDeviceId ?? 'unknown'}`,
    action: 'audio.start',
    detail: { session_id: shortId, max_session_sec: limits.maxSessionSec },
  });

  log.info(`session ${shortId} started for child ${childDevice.id}`);
  return { shortId, codec: 'pending', joined: false };
}

/** Add a parent to a live session. Returns the session, or null if it has ended. */
function subscribe(shortId, parentConn) {
  const session = hub.subscribeAudio(shortId, parentConn);
  if (session) {
    log.info(`parent ${parentConn.deviceId} subscribed to session ${shortId}`);
  }
  return session;
}

/**
 * End a session.
 *
 * Delegates entirely to the hub, which fires `onAudioSessionClosed` and so writes the
 * bookkeeping. Calling this for a session that has already ended is a no-op — the hub's
 * teardown path and a parent's explicit stop both reach here for the same session
 * without coordination.
 */
function endSession(shortId, reason) {
  return hub.closeAudioSession(shortId, reason);
}

/**
 * The database half of ending a session.
 *
 * Only ever reached through the hub hook, so there is exactly one writer and no path
 * that closes a session without recording it.
 */
async function markEnded(session, reason) {
  try {
    await prisma.audioSession.update({
      where: { shortId: session.shortId },
      data: {
        endedAt: new Date(),
        endReason: reason,
        framesUplink: BigInt(session.frames ?? 0),
        bytesUplink: BigInt(session.bytes ?? 0),
      },
    });
    log.info(
      `session ${session.shortId} ended (${reason}) — ` +
        `${session.frames} frames, ${session.bytes} bytes relayed`
    );
  } catch (e) {
    // A session whose row was never created (the device vanished mid-setup) has nothing
    // to update. Not worth failing a teardown over.
    log.warn(`could not record the end of session ${session.shortId}: ${e.message}`);
  }
}

/** Connect the service to the hub. Called once at startup. */
function register() {
  hub.onAudioSessionClosed = (session, reason) => {
    markEnded(session, reason).catch((e) =>
      log.warn(`audio teardown failed for ${session.shortId}: ${e.message}`)
    );
  };
}

/** The child has configured its encoder; record the codec it settled on. */
async function markReady(shortId, { codec, sampleRate, channels }) {
  const session = hub.audioSessions.get(shortId);
  if (session) {
    session.codec = codec;
    session.sampleRate = sampleRate;
    session.channels = channels;
  }

  await prisma.audioSession
    .update({ where: { shortId }, data: { codec, sampleRate } })
    .catch((e) => log.warn(`could not record the codec for ${shortId}: ${e.message}`));

  return session ?? null;
}

/**
 * Relay one uplink frame from the child to everyone listening.
 *
 * The payload is forwarded byte for byte; the server has no codec and never inspects it.
 * Sequence gaps are counted rather than corrected — the transport is TCP, so a gap means
 * the *child* dropped a frame because it could not keep up, which is worth surfacing to
 * a listener rather than hiding.
 */
function relayFrame(shortId, childDeviceId, buf) {
  return hub.relayAudio(shortId, childDeviceId, buf);
}

/** Sessions belonging to a family, for the parent UI and the admin page. */
async function recentFor(childDeviceId, limit = 20) {
  return prisma.audioSession.findMany({
    where: { childDeviceId },
    orderBy: { startedAt: 'desc' },
    take: limit,
  });
}

module.exports = {
  register,
  startSession,
  subscribe,
  endSession,
  markReady,
  relayFrame,
  recentFor,
  COMMANDS,
};
