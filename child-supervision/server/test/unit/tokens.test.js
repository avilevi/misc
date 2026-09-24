'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');

const {
  mintDeviceToken,
  generatePairingCode,
  normalizePairingCode,
  sha256,
  safeEqual,
} = require('../../src/lib/tokens');

test('pairing codes', async (t) => {
  await t.test('are formatted as XXXX-XXXX', () => {
    for (let i = 0; i < 200; i++) {
      assert.match(generatePairingCode(), /^[0-9A-Z]{4}-[0-9A-Z]{4}$/);
    }
  });

  await t.test('never contain the excluded confusable letters', () => {
    // Crockford base32 drops I, L, O and U precisely because they are misread as 1, 1,
    // 0 and V. If one ever appears, codes become unreadable over the phone.
    for (let i = 0; i < 500; i++) {
      assert.doesNotMatch(generatePairingCode(), /[ILOU]/, 'excluded letter appeared');
    }
  });

  await t.test('do not repeat across a realistic sample', () => {
    // Not a statistical proof of randomness — a smoke test that the generator is not
    // seeded or truncated in a way that collapses its space.
    const codes = new Set();
    for (let i = 0; i < 2000; i++) codes.add(generatePairingCode());
    assert.ok(codes.size > 1990, `expected near-unique codes, got ${codes.size}/2000`);
  });
});

test('normalizePairingCode', async (t) => {
  await t.test('accepts the canonical form unchanged', () => {
    assert.equal(normalizePairingCode('7K4M-9Q2P'), '7K4M-9Q2P');
  });

  await t.test('restores the dash and case', () => {
    assert.equal(normalizePairingCode('7k4m9q2p'), '7K4M-9Q2P');
    assert.equal(normalizePairingCode('7k4m 9q2p'), '7K4M-9Q2P');
    assert.equal(normalizePairingCode(' 7K4M9Q2P '), '7K4M-9Q2P');
  });

  await t.test('maps the confusables back onto their intended characters', () => {
    // Someone reading a code off another screen types 0 for O and 1 or I for L. The
    // generated alphabet never contains those, so mapping them is unambiguous.
    assert.equal(normalizePairingCode('O123-4567'), '0123-4567');
    assert.equal(normalizePairingCode('I123-4567'), '1123-4567');
    assert.equal(normalizePairingCode('L123-4567'), '1123-4567');
  });

  await t.test('rejects anything that is not exactly eight characters', () => {
    assert.equal(normalizePairingCode('7K4M-9Q2'), '', 'seven chars');
    assert.equal(normalizePairingCode('7K4M-9Q2PP'), '', 'nine chars');
    assert.equal(normalizePairingCode(''), '', 'empty');
    assert.equal(normalizePairingCode('----'), '', 'dashes only');
    assert.equal(normalizePairingCode(null), '', 'null');
    assert.equal(normalizePairingCode(undefined), '', 'undefined');
    assert.equal(normalizePairingCode(12345678), '', 'a number');
  });
});

test('device tokens', async (t) => {
  await t.test('are long, URL-safe and unique', () => {
    const tokens = new Set();
    for (let i = 0; i < 1000; i++) {
      const token = mintDeviceToken();
      assert.match(token, /^[A-Za-z0-9_-]+$/, 'must survive being put in a URL');
      assert.ok(token.length >= 40, `expected >= 40 chars, got ${token.length}`);
      tokens.add(token);
    }
    assert.equal(tokens.size, 1000);
  });
});

test('sha256', async (t) => {
  await t.test('is deterministic and hex-encoded', () => {
    const a = sha256('hello');
    assert.equal(a, sha256('hello'));
    assert.match(a, /^[0-9a-f]{64}$/);
    assert.notEqual(a, sha256('hello '));
  });

  await t.test('never returns the input', () => {
    // The whole point is that a database read yields nothing replayable.
    const token = mintDeviceToken();
    assert.notEqual(sha256(token), token);
    assert.ok(!sha256(token).includes(token));
  });
});

test('safeEqual', async (t) => {
  await t.test('compares equal values and rejects different ones', () => {
    assert.equal(safeEqual('abc', 'abc'), true);
    assert.equal(safeEqual('abc', 'abd'), false);
  });

  await t.test('rejects a length mismatch without throwing', () => {
    // timingSafeEqual throws on differing lengths; this wrapper must not, or a
    // short input would become a 500 instead of a rejection.
    assert.equal(safeEqual('abc', 'abcd'), false);
    assert.equal(safeEqual('', 'abc'), false);
  });
});
