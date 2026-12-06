#!/usr/bin/env node
'use strict';

/**
 * Fake child device — the M1/M2 test harness for the child half of the protocol.
 *
 * Redeems a pairing code once, caches the resulting device token in .fake-child.json,
 * then connects, authenticates, and streams synthetic GPS points. It acks commands
 * exactly as the real app will, so command delivery, expiry and the offline queue can
 * all be exercised without a phone.
 *
 *   node src/tools/fake_child.js --code 7K4M-9Q2P
 *   node src/tools/fake_child.js                 # reconnect with the cached token
 *   node src/tools/fake_child.js --mic-ready     # simulate the mic FGS holding mic
 *   node src/tools/fake_child.js --offline 60000 # stay disconnected for a minute
 */

const fs = require('fs');
const path = require('path');
const WebSocket = require('ws');

const CACHE = path.join(__dirname, '..', '..', '.fake-child.json');

function parseArgs(argv) {
  const out = {
    server: 'http://localhost:8090',
    interval: 10_000,
    micReady: false,
    micState: 'free',
    callCapture: false,
    offline: 0,
  };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--mic-ready') out.micReady = true;
    else if (a === '--call-capture') out.callCapture = true;
    else if (a === '--mic-state') out.micState = argv[++i];
    else if (a === '--offline') out.offline = Number(argv[++i]);
    else if (a.startsWith('--')) out[a.slice(2)] = argv[++i];
  }
  return out;
}

const args = parseArgs(process.argv);
const base = args.server.replace(/\/$/, '');

function loadCache() {
  try {
    return JSON.parse(fs.readFileSync(CACHE, 'utf8'));
  } catch {
    return null;
  }
}

function saveCache(data) {
  fs.writeFileSync(CACHE, JSON.stringify(data, null, 2));
}

function ts() {
  return new Date().toISOString().slice(11, 19);
}

function log(...parts) {
  console.log(`[${ts()}]`, ...parts);
}

async function redeem(code) {
  const res = await fetch(`${base}/api/v1/pairing/redeem`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      code,
      device: { label: 'Fake child phone', model: 'node', platform: 'cli', app_version: '1.0.0', sdk_int: 34 },
    }),
  });
  const json = await res.json();
  if (!res.ok) throw new Error(`${res.status} ${json.error}`);
  saveCache({
    device_id: json.device_id,
    device_token: json.device_token,
    label: json.label,
    server: base,
  });
  return json;
}

// A slow walk so successive fixes are plausibly related rather than teleporting.
let simLat = 32.0853; // Tel Aviv
let simLon = 34.7818;
let seq = 0;
const pending = [];

function nextPoint() {
  simLat += (Math.random() - 0.5) * 0.0008;
  simLon += (Math.random() - 0.5) * 0.0008;
  return {
    captured_at: Date.now(),
    lat: simLat,
    lon: simLon,
    accuracy_m: 8 + Math.random() * 12,
    speed_mps: 1.2,
    bearing_deg: Math.random() * 360,
    provider: 'fake',
    battery_pct: 80 - (seq++ % 20),
    is_charging: false,
  };
}

async function main() {
  // ── Identity: redeem once, then reuse the cached token ───────────────────
  let creds = loadCache();
  if (args.code) {
    log(`redeeming pairing code ${args.code}`);
    const res = await redeem(args.code);
    log(`paired — device_id=${res.device_id} label="${res.label}"`);
    log('  device token cached in .fake-child.json (gitignored)');
    creds = loadCache();
  }

  if (!creds?.device_token) {
    console.error('no cached device token and no --code given.');
    console.error('Run fake_parent.js --new-code first, then pass the code here.');
    process.exit(1);
  }

  if (creds.server && creds.server !== base) {
    log(`note: cache was minted against ${creds.server}, using ${base} anyway`);
  }

  if (args.offline) {
    log(`simulating offline for ${args.offline}ms before connecting…`);
    await new Promise((r) => setTimeout(r, args.offline));
  }

  connect(creds);
}

function connect(creds) {
  const wsUrl = `${base.replace(/^http/, 'ws')}/ws`;
  log(`connecting to ${wsUrl} as ${creds.device_id}`);

  const ws = new WebSocket(wsUrl);
  let locTimer = null;
  let pingTimer = null;
  const acked = new Set(); // redelivery guard, mirroring what the real app will do

  ws.on('open', () => {
    ws.send(
      JSON.stringify({
        v: 1,
        t: 'hello',
        id: `hello-${Date.now()}`,
        ts: Date.now(),
        d: {
          token: creds.device_token,
          role: 'child',
          app_version: '1.0.0',
          sdk_int: 34,
          model: 'node',
          // The union of FGS types the service holds. Location(8) + specialUse, or
          // + microphone(128) when armed full. The server stores this verbatim.
          fgs_types: args.micReady ? 8 | 128 | 0x40000000 : 8 | 0x40000000,
          mic_ready: args.micReady,
          // `--mic-state in_call` + `--call-capture` reproduces the call path
          // without a phone: the server stores it and the parent UI blocks or
          // offers call listening accordingly.
          mic_state: args.micState,
          call_capture: args.callCapture,
          battery_pct: 77,
          is_charging: false,
        },
      })
    );
  });

  ws.on('message', (data) => {
    const msg = JSON.parse(data.toString());

    switch (msg.t) {
      case 'hello_ack': {
        const d = msg.d;
        log(`READY — server time ${new Date(d.server_time).toISOString()}`);
        log(`  settings: ${JSON.stringify(d.settings)}`);
        if (d.pending_commands?.length) {
          log(`  ${d.pending_commands.length} queued command(s) delivered on connect:`);
          for (const c of d.pending_commands) handleCommand(ws, c, acked);
        }

        locTimer = setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(
              JSON.stringify({ v: 1, t: 'location', id: `loc-${Date.now()}`, ts: Date.now(), d: nextPoint() })
            );
          }
        }, args.interval);

        pingTimer = setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ v: 1, t: 'ping', id: `p-${Date.now()}`, ts: Date.now(), d: { ts: Date.now() } }));
          }
        }, 25_000);
        break;
      }

      case 'pong':
        break;

      case 'command':
        handleCommand(ws, msg.d, acked);
        break;

      case 'command_cancel':
        log(`COMMAND CANCELLED  ${msg.d.command_id} (expired before delivery)`);
        acked.add(msg.d.command_id);
        break;

      case 'rearm_request':
        log(`REARM REQUESTED — ${msg.d.reason} (the real app raises a notification here)`);
        break;

      case 'audio_stop':
        log(`AUDIO STOP  session=${msg.d.session_id} reason=${msg.d.reason}`);
        break;

      case 'error':
        log(`ERROR  ${msg.d.code}: ${msg.d.message}`);
        break;

      default:
        log(`← ${msg.t}  ${JSON.stringify(msg.d).slice(0, 200)}`);
    }
  });

  ws.on('close', (code, reason) => {
    clearInterval(locTimer);
    clearInterval(pingTimer);
    log(`socket closed ${code} ${reason?.toString() ?? ''}`);
    process.exit(code === 4403 ? 1 : 0);
  });

  ws.on('error', (e) => log(`socket error: ${e.message}`));
}

/** Ack a command the way the real device will, including the redelivery guard. */
function handleCommand(ws, cmd, acked) {
  if (acked.has(cmd.command_id)) {
    log(`ignoring redelivered command ${cmd.command_id}`);
    return;
  }
  acked.add(cmd.command_id);

  log(`COMMAND  ${cmd.type}  args=${JSON.stringify(cmd.args ?? {})}`);

  // The real DeviceController does the work here and reports a real outcome.
  ws.send(
    JSON.stringify({
      v: 1,
      t: 'command_ack',
      id: `ack-${cmd.command_id}`,
      ts: Date.now(),
      d: { command_id: cmd.command_id, status: 'ok', result: { applied: true, simulated: true }, error: null },
    })
  );
}

main().catch((e) => {
  console.error('fatal:', e.message);
  process.exit(1);
});
