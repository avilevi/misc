'use strict';

require('./env');

const prisma = require('../../src/lib/prisma');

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

async function disconnect() {
  await prisma.$disconnect();
}

module.exports = { prisma, resetDatabase, disconnect, TABLES };
