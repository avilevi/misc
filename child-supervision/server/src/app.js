'use strict';

const path = require('path');
const express = require('express');
const helmet = require('helmet');
const cors = require('cors');
const morgan = require('morgan');

const config = require('./config');
const prisma = require('./lib/prisma');
const { logger } = require('./lib/log');
const { httpError } = require('./lib/http');
const apiRoutes = require('./routes');

const log = logger('http');

function createApp() {
  const app = express();

  // Behind cloudflared, so the real client IP arrives in X-Forwarded-For. One hop only —
  // trusting more would let a client spoof its own address.
  app.set('trust proxy', 1);
  app.disable('x-powered-by');

  app.use(helmet({ crossOriginResourcePolicy: { policy: 'cross-origin' } }));
  app.use(cors());
  app.use(express.json({ limit: '512kb' }));

  if (config.env !== 'test') {
    app.use(
      morgan(config.env === 'production' ? 'tiny' : 'dev', {
        // Never log tokens: the WS handshake carries them in the body, but auth headers
        // and query strings do show up on other paths.
        skip: (req) => req.path === '/healthz' || req.path === '/readyz',
      })
    );
  }

  // ── Health ────────────────────────────────────────────────────────────────
  app.get('/healthz', (req, res) => res.json({ ok: true, ts: Date.now() }));

  app.get('/readyz', async (req, res) => {
    try {
      await prisma.$queryRaw`SELECT 1`;
      res.json({ ok: true, db: 'up' });
    } catch (e) {
      res.status(503).json({ ok: false, db: 'down', error: e.message });
    }
  });

  // ── App distribution ──────────────────────────────────────────────────────
  // The APK and version.json are served from here rather than GitHub Releases, so the
  // app updates from whichever server it is pointed at. `no-store` matters: the files
  // are overwritten in place on every publish, and Cloudflare caches by extension —
  // without this a freshly built APK stays invisible at the origin URL for hours.
  app.use(
    '/downloads',
    express.static(path.join(__dirname, '..', 'downloads'), {
      etag: false,
      lastModified: false,
      setHeaders: (res, filePath) => {
        res.setHeader('Cache-Control', 'no-store, no-cache, must-revalidate');
        if (filePath.endsWith('.apk')) {
          res.setHeader('Content-Type', 'application/vnd.android.package-archive');
          res.setHeader('Content-Disposition', 'attachment; filename="warden.apk"');
        }
      },
    })
  );

  // ── Admin ─────────────────────────────────────────────────────────────────
  // Behind HTTP Basic auth over TLS, and disabled entirely unless ADMIN_USER and
  // ADMIN_PASSWORD are set — see the note in routes/admin.js for why it fails closed.
  // Mounted before the API so the two can't shadow each other.
  app.use('/admin', require('./routes/admin'));

  // ── API ───────────────────────────────────────────────────────────────────
  app.use('/api/v1', apiRoutes);

  app.use((req, res, next) => next(httpError(404, `No route for ${req.method} ${req.path}`)));

  // eslint-disable-next-line no-unused-vars -- Express identifies error middleware by arity
  app.use((err, req, res, next) => {
    const status = err.status || 500;

    if (status >= 500) {
      log.error(`${req.method} ${req.path} → ${status}: ${err.message}`, err);
    }

    res.status(status).json({
      error: status >= 500 ? 'Internal server error' : err.message,
      ...(err.code ? { code: err.code } : {}),
    });
  });

  return app;
}

module.exports = { createApp };
