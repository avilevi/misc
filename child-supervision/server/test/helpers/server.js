'use strict';

require('./env');

const http = require('http');
const { createApp } = require('../../src/app');
const { setupWebSocket } = require('../../src/websocket');
const { hub } = require('../../src/websocket/hub');

/**
 * A real server on an ephemeral port.
 *
 * Deliberately not a mocked app: the things most worth testing here — the WebSocket
 * handshake, presence fan-out, the offline command queue — only exist once there is a
 * socket, and a mocked one would prove nothing about them.
 *
 * One server per test file. The connection hub is a module-level singleton, so two
 * servers in one process would share a registry and tests would see each other's
 * devices.
 */
async function startServer() {
  const app = createApp();
  const server = http.createServer(app);
  const wss = setupWebSocket(server);

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();

  return {
    url: `http://127.0.0.1:${port}`,
    wsUrl: `ws://127.0.0.1:${port}/ws`,
    port,

    /** Sockets still registered — a test that leaves one open is a test that leaks. */
    openConnections: () => hub.byDevice.size,

    async close() {
      // Close live sockets first, or `server.close` waits for them forever.
      for (const deviceId of [...hub.byDevice.keys()]) {
        hub.get(deviceId)?.close(1001, 'test teardown');
      }
      await new Promise((resolve) => wss.close(resolve));
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

module.exports = { startServer };
