'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody } = require('../lib/http');
const { requireAuth } = require('../middleware/auth');
const accounts = require('../services/accounts');

const router = express.Router();

// Device descriptors are optional on every auth call. When present, the server records
// (or reuses) a Device row for this phone so the family's device list is accurate.
const deviceSchema = z
  .object({
    install_id: z.string().min(8).max(64),
    label: z.string().max(64).optional(),
    model: z.string().max(64).optional(),
    platform: z.string().max(32).optional(),
    app_version: z.string().max(32).optional(),
    sdk_int: z.number().int().min(1).max(100).optional(),
    user_agent: z.string().max(200).optional(),
  })
  .partial({ install_id: true })
  .optional();

const credentials = z.object({
  email: z.string().email().max(200),
  password: z.string().min(8).max(200),
});

router.post(
  '/register',
  asyncHandler(async (req, res) => {
    const body = validateBody(
      credentials.extend({
        display_name: z.string().max(80).optional(),
        device: deviceSchema,
      }),
      req.body
    );

    const session = await accounts.register({
      email: body.email,
      password: body.password,
      displayName: body.display_name,
      device: body.device,
    });
    res.status(201).json(session);
  })
);

router.post(
  '/login',
  asyncHandler(async (req, res) => {
    const body = validateBody(credentials.extend({ device: deviceSchema }), req.body);
    const session = await accounts.login({
      email: body.email,
      password: body.password,
      device: body.device,
    });
    res.json(session);
  })
);

router.post(
  '/refresh',
  asyncHandler(async (req, res) => {
    const body = validateBody(z.object({ refresh_token: z.string().min(16) }), req.body);
    res.json(await accounts.refresh({ refreshToken: body.refresh_token }));
  })
);

router.post(
  '/logout',
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({ refresh_token: z.string().min(16).optional() }),
      req.body ?? {}
    );
    await accounts.logout({ refreshToken: body.refresh_token });
    res.status(204).end();
  })
);

router.get(
  '/me',
  requireAuth,
  asyncHandler(async (req, res) => {
    res.json({
      account_id: req.account.id,
      email: req.account.email,
      display_name: req.account.displayName,
    });
  })
);

module.exports = router;
