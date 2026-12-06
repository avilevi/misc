#!/usr/bin/env node
'use strict';

/**
 * Fake parent client — the M1/M2 test harness for the WebSocket protocol.
 *
 * It is a real client: registers or logs in, opens a socket, authenticates, watches
 * its devices, and prints everything the server pushes. Use it to exercise the whole
 * protocol before any Android code depends on it.
 *
 *   node src/tools/fake_parent.js --email me@example.com --password hunter2two --register
 *   node src/tools/fake_parent.js --email me@example.com --password hunter2two --new-code
 *   node src/tools/fake_parent.js --email me@example.com --password hunter2two --watch
 */

const WebSocket = require('ws');

function parseArgs(argv) {
  const out = { server: 'http://localhost:8090', register: false, newCode: false, watch: true };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--register') out.register = true;
    else if (a === '--new-code') out.newCode = true;
    else if (a === '--no-watch') out.watch = false;
    else if (a.startsWith('--')) out[a.slice(2)] = argv[++i];
  }
  return out;
}

const args = parseArgs(process.argv);
const base = args.server.replace(/\/$/, '');

async function api(path, { method = 'GET', body, token } = {}) {
  const res = await fetch(`${base}/api/v1${path}`, {
    method,
    headers: {
      ...(body ? { 'Content-Type': 'application/json' } : {}),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await res.text();
  let json;
  try {
    json = text ? JSON.parse(text) : {};
  } catch {
    json = { raw: text };
  }
  if (!res.ok) throw new Error(`${res.status} ${json.error || text}`);
  return json;
}

function ts() {
  return new Date().toISOString().slice(11, 19);
}

function log(...parts) {
  console.log(`[${ts()}]`, ...parts);
}

async function main() {
  if (!args.email || !args.password) {
    console.error('usage: fake_parent.js --email <email> --password <pw> [--register] [--new-code]');
    process.exit(1);
  }

  // ── Auth ────────────────────────────────────────────────────────────────
  const device = {
    install_id: `fake-parent-${args.email.replace(/[^a-z0-9]/gi, '')}`,
    label: 'Fake parent CLI',
    model: 'node',
    platform: 'cli',
    app_version: '1.0.0',
  };

  const session = args.register
    ? await api('/auth/register', {
        method: 'POST',
        body: { email: args.email, password: args.password, display_name: 'Fake Parent', device },
      })
    : await api('/auth/login', {
        method: 'POST',
        body: { email: args.email, password: args.password, device },
      });

  log(`authenticated as ${session.account.email} (account ${session.account.account_id})`);

  // ── Optionally issue a pairing code for a child to redeem ────────────────
  if (args.newCode) {
    const code = await api('/pairing/codes', {
      method: 'POST',
      body: { label_hint: 'Test child phone' },
      token: session.access_token,
    });
    log('');
    log('  ┌─────────────────────────────────────┐');
    log(`     PAIRING CODE:  ${code.code}          `);
    log('  └─────────────────────────────────────┘');
    log(`  expires ${new Date(code.expires_at).toISOString()}`);
    log('');
    log(`  run:  node src/tools/fake_child.js --code ${code.code}`);
    log('');
  }

  // ── Socket ──────────────────────────────────────────────────────────────
  const wsUrl = `${base.replace(/^http/, 'ws')}/ws`;
  log(`connecting to ${wsUrl}`);

  const ws = new WebSocket(wsUrl);
  let pingTimer = null;

  ws.on('open', () => {
    ws.send(
      JSON.stringify({
        v: 1,
        t: 'hello',
        id: 'hello-1',
        ts: Date.now(),
        d: { token: session.access_token, role: 'parent', install_id: device.install_id },
      })
    );
  });

  ws.on('message', async (data) => {
    const msg = JSON.parse(data.toString());

    switch (msg.t) {
      case 'hello_ack': {
        const d = msg.d;
        log(`READY — device ${d.device_id}, ${d.peers?.length ?? 0} peer(s)`);
        for (const p of d.peers ?? []) {
          log(
            `   ${p.role === 'child' ? '👶' : '👤'} ${p.label.padEnd(24)} ` +
              `${p.online ? 'online' : 'offline'}` +
              `${p.role === 'child' ? `  mic=${p.mic_ready}  state=${p.mic_state ?? '?'}  callCapture=${p.call_capture}  batt=${p.battery_pct ?? '?'}%` : ''}`
          );
        }

        if (args.watch) {
          const childIds = (d.peers ?? []).filter((p) => p.role === 'child').map((p) => p.device_id);
          ws.send(
            JSON.stringify({ v: 1, t: 'watch', id: 'watch-1', ts: Date.now(), d: { device_ids: childIds } })
          );
          log(`watching ${childIds.length} child device(s)`);
        }

        // Application-level heartbeat, separate from the protocol ping. It exists so
        // the client can measure RTT and the server can reap dead peers.
        pingTimer = setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ v: 1, t: 'ping', id: `p-${Date.now()}`, ts: Date.now(), d: { ts: Date.now() } }));
          }
        }, 25_000);
        break;
      }

      case 'pong':
        log(`pong rtt=${Date.now() - msg.d.ts}ms`);
        break;

      case 'peer_status': {
        const d = msg.d;
        if (d.event === 'state' || d.event === 'presence_snapshot') {
          const list = d.peers ?? [d.device];
          for (const p of list) {
            if (!p) continue;
            log(
              `STATE  ${p.label ?? p.device_id}  online=${p.online}` +
                (p.last_lat != null
                  ? `  @${p.last_lat.toFixed(5)},${p.last_lon.toFixed(5)}`
                  : '  (no fix)') +
                (p.battery_pct != null ? `  batt=${p.battery_pct}%` : '')
            );
          }
        } else {
          log(`PRESENCE  ${d.event}  device=${d.device_id ?? d.device?.label ?? ''}`);
        }
        break;
      }

      case 'command_result':
        log(`COMMAND  ${msg.d.type} → ${msg.d.status}${msg.d.mic_blocked ? ' (MIC BLOCKED)' : ''}`);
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
    clearInterval(pingTimer);
    log(`socket closed ${code} ${reason?.toString() ?? ''}`);
    // 4403 is terminal (revoked) — reconnecting would just loop.
    if (code === 4403) process.exit(1);
    process.exit(0);
  });

  ws.on('error', (e) => log(`socket error: ${e.message}`));
}

main().catch((e) => {
  console.error('fatal:', e.message);
  process.exit(1);
});
