'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody } = require('../lib/http');
const { requireAuth } = require('../middleware/auth');
const { rateLimit } = require('../middleware/rateLimit');
const prisma = require('../lib/prisma');
const accounts = require('../services/accounts');

const router = express.Router();

/**
 * Credential endpoints get the same treatment as pairing.
 *
 * bcrypt at 12 rounds is deliberately expensive, which also makes login a cheap way to
 * burn server CPU. Throttling is the control for both problems at once.
 */
const credentialLimiter = rateLimit({
  windowMs: 15 * 60 * 1000,
  max: 30,
  message: 'Too many attempts. Wait a few minutes and try again.',
});

// Its own bucket rather than sharing the credential one: pairing a watch must not be
// refused because the same household signed in on several phones, and a stolen access
// token must not be able to mint sessions without bound.
const watchLimiter = rateLimit({
  windowMs: 15 * 60 * 1000,
  max: 20,
  message: 'Too many watch pairing attempts. Wait a few minutes and try again.',
});

// Device descriptors are optional on every auth call. When present, the server records
// (or reuses) a Device row for this phone so the family's device list is accurate.
//
// Fields use `.nullish()` rather than `.optional()` throughout: a client that
// serialises an absent field as an explicit `null` is making a reasonable choice, and
// answering it with a 400 turns a cosmetic difference in JSON encoding into an
// authentication failure. Moshi omits nulls so the Android client would not hit this,
// but a browser or curl client easily would.
const deviceSchema = z
  .object({
    install_id: z.string().min(8).max(64),
    label: z.string().max(64).nullish(),
    model: z.string().max(64).nullish(),
    platform: z.string().max(32).nullish(),
    app_version: z.string().max(32).nullish(),
    sdk_int: z.number().int().min(1).max(100).nullish(),
    user_agent: z.string().max(200).nullish(),
  })
  .partial({ install_id: true })
  .nullish()
  .transform((v) => v ?? undefined);

const credentials = z.object({
  email: z.string().email().max(200),
  password: z.string().min(8).max(200),
});

// Unlike a login, the install id is mandatory: it is what gives the watch a device row
// of its own rather than letting it fall back to a model-derived id and collide with the
// phone that introduced it.
const watchDeviceSchema = z.object({
  install_id: z.string().min(8).max(64),
  label: z.string().max(64).nullish(),
  model: z.string().max(64).nullish(),
  app_version: z.string().max(32).nullish(),
  sdk_int: z.number().int().min(1).max(100).nullish(),
  user_agent: z.string().max(200).nullish(),
});

router.post(
  '/register',
  credentialLimiter,
  asyncHandler(async (req, res) => {
    const body = validateBody(
      credentials.extend({
        display_name: z.string().max(80).nullish(),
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
  credentialLimiter,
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

/**
 * Exchange a phone's access token for a watch session of its own.
 *
 * The phone sends this call's credential over the Wearable Data Layer, not in a URL and
 * not as a stored password. The install id is mandatory here, unlike on login: it is
 * what gives the watch a device row of its own rather than letting it fall back to a
 * model-derived id and collide with the phone that introduced it.
 */
router.post(
  '/watch-session',
  watchLimiter,
  requireAuth,
  asyncHandler(async (req, res) => {
    const body = validateBody(z.object({ device: watchDeviceSchema }), req.body);
    const session = await accounts.watchSession({
      account: req.account,
      device: body.device,
    });
    res.status(201).json(session);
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

/**
 * Rename yourself.
 *
 * A family is people, and the app otherwise only ever shows a phone's model — so a
 * parent who wants to be "Ami" rather than an email address has nowhere to say so.
 *
 * An empty string clears the name rather than being rejected: "I would rather not have
 * one" is a legitimate answer, and the clients fall back to the email.
 */
router.patch(
  '/me',
  requireAuth,
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({ display_name: z.string().max(80).nullish() }),
      req.body ?? {}
    );

    const trimmed = body.display_name?.trim();
    const updated = await prisma.account.update({
      where: { id: req.accountId },
      data: { displayName: trimmed ? trimmed : null },
    });

    res.json({
      account_id: updated.id,
      email: updated.email,
      display_name: updated.displayName,
    });
  })
);

module.exports = router;
