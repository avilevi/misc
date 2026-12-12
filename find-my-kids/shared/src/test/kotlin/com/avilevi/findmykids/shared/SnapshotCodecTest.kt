package com.avilevi.findmykids.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotCodecTest {

    private val gal = ChildFix(
        id = "142755137", name = "Gal", lat = 31.9743737, lon = 34.7695996,
        accuracy = 12, battery = 69, seen = "2026-12-11 21:13:13+03:00",
        warnings = "administrator,accessibilityOff",
    )
    private val gaya = ChildFix(
        id = "167254489", name = "Gaya", lat = 32.07, lon = 34.78,
        accuracy = 6, battery = null, seen = "2026-12-11 21:13:44+03:00", warnings = null,
    )

    @Test
    fun roundTripKeepsEveryField() {
        val snapshot = Snapshot(ts = 1765470000000L, children = listOf(gal, gaya))
        val decoded = SnapshotCodec.decode(SnapshotCodec.encode(snapshot))
        assertEquals(snapshot, decoded)
    }

    @Test
    fun missingBatteryAndWarningsSurviveAsNull() {
        val decoded = SnapshotCodec.decode(
            SnapshotCodec.encode(Snapshot(1L, listOf(gaya))),
        )!!
        assertNull(decoded.children.single().battery)
        assertNull(decoded.children.single().warnings)
    }

    @Test
    fun emptySnapshotIsValid() {
        val decoded = SnapshotCodec.decode(SnapshotCodec.encode(Snapshot(2L, emptyList())))!!
        assertTrue(decoded.children.isEmpty())
    }

    @Test
    fun garbageDecodesToNull() {
        assertNull(SnapshotCodec.decode("not json".toByteArray()))
        assertNull(SnapshotCodec.decode(byteArrayOf()))
    }

    @Test
    fun refreshRequestRoundTrips() {
        assertEquals(42L, SnapshotCodec.decodeRefreshRequest(SnapshotCodec.encodeRefreshRequest(42L)))
        assertNull(SnapshotCodec.decodeRefreshRequest("nope".toByteArray()))
    }
}
