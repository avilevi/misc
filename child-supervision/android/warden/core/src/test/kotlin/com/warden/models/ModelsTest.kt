package com.warden.models

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The DTOs and their parsing.
 *
 * Every field is nullable or defaulted so Moshi never throws on a key the server has not
 * sent. That is what lets a server that adds or renames a field degrade to a null
 * instead of crashing — and this app's crashes would land on a child's phone, where
 * there is no easy way to debug them.
 */
class ModelsTest {

    private val moshi: Moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()

    private fun device(json: String): DeviceDto =
        moshi.adapter(DeviceDto::class.java).fromJson(json)!!

    @Test
    fun `isChild distinguishes the roles`() {
        assertTrue(device("""{"role":"child"}""").isChild)
        assertFalse(device("""{"role":"parent"}""").isChild)
    }

    @Test
    fun `hasFix requires both coordinates`() {
        assertFalse("neither", device("{}").hasFix)
        assertFalse("latitude only", device("""{"last_lat":32.0}""").hasFix)
        assertFalse("longitude only", device("""{"last_lon":34.0}""").hasFix)
        assertTrue("both", device("""{"last_lat":32.0,"last_lon":34.0}""").hasFix)
    }

    @Test
    fun `a completely empty object parses without throwing`() {
        // The server adding, renaming or temporarily omitting fields must not be fatal.
        val d = device("{}")

        assertEquals("", d.deviceId)
        assertEquals("child", d.role)
        assertEquals("", d.label)
        assertFalse(d.online)
        assertFalse(d.micReady)
        assertFalse(d.hasFix)
        assertNull(d.batteryPct)
        assertNull(d.lastSeenAt)
    }

    @Test
    fun `unknown keys are ignored rather than fatal`() {
        val d = device("""{"device_id":"abc","role":"child","something_new":42}""")
        assertEquals("abc", d.deviceId)
    }

    @Test
    fun `mic_ready defaults to false when the server omits it`() {
        // The safe default matters: claiming listening is available when it is not
        // produces silence with no explanation, which is the failure this whole
        // mechanism exists to avoid.
        assertFalse(device("""{"role":"child"}""").micReady)
        assertTrue(device("""{"role":"child","mic_ready":true}""").micReady)
    }

    @Test
    fun `mic_state and call_capture parse with safe defaults`() {
        val empty = device("{}")
        assertNull("an older child reports no state", empty.micState)
        assertFalse(empty.callCapture)

        val call = device(
            """{"role":"child","mic_ready":true,"mic_state":"in_call","call_capture":true}"""
        )
        assertEquals("in_call", call.micState)
        assertTrue(call.callCapture)
        assertTrue(call.micInCall)
        assertFalse(call.micInUse)
    }

    @Test
    fun `canAttemptListen accounts for the live microphone state`() {
        // An older child has no mic_state; the old rule — micReady alone — applies.
        assertTrue(device("""{"mic_ready":true}""").canAttemptListen)
        assertFalse(device("""{"mic_ready":false}""").canAttemptListen)

        assertTrue(device("""{"mic_ready":true,"mic_state":"free"}""").canAttemptListen)

        // A call or another app blocks unless the child can attempt call capture.
        assertFalse(device("""{"mic_ready":true,"mic_state":"in_call"}""").canAttemptListen)
        assertTrue(
            device("""{"mic_ready":true,"mic_state":"in_call","call_capture":true}""")
                .canAttemptListen
        )
        assertFalse(device("""{"mic_ready":true,"mic_state":"in_use"}""").canAttemptListen)
        assertTrue(
            device("""{"mic_ready":true,"mic_state":"in_use","call_capture":true}""")
                .canAttemptListen
        )

        // The FGS microphone type still has to be there, whatever the live state.
        assertFalse(
            device("""{"mic_ready":false,"mic_state":"free","call_capture":true}""")
                .canAttemptListen
        )
    }

    @Test
    fun `a session response parses`() {
        val json = """
            {
              "access_token": "abc",
              "refresh_token": "def",
              "expires_in": 1800,
              "account": {"account_id": 7, "email": "a@b.c", "display_name": "Avi"},
              "device_id": "11111111-1111-4111-8111-111111111111"
            }
        """.trimIndent()

        val session = moshi.adapter(SessionResponse::class.java).fromJson(json)!!
        assertEquals("abc", session.accessToken)
        assertEquals(1800L, session.expiresIn)
        assertEquals(7L, session.account?.accountId)
        assertEquals("Avi", session.account?.displayName)
    }

    @Test
    fun `a pairing response parses`() {
        val json = """{"code":"7K4M-9Q2P","expires_at":1790240000000,"qr_payload":"warden://pair?c=7K4M9Q2P"}"""
        val response = moshi.adapter(PairingCodeResponse::class.java).fromJson(json)!!

        assertEquals("7K4M-9Q2P", response.code)
        assertEquals(1790240000000L, response.expiresAt)
    }

    @Test
    fun `a redeem response parses`() {
        val json = """{"device_id":"abc","device_token":"tok","account_id":3,"label":"Daniel's phone"}"""
        val response = moshi.adapter(RedeemResponse::class.java).fromJson(json)!!

        assertEquals("abc", response.deviceId)
        assertEquals("tok", response.deviceToken)
        assertEquals(3L, response.accountId)
    }

    @Test
    fun `a location point round-trips`() {
        val point = LocationPointDto(
            capturedAt = 1_700_000_000_000,
            lat = 32.0853,
            lon = 34.7818,
            accuracyM = 8.5,
            batteryPct = 66,
            isCharging = false,
        )

        val adapter = moshi.adapter(LocationPointDto::class.java)
        val restored = adapter.fromJson(adapter.toJson(point))!!

        assertEquals(point.capturedAt, restored.capturedAt)
        assertEquals(point.lat, restored.lat, 0.000001)
        assertEquals(point.batteryPct, restored.batteryPct)
        assertEquals(point.isCharging, restored.isCharging)
    }

    @Test
    fun `null optional location fields are omitted rather than serialised as null`() {
        // The server's schemas accept null, but omitting is tidier on the wire and keeps
        // a stationary phone's frames as small as possible.
        val json = moshi.adapter(LocationPointDto::class.java)
            .toJson(LocationPointDto(capturedAt = 1, lat = 2.0, lon = 3.0))

        assertFalse("null fields should not appear", json.contains("null"))
        assertTrue(json.contains("\"lat\""))

        // And the server can read what we actually send.
        assertTrue(json.contains("captured_at"))
    }

    @Test
    fun `server settings are read from the hello_ack shape`() {
        val json = """{"location_interval_sec":45,"location_min_distance_m":50,"audio_allowed":false}"""
        val ack = moshi.adapter(HelloAckProbe::class.java).fromJson(json)!!

        assertEquals(45, ack.locationIntervalSec)
        assertEquals(50, ack.locationMinDistanceM)
        assertFalse(ack.audioAllowed)
    }

    /** Mirrors the fields the client reads out of `hello_ack`'s settings object. */
    private data class HelloAckProbe(
        @com.squareup.moshi.Json(name = "location_interval_sec") val locationIntervalSec: Int = 30,
        @com.squareup.moshi.Json(name = "location_min_distance_m") val locationMinDistanceM: Int = 25,
        @com.squareup.moshi.Json(name = "audio_allowed") val audioAllowed: Boolean = true,
    )
}
