'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');

const { FGS, FGS_FULL, FGS_DEGRADED, FGS_TYPE_NAMES, hasMicrophone } = require('../../src/lib/fgsTypes');

test('foreground service types', async (t) => {
  await t.test('FULL is the value the Android manifest declares', () => {
    // These bits are duplicated from the platform constants because the two codebases
    // cannot share them. Pinning the number to what `aapt2 dump xmltree` reports for
    // the built APK is what keeps the admin page's decoding honest — if the manifest
    // and this ever drift, the page would silently mis-describe every child device.
    assert.equal(FGS_FULL, 0x40000088);
  });

  await t.test('DEGRADED keeps location and specialUse but not the microphone', () => {
    // What a service restarted after a boot or an update can hold. A child in this
    // state cannot be listened to, and the admin page has to say so.
    assert.equal(FGS_DEGRADED, FGS.LOCATION | FGS.SPECIAL_USE);
    assert.equal(hasMicrophone(FGS_DEGRADED), false);
  });

  await t.test('hasMicrophone tracks the bit', () => {
    assert.equal(hasMicrophone(FGS_FULL), true);
    assert.equal(hasMicrophone(FGS_DEGRADED), false);
    assert.equal(hasMicrophone(0), false);
  });

  await t.test('names decode in a readable order', () => {
    assert.deepEqual(FGS_TYPE_NAMES(FGS_FULL), ['location', 'microphone', 'specialUse']);
    assert.deepEqual(FGS_TYPE_NAMES(FGS_DEGRADED), ['location', 'specialUse']);
    assert.deepEqual(FGS_TYPE_NAMES(FGS.LOCATION), ['location']);
    assert.deepEqual(FGS_TYPE_NAMES(0), []);
  });

  await t.test('an unknown bit does not invent a name', () => {
    // A future Android version adding a type must show up as "not reported" rather
    // than as a wrong description.
    assert.deepEqual(FGS_TYPE_NAMES(1 << 20), []);
    assert.deepEqual(FGS_TYPE_NAMES(FGS.LOCATION | (1 << 20)), ['location']);
  });

  await t.test('a device that reports nothing decodes to nothing', () => {
    assert.deepEqual(FGS_TYPE_NAMES(null ?? 0), []);
  });
});
