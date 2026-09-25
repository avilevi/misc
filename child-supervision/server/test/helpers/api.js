'use strict';

/**
 * Thin REST client for the tests.
 *
 * Uses the platform `fetch` rather than a library: the API surface under test is small,
 * and a helper that returns `{status, body}` for everything makes it easy to assert on
 * the failures (409, 401, 404, 429) that are half the value of these tests.
 */
class Api {
  constructor(baseUrl) {
    this.baseUrl = baseUrl.replace(/\/$/, '');
  }

  async request(method, path, { body, token, deviceToken, headers = {} } = {}) {
    const response = await fetch(`${this.baseUrl}/api/v1${path}`, {
      method,
      headers: {
        ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
        ...(deviceToken ? { 'X-Device-Token': deviceToken } : {}),
        ...headers,
      },
      ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    });

    const text = await response.text();
    let parsed = null;
    if (text) {
      try {
        parsed = JSON.parse(text);
      } catch {
        parsed = { raw: text };
      }
    }

    return { status: response.status, body: parsed };
  }

  get(path, opts) {
    return this.request('GET', path, opts);
  }

  post(path, body, opts) {
    return this.request('POST', path, { body, ...opts });
  }

  patch(path, body, opts) {
    return this.request('PATCH', path, { body, ...opts });
  }

  delete(path, opts) {
    return this.request('DELETE', path, opts);
  }

  health() {
    return fetch(`${this.baseUrl}/readyz`).then((r) => r.json());
  }

  // ── Convenience wrappers that throw on failure ───────────────────────────
  // For setup steps, where a failure means the test is wrong rather than the code.
  // Assertions in the tests themselves use the raw methods above.

  async registerParent({ email, password = 'correct-horse-battery', displayName, installId } = {}) {
    const { status, body } = await this.post('/auth/register', {
      email,
      password,
      display_name: displayName ?? null,
      device: {
        install_id: installId ?? `test-${Math.random().toString(36).slice(2, 12)}`,
        label: 'Test parent',
        model: 'node',
        platform: 'test',
      },
    });
    if (status !== 201) throw new Error(`register failed: ${status} ${JSON.stringify(body)}`);
    return body;
  }

  async createCode(token, labelHint = null) {
    const { status, body } = await this.post(
      '/pairing/codes',
      { label_hint: labelHint },
      { token }
    );
    if (status !== 201) throw new Error(`createCode failed: ${status} ${JSON.stringify(body)}`);
    return body;
  }

  /** Redeem a pairing code and return {deviceId, deviceToken}. */
  async pairChild(code) {
    const { status, body } = await this.post('/pairing/redeem', {
      code,
      device: { label: 'Test child phone', model: 'node', platform: 'test', sdk_int: 34 },
    });
    if (status !== 201) throw new Error(`redeem failed: ${status} ${JSON.stringify(body)}`);
    return { deviceId: body.device_id, deviceToken: body.device_token };
  }

  /**
   * Full setup: a family with one parent and one paired child.
   *
   * Returns `installId` too, so a test can open a WebSocket as the same parent *phone*
   * rather than an invented second one. The app sends the same install id on login and
   * on the handshake, and the device row is keyed on it — a fixture that omits it
   * silently creates a second parent device, which then shows up in assertions about
   * "the device that did this".
   */
  async family({ email = `parent-${Date.now()}-${Math.random().toString(36).slice(2, 8)}@test.local` } = {}) {
    const installId = `install-${Math.random().toString(36).slice(2, 12)}`;
    const parent = await this.registerParent({ email, installId });
    const code = await this.createCode(parent.access_token, 'Test child');
    const child = await this.pairChild(code.code);
    return {
      email,
      installId,
      token: parent.access_token,
      refreshToken: parent.refresh_token,
      accountId: parent.account.account_id,
      parentDeviceId: parent.device_id,
      childDeviceId: child.deviceId,
      childToken: child.deviceToken,
    };
  }
}

module.exports = { Api };
