'use strict';

const prisma = require('../lib/prisma');
const { verifyAccessToken } = require('../lib/jwt');
const { sha256 } = require('../lib/tokens');
const { httpError } = require('../lib/http');

/**
 * Parent authentication: `Authorization: Bearer <access token>`.
 * Populates req.account and req.accountId.
 */
async function requireAuth(req, res, next) {
  const header = req.headers.authorization;
  if (!header?.startsWith('Bearer ')) {
    return next(httpError(401, 'Unauthorized'));
  }

  const claims = verifyAccessToken(header.slice(7));
  if (!claims) return next(httpError(401, 'Invalid token'));

  const account = await prisma.account.findUnique({ where: { id: Number(claims.sub) } });
  if (!account) return next(httpError(401, 'Invalid token'));

  req.account = account;
  req.accountId = account.id;
  next();
}

/**
 * Child-device authentication: `X-Device-Token: <opaque device token>`.
 *
 * Used only by the HTTP location-upload fallback, for when the socket is wedged but
 * HTTPS still works. Populates req.device.
 */
async function requireChildDevice(req, res, next) {
  const token = req.headers['x-device-token'];
  if (!token || typeof token !== 'string') {
    return next(httpError(401, 'Missing device token'));
  }

  const device = await prisma.device.findUnique({ where: { tokenHash: sha256(token) } });
  if (!device || device.revokedAt) return next(httpError(401, 'Invalid device token'));
  if (device.role !== 'child') return next(httpError(403, 'Not a child device'));

  req.device = device;
  next();
}

/**
 * Load a device and assert it belongs to the authenticated account. Guards every
 * route that takes a :deviceId, so one family can never read another's data by
 * guessing a uuid.
 */
async function loadOwnedDevice(req, res, next) {
  const device = await prisma.device.findUnique({ where: { id: req.params.deviceId } });
  if (!device || device.accountId !== req.accountId) {
    return next(httpError(404, 'No such device'));
  }
  req.device = device;
  next();
}

module.exports = { requireAuth, requireChildDevice, loadOwnedDevice };
