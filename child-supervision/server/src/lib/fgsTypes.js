'use strict';

/**
 * Foreground-service type bits, mirroring `FgsTypes.kt` on the Android side.
 *
 * Duplicated across the two codebases on purpose — they are platform constants from
 * `android.content.pm.ServiceInfo`, and neither side can import the other. The admin
 * page uses them to decode the bitmask a child reports into something a person can read,
 * because "fgs_types: 1073741960" tells you nothing and "location|microphone|specialUse"
 * tells you whether listening will work.
 */
const FGS = {
  LOCATION: 0x00000008,
  MICROPHONE: 0x00000080,
  SPECIAL_USE: 0x40000000,
};

/** What a fully-armed service holds. Matches the manifest's foregroundServiceType. */
const FGS_FULL = FGS.LOCATION | FGS.MICROPHONE | FGS.SPECIAL_USE; // 0x40000088

/** What a service restarted after a boot or an update can hold. */
const FGS_DEGRADED = FGS.LOCATION | FGS.SPECIAL_USE;

function FGS_TYPE_NAMES(mask) {
  const parts = [];
  if (mask & FGS.LOCATION) parts.push('location');
  if (mask & FGS.MICROPHONE) parts.push('microphone');
  if (mask & FGS.SPECIAL_USE) parts.push('specialUse');
  return parts;
}

function hasMicrophone(mask) {
  return (mask & FGS.MICROPHONE) !== 0;
}

module.exports = { FGS, FGS_FULL, FGS_DEGRADED, FGS_TYPE_NAMES, hasMicrophone };
