'use strict';

const jwt = require('jsonwebtoken');
const config = require('../config');

/**
 * Access tokens are short-lived JWTs identifying a parent Account.
 *   sub = account id, typ = 'access'
 *
 * Child devices do NOT get JWTs — they authenticate with an opaque device token
 * that is looked up by hash. See middleware/auth.js.
 */
function signAccessToken(account) {
  return jwt.sign(
    { sub: String(account.id), typ: 'access', email: account.email },
    config.jwtSecret,
    { expiresIn: `${config.accessTtlMin}m` }
  );
}

/** Returns the decoded payload, or null if invalid/expired. Never throws. */
function verifyAccessToken(token) {
  try {
    const payload = jwt.verify(token, config.jwtSecret);
    if (payload.typ !== 'access') return null;
    return payload;
  } catch {
    return null;
  }
}

function accessTtlSeconds() {
  return config.accessTtlMin * 60;
}

module.exports = { signAccessToken, verifyAccessToken, accessTtlSeconds };
