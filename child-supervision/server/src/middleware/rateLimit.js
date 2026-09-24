'use strict';

const { httpError } = require('../lib/http');

/**
 * Fixed-window rate limiting, in process.
 *
 * In memory and therefore per-process, which is correct here because the server
 * deliberately runs as a single process — the WebSocket hub has the same constraint.
 * If that ever changes, this needs to move to Redis or it silently becomes N times
 * more permissive.
 *
 * This is the real defence for the pairing endpoint. A per-code attempt counter cannot
 * work there: a wrong guess names a code that does not exist, so there is no row to
 * charge the attempt to. Limiting by caller is the only control that actually applies.
 *
 * It is a blunt instrument — a shared NAT gets one bucket — which is an acceptable
 * trade for a service with one family on it. It exists to stop a script, not a
 * determined distributed attacker.
 */
// Every limiter ever constructed, so a test can reset them all between cases. Without
// this, a test that deliberately exhausts a bucket would leak a 429 into every
// subsequent test in the same process.
const instances = [];

function resetAllLimiters() {
  for (const limiter of instances) limiter._reset();
}

function rateLimit({ windowMs, max, message, keyGenerator }) {
  const buckets = new Map();

  // Sweep expired buckets so a long-running process doesn't accumulate one entry per
  // address it has ever seen.
  const sweeper = setInterval(() => {
    const now = Date.now();
    for (const [key, bucket] of buckets) {
      if (now >= bucket.resetAt) buckets.delete(key);
    }
  }, windowMs);
  sweeper.unref?.();

  function middleware(req, res, next) {
    const key = keyGenerator ? keyGenerator(req) : defaultKey(req);
    const now = Date.now();

    let bucket = buckets.get(key);
    if (!bucket || now >= bucket.resetAt) {
      bucket = { count: 0, resetAt: now + windowMs };
      buckets.set(key, bucket);
    }

    bucket.count += 1;

    const remaining = Math.max(0, max - bucket.count);
    res.setHeader('X-RateLimit-Limit', String(max));
    res.setHeader('X-RateLimit-Remaining', String(remaining));
    res.setHeader('X-RateLimit-Reset', String(Math.ceil(bucket.resetAt / 1000)));

    if (bucket.count > max) {
      const retryAfterSec = Math.max(1, Math.ceil((bucket.resetAt - now) / 1000));
      res.setHeader('Retry-After', String(retryAfterSec));
      return next(httpError(429, message ?? 'Too many attempts. Try again shortly.'));
    }

    next();
  }

  /** Test seam — lets a test reset between cases without reaching into the closure. */
  middleware._reset = () => buckets.clear();

  instances.push(middleware);
  return middleware;
}

function defaultKey(req) {
  // trust proxy is set to 1 hop in app.js, so req.ip is the real client behind
  // cloudflared rather than the tunnel's address.
  return req.ip ?? req.socket?.remoteAddress ?? 'unknown';
}

module.exports = { rateLimit, resetAllLimiters };
