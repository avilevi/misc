'use strict';

const http = require('http');

const config = require('./config');
const prisma = require('./lib/prisma');
const { logger } = require('./lib/log');
const { createApp } = require('./app');
const { setupWebSocket } = require('./websocket');
const { hub } = require('./websocket/hub');
const commands = require('./services/commands');
const retention = require('./services/retention');

const log = logger('server');

async function main() {
  const app = createApp();
  const server = http.createServer(app);

  // WebSocket and HTTP share one port: cloudflared terminates TLS and proxies the
  // upgrade natively, so there is no separate socket server or reverse proxy here.
  setupWebSocket(server);

  // Expire stale commands so a phone that reconnects after a long outage doesn't
  // suddenly apply a ringer change the parent issued and forgot about.
  const commandReaper = setInterval(() => {
    commands.reapExpired().catch((e) => log.error(`command reaper failed: ${e.message}`, e));
  }, 15_000);
  commandReaper.unref?.();

  retention.start();

  const conn = await prisma.$queryRaw`SELECT 1`.then(
    () => 'ok',
    (e) => `FAILED: ${e.message}`
  );
  log.info(`database: ${conn}`);

  server.listen(config.port, '0.0.0.0', () => {
    log.info(`listening on :${config.port} (${config.env})`);
    log.info(`websocket at /ws, downloads at /downloads, api at /api/v1`);
  });

  // ── Shutdown ──────────────────────────────────────────────────────────────
  // Close sockets before the HTTP server so clients get a clean close frame rather
  // than a TCP reset, which would put them straight into reconnect backoff.
  let shuttingDown = false;
  async function shutdown(signal) {
    if (shuttingDown) return;
    shuttingDown = true;
    log.info(`${signal} received, shutting down`);

    clearInterval(commandReaper);

    for (const deviceId of [...hub.byDevice.keys()]) {
      const c = hub.get(deviceId);
      if (c) c.close(1001, 'server shutting down'); // 1001 = going away
    }

    server.close(async () => {
      await prisma.$disconnect().catch(() => {});
      log.info('bye');
      process.exit(0);
    });

    // Don't hang forever on a stuck socket.
    setTimeout(() => {
      log.warn('forcing exit after 10s');
      process.exit(1);
    }, 10_000).unref?.();
  }

  process.on('SIGTERM', () => shutdown('SIGTERM'));
  process.on('SIGINT', () => shutdown('SIGINT'));

  process.on('unhandledRejection', (reason) => {
    log.error(`unhandled rejection: ${reason}`, reason);
  });

  /**
   * Log and keep running rather than exiting.
   *
   * The default behaviour is to terminate, which here means every paired child phone
   * loses its socket because of one bad callback — a wildly disproportionate blast
   * radius for a server whose whole job is staying reachable. Docker's restart policy
   * brings us back, but only after every device has already been dropped.
   *
   * This is not a substitute for fixing the underlying bug: it is logged at error level
   * so the cause is still obvious in `docker compose logs`.
   */
  process.on('uncaughtException', (err) => {
    log.error(`UNCAUGHT EXCEPTION (server kept running): ${err.message}`, err);
  });
}

main().catch((e) => {
  log.error(`failed to start: ${e.message}`, e);
  process.exit(1);
});

module.exports = { hub, stats: () => hub.stats() };
