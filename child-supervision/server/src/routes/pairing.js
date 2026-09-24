'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody } = require('../lib/http');
const { requireAuth } = require('../middleware/auth');
const { rateLimit } = require('../middleware/rateLimit');
const pairing = require('../services/pairing');

const router = express.Router();

/**
 * Redeeming is the one unauthenticated endpoint that changes state, so it is the one
 * worth throttling.
 *
 * A per-code attempt counter cannot defend this endpoint: a wrong guess names a code
 * that does not exist, so there is no row to charge the attempt to. Limiting the caller
 * is the only control that actually applies. (In fairness the codes are 40 bits with a
 * 15-minute life, so guessing is not the realistic threat — a leaked code is. This is
 * here to stop a script and to keep the endpoint from being a free write primitive.)
 */
const redeemLimiter = rateLimit({
  windowMs: 15 * 60 * 1000,
  max: 20,
  message: 'Too many pairing attempts. Wait a few minutes and try again.',
});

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
        // nullish, not optional — see the note on deviceSchema in routes/auth.js.
        label_hint: z.string().max(64).nullish(),
        created_by_device_id: z.string().uuid().nullish(),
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
  redeemLimiter,
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({
        code: z.string().min(4).max(16),
        device: z
          .object({
            label: z.string().max(64).nullish(),
            model: z.string().max(64).nullish(),
            platform: z.string().max(32).nullish(),
            app_version: z.string().max(32).nullish(),
            sdk_int: z.number().int().min(1).max(100).nullish(),
          })
          .nullish()
          .transform((v) => v ?? undefined),
      }),
      req.body
    );

    const result = await pairing.redeem({ code: body.code, device: body.device ?? {} });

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
