'use strict';

/**
 * The admin page, rendered as a string.
 *
 * Hand-rolled rather than a template engine or a build step, matching the rest of this
 * repo. It is one page that one person looks at; a bundler would be more moving parts
 * than the thing it renders.
 *
 * Everything interpolated from the database goes through `esc()`. Device labels are
 * user-supplied — a parent can rename a phone to anything, including markup — so this is
 * not a formality.
 */

function esc(value) {
  if (value === null || value === undefined) return '';
  return String(value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function ago(ms) {
  if (ms === null || ms === undefined) return '—';
  const delta = Date.now() - ms;
  if (delta < 0) return 'in the future';
  if (delta < 60_000) return `${Math.round(delta / 1000)}s ago`;
  if (delta < 3_600_000) return `${Math.round(delta / 60_000)}m ago`;
  if (delta < 86_400_000) return `${Math.round(delta / 3_600_000)}h ago`;
  return `${Math.round(delta / 86_400_000)}d ago`;
}

function duration(ms) {
  if (ms === null || ms === undefined) return '—';
  const s = Math.round(ms / 1000);
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m ${s % 60}s`;
  const h = Math.floor(m / 60);
  if (h < 24) return `${h}h ${m % 60}m`;
  return `${Math.floor(h / 24)}d ${h % 24}h`;
}

function bytes(n) {
  if (!n) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB'];
  let i = 0;
  let v = Number(n);
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
}

function dot(ok, label) {
  return `<span class="dot ${ok ? 'on' : 'off'}"></span>${esc(label)}`;
}

function stat(label, value, tone = '') {
  return `<div class="stat ${tone}">
    <div class="stat-v">${esc(value)}</div>
    <div class="stat-l">${esc(label)}</div>
  </div>`;
}

function deviceRow(d, role) {
  const listening = d.listeningAvailable
    ? '<span class="pill ok">listening ready</span>'
    : role === 'child'
      ? '<span class="pill warn">listening unavailable</span>'
      : '<span class="pill mute">—</span>';

  const fix = d.lastLat !== null && d.lastLon !== null
    ? `${d.lastLat.toFixed(5)}, ${d.lastLon.toFixed(5)} <span class="dim">${esc(ago(d.lastLocAt))}</span>`
    : '<span class="dim">no fix</span>';

  const battery = d.batteryPct === null || d.batteryPct === undefined
    ? '<span class="dim">—</span>'
    : `${d.batteryPct}%${d.isCharging ? ' ⚡' : ''}`;

  const revoked = d.revokedAt ? ' <span class="pill bad">revoked</span>' : '';

  return `<tr class="${d.online ? '' : 'stale'}">
    <td>${dot(d.online, d.label)}${revoked}
        <div class="dim small">${esc(d.model || 'unknown model')}${d.appVersion ? ` · v${esc(d.appVersion)}` : ''}${d.sdkInt ? ` · API ${esc(d.sdkInt)}` : ''}</div></td>
    <td>${listening}
        <div class="dim small">${esc((d.fgsTypeNames || []).join(' | ') || 'nothing reported')}</div></td>
    <td>${battery}</td>
    <td>${fix}</td>
    <td><span class="dim">${esc(ago(d.lastSeenAt))}</span></td>
  </tr>`;
}

function familyCard(f) {
  const children = f.children.length
    ? `<table>
         <thead><tr><th>Device</th><th>Capability</th><th>Battery</th><th>Last fix</th><th>Seen</th></tr></thead>
         <tbody>${f.children.map((d) => deviceRow(d, 'child')).join('')}</tbody>
       </table>`
    : '<p class="dim">No child devices paired.</p>';

  const parents = f.parents.length
    ? `<table>
         <thead><tr><th>Device</th><th>Capability</th><th>Battery</th><th>Last fix</th><th>Seen</th></tr></thead>
         <tbody>${f.parents.map((d) => deviceRow(d, 'parent')).join('')}</tbody>
       </table>`
    : '<p class="dim">No parent devices.</p>';

  const codes = f.pendingCodes.length
    ? `<p class="small">Pairing code outstanding:
         ${f.pendingCodes.map((c) => `<code>${esc(c.code)}</code> <span class="dim">expires ${esc(ago(c.expiresAt))}</span>`).join(', ')}
       </p>`
    : '';

  return `<section class="card">
    <header>
      <h2>${esc(f.email)}</h2>
      <span class="dim">account ${f.accountId} · joined ${esc(new Date(f.createdAt).toISOString().slice(0, 10))} ·
        ${f.parents.length + f.children.length} device(s), ${f.onlineCount} online</span>
    </header>
    <h3>Children</h3>
    ${children}
    <h3>Parents</h3>
    ${parents}
    ${codes}
  </section>`;
}

function render(stats) {
  const t = stats.totals;

  return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Warden admin</title>
${stats.autoRefresh ? '<meta http-equiv="refresh" content="20">' : ''}
<style>
  :root {
    --bg: #0B1121; --surface: #141C2F; --surface2: #1E2740;
    --text: #E8ECF4; --dim: #8A94AB; --line: #26314D;
    --teal: #00D4C3; --green: #3DDC84; --amber: #FFB020; --red: #FF5C5C;
  }
  * { box-sizing: border-box; }
  body { margin: 0; padding: 24px; background: var(--bg); color: var(--text);
         font: 14px/1.5 ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
  h1 { font-size: 20px; margin: 0 0 4px; color: var(--teal); }
  h2 { font-size: 15px; margin: 0 0 2px; }
  h3 { font-size: 12px; text-transform: uppercase; letter-spacing: .08em;
       color: var(--dim); margin: 18px 0 6px; font-weight: 600; }
  a { color: var(--teal); }
  .dim { color: var(--dim); }
  .small { font-size: 12px; }
  header.top { display: flex; justify-content: space-between; align-items: baseline;
               flex-wrap: wrap; gap: 12px; margin-bottom: 20px; }
  .stats { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 24px; }
  .stat { background: var(--surface); border: 1px solid var(--line); border-radius: 10px;
          padding: 10px 16px; min-width: 104px; }
  .stat-v { font-size: 22px; font-weight: 600; }
  .stat-l { font-size: 11px; color: var(--dim); text-transform: uppercase; letter-spacing: .05em; }
  .stat.good .stat-v { color: var(--green); }
  .stat.warn .stat-v { color: var(--amber); }
  .stat.bad  .stat-v { color: var(--red); }
  .card { background: var(--surface); border: 1px solid var(--line); border-radius: 12px;
          padding: 16px 18px; margin-bottom: 14px; }
  .card > header { display: flex; justify-content: space-between; align-items: baseline;
                   flex-wrap: wrap; gap: 8px; }
  table { width: 100%; border-collapse: collapse; margin-top: 4px; }
  th { text-align: left; font-size: 11px; color: var(--dim); text-transform: uppercase;
       letter-spacing: .05em; padding: 6px 8px; border-bottom: 1px solid var(--line); font-weight: 600; }
  td { padding: 8px; border-bottom: 1px solid var(--surface2); vertical-align: top; }
  tr.stale td { opacity: .55; }
  tr:last-child td { border-bottom: none; }
  .dot { display: inline-block; width: 8px; height: 8px; border-radius: 50%;
         margin-right: 7px; vertical-align: middle; }
  .dot.on { background: var(--green); }
  .dot.off { background: #3A4460; }
  .pill { display: inline-block; padding: 1px 8px; border-radius: 20px; font-size: 11px; }
  .pill.ok { background: rgba(61,220,132,.13); color: var(--green); }
  .pill.warn { background: rgba(255,176,32,.13); color: var(--amber); }
  .pill.bad { background: rgba(255,92,92,.13); color: var(--red); }
  .pill.mute { background: var(--surface2); color: var(--dim); }
  code { background: var(--surface2); padding: 1px 6px; border-radius: 5px; font-size: 12px; }
  .foot { color: var(--dim); font-size: 12px; margin-top: 28px; }
</style>
</head>
<body>

<header class="top">
  <div>
    <h1>Warden admin</h1>
    <div class="dim small">child.nvlf.uk · generated ${esc(new Date(stats.generatedAt).toISOString().replace('T', ' ').slice(0, 19))} UTC</div>
  </div>
  <div class="small">
    ${stats.autoRefresh ? 'auto-refresh on · <a href="?refresh=0">pause</a>' : 'auto-refresh paused · <a href="?refresh=1">resume</a>'}
    · <a href="/admin">refresh now</a>
    · <a href="/admin/api/stats">json</a>
  </div>
</header>

<div class="stats">
  ${stat('families', t.families)}
  ${stat('devices', t.devices)}
  ${stat('children', t.children)}
  ${stat('online', t.online, t.online > 0 ? 'good' : '')}
  ${stat('listening ready', t.micReady, t.micReady > 0 ? 'good' : 'warn')}
  ${stat('locations', t.locations.toLocaleString())}
  ${stat('revoked', t.revoked, t.revoked > 0 ? 'warn' : '')}
  ${stat('server uptime', duration(stats.server.uptimeMs))}
</div>

<h3 style="margin-top:0">Families</h3>
${stats.families.length ? stats.families.map(familyCard).join('') : '<p class="dim">No families registered yet.</p>'}

<section class="card">
  <h2>Audio sessions</h2>
  <div class="dim small">Metadata only — no audio is ever stored. Uplink bytes are counted as they are relayed and then discarded.</div>
  ${stats.audioSessions.length
    ? `<table>
        <thead><tr><th>Session</th><th>Device</th><th>Codec</th><th>Started</th><th>Ended</th><th>Relayed</th></tr></thead>
        <tbody>${stats.audioSessions.map((s) => `<tr>
          <td>${esc(s.shortId)} ${s.live ? '<span class="pill ok">live</span>' : ''}</td>
          <td>${esc(s.childLabel)}</td>
          <td>${esc(s.codec)}</td>
          <td class="dim">${esc(ago(s.startedAt))}</td>
          <td class="dim">${s.endedAt ? esc(ago(s.endedAt)) : '—'}${s.endReason ? ` <span class="small">(${esc(s.endReason)})</span>` : ''}</td>
          <td class="small">${esc(bytes(s.bytesUplink))} in ${esc(s.framesUplink)} frames</td>
        </tr>`).join('')}</tbody>
      </table>`
    : '<p class="dim">None yet.</p>'}
</section>

<section class="card">
  <h2>Recent activity</h2>
  ${stats.audit.length
    ? `<table>
        <thead><tr><th>When</th><th>Actor</th><th>Action</th><th>Detail</th></tr></thead>
        <tbody>${stats.audit.map((a) => `<tr>
          <td class="dim">${esc(ago(a.createdAt))}</td>
          <td class="dim small">${esc(a.actor || '—')}</td>
          <td>${esc(a.action)}</td>
          <td class="dim small">${esc(JSON.stringify(a.detail || {}))}</td>
        </tr>`).join('')}</tbody>
      </table>`
    : '<p class="dim">Nothing yet.</p>'}
</section>

<p class="foot">
  Commands: ${stats.totals.commandsTotal} total${Object.entries(stats.totals.commands).length
    ? ` (${Object.entries(stats.totals.commands).map(([k, v]) => `${esc(k)} ${v}`).join(', ')})` : ''}
  · node ${esc(stats.server.nodeVersion)} · ${esc(stats.server.env)}
  · ${stats.server.connections} live connection(s)
  · ${stats.server.activeAudioSessions} live audio session(s)
</p>

<script>
  // A meta refresh resets scroll, which is maddening on a long list of families.
  // Remember the position and restore it after the reload.
  const KEY = 'warden-admin-scroll';
  addEventListener('beforeunload', () => sessionStorage.setItem(KEY, String(scrollY)));
  addEventListener('load', () => {
    const y = sessionStorage.getItem(KEY);
    if (y) scrollTo(0, Number(y));
  });
</script>
</body>
</html>`;
}

module.exports = { render, esc };
