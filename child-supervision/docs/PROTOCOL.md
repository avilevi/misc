# Warden WebSocket protocol

Normative reference. `server/src/websocket/protocol.js` is the source of truth — this
document describes it, and both the server and the Android client conform to it.

Endpoint: `wss://child.nvlf.uk/ws`

One endpoint serves both roles. The role comes from the token presented in the first
message, and the token determines what that connection is allowed to do.

A parent's phone and the Wear OS watch app are both `parent` connections. The watch gets
its own access/refresh token pair through `POST /auth/watch-session`, authorised by a
short-lived access token the phone hands it over the Wearable Data Layer; it never shares
the phone's refresh token. On this socket it behaves exactly like the phone — the same
`hello`, `watch`, `command` and `audio` messages.

## Why the handshake is a message, not a query param

Authentication happens in the **first message**, not via `?token=` or an
`Authorization` header. Three reasons:

- Query strings land in access logs, proxy logs and Cloudflare logs. This connection is
  remote control of a child's phone.
- A browser `WebSocket` cannot set headers, so a header-based scheme would block the M6
  web dashboard before it starts.
- A `Sec-WebSocket-Protocol` hack would couple auth to a header designed for something
  else.

The client has **5 seconds** to send `hello`. Anything else as the first frame, or
nothing at all, closes the socket with `4408`.

## Envelope

Every control frame, both directions:

```jsonc
{
  "v": 1,
  "t": "command",           // message type
  "id": "9f1c…",            // uuid of THIS message, sender-assigned
  "ts": 1758700000123,      // sender epoch ms
  "reply_to": null,         // id of the message this responds to, or null
  "d": { }                  // type-specific payload
}
```

`id`/`reply_to` give request/response correlation, which is what lets `command_ack`
reference the originating command without a second id space.

**Forward compatibility:** an unknown `t`, or a payload that fails validation, gets an
`error` reply and the socket **stays open**. An older server tolerates a newer client
rather than dropping it.

## Audio uses a separate socket

Audio never travels in these frames. It is relayed as binary frames over its own
connection, so audio backpressure can never stall control messages and binary frames
need no framing byte.

The wire format is a 20-byte big-endian header followed by one codec frame:

| Offset | Size | Field | Notes |
|---|---|---|---|
| 0 | 1 | `kind` | `0x01` = audio |
| 1 | 1 | `direction` | `0x01` uplink, `0x02` downlink |
| 2 | 1 | `codec` | `0x01` OPUS, `0x02` AAC_ADTS, `0x03` PCM_S16LE |
| 3 | 1 | `flags` | bit0 MARK_START, bit1 MARK_END, bit2 DISCONTINUITY |
| 4 | 4 | `session_id` | uint32, server-assigned |
| 8 | 4 | `seq` | uint32, monotonic per session per direction |
| 12 | 8 | `capture_ms` | uint64 epoch ms |
| 20 | … | `payload` | one codec frame |

**The server never decodes audio.** It validates the header and forwards the bytes. That
is what keeps the server free of codec dependencies and lets the browser-decode question
be settled later.

## Message types

### Child → server

| `t` | `d` | Notes |
|---|---|---|
| `hello` | `{token, role:"child", app_version?, sdk_int?, model?, fgs_types?, mic_ready?, mic_state?, call_capture?, battery_pct?, is_charging?, screen_on?}` | Must be first. |
| `ping` | `{ts}` | App-level heartbeat, every 25s. |
| `location` | a single point | |
| `location_batch` | `{points:[…]}` — max 500 | Outbox flush after reconnect. |
| `state` | any subset of `{fgs_types, mic_ready, mic_state, call_capture, battery_pct, is_charging, screen_on, location_enabled, audio_allowed}` | Partial update. |
| `command_ack` | `{command_id, status:"ok"\|"error", result?, error?}` | Terminal. |
| `command_progress` | `{command_id, pct, note?}` | Non-terminal. |
| `audio_ready` | `{session_id, codec, sample_rate, channels}` | Sent once the encoder is configured. |
| `audio_stop` | `{session_id, reason}` | `child_stop` \| `error` \| `permission_lost` \| `timeout` \| `in_call` \| `mic_busy` \| `call_blocked` \| `mic_muted` \| `parent_stop`. |
| `event` | `{level, code, message?}` | Diagnostics; `warn`+ is written to the audit log. |

A location point is:

```jsonc
{
  "captured_at": 1758700000123,   // epoch ms, must be within -7d .. +5min of now
  "lat": 32.0853, "lon": 34.7818, // validated ranges
  "accuracy_m": 12.0, "altitude_m": 30.0, "speed_mps": 1.2,
  "bearing_deg": 180.0, "provider": "fused",
  "battery_pct": 77, "is_charging": false
}
```

### Parent → server

| `t` | `d` |
|---|---|
| `hello` | `{token, role:"parent", install_id?, app_version?, sdk_int?, model?}` |
| `ping` | `{ts}` |
| `watch` | `{device_ids:[…]}` — replaces the subscription set wholesale |
| `command` | `{device_id, type, args}` |
| `presence_query` | `{device_ids?}` |

### Server → child

| `t` | `d` |
|---|---|
| `hello_ack` | `{session_id, server_time, device_id, account_id, role, heartbeat_interval_s, settings, peers, pending_commands}` |
| `command` | `{command_id, type, args, expires_at}` |
| `command_cancel` | `{command_id}` — the command expired before it could be applied |
| `audio_request` | `{session_id, codec_preference, sample_rate, channels, frame_ms, max_kbps, expires_at}` |
| `audio_stop` | `{session_id, reason}` |
| `config` | settings delta |
| `rearm_request` | `{reason}` — raise the "tap to restore listening" notification |
| `pong`, `error` | |

### Server → parent

| `t` | `d` |
|---|---|
| `hello_ack` | as above, `settings: null` |
| `peer_status` | `{event, device?}` — `online` \| `offline` \| `state` \| `watch_ack` \| `presence_snapshot` \| `device_enrolled` \| `device_revoked` |
| `command_result` | `{command_id, device_id, type, status, result?, error?}` |
| `audio_ready` | `{session_id, codec, sample_rate, channels}` |
| `alert` | `{level, title, body}` |
| `pong`, `error` | |

## Device microphone capability

Three fields describe three different questions. They are not interchangeable:

| field | question | values |
|---|---|---|
| `mic_ready` | does the foreground service hold the microphone **type**? | boolean |
| `mic_state` | what is the microphone doing **right now**? | `free` \| `in_call` \| `in_use` |
| `call_capture` | can the child attempt capture **during a call**? | boolean (accessibility service enabled and bound) |

`mic_state` comes from the child: `in_call` when `AudioManager.getMode()` is
`MODE_IN_CALL` or `MODE_IN_COMMUNICATION`, `in_use` when another app holds an
active recording, `free` otherwise. It is live state and may be a few seconds
stale; the child is authoritative when a session starts.

`call_capture` is a **capability, not a guarantee**. AOSP permits an
accessibility-service UID in the top..bound-foreground-service range to capture
with `VOICE_RECOGNITION` during a call, but an OEM may still silence it. When
that happens the child ends the session with `call_blocked`; the parent is told,
rather than being left with a silent session.

**The far end is never available.** The accessibility path yields the
microphone — the child's side and the room — not the other party's audio. Call
downlink capture requires `CAPTURE_AUDIO_OUTPUT`, which is a system permission,
and `MediaProjection` playback capture excludes voice-call usage.

## Command types

| `type` | `args` | Result |
|---|---|---|
| `ringer.set_mode` | `{mode: "silent"\|"vibrate"\|"normal"}` | `{applied: true}` |
| `ringer.set_volume` | `{stream: "ring"\|"music"\|"alarm"\|"notification", pct: 0..100}` | `{applied, current_pct}` |
| `audio.start` | `{}` | `{session_id}` |
| `audio.stop` | `{session_id}` | `{}` |
| `device.request_state` | `{}` | full state blob |
| `device.request_location` | `{}` | one-shot fix |
| `device.rearm` | `{}` | `{notified: true}` |
| `device.sync_settings` | `{}` | `{}` |

## Command lifecycle and offline delivery

```
                  ┌─────────┐  child connected   ┌───────┐  command_ack  ┌───────┐
  parent ───────► │ pending │ ─────────────────► │ sent  │ ────────────► │ acked │
                  └─────────┘                    └───────┘               └───────┘
                       │                             │
                       │ child offline               │ no ack before expires_at
                       ▼                             ▼
              delivered in hello_ack          ┌──────────┐
              on next connect                 │ expired  │ ──► command_cancel
                                              └──────────┘
```

A command created while the child is offline simply stays `pending` and rides out in the
`hello_ack` on the child's next connect. The device acks through the same path either
way, so it never needs to know which route a command took.

Commands expire after `COMMAND_TTL_SEC` (default 120s). The reaper emits
`command_cancel` on expiry — **without that, a phone reconnecting an hour later would
apply a stale ringer command and go silent at a random moment.**

**Redelivery:** a reconnect can re-deliver a command the device already acked. The device
must ignore a repeated `command_id` (a small LRU is sufficient).

**Mic-gated commands:** `audio.start` against a device whose `mic_ready` is false is left
`pending` and returns `mic_blocked: true`. The server also sends `rearm_request` so the
child raises the notification that restores microphone capability. The parent UI must
show "waiting for a tap on the child's phone", never a silent failure.

## Close codes

| Code | Meaning |
|---|---|
| `4401` | Authentication failed — bad token, or wrong role for that token |
| `4403` | Device revoked by a parent. **Terminal** — do not reconnect |
| `4408` | No `hello` received within the timeout |
| `4429` | Superseded by a newer connection for the same device (server keeps the newest) |
| `1011` | Server error |
| `1001` | Server shutting down. Reconnect with backoff |

## Heartbeat

Two independent mechanisms, and both are required:

- **Protocol-level WS ping every 20s** (`wsPingIntervalMs`). This is what keeps OkHttp,
  cloudflared and Cloudflare from treating the socket as idle. Cloudflare closes idle
  proxied WebSockets; NovaLife's own code records sockets dying with code `1006` after
  ~15–20s of silence without this.
- **Application-level `ping`/`pong` every 25s.** Separate, and it exists so the client
  can measure RTT and the server can reap dead peers without waiting for a TCP FIN that
  may never arrive.

The server reaps any connection that hasn't been heard from in 90s.

## Privacy

**No audio is ever stored.** `AudioSession` rows record who listened, to which device,
and for how long — metadata only. Audio is relayed live and discarded. See the header of
`server/prisma/schema.prisma`.
