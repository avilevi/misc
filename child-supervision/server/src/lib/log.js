'use strict';

const config = require('../config');

const LEVELS = { error: 0, warn: 1, info: 2, debug: 3 };
const threshold = LEVELS[config.logLevel] ?? LEVELS.info;

/**
 * Truncate anything that looks like a credential before it reaches a log line.
 * Tokens in logs are how a self-hosted service leaks itself.
 */
function redact(value) {
  if (typeof value !== 'string') return value;
  if (value.length <= 12) return value;
  return `${value.slice(0, 6)}…${value.slice(-4)} (${value.length}c)`;
}

function emit(level, tag, msg, extra) {
  if (LEVELS[level] > threshold) return;
  const line = `${new Date().toISOString()} [${level.toUpperCase()}] ${tag}: ${msg}`;
  const out = level === 'error' ? console.error : level === 'warn' ? console.warn : console.log;
  if (extra !== undefined) out(line, extra);
  else out(line);
}

/** Per-module logger. The tag is the module name, mirroring the Android side's TAG. */
function logger(tag) {
  return {
    error: (m, e) => emit('error', tag, m, e),
    warn: (m, e) => emit('warn', tag, m, e),
    info: (m, e) => emit('info', tag, m, e),
    debug: (m, e) => emit('debug', tag, m, e),
    redact,
  };
}

module.exports = { logger, redact };
