'use strict';

const { WebSocketServer, WebSocket } = require('ws');
const config = require('../config');
const prisma = require('../lib/prisma');
const { logger } = require('../lib/log');
const { sha256 } = require('../lib/tokens');
const { verifyAccessToken } = require('../lib/jwt');
const { CLOSE, C2S, S2C, COMMANDS, parseInbound, out } = require('./protocol');
const { hub, Connection } = require('./hub');
const audioFrame = require('../lib/audioFrame');
const locations = require('../services/locations');
const audio = require('../services/audio');
const commands = require('../services/commands');
const presence = require('../services/presence');
const devices = require('../services/devices');
const audit = require('../services/audit');

const log = logger('ws');

// A location_batch of 500 points as JSON is comfortably under this; audio never comes
// through here at all. The cap exists so one client can't make the server allocate
// arbitrarily.
const MAX_PAYLOAD = 256 * 1024;

/**
 * Attach the WebSocket endpoint to the HTTP server.
 *
 * One endpoint for both roles; the role comes from the token presented in the first
 * message. Authenticating on the first *message* rather than a query param is
 * deliberate — query strings end up in access logs and proxy logs, and this connection
 * is remote control of a child's phone.
 */
function setupWebSocket(server) {
  // Wired here rather than in server.js so that every path which sets up the socket
  // layer gets it — including the test harness, which builds the app directly. Left in
  // server.js, sessions ended by a disconnect would silently never be recorded, and the
  // only symptom would be missing rows in a table nobody reads until they need it.
  audio.register();

  const wss = new WebSocketServer({ server, path: '/ws', maxPayload: MAX_PAYLOAD });

  wss.on('connection', (ws, req) => {
    handleConnection(ws, req);
  });

  /**
   * Every periodic task runs through here.
   *
   * A timer body that throws takes down the entire process — killing every connected
   * device — which is wildly disproportionate to a bug in a maintenance loop. Each
   * tick is isolated so the worst case is one skipped pass.
   */
  function every(ms, name, fn) {
    const timer = setInterval(() => {
      try {
        fn();
      } catch (e) {
        log.error(`${name} tick failed (continuing): ${e.message}`, e);
      }
    }, ms);
    timer.unref?.();
    return timer;
  }

  // Protocol-level pings keep every hop in the path — OkHttp, cloudflared, Cloudflare —
  // from treating the socket as idle and dropping it at ~15-20s of silence.
  const pingTimer = every(config.wsPingIntervalMs, 'ws-ping', () => {
    for (const conn of hub.byDevice.values()) {
      if (conn.closed) continue;
      if (conn.ws?.readyState !== WebSocket.OPEN) continue;
      try {
        conn.ws.ping();
      } catch {
        /* the reap pass will collect it */
      }
    }
  });

  const reapTimer = every(30_000, 'ws-reap', () => hub.reap());
  const audioTimer = every(5_000, 'audio-expiry', () => hub.expireAudioSessions());

  wss.on('close', () => {
    clearInterval(pingTimer);
    clearInterval(reapTimer);
    clearInterval(audioTimer);
  });

  log.info('websocket endpoint ready at /ws');
  return wss;
}

function handleConnection(ws, req) {
  const state = {
    authed: false,
    conn: null,
    device: null,
    role: null,
  };

  const helloTimer = setTimeout(() => {
    if (!state.authed) {
      log.warn('closing connection: no hello within timeout');
      safeClose(ws, CLOSE.NO_HELLO, 'hello not received in time');
    }
  }, config.helloTimeoutMs);

  ws.on('pong', () => {
    if (state.conn) state.conn.lastPongAt = Date.now();
  });

  ws.on('message', async (data, isBinary) => {
    try {
      if (isBinary) return onBinaryFrame(state, data);
      if (!state.authed) return onPreAuthMessage(ws, state, data, helloTimer);
      return onAuthedMessage(state, data);
    } catch (e) {
      log.error(`unhandled error in message handler: ${e.message}`, e);
      if (state.conn) {
        state.conn.send(out.error('internal_error', 'server error', null, false));
      }
    }
  });

  ws.on('close', (code) => {
    clearTimeout(helloTimer);
    // A throw here would be an uncaught exception in a socket callback, which brings
    // down the process and drops every other connected device with it.
    try {
      if (state.conn) hub.unregister(state.conn, `close ${code}`);
    } catch (e) {
      log.error(`unregister failed for close ${code}: ${e.message}`, e);
    }
  });

  ws.on('error', (e) => {
    log.warn(`socket error: ${e.message}`);
  });

  // Nothing else is accepted before `hello` — no grace period, no partially-trusted state.
}

// ── Handshake ─────────────────────────────────────────────────────────────────

async function onPreAuthMessage(ws, state, data, helloTimer) {
  let json;
  try {
    json = JSON.parse(data);
  } catch {
    return safeClose(ws, CLOSE.AUTH_FAILED, 'first frame must be a JSON hello');
  }

  if (json?.t !== C2S.HELLO) {
    return safeClose(ws, CLOSE.AUTH_FAILED, 'first message must be hello');
  }

  // The client's claimed role only selects which schema to validate against. It grants
  // nothing: a child claim still has to match a device token hash, and a parent claim
  // still has to carry a signed JWT.
  const claimedRole = json?.d?.role;
  if (claimedRole !== 'child' && claimedRole !== 'parent') {
    return safeClose(ws, CLOSE.AUTH_FAILED, 'hello must declare role child or parent');
  }

  const parsed = parseInbound(data, claimedRole);
  if (!parsed.ok) {
    return safeClose(ws, CLOSE.AUTH_FAILED, parsed.message);
  }

  const payload = parsed.payload;

  try {
    if (claimedRole === 'child') {
      const device = await authenticateChild(payload);
      if (!device) {
        log.warn('child handshake refused: invalid device token');
        await audit.write({
          actor: 'server',
          action: 'device.auth_failed',
          detail: { reason: 'bad device token' },
        });
        return safeClose(ws, CLOSE.AUTH_FAILED, 'invalid device token');
      }
      await completeHandshake({ ws, state, device, role: 'child', hello: payload, helloTimer });
    } else {
      const accountId = authenticateParent(payload);
      if (!accountId) {
        // The single most likely cause in normal use: the parent's access token expired
        // after 30 minutes and the app tried to reconnect with the stale one.
        log.warn('parent handshake refused: invalid or expired access token');
        return safeClose(ws, CLOSE.AUTH_FAILED, 'invalid or expired token');
      }
      const device = await devices.upsertParentDevice(accountId, payload);
      await completeHandshake({ ws, state, device, role: 'parent', hello: payload, helloTimer, accountId });
    }
  } catch (e) {
    log.error(`handshake failed: ${e.message}`, e);
    safeClose(ws, CLOSE.SERVER_ERROR, 'handshake failed');
  }
}

/** Child devices authenticate by opaque token, looked up by hash. Never a JWT. */
async function authenticateChild(payload) {
  const device = await prisma.device.findUnique({
    where: { tokenHash: sha256(payload.token) },
  });
  if (!device || device.revokedAt) return null;
  return device;
}

/** Returns the account id from a valid access token, or null. */
function authenticateParent(payload) {
  const claims = verifyAccessToken(payload.token);
  if (!claims) return null;
  const id = Number(claims.sub);
  return Number.isInteger(id) ? id : null;
}

async function completeHandshake({ ws, state, device, role, hello, helloTimer, accountId }) {
  clearTimeout(helloTimer);

  const familyId = accountId ?? device.accountId;

  const conn = new Connection({ deviceId: device.id, accountId: familyId, role, ws });
  conn.micReady = device.micReady;
  state.conn = conn;
  state.device = device;
  state.role = role;
  state.authed = true;

  // Child devices report their capability set on every connect, so the parent always
  // has a truthful mic_ready rather than a stale one from before a reboot.
  if (role === 'child') {
    await prisma.device.update({
      where: { id: device.id },
      data: {
        lastSeenAt: new Date(),
        micReady: hello.mic_ready ?? device.micReady,
        micState: hello.mic_state ?? device.micState,
        callCapture: hello.call_capture ?? device.callCapture,
        fgsTypes: hello.fgs_types ?? device.fgsTypes,
        batteryPct: hello.battery_pct ?? device.batteryPct,
        isCharging: hello.is_charging ?? device.isCharging,
        screenOn: hello.screen_on ?? device.screenOn,
        appVersion: hello.app_version ?? device.appVersion,
        sdkInt: hello.sdk_int ?? device.sdkInt,
        model: hello.model ?? device.model,
      },
    });
    conn.micReady = hello.mic_ready ?? device.micReady;
    conn.micState = hello.mic_state ?? device.micState;
    conn.callCapture = hello.call_capture ?? device.callCapture;
  }

  hub.register(conn);

  const settings = role === 'child' ? await getSettings(device.id) : null;
  const peers = await presence.snapshot(familyId);

  const ack = {
    session_id: conn.connectedAt,
    server_time: Date.now(),
    device_id: device.id,
    account_id: familyId,
    role,
    heartbeat_interval_s: config.heartbeatIntervalS,
    settings,
    peers,
  };

  // A child that reconnects picks up anything still pending, right here.
  if (role === 'child') {
    ack.pending_commands = await commands.pendingFor(device.id);
  }

  conn.send(out.helloAck(ack, hello?.id ?? null));
  log.info(`${role} ${device.id} ready (${ack.pending_commands?.length ?? 0} pending commands)`);
}

async function getSettings(deviceId) {
  const s = await prisma.deviceSetting.findUnique({ where: { deviceId } });
  if (!s) return { location_interval_sec: 30, location_min_distance_m: 25, audio_allowed: true };
  return {
    location_interval_sec: s.locationIntervalSec,
    location_min_distance_m: s.locationMinDistanceM,
    audio_allowed: s.audioAllowed,
    audio_max_session_sec: s.audioMaxSessionSec,
  };
}

// ── Authenticated dispatch ────────────────────────────────────────────────────

async function onAuthedMessage(state, data) {
  const { conn, role } = state;
  const parsed = parseInbound(data, role);

  if (!parsed.ok) {
    // Unknown types and malformed payloads are survivable: reply and keep the socket,
    // so a newer client against an older server degrades instead of dying.
    conn.send(out.error(parsed.code, parsed.message, parsed.replyTo ?? null, false));
    return;
  }

  const { envelope, payload } = parsed;
  conn.lastPongAt = Date.now();

  const handlers = role === 'child' ? childHandlers : parentHandlers;
  const handler = handlers[envelope.t];
  if (!handler) {
    conn.send(out.error('unsupported_type', `no handler for ${envelope.t}`, envelope.id ?? null));
    return;
  }

  await handler(state, payload, envelope);
}

// ── Child handlers ────────────────────────────────────────────────────────────

const childHandlers = {
  [C2S.PING]: async (state, payload, env) => {
    state.conn.send(out.pong({ ts: payload.ts ?? env.ts ?? Date.now() }, env.id ?? null));
    presence.touch(state.device.id);
  },

  [C2S.LOCATION]: async (state, payload) => {
    const { device } = await locations.ingest(state.device.id, [payload]);
    hub.pushDeviceState(device.accountId, device, state.device.id);
  },

  [C2S.LOCATION_BATCH]: async (state, payload) => {
    const { count, device } = await locations.ingest(state.device.id, payload.points);
    if (count > 0) hub.pushDeviceState(device.accountId, device, state.device.id);
  },

  [C2S.STATE]: async (state, payload) => {
    const device = await prisma.device.update({
      where: { id: state.device.id },
      data: {
        lastSeenAt: new Date(),
        ...(payload.mic_ready !== undefined ? { micReady: payload.mic_ready } : {}),
        ...(payload.mic_state !== undefined ? { micState: payload.mic_state } : {}),
        ...(payload.call_capture !== undefined ? { callCapture: payload.call_capture } : {}),
        ...(payload.fgs_types !== undefined ? { fgsTypes: payload.fgs_types } : {}),
        ...(payload.battery_pct !== undefined ? { batteryPct: payload.battery_pct } : {}),
        ...(payload.is_charging !== undefined ? { isCharging: payload.is_charging } : {}),
        ...(payload.screen_on !== undefined ? { screenOn: payload.screen_on } : {}),
      },
    });
    state.conn.micReady = device.micReady;
    state.conn.micState = device.micState;
    state.conn.callCapture = device.callCapture;
    hub.pushDeviceState(device.accountId, device, state.device.id);
  },

  [C2S.COMMAND_ACK]: async (state, payload) => {
    await commands.ack(payload.command_id, payload.status, payload.result, payload.error);
  },

  [C2S.COMMAND_PROGRESS]: async (state, payload) => {
    // Non-terminal; only worth a log line at this stage.
    log.debug(`command ${payload.command_id} at ${payload.pct}%`);
  },

  [C2S.AUDIO_STOP]: async (state, payload) => {
    // The child saying it stopped (or that it could not start). Ends the session and
    // tells everyone listening, through the same path a parent's stop takes.
    audio.endSession(payload.session_id, payload.reason);
  },

  [C2S.AUDIO_READY]: async (state, payload) => {
    // The encoder is configured. Record what it settled on and tell the listeners —
    // only the listeners, not the whole family: a parent who did not ask to listen
    // should not receive audio events.
    const session = await audio.markReady(payload.session_id, {
      codec: payload.codec,
      sampleRate: payload.sample_rate,
      channels: payload.channels,
    });

    if (!session) {
      log.warn(`audio_ready for unknown session ${payload.session_id}`);
      return;
    }

    const ready = out.audioReady({
      session_id: payload.session_id,
      codec: payload.codec,
      sample_rate: payload.sample_rate,
      channels: payload.channels,
    });
    for (const parent of session.subscribers) parent.send(ready);
  },

  [C2S.EVENT]: async (state, payload) => {
    if (payload.level === 'info') {
      log.info(`child ${state.device.id}: ${payload.code} ${payload.message ?? ''}`);
    } else {
      log.warn(`child ${state.device.id}: ${payload.code} ${payload.message ?? ''}`);
      await audit.write({
        accountId: state.conn.accountId,
        deviceId: state.device.id,
        actor: `child:${state.device.id}`,
        action: `event.${payload.code}`,
        detail: { level: payload.level, message: payload.message },
      });
    }
  },
};

// ── Parent handlers ───────────────────────────────────────────────────────────

const parentHandlers = {
  [C2S.PING]: async (state, payload, env) => {
    state.conn.send(out.pong({ ts: payload.ts ?? env.ts ?? Date.now() }, env.id ?? null));
  },

  [C2S.WATCH]: async (state, payload, env) => {
    // Replaced wholesale rather than merged — the client is asserting its full
    // subscription set, so a device it stopped watching must actually drop off.
    state.conn.watching = new Set(payload.device_ids);
    const peers = await presence.snapshot(state.conn.accountId);
    state.conn.send(
      out.peerStatus({
        event: 'watch_ack',
        device_ids: payload.device_ids,
        peers: peers.filter((p) => state.conn.watching.has(p.device_id) || p.role === 'child'),
      }, env.id ?? null)
    );
  },

  [C2S.COMMAND]: async (state, payload, env) => {
    const target = await prisma.device.findUnique({ where: { id: payload.device_id } });
    if (!target || target.accountId !== state.conn.accountId) {
      state.conn.send(out.error('not_found', 'no such device in your family', env.id ?? null));
      return;
    }
    if (target.role !== 'child') {
      state.conn.send(out.error('bad_request', 'commands target child devices only', env.id ?? null));
      return;
    }

    // Audio is orchestrated here rather than forwarded as a generic command.
    //
    // A listen session is a server-side object with a lifetime, subscribers and a cap —
    // not something the child can start on its own authority. The child is told to
    // produce frames only after the server has decided a session exists.
    if (payload.type === COMMANDS.AUDIO_START) {
      try {
        const started = await audio.startSession({
          childDevice: target,
          startedByDeviceId: state.device.id,
          accountId: state.conn.accountId,
        });
        audio.subscribe(started.shortId, state.conn);

        state.conn.send(
          out.audioReady({
            session_id: started.shortId,
            codec: started.codec,
            joining: started.joined,
          }, env.id ?? null)
        );
      } catch (e) {
        // The service writes these messages for a person — "that phone is not connected
        // right now", "it needs one tap on the notification there" — so they are passed
        // through rather than replaced with something generic.
        state.conn.send(
          out.error(e.code ?? 'audio_failed', e.message, env.id ?? null, false)
        );
      }
      return;
    }

    if (payload.type === COMMANDS.AUDIO_STOP) {
      const stopped = audio.endSession(
        Number(payload.args?.session_id ?? 0),
        'parent_stop'
      );
      state.conn.send(
        out.commandResult({
          command_id: null,
          device_id: target.id,
          type: payload.type,
          status: stopped ? 'acked' : 'failed',
          error: stopped ? null : 'no such session',
        }, env.id ?? null)
      );
      return;
    }

    const result = await commands.createAndDispatch({
      childDeviceId: payload.device_id,
      issuedByDeviceId: state.device.id,
      type: payload.type,
      args: payload.args,
      accountId: state.conn.accountId,
    });

    state.conn.send(
      out.commandResult({
        command_id: result.id,
        device_id: result.deviceId,
        type: result.type,
        status: result.status,
        mic_blocked: result.mic_blocked ?? false,
      }, env.id ?? null)
    );
  },

  [C2S.PRESENCE_QUERY]: async (state, payload, env) => {
    const peers = await presence.snapshot(state.conn.accountId);
    state.conn.send(out.peerStatus({ event: 'presence_snapshot', peers }, env.id ?? null));
  },
};

// ── Binary frames (audio) ─────────────────────────────────────────────────────

/**
 * Binary frames are audio, and only ever uplink from a child.
 *
 * A parent sending binary is either confused or probing, and neither is worth a reply.
 */
function onBinaryFrame(state, data) {
  if (!state.authed || state.role !== 'child') return;

  const frame = audioFrame.parse(data);
  if (!frame.ok) {
    // Logged but not fatal: a phone on a bad connection can produce a torn frame, and
    // dropping one frame is better than dropping the session.
    log.warn(`dropping a bad audio frame from ${state.device.id}: ${frame.reason}`);
    return;
  }

  if (frame.header.direction !== audioFrame.DIRECTION_UPLINK) {
    log.warn(`child ${state.device.id} sent a non-uplink audio frame`);
    return;
  }

  state.conn.lastPongAt = Date.now();
  audio.relayFrame(frame.header.sessionId, state.device.id, data);
}

// ── Helpers ───────────────────────────────────────────────────────────────────

function safeClose(ws, code, reason) {
  // Logged, because these are the closes that happen BEFORE a connection is registered
  // and therefore never reach the hub's connect/disconnect logging.
  //
  // That gap made a real bug invisible: a parent app reconnecting with an expired access
  // token was being refused with 4401 on every attempt, over and over, and the server
  // showed absolutely nothing — the only evidence was an absence of log lines, which
  // looks identical to the client not trying at all.
  log.info(`closing socket: ${code} ${reason}`);
  try {
    ws.close(code, reason);
  } catch {
    /* already closing */
  }
}

module.exports = { setupWebSocket, hub };
