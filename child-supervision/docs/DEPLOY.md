# Deploying Warden

Everything runs on the NUC. The API is published only on loopback; cloudflared is the
sole ingress, so nothing is exposed to the LAN or the internet directly.

## What runs where

| Piece | Where | Port |
|---|---|---|
| Postgres 16 | compose service `postgres`, private network only | — |
| Warden API (HTTP + WebSocket) | compose service `api` | `127.0.0.1:8090` |
| Public hostname | cloudflared tunnel → `localhost:8090` | `child.nvlf.uk` |
| APK + `version.json` | `server/downloads/`, bind-mounted read-only into the api | `/downloads/` |

Port 80 is already taken by `novalife-unified-inbox`, hence 8090. Port 8090 was verified
free.

## First deploy

```bash
cd ~/git/misc/child-supervision/server
cp .env.example .env
# Fill in POSTGRES_PASSWORD and JWT_SECRET.
#   openssl rand -hex 32     # JWT_SECRET
#   openssl rand -hex 16     # POSTGRES_PASSWORD  (must also go in DATABASE_URL)
docker compose up -d --build
curl -s http://127.0.0.1:8090/readyz
```

`readyz` must return `{"ok":true,"db":"up"}`. Migrations run automatically at container
start (`prisma migrate deploy`), after Postgres reports healthy.

## Cloudflared ingress

The running tunnel is the **systemd** `cloudflared.service`, and it reads
`/etc/cloudflared/config.yml` — **not** `~/.cloudflared/config.yml`. Editing the wrong
file is the classic mistake here; the hostname will simply never resolve.

Add this **above** the catch-all `http_status:404` rule:

```yaml
  - hostname: child.nvlf.uk
    service: http://localhost:8090
```

Then:

```bash
sudo cloudflared tunnel ingress validate
cloudflared tunnel route dns 24344751-1d6a-4c98-abec-42433528a33e child.nvlf.uk
sudo systemctl restart cloudflared
sudo journalctl -u cloudflared -n 50 --no-pager
```

Verify:

```bash
curl -s https://child.nvlf.uk/readyz
# A socket with no hello should be accepted, then closed with 4408 after 5s.
# That close is correct behaviour, not a failure.
npx wscat -c wss://child.nvlf.uk/ws
```

## Day-to-day

```bash
cd ~/git/misc/child-supervision/server
docker compose logs -f api
docker compose restart api
docker compose up -d --build api     # after a code change
```

The `downloads/` directory is a bind mount, so publishing a new APK takes effect
immediately — no rebuild or restart.

## Authoring a migration

The container applies migrations; it does not author them. To create one, use the dev
override so the generated SQL lands on the host where it can be committed:

```bash
docker compose -f docker-compose.yml -f docker-compose.dev.yml \
  run --rm api npx prisma migrate dev --name <name>
```

Then rebuild so the image contains it — the production container runs migrations from
inside the image, so **a migration that isn't baked into a rebuilt image will not be
applied on a fresh deploy**:

```bash
docker compose up -d --build api
```

Verify a clean deploy actually works before trusting it:

```bash
docker compose down -v && docker compose up -d
docker compose logs api | grep -A3 'migration'
```

## Troubleshooting

**`dial tcp 127.0.0.1:8090: connect: connection refused` from cloudflared** — almost always
the api container being down rather than a port conflict. Check `docker compose ps` first.

**Sockets dropping at a suspiciously round interval** — an idle-timeout somewhere in the
path. The heartbeat is sized to prevent this; if it recurs, shorten
`wsPingIntervalMs` in `config.js` rather than adding a proxy.

**`Unable to find query engine` / Prisma engine errors** — the musl OpenSSL dependency.
The Dockerfile installs `openssl` for exactly this reason.

**A device shows online forever after being killed** — the reap pass closes anything
unheard-from for 90s. If it doesn't, the process was likely started with more than one
worker: the connection registry is in-memory and **the server must run as a single
process**. The Dockerfile's `CMD` starts one, with no cluster mode.
