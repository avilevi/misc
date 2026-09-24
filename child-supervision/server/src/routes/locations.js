'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody } = require('../lib/http');
const { requireChildDevice } = require('../middleware/auth');
const locations = require('../services/locations');
const { hub } = require('../websocket/hub');

const router = express.Router();

// A point as the child device reports it. Mirrors locationPointSchema in the WS
// protocol; kept local so an HTTP-only client doesn't have to import the socket layer.
const pointSchema = z.object({
  captured_at: z.number().int(),
  lat: z.number().min(-90).max(90),
  lon: z.number().min(-180).max(180),
  accuracy_m: z.number().nonnegative().max(100_000).optional(),
  altitude_m: z.number().min(-1000).max(20_000).optional(),
  speed_mps: z.number().min(0).max(500).optional(),
  bearing_deg: z.number().min(0).max(360).optional(),
  provider: z.string().max(32).optional(),
  battery_pct: z.number().int().min(0).max(100).optional(),
  is_charging: z.boolean().optional(),
});

/**
 * HTTP location upload — the fallback path for when the socket is wedged but HTTPS
 * still works, and the tooling path for M2 debugging before the Android app exists.
 *
 * Authenticated by the child's own device token rather than a parent JWT: the token
 * already identifies the device, so there is no device id in the URL to get wrong.
 * Both this and the WS path land in the same `ingest`, so they dedupe identically.
 */
router.post(
  '/',
  requireChildDevice,
  asyncHandler(async (req, res) => {
    const body = validateBody(
      z.object({ points: z.array(pointSchema).min(1).max(500) }),
      req.body
    );

    const { count, device } = await locations.ingest(req.device.id, body.points);
    hub.pushDeviceState(device.accountId, device, req.device.id);

    res.json({ accepted: count, received: body.points.length });
  })
);

module.exports = router;
