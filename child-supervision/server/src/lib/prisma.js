'use strict';

const { PrismaClient } = require('@prisma/client');

// One client for the process. Prisma pools connections internally, so creating a
// second client per request would exhaust the pool under load.
const prisma = new PrismaClient({
  log: process.env.LOG_LEVEL === 'debug' ? ['query', 'warn', 'error'] : ['warn', 'error'],
});

module.exports = prisma;
