'use strict';

require('dotenv').config();

/** Read a required env var, failing loudly at boot rather than at first use. */
function required(name) {
  const v = process.env[name];
  if (!v || v === 'CHANGE_ME' || v === 'CHANGE_ME_64_HEX_CHARS') {
    console.error(`[config] FATAL: ${name} is missing or still set to the placeholder.`);
    console.error('[config] Copy .env.example to .env and fill it in.');
    process.exit(1);
  }
  return v;
}

function num(name, fallback) {
  const v = process.env[name];
  if (v === undefined || v === '') return fallback;
  const n = Number(v);
  if (!Number.isFinite(n)) {
    console.error(`[config] FATAL: ${name} must be a number, got "${v}".`);
    process.exit(1);
  }
  return n;
}

const config = {
  env: process.env.NODE_ENV || 'development',
  port: num('PORT', 8000),
  logLevel: process.env.LOG_LEVEL || 'info',

  databaseUrl: required('DATABASE_URL'),
  jwtSecret: required('JWT_SECRET'),

  accessTtlMin: num('ACCESS_TTL_MIN', 30),
  refreshTtlDays: num('REFRESH_TTL_DAYS', 30),
  pairingCodeTtlMin: num('PAIRING_CODE_TTL_MIN', 15),

  commandTtlSec: num('COMMAND_TTL_SEC', 120),

  locationRetentionDays: num('LOCATION_RETENTION_DAYS', 30),
  commandRetentionDays: num('COMMAND_RETENTION_DAYS', 7),
  auditRetentionDays: num('AUDIT_RETENTION_DAYS', 180),

  audioMaxSessionSec: num('AUDIO_MAX_SESSION_SEC', 300),

  publicBaseUrl: process.env.PUBLIC_BASE_URL || 'http://localhost:8000',

  // ── WebSocket tuning ──────────────────────────────────────────────────────
  // Cloudflare / cloudflared / OkHttp drop idle sockets at ~15-20s of silence, so the
  // protocol-level ping must be well under that. The app-level ping/pong is separate
  // and exists so the client can measure RTT and the server can reap dead peers
  // without waiting for a TCP FIN that may never arrive.
  wsPingIntervalMs: 20_000,
  wsReapAfterMs: 90_000,
  helloTimeoutMs: 5_000,
  heartbeatIntervalS: 25,
};

module.exports = config;
