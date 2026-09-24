'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody, httpError } = require('../lib/http');
const { requireAuth } = require('../middleware/auth');
const pairing = require('../services/pairing');

const router = express.Router();

/**
 * Mint an enrolment code. The parent reads it off their own screen and types it into
 * the child's phone — both devices are in the parent's hands during setup.
 */
router.post(
  '/codes',
  requireAuth,
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({
        label_hint: z.string().max(64).optional(),
        created_by_device_id: z.string().uuid().optional(),
      }),
      req.body ?? {}
    );

    const result = await pairing.createCode({
      accountId: req.accountId,
      createdByDeviceId: body.created_by_device_id ?? null,
      labelHint: body.label_hint ?? null,
    });

    res.status(201).json({
      code: result.code,
      expires_at: result.expires_at,
      // Enough for the child app to render a QR without a second round trip. The
      // child still redeems over the network, so the host here is informational.
      qr_payload: `warden://pair?c=${result.code.replace('-', '')}`,
    });
  })
);

/** Poll target for the parent's "waiting for child…" screen. */
router.get(
  '/codes/:code',
  requireAuth,
  asyncHandler(async (req, res) => {
    res.json(await pairing.status(req.params.code, req.accountId));
  })
);

/**
 * Redeem a code from the child's phone. Unauthenticated by necessity — this is what
 * creates the child's identity. It is single-use, expires in 15 minutes, and locks
 * after five bad lookups so it can't be brute-forced inside that window.
 */
router.post(
  '/redeem',
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({
        code: z.string().min(4).max(16),
        device: z
          .object({
            label: z.string().max(64).optional(),
            model: z.string().max(64).optional(),
            platform: z.string().max(32).optional(),
            app_version: z.string().max(32).optional(),
            sdk_int: z.number().int().min(1).max(100).optional(),
          })
          .optional(),
      }),
      req.body
    );

    let result;
    try {
      result = await pairing.redeem({ code: body.code, device: body.device ?? {} });
    } catch (e) {
      // Count the failure before rethrowing so repeated guesses burn the code.
      if (e.status === 404) await pairing.noteFailedAttempt(body.code);
      throw e;
    }

    res.status(201).json({
      device_id: result.device.id,
      // Returned exactly once. The server keeps only its sha256, and there is no
      // recovery path — losing it means re-pairing the phone.
      device_token: result.token,
      account_id: result.device.accountId,
      label: result.device.label,
    });
  })
);

module.exports = router;
