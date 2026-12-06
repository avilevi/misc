'use strict';

const { z } = require('zod');

// ═══════════════════════════════════════════════════════════════════════════════
// Warden WebSocket protocol — the single source of truth.
//
// Every control frame in both directions uses the same envelope:
//
//   { "t": "<type>", "id": "<uuid>", "ts": 1758700000123, "reply_to": null, "d": {…} }
//
//   id        sender-assigned uuid for THIS message
//   ts        sender epoch milliseconds
//   reply_to  the id of the message this responds to, or null
//
// id/reply_to give request/response correlation, which is what lets `command_ack`
// reference the originating command without a second id space.
//
// Audio is NOT sent in these frames. It rides a separate binary socket, so audio
// backpressure can never stall control messages and binary frames need no framing byte.
// ═══════════════════════════════════════════════════════════════════════════════

const PROTOCOL_VERSION = 1;

// The live microphone state, as reported by the child. `mic_ready` says the
// foreground service holds the microphone *type*; `mic_state` says whether the
// microphone is actually free right now. They answer different questions.
const MIC_STATES = ['free', 'in_call', 'in_use'];

// ── Close codes ───────────────────────────────────────────────────────────────
// 4xxx is the private-use range, so these can't be confused with RFC 6455 codes.
const CLOSE = {
  AUTH_FAILED: 4401,   // bad token, or wrong role for the token presented
  REVOKED: 4403,       // device was revoked by a parent
  NO_HELLO: 4408,      // no `hello` within the timeout
  SUPERSEDED: 4429,    // a newer connection for the same device took over
  SERVER_ERROR: 1011,
};

// ── Message types ─────────────────────────────────────────────────────────────
// C2S = client → server, S2C = server → client. Suffixed by the role allowed to send.

const C2S = {
  HELLO: 'hello',
  PING: 'ping',
  // child only
  LOCATION: 'location',
  LOCATION_BATCH: 'location_batch',
  STATE: 'state',
  COMMAND_ACK: 'command_ack',
  COMMAND_PROGRESS: 'command_progress',
  AUDIO_READY: 'audio_ready',
  AUDIO_STOP: 'audio_stop',
  EVENT: 'event',
  // parent only
  WATCH: 'watch',
  COMMAND: 'command',
  PRESENCE_QUERY: 'presence_query',
};

const S2C = {
  HELLO_ACK: 'hello_ack',
  PONG: 'pong',
  ERROR: 'error',
  // to child
  COMMAND: 'command',
  COMMAND_CANCEL: 'command_cancel',
  AUDIO_REQUEST: 'audio_request',
  AUDIO_STOP: 'audio_stop',
  CONFIG: 'config',
  REARM_REQUEST: 'rearm_request',
  // to parent
  PEER_STATUS: 'peer_status',
  COMMAND_RESULT: 'command_result',
  AUDIO_READY: 'audio_ready',
  ALERT: 'alert',
};

// ── Command types ─────────────────────────────────────────────────────────────
const COMMANDS = {
  RINGER_SET_MODE: 'ringer.set_mode',
  RINGER_SET_VOLUME: 'ringer.set_volume',
  AUDIO_START: 'audio.start',
  AUDIO_STOP: 'audio.stop',
  REQUEST_STATE: 'device.request_state',
  REQUEST_LOCATION: 'device.request_location',
  REARM: 'device.rearm',
  SYNC_SETTINGS: 'device.sync_settings',
};

// ── Primitives ────────────────────────────────────────────────────────────────

const idSchema = z.string().min(1).max(64);
const tsSchema = z.number().int().nonnegative();

const latSchema = z.number().min(-90).max(90);
const lonSchema = z.number().min(-180).max(180);

// A phone that has been off for a week still has valid history, so the window is
// generous — but a wildly wrong clock must not be accepted, or it corrupts ordering.
const capturedAtSchema = z
  .number()
  .int()
  .refine((ms) => ms > Date.now() - 7 * 24 * 3600 * 1000, 'captured_at too far in the past')
  .refine((ms) => ms < Date.now() + 5 * 60 * 1000, 'captured_at too far in the future');

const locationPointSchema = z.object({
  captured_at: capturedAtSchema,
  lat: latSchema,
  lon: lonSchema,
  accuracy_m: z.number().nonnegative().max(100_000).optional(),
  altitude_m: z.number().min(-1000).max(20_000).optional(),
  speed_mps: z.number().min(0).max(500).optional(),
  bearing_deg: z.number().min(0).max(360).optional(),
  provider: z.string().max(32).optional(),
  battery_pct: z.number().int().min(0).max(100).optional(),
  is_charging: z.boolean().optional(),
});

// ── Envelope ──────────────────────────────────────────────────────────────────

const envelopeSchema = z.object({
  v: z.number().int().optional().default(PROTOCOL_VERSION),
  t: z.string().min(1).max(48),
  id: idSchema.optional(),
  ts: tsSchema.optional(),
  reply_to: idSchema.nullable().optional(),
  d: z.unknown().optional().default({}),
});

// ── Per-type payload schemas (client → server) ────────────────────────────────
// Every one of these is a deliberate choice about what a device is allowed to claim.
// Anything not listed here is rejected with `unsupported_type` and the socket stays
// open, so a newer client talking to an older server degrades instead of dying.

const childSchemas = {
  // `.nullish()` throughout, not `.optional()`. The Android client builds its hello from
  // a capability snapshot whose values can legitimately be null — a battery read that
  // fails returns null, not a missing key — and it writes them as explicit JSON nulls.
  // With `.optional()` that would fail validation and close the socket with a 4401,
  // which is the worst possible failure mode: a phone that cannot connect at all
  // because it could not read its own battery level.
  [C2S.HELLO]: z.object({
    token: z.string().min(16),
    role: z.literal('child'),
    app_version: z.string().max(32).nullish(),
    sdk_int: z.number().int().min(1).max(100).nullish(),
    model: z.string().max(64).nullish(),
    fgs_types: z.number().int().nullish(),
    mic_ready: z.boolean().nullish(),
    mic_state: z.enum(MIC_STATES).nullish(),
    call_capture: z.boolean().nullish(),
    battery_pct: z.number().int().min(0).max(100).nullish(),
    is_charging: z.boolean().nullish(),
    screen_on: z.boolean().nullish(),
  }),

  [C2S.PING]: z.object({ ts: tsSchema.optional() }).optional().default({}),

  [C2S.LOCATION]: locationPointSchema,

  [C2S.LOCATION_BATCH]: z.object({
    // Capped so one frame can't be used to push an unbounded write.
    points: z.array(locationPointSchema).min(1).max(500),
  }),

  // Nullish for the same reason as hello: the client reports whatever it can read, and
  // "could not read the battery" is a null rather than an omitted key.
  [C2S.STATE]: z
    .object({
      fgs_types: z.number().int().nullish(),
      mic_ready: z.boolean().nullish(),
      mic_state: z.enum(MIC_STATES).nullish(),
      call_capture: z.boolean().nullish(),
      battery_pct: z.number().int().min(0).max(100).nullish(),
      is_charging: z.boolean().nullish(),
      screen_on: z.boolean().nullish(),
      location_enabled: z.boolean().nullish(),
      audio_allowed: z.boolean().nullish(),
    })
    .refine(
      // A null value is still "present" for this purpose — the guard is against a frame
      // that carries no information, not against one carrying a null reading.
      (o) => Object.values(o).some((v) => v !== undefined),
      'state update must carry at least one field'
    ),

  [C2S.COMMAND_ACK]: z.object({
    command_id: z.string().min(1).max(64),
    status: z.enum(['ok', 'error']),
    result: z.unknown().optional(),
    error: z.string().max(512).nullable().optional(),
  }),

  [C2S.COMMAND_PROGRESS]: z.object({
    command_id: z.string().min(1).max(64),
    pct: z.number().int().min(0).max(100),
    note: z.string().max(200).optional(),
  }),

  [C2S.AUDIO_READY]: z.object({
    session_id: z.number().int().nonnegative(),
    codec: z.enum(['aac_adts', 'opus', 'pcm_s16le']),
    sample_rate: z.number().int().min(8000).max(48000),
    channels: z.number().int().min(1).max(2).default(1),
  }),

  [C2S.AUDIO_STOP]: z.object({
    session_id: z.number().int().nonnegative(),
    // `in_call` and `mic_busy` are refusals/terminations caused by the mic being
    // unavailable. `call_blocked` means the accessibility call-capture path was
    // attempted but Android still silenced us. `mic_muted` means the system
    // microphone toggle (or sensor privacy) muted an otherwise free capture.
    // `parent_stop` is what the child echoes when the server ends a session; it
    // used to be rejected here.
    reason: z.enum([
      'child_stop',
      'error',
      'permission_lost',
      'timeout',
      'in_call',
      'mic_busy',
      'call_blocked',
      'mic_muted',
      'parent_stop',
    ]),
  }),

  [C2S.EVENT]: z.object({
    level: z.enum(['info', 'warn', 'error']),
    code: z.string().max(64),
    message: z.string().max(512).optional(),
  }),
};

const parentSchemas = {
  [C2S.HELLO]: z.object({
    token: z.string().min(8),
    role: z.literal('parent'),
    // Stable per-install id so reconnecting on the same phone reuses its Device row
    // instead of creating a duplicate in the family's device list.
    install_id: z.string().min(8).max(64).nullish(),
    app_version: z.string().max(32).nullish(),
    sdk_int: z.number().int().min(1).max(100).nullish(),
    model: z.string().max(64).nullish(),
  }),

  [C2S.PING]: z.object({ ts: tsSchema.optional() }).optional().default({}),

  [C2S.WATCH]: z.object({
    device_ids: z.array(z.string().uuid()).max(64),
  }),

  [C2S.COMMAND]: z.object({
    device_id: z.string().uuid(),
    type: z.enum(Object.values(COMMANDS)),
    args: z.record(z.string(), z.unknown()).optional().default({}),
  }),

  [C2S.PRESENCE_QUERY]: z.object({
    device_ids: z.array(z.string().uuid()).max(64).optional(),
  }),
};

const schemasByRole = { child: childSchemas, parent: parentSchemas };

/**
 * Parse and validate one inbound frame.
 *
 * Returns { ok: true, envelope, payload } or { ok: false, code, message, fatal }.
 * `fatal` distinguishes "we don't understand this message" (survivable — reply with an
 * error and keep the socket) from "this connection is broken" (close it).
 */
function parseInbound(raw, role) {
  let json;
  try {
    json = JSON.parse(raw);
  } catch {
    return { ok: false, code: 'bad_json', message: 'frame is not valid JSON', fatal: false };
  }

  const env = envelopeSchema.safeParse(json);
  if (!env.success) {
    return {
      ok: false,
      code: 'bad_envelope',
      message: env.error.issues.map((i) => `${i.path.join('.')}: ${i.message}`).join('; '),
      fatal: false,
    };
  }

  const envelope = env.data;
  const schema = schemasByRole[role]?.[envelope.t];
  if (!schema) {
    return {
      ok: false,
      code: 'unsupported_type',
      // Reported against the offending message so the client can correlate.
      replyTo: envelope.id ?? null,
      message: `message type "${envelope.t}" is not valid for role "${role}"`,
      fatal: false,
    };
  }

  const payload = schema.safeParse(envelope.d);
  if (!payload.success) {
    return {
      ok: false,
      code: 'bad_payload',
      replyTo: envelope.id ?? null,
      message: payload.error.issues.map((i) => `${i.path.join('.')}: ${i.message}`).join('; '),
      fatal: false,
    };
  }

  return { ok: true, envelope, payload: payload.data };
}

// ── Outbound builders ─────────────────────────────────────────────────────────
// Always go through these so every frame carries a consistent envelope.

const crypto = require('crypto');

function make(type, data, replyTo = null) {
  return {
    v: PROTOCOL_VERSION,
    t: type,
    id: crypto.randomUUID(),
    ts: Date.now(),
    reply_to: replyTo,
    d: data ?? {},
  };
}

const out = {
  helloAck: (data, replyTo) => make(S2C.HELLO_ACK, data, replyTo),
  pong: (data, replyTo) => make(S2C.PONG, data, replyTo),
  error: (code, message, replyTo = null, fatal = false) =>
    make(S2C.ERROR, { code, message, fatal }, replyTo),

  command: (data) => make(S2C.COMMAND, data),
  commandCancel: (data) => make(S2C.COMMAND_CANCEL, data),
  audioRequest: (data) => make(S2C.AUDIO_REQUEST, data),
  // Sent to a parent both when a session starts (with the codec still `pending`) and
  // again once the child reports the encoder it settled on.
  audioReady: (data, replyTo = null) => make(S2C.AUDIO_READY, data, replyTo),
  audioStop: (data) => make(S2C.AUDIO_STOP, data),
  config: (data) => make(S2C.CONFIG, data),
  rearmRequest: (data) => make(S2C.REARM_REQUEST, data),

  peerStatus: (data) => make(S2C.PEER_STATUS, data),
  commandResult: (data) => make(S2C.COMMAND_RESULT, data),
  alert: (data) => make(S2C.ALERT, data),
};

/** Shape a Device row into the compact form parents receive. */
function deviceView(device, online) {
  return {
    device_id: device.id,
    role: device.role,
    label: device.label,
    online: Boolean(online),
    mic_ready: Boolean(device.micReady),
    mic_state: device.micState ?? null,
    call_capture: Boolean(device.callCapture),
    battery_pct: device.batteryPct ?? null,
    is_charging: device.isCharging ?? null,
    last_seen_at: device.lastSeenAt ? device.lastSeenAt.getTime() : null,
    last_lat: device.lastLat ?? null,
    last_lon: device.lastLon ?? null,
    last_loc_at: device.lastLocAt ? device.lastLocAt.getTime() : null,
  };
}

module.exports = {
  PROTOCOL_VERSION,
  CLOSE,
  C2S,
  S2C,
  COMMANDS,
  MIC_STATES,
  parseInbound,
  out,
  deviceView,
  schemasByRole,
};
