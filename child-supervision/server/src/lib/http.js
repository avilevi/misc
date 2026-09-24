'use strict';

/**
 * Wrap an async route handler so a rejected promise reaches Express's error middleware.
 *
 * Express 4 does not await handlers — without this, a thrown error inside an `async`
 * route becomes an unhandled rejection and the request hangs until it times out.
 */
function asyncHandler(fn) {
  return (req, res, next) => Promise.resolve(fn(req, res, next)).catch(next);
}

/** Throwable with an HTTP status attached, caught by the error middleware in app.js. */
function httpError(status, message, code) {
  const err = new Error(message);
  err.status = status;
  if (code) err.code = code;
  return err;
}

/** Flatten a ZodError into one readable sentence for the client. */
function firstIssue(error) {
  const issue = error.issues?.[0];
  if (!issue) return 'Invalid request body.';
  const path = issue.path?.join('.');
  return path ? `${path}: ${issue.message}` : issue.message;
}

/**
 * Validate a request body, throwing a 400 with a useful message rather than letting a
 * malformed field reach Prisma as a 500.
 */
function validateBody(schema, body) {
  const parsed = schema.safeParse(body);
  if (!parsed.success) throw httpError(400, firstIssue(parsed.error));
  return parsed.data;
}

module.exports = { asyncHandler, httpError, validateBody, firstIssue };
