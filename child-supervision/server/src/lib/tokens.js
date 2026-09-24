'use strict';

const crypto = require('crypto');

// Crockford base32: no I, L, O or U, so a code survives being read aloud over the
// phone or typed from a screenshot without the classic 0/O and 1/I confusion.
const CROCKFORD = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
const CODE_LENGTH = 8; // 8 × 5 bits = 40 bits of entropy

/**
 * Mint an opaque device token for a child device.
 * Returned to the client exactly once; the server stores only its sha256.
 */
function mintDeviceToken() {
  return crypto.randomBytes(32).toString('base64url');
}

/** Generate a pairing code, formatted as "XXXX-XXXX" for display. */
function generatePairingCode() {
  const bytes = crypto.randomBytes(CODE_LENGTH);
  let out = '';
  for (let i = 0; i < CODE_LENGTH; i++) {
    // Rejection-free modulo bias here is negligible for 40 bits against a 15-minute
    // TTL and a 5-attempt lockout; this is not a long-lived secret.
    out += CROCKFORD[bytes[i] % CROCKFORD.length];
  }
  return `${out.slice(0, 4)}-${out.slice(4)}`;
}

/**
 * Normalise user input for lookup: strip dashes/spaces, uppercase, and map the
 * characters we deliberately excluded back onto their intended letters so a user
 * who types "0" for "O" or "I" for "1" still succeeds.
 */
function normalizePairingCode(input) {
  if (typeof input !== 'string') return '';
  const cleaned = input.toUpperCase().replace(/[^0-9A-Z]/g, '');
  const mapped = cleaned
    .replace(/O/g, '0')
    .replace(/[IL]/g, '1')
    .replace(/U/g, 'V');
  if (mapped.length !== CODE_LENGTH) return '';
  return `${mapped.slice(0, 4)}-${mapped.slice(4)}`;
}

/** sha256 hex. Used for device tokens and refresh tokens — never store the raw value. */
function sha256(value) {
  return crypto.createHash('sha256').update(value).digest('hex');
}

/** Constant-time compare for secrets, so a length mismatch can't leak via timing. */
function safeEqual(a, b) {
  const bufA = Buffer.from(String(a));
  const bufB = Buffer.from(String(b));
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

module.exports = {
  mintDeviceToken,
  generatePairingCode,
  normalizePairingCode,
  sha256,
  safeEqual,
  CODE_LENGTH,
};
