'use strict';

const WebSocket = require('ws');
const config = require('../config');
const { logger } = require('../lib/log');
const { CLOSE, out, deviceView } = require('./protocol');
const audioFrame = require('../lib/audioFrame');

const log = logger('hub');

/**
 * One live socket.
 *
 * `watching` is the set of child device ids a parent has subscribed to. It is
 * explicit rather than account-wide on purpose: a second parent device that never
 * opened a stream must not silently start receiving one.
 */
class Connection {
  constructor({ deviceId, accountId, role, ws }) {
    this.deviceId = deviceId;
    this.accountId = accountId;
    this.role = role;
    this.ws = ws;
    this.connectedAt = Date.now();
    this.lastPongAt = Date.now();
    this.watching = new Set();
    this.closed = false;
  }

  send(envelope) {
    if (this.closed || this.ws.readyState !== WebSocket.OPEN) return false;
    try {
      this.ws.send(JSON.stringify(envelope));
      return true;
    } catch (e) {
      log.warn(`send to ${this.deviceId} failed: ${e.message}`);
      return false;
    }
  }

  sendBinary(buf) {
    if (this.closed || this.ws.readyState !== WebSocket.OPEN) return false;
    try {
      this.ws.send(buf, { binary: true });
      return true;
    } catch (e) {
      log.warn(`binary send to ${this.deviceId} failed: ${e.message}`);
      return false;
    }
  }

  close(code, reason) {
    this.closed = true;
    try {
      this.ws.close(code, reason);
    } catch {
      /* already gone */
    }
  }
}

/**
 * In-memory connection registry.
 *
 * Single-process only. Running uvicorn-style multi-worker would silently break routing —
 * the Dockerfile starts exactly one node process, and DEPLOY.md says so.
 */
class Hub {
  constructor() {
    /** @type {Map<string, Connection>} deviceId → connection */
    this.byDevice = new Map();
    /** @type {Map<number, Set<string>>} accountId → deviceIds currently connected */
    this.byAccount = new Map();
    /** @type {Map<number, object>} shortId → live audio session */
    this.audioSessions = new Map();
    /** Called by the hub when a connection is registered/unregistered, to touch the DB. */
    this.onPresenceChange = null;
  }

  // ── Registration ──────────────────────────────────────────────────────────

  register(conn) {
    const existing = this.byDevice.get(conn.deviceId);
    if (existing && existing !== conn) {
      // Server keeps the newest socket. The old one is told why so the client
      // doesn't sit in a reconnect loop fighting its own other instance.
      log.info(`superseding older connection for device ${conn.deviceId}`);
      existing.close(CLOSE.SUPERSEDED, 'superseded by a newer connection');
    }

    this.byDevice.set(conn.deviceId, conn);

    if (!this.byAccount.has(conn.accountId)) this.byAccount.set(conn.accountId, new Set());
    this.byAccount.get(conn.accountId).add(conn.deviceId);

    log.info(`${conn.role} ${conn.deviceId} connected (account ${conn.accountId})`);
    this.onPresenceChange?.(conn, true);
    this.fanOutPresence(conn.accountId, conn, 'online');
    return conn;
  }

  /**
   * Remove a connection.
   *
   * Only removes it if the registered connection is *this* one. Without that guard a
   * late `unregister` from a socket that was already superseded would evict the new,
   * healthy connection — the classic bug in this pattern.
   */
  unregister(conn, reason = 'closed') {
    conn.closed = true;

    const current = this.byDevice.get(conn.deviceId);
    if (current === conn) {
      this.byDevice.delete(conn.deviceId);
      this.byAccount.get(conn.accountId)?.delete(conn.deviceId);
      log.info(`${conn.role} ${conn.deviceId} disconnected (${reason})`);
      this.onPresenceChange?.(conn, false);
      this.fanOutPresence(conn.accountId, conn, 'offline');
    }

    this.teardownAudioFor(conn);
  }

  // ── Queries ───────────────────────────────────────────────────────────────

  isOnline(deviceId) {
    return this.byDevice.has(deviceId);
  }

  get(deviceId) {
    return this.byDevice.get(deviceId) ?? null;
  }

  /** Every currently-connected parent connection for an account. */
  parentsOf(accountId) {
    const ids = this.byAccount.get(accountId);
    if (!ids) return [];
    const out = [];
    for (const id of ids) {
      const c = this.byDevice.get(id);
      if (c && c.role === 'parent') out.push(c);
    }
    return out;
  }

  // ── Sending ───────────────────────────────────────────────────────────────

  /** Returns false when the device isn't connected — callers leave the work queued. */
  sendToDevice(deviceId, envelope) {
    const conn = this.byDevice.get(deviceId);
    if (!conn) return false;
    return conn.send(envelope);
  }

  broadcastToAccount(accountId, envelope, { exclude = null, role = null } = {}) {
    let sent = 0;
    for (const conn of this.parentsOf(accountId)) {
      if (conn === exclude) continue;
      if (role && conn.role !== role) continue;
      if (conn.send(envelope)) sent++;
    }
    return sent;
  }

  /** Push a presence transition about `subject` to every other parent in its account. */
  fanOutPresence(accountId, subject, event) {
    if (subject.role !== 'child' && event !== 'state') {
      // Parents don't need to know about other parents' phones coming and going.
      return;
    }
    const payload = out.peerStatus({
      event,
      device_id: subject.deviceId,
      online: event === 'online',
      mic_ready: subject.micReady ?? undefined,
    });
    this.broadcastToAccount(accountId, payload, { exclude: subject });
  }

  /** Push a full device snapshot (state changed: battery, mic_ready, last fix, …). */
  pushDeviceState(accountId, device, excludeDeviceId = null) {
    const conn = this.byDevice.get(device.id);
    const payload = out.peerStatus({
      event: 'state',
      device: deviceView(device, Boolean(conn)),
    });
    for (const parent of this.parentsOf(accountId)) {
      if (parent.deviceId === excludeDeviceId) continue;
      parent.send(payload);
    }
  }

  // ── Reaping ───────────────────────────────────────────────────────────────

  /**
   * Close connections that have stopped answering pings. Without this a socket that
   * died without a FIN (tunnel restart, carrier NAT timeout) would keep the device
   * showing as online forever.
   */
  reap() {
    const cutoff = Date.now() - config.wsReapAfterMs;
    for (const conn of this.byDevice.values()) {
      if (conn.lastPongAt < cutoff) {
        log.warn(`reaping stale connection ${conn.deviceId}`);
        conn.close(CLOSE.SERVER_ERROR, 'heartbeat timeout');
        this.unregister(conn, 'heartbeat timeout');
      }
    }
  }

  // ── Audio sessions ────────────────────────────────────────────────────────

  /**
   * A live audio session: the child producing frames plus the parents that asked for
   * them. `subscribers` is explicit, so a parent who never opened the stream never
   * receives audio.
   */
  openAudioSession({ shortId, childDeviceId, accountId, codec }) {
    const session = {
      shortId,
      childDeviceId,
      accountId,
      codec,
      subscribers: new Set(),
      startedAt: Date.now(),
      frames: 0,
      bytes: 0,
      deadline: Date.now() + config.audioMaxSessionSec * 1000,
    };
    this.audioSessions.set(shortId, session);
    return session;
  }

  subscribeAudio(shortId, parentConn) {
    const session = this.audioSessions.get(shortId);
    if (!session) return null;
    session.subscribers.add(parentConn);
    return session;
  }

  /** Relay a binary frame from the child to every subscriber. Returns bytes relayed. */
  relayAudio(shortId, fromDeviceId, buf) {
    const session = this.audioSessions.get(shortId);
    if (!session) return 0;
    if (session.childDeviceId !== fromDeviceId) {
      log.warn(`audio frame for session ${shortId} from wrong device ${fromDeviceId}`);
      return 0;
    }

    session.frames++;
    // Audio bytes, not wire bytes: the 20-byte header is fixed per-frame overhead and
    // counting it would make "how much was listened to" wrong by 20 bytes a frame — a
    // 60% error at these frame sizes.
    session.bytes += Math.max(0, buf.length - audioFrame.HEADER_BYTES);

    // Flip the direction byte on the way out. The payload is untouched — the server has
    // no codec and must never need one — but the header should describe the frame from
    // the receiver's point of view, so a listener can tell audio apart from its own
    // echo if a routing bug ever sends one back.
    const outbound = audioFrame.withDirection(buf, audioFrame.DIRECTION_DOWNLINK);

    let relayed = 0;
    for (const parent of session.subscribers) {
      if (parent.sendBinary(outbound)) relayed++;
    }
    return relayed;
  }

  closeAudioSession(shortId, reason) {
    const session = this.audioSessions.get(shortId);
    if (!session) return null;
    this.audioSessions.delete(shortId);

    const payload = out.audioStop({ session_id: shortId, reason });
    this.sendToDevice(session.childDeviceId, payload);
    for (const parent of session.subscribers) parent.send(payload);

    // Everything that ends a session goes through here — an explicit stop, a timeout,
    // the child disconnecting, the parent disconnecting — so this is the one place the
    // database can be told. The service registers it at startup.
    this.onAudioSessionClosed?.(session, reason);

    return session;
  }

  /** Drop any session involving this connection — used on disconnect. */
  teardownAudioFor(conn) {
    for (const [shortId, session] of [...this.audioSessions]) {
      const isChild = session.childDeviceId === conn.deviceId;
      const isSub = session.subscribers.has(conn);
      if (isChild || isSub) {
        session.subscribers.delete(conn);
        // The child going away ends the session outright; one parent leaving doesn't.
        if (isChild || session.subscribers.size === 0) {
          this.closeAudioSession(shortId, 'disconnect');
        }
      }
    }
  }

  /** Sessions past their cap. Called on a timer. */
  expireAudioSessions() {
    const now = Date.now();
    for (const [shortId, session] of [...this.audioSessions]) {
      if (now > session.deadline) this.closeAudioSession(shortId, 'timeout');
    }
  }

  stats() {
    return {
      connections: this.byDevice.size,
      accounts: this.byAccount.size,
      audioSessions: this.audioSessions.size,
    };
  }
}

// A single process-wide instance. Exported from this module rather than created in the
// websocket endpoint so that services can reach it without importing the endpoint —
// which would be a require cycle (endpoint → services → endpoint).
const hub = new Hub();

module.exports = { Hub, Connection, hub };
