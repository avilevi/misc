'use strict';

const express = require('express');
const { z } = require('zod');
const { asyncHandler, validateBody, httpError } = require('../lib/http');
const { requireAuth, loadOwnedDevice } = require('../middleware/auth');
const { hub } = require('../websocket/hub');
const devicesService = require('../services/devices');
const locations = require('../services/locations');
const commands = require('../services/commands');
const audit = require('../services/audit');

const router = express.Router();

router.use(requireAuth);

/** Compact form of a Device row for the API. */
function deviceJson(d) {
  return {
    device_id: d.id,
    role: d.role,
    label: d.label,
    online: hub.isOnline(d.id),
    // mic_ready tells the parent whether "Listen" will work now or needs a tap on the
    // child's phone first. The client must branch on this, never assume.
    mic_ready: d.micReady,
    mic_state: d.micState ?? null,
    call_capture: Boolean(d.callCapture),
    fgs_types: d.fgsTypes,
    battery_pct: d.batteryPct,
    is_charging: d.isCharging,
    screen_on: d.screenOn,
    model: d.model,
    app_version: d.appVersion,
    sdk_int: d.sdkInt,
    last_seen_at: d.lastSeenAt ? d.lastSeenAt.getTime() : null,
    last_lat: d.lastLat,
    last_lon: d.lastLon,
    last_loc_at: d.lastLocAt ? d.lastLocAt.getTime() : null,
    created_at: d.createdAt.getTime(),
  };
}

// ── Static paths first ────────────────────────────────────────────────────────
// `/audit` must be declared before `/:deviceId` or the parameterised route swallows
// it and 404s on a device literally named "audit".

/** Family audit trail — every remote action against a child device. */
router.get(
  '/audit',
  asyncHandler(async (req, res) => {
    const rows = await audit.tail(req.accountId);
    res.json({
      entries: rows.map((r) => ({
        id: Number(r.id),
        device_id: r.deviceId,
        actor: r.actor,
        action: r.action,
        detail: r.detail,
        created_at: r.createdAt.getTime(),
      })),
    });
  })
);

/** Every live device in the family. */
router.get(
  '/',
  asyncHandler(async (req, res) => {
    const devices = await devicesService.listForAccount(req.accountId);
    res.json({ devices });
  })
);

// ── Per-device ────────────────────────────────────────────────────────────────

router.get(
  '/:deviceId',
  loadOwnedDevice,
  asyncHandler(async (req, res) => {
    res.json(deviceJson(req.device));
  })
);

router.patch(
  '/:deviceId',
  loadOwnedDevice,
  asyncHandler(async (req, res) => {
    const body = validateBody(z.object({ label: z.string().min(1).max(64) }), req.body);
    const updated = await devicesService.rename(req.device.id, body.label, {
      accountId: req.accountId,
      actor: `parent:${req.accountId}`,
    });
    res.json({ device_id: updated.id, label: updated.label });
  })
);

/**
 * Revoke a device. The row survives with revokedAt set so its location history and
 * audit trail remain — deleting it would cascade both away.
 *
 * There is deliberately no "you cannot remove your last child device" guard. There was
 * one, and it blocked the most ordinary reason to remove a phone at all: the child got a
 * new one. Replacing a handset means removing the old and pairing the new, which is a
 * moment of having only one — or briefly none — and a guard that refuses that just makes
 * the client work around it.
 *
 * Accidental removal is the client's problem to prevent, with a confirmation that names
 * the device. That is where the warning belongs: in front of a person, not in front of a
 * correct request.
 */
router.delete(
  '/:deviceId',
  loadOwnedDevice,
  asyncHandler(async (req, res) => {
    await devicesService.revoke(req.device.id, {
      accountId: req.accountId,
      actor: `parent:${req.accountId}`,
    });
    res.status(204).end();
  })
);

/** Location history, for the map's trail view. */
router.get(
  '/:deviceId/locations',
  loadOwnedDevice,
  asyncHandler(async (req, res) => {
    const query = z
      .object({
        since: z.coerce.number().int().optional(),
        until: z.coerce.number().int().optional(),
        limit: z.coerce.number().int().min(1).max(5000).optional(),
      })
      .parse(req.query);

    const rows = await locations.history(req.device.id, query);

    res.json({
      device_id: req.device.id,
      points: rows.map((r) => ({
        captured_at: r.capturedAt.getTime(),
        lat: r.lat,
        lon: r.lon,
        accuracy_m: r.accuracyM,
        speed_mps: r.speedMps,
        bearing_deg: r.bearingDeg,
        battery_pct: r.batteryPct,
        is_charging: r.isCharging,
      })),
    });
  })
);

/** Command history — the detail screen's log. */
router.get(
  '/:deviceId/commands',
  loadOwnedDevice,
  asyncHandler(async (req, res) => {
    const rows = await commands.recent(req.device.id);
    res.json({
      device_id: req.device.id,
      commands: rows.map((c) => ({
        command_id: c.id,
        type: c.type,
        args: c.args,
        status: c.status,
        created_at: c.createdAt.getTime(),
        acked_at: c.ackedAt ? c.ackedAt.getTime() : null,
        error: c.error,
      })),
    });
  })
);

module.exports = router;
module.exports.deviceJson = deviceJson;
