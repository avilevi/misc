'use strict';

const express = require('express');
const { logger } = require('../lib/log');
const { safeEqual } = require('../lib/tokens');
const { asyncHandler, httpError } = require('../lib/http');
const stats = require('../services/stats');
const adminPage = require('../adminPage');

const log = logger('admin');
const router = express.Router();

/**
 * The admin surface is **off unless credentials are configured**.
 *
 * Fails closed on purpose. This page lists every family, every child's device and
 * location, and who is connected — the most sensitive view in the system. A missing
 * ADMIN_PASSWORD should mean "nobody can see this", never "everybody can".
 */
function requirement() {
  const user = process.env.ADMIN_USER;
  const password = process.env.ADMIN_PASSWORD;
  return user && password ? { user, password } : null;
}

function requireAdmin(req, res, next) {
  const creds = requirement();
  if (!creds) {
    return next(
      httpError(
        503,
        'Admin is disabled. Set ADMIN_USER and ADMIN_PASSWORD in server/.env to enable it.'
      )
    );
  }

  const header = req.headers.authorization || '';
  if (!header.startsWith('Basic ')) {
    res.setHeader('WWW-Authenticate', 'Basic realm="Warden admin", charset="UTF-8"');
    return next(httpError(401, 'Authentication required'));
  }

  let decoded;
  try {
    decoded = Buffer.from(header.slice(6), 'base64').toString('utf8');
  } catch {
    return next(httpError(401, 'Malformed credentials'));
  }

  const separator = decoded.indexOf(':');
  const user = separator === -1 ? decoded : decoded.slice(0, separator);
  const password = separator === -1 ? '' : decoded.slice(separator + 1);

  // Constant-time, and both halves checked even if the first fails, so the response
  // time doesn't reveal whether the username was right.
  const userOk = safeEqual(user, creds.user);
  const passOk = safeEqual(password, creds.password);
  if (!userOk || !passOk) {
    log.warn(`failed admin login from ${req.ip}`);
    res.setHeader('WWW-Authenticate', 'Basic realm="Warden admin", charset="UTF-8"');
    return next(httpError(401, 'Invalid credentials'));
  }

  next();
}

/**
 * Whether admin is enabled at all, without needing credentials.
 *
 * Declared above the auth wall so it can answer that question. It reveals only whether
 * the feature is on, which is not sensitive, and it makes "the page 401s" debuggable
 * from a terminal without guessing at the password.
 */
router.get('/health', (req, res) => {
  res.json({ enabled: requirement() !== null });
});

router.use(requireAdmin);

router.get(
  '/api/stats',
  asyncHandler(async (req, res) => {
    res.json(await stats.collect());
  })
);

router.get(
  '/',
  asyncHandler(async (req, res) => {
    const data = await stats.collect();
    // Default on, pausable — an admin page that keeps re-rendering while you read it is
    // its own kind of annoying, so the pause is one click.
    data.autoRefresh = req.query.refresh !== '0';

    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.setHeader('Cache-Control', 'no-store');
    res.send(adminPage.render(data));
  })
);

module.exports = router;
