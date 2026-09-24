'use strict';

/**
 * Points the whole process at a throwaway test database.
 *
 * This file MUST be the first thing loaded — it is wired in via `--require` in the test
 * script, specifically so it runs before anything that constructs a Prisma client or
 * reads config. `src/lib/prisma.js` reads DATABASE_URL at construction time, so setting
 * it later would silently leave tests pointed at the real database.
 *
 * The test database lives in the same Postgres container as production but is a
 * separate database, reached over the loopback port the dev compose override publishes
 * (5433). The URL is derived from .env rather than configured separately, so there is no
 * second place to keep the password in sync.
 */

const path = require('path');

require('dotenv').config({ path: path.join(__dirname, '..', '..', '.env') });

const base = process.env.DATABASE_URL;
if (!base) {
  throw new Error(
    'DATABASE_URL is not set. Copy server/.env.example to server/.env before running tests.'
  );
}

let url;
try {
  url = new URL(base);
} catch {
  throw new Error(`DATABASE_URL is not a valid URL: ${base}`);
}

// Loopback + the dev-override port. The production compose keeps Postgres unreachable
// from the host on purpose; tests are the one thing that needs it.
url.hostname = process.env.TEST_DB_HOST || '127.0.0.1';
url.port = process.env.TEST_DB_PORT || '5433';
url.pathname = `/${process.env.TEST_DB_NAME || 'warden_test'}`;

process.env.DATABASE_URL = url.toString();

// Quiet the app under test. The suite asserts on behaviour, not on log lines, and a
// wall of request logging hides the failures that matter.
process.env.NODE_ENV = 'test';
process.env.LOG_LEVEL = process.env.TEST_LOG_LEVEL || 'error';

module.exports = { testDatabaseUrl: process.env.DATABASE_URL };
