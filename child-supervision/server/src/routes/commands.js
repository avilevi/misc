'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody, httpError } = require('../lib/http');
const { requireAuth } = require('../middleware/auth');
const prisma = require('../lib/prisma');
const commands = require('../services/commands');
const { COMMANDS } = require('../websocket/protocol');

const router = express.Router();

router.use(requireAuth);

/**
 * Dispatch a command over REST.
 *
 * The Android parent app normally sends commands over its WebSocket, where it already
 * has a live connection. This exists for the web dashboard (M6), for curl-driven
 * testing, and as a fallback when a parent's socket is down — delivery semantics are
 * identical either way, since both call `createAndDispatch`.
 */
router.post(
  '/',
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({
        device_id: z.string().uuid(),
        type: z.enum(Object.values(COMMANDS)),
        args: z.record(z.string(), z.unknown()).optional().default({}),
      }),
      req.body
    );

    const target = await prisma.device.findUnique({ where: { id: body.device_id } });
    if (!target || target.accountId !== req.accountId) {
      throw httpError(404, 'No such device in your family');
    }
    if (target.role !== 'child') {
      throw httpError(400, 'Commands target child devices only');
    }

    const result = await commands.createAndDispatch({
      childDeviceId: body.device_id,
      // REST callers have no device row of their own; the audit trail records the
      // account instead. The WS path fills this in with the real parent device.
      issuedByDeviceId: req.headers['x-device-id'] || null,
      type: body.type,
      args: body.args,
      accountId: req.accountId,
    });

    res.status(202).json({
      command_id: result.id,
      device_id: result.deviceId,
      type: result.type,
      // 'sent' when the child was connected, 'pending' when it will be delivered on
      // its next connect. 'mic_blocked' means it is waiting on a mic re-arm tap.
      status: result.status,
      mic_blocked: result.mic_blocked ?? false,
    });
  })
);

module.exports = router;
