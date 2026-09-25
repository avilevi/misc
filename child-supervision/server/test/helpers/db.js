'use strict';

require('./env');

const prisma = require('../../src/lib/prisma');
const { hub } = require('../../src/websocket/hub');

// Every table, children first is unnecessary because TRUNCATE ... CASCADE handles the
// foreign keys — but listing them explicitly means adding a table to the schema without
// adding it here is a visible omission rather than a silent source of cross-test bleed.
const TABLES = [
  'AuditLog',
  'AudioSession',
  'Command',
  'Location',
  'DeviceSetting',
  'PairingCode',
  'RefreshToken',
  'Device',
  'Account',
];

/**
 * Empty every table and reset the id sequences.
 *
 * Called before each test so tests can't leak state into each other. This matters more
 * than it looks: pairing codes are single-use and device tokens are unique, so a test
 * that reuses a code from a previous test would pass for the wrong reason.
 */
async function resetDatabase() {
  const list = TABLES.map((t) => `"${t}"`).join(', ');
  await prisma.$executeRawUnsafe(`TRUNCATE TABLE ${list} RESTART IDENTITY CASCADE`);
}

/**
 * Clear in-memory server state that outlives a test.
 *
 * The connection hub is a module-level singleton, shared by every test in a file. Audio
 * sessions in particular are not cleaned up until a socket closes, which can be a tick
 * after the assertion that counts them.
 *
 * **Connections are deliberately left alone.** `startServer`'s teardown walks
 * `hub.byDevice` to close every socket before shutting the server down; clearing it here
 * would strand those sockets and `server.close()` would wait for them forever. Tests
 * close their own sockets, and each one uses a fresh family with fresh device ids, so a
 * lingering connection from a previous test cannot be mistaken for a current one.
 */
function resetHub() {
  hub.audioSessions.clear();
}

async function disconnect() {
  await prisma.$disconnect();
}

module.exports = { prisma, resetDatabase, resetHub, disconnect, TABLES };
