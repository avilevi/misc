'use strict';

const WebSocket = require('ws');
const crypto = require('crypto');

/**
 * A test client for the WebSocket protocol.
 *
 * Sockets are inherently asynchronous and a protocol test is fundamentally a sequence of
 * "send this, expect that". Without a helper that reads as that sequence, tests fill up
 * with listener bookkeeping and stop describing the behaviour they check.
 *
 * Messages are buffered, so `await next('hello_ack')` works whether the frame arrived
 * before or after the call — which matters because the server can answer faster than the
 * test gets around to awaiting.
 */
class TestSocket {
  constructor(ws) {
    this.ws = ws;
    this.buffer = [];
    this.waiters = [];
    this.closeInfo = null;
    this.closeWaiters = [];
    /** Binary frames are audio, and are kept apart from the JSON control stream. */
    this.binary = [];
    this.binaryWaiters = [];

    ws.on('message', (data, isBinary) => {
      if (isBinary) return this.#onBinary(Buffer.from(data));
      this.#onMessage(JSON.parse(data.toString()));
    });
    ws.on('close', (code, reason) => {
      this.closeInfo = { code, reason: reason?.toString() ?? '' };
      for (const w of this.waiters.splice(0)) {
        clearTimeout(w.timer);
        w.reject(new Error(`socket closed (${code}) while waiting for "${w.type}"`));
      }
      for (const resolve of this.closeWaiters.splice(0)) resolve(this.closeInfo);
    });
    ws.on('error', () => {
      /* the close handler reports it */
    });
  }

  static async open(wsUrl) {
    const ws = new WebSocket(wsUrl);
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('socket open timed out')), 5000);
      ws.once('open', () => {
        clearTimeout(timer);
        resolve();
      });
      ws.once('error', (e) => {
        clearTimeout(timer);
        reject(e);
      });
    });
    return new TestSocket(ws);
  }

  #onMessage(message) {
    const index = this.waiters.findIndex((w) => w.type === message.t);
    if (index !== -1) {
      const [waiter] = this.waiters.splice(index, 1);
      clearTimeout(waiter.timer);
      waiter.resolve(message);
      return;
    }
    this.buffer.push(message);
  }

  #onBinary(buf) {
    const [waiter] = this.binaryWaiters.splice(0, 1);
    if (waiter) {
      clearTimeout(waiter.timer);
      waiter.resolve(buf);
      return;
    }
    this.binary.push(buf);
  }

  /** Send a raw binary frame — this is how a child device produces audio. */
  sendBinary(buf) {
    this.ws.send(buf, { binary: true });
  }

  /** Await the next binary frame, or reject with what is buffered. */
  nextBinary(timeoutMs = 3000) {
    if (this.binary.length) return Promise.resolve(this.binary.shift());

    return new Promise((resolve, reject) => {
      const waiter = { resolve, reject, timer: null };
      waiter.timer = setTimeout(() => {
        this.binaryWaiters = this.binaryWaiters.filter((w) => w !== waiter);
        reject(new Error('timed out waiting for a binary frame'));
      }, timeoutMs);
      this.binaryWaiters.push(waiter);
    });
  }

  /** How many binary frames have arrived and not been consumed. */
  bufferedBinaryCount() {
    return this.binary.length;
  }

  /** Send a raw frame. Payload is wrapped in the standard envelope. */
  send(type, payload = {}) {
    this.ws.send(
      JSON.stringify({
        v: 1,
        t: type,
        id: crypto.randomUUID(),
        ts: Date.now(),
        d: payload,
      })
    );
  }

  /**
   * Await the next message of a given type.
   *
   * Consumes from the buffer first, so a message that arrived early is not lost. Rejects
   * on timeout with the types actually received, which turns "test hung" into a readable
   * failure.
   */
  next(type, timeoutMs = 3000) {
    const index = this.buffer.findIndex((m) => m.t === type);
    if (index !== -1) {
      const [message] = this.buffer.splice(index, 1);
      return Promise.resolve(message);
    }

    return new Promise((resolve, reject) => {
      const waiter = { type, resolve, reject, timer: null };
      waiter.timer = setTimeout(() => {
        this.waiters = this.waiters.filter((w) => w !== waiter);
        const seen = this.buffer.map((m) => m.t).join(', ') || '(none)';
        reject(new Error(`timed out waiting for "${type}"; buffered: ${seen}`));
      }, timeoutMs);
      this.waiters.push(waiter);
    });
  }

  /** Handshake. Resolves with the `hello_ack` payload. */
  async hello(token, role, extras = {}) {
    this.send('hello', { token, role, ...extras });
    const ack = await this.next('hello_ack');
    return ack.d;
  }

  /** Wait for the socket to close and report how. */
  waitForClose(timeoutMs = 5000) {
    if (this.closeInfo) return Promise.resolve(this.closeInfo);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(
        () => reject(new Error('timed out waiting for the socket to close')),
        timeoutMs
      );
      this.closeWaiters.push((info) => {
        clearTimeout(timer);
        resolve(info);
      });
    });
  }

  /** Send and wait for the correlated reply — the `reply_to` contract. */
  async request(type, payload, replyType, timeoutMs = 3000) {
    const id = crypto.randomUUID();
    this.ws.send(JSON.stringify({ v: 1, t: type, id, ts: Date.now(), d: payload }));

    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const reply = await this.next(replyType, deadline - Date.now());
      if (reply.reply_to === id) return reply;
    }
    throw new Error(`no ${replyType} correlated with ${type}`);
  }

  close() {
    try {
      this.ws.close();
    } catch {
      /* already closing */
    }
  }

  terminate() {
    try {
      this.ws.terminate();
    } catch {
      /* already gone */
    }
  }

  get closed() {
    return this.closeInfo !== null;
  }
}

module.exports = { TestSocket };
