package com.warden

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone-to-watch hand-off crosses an APK boundary, where two builds installed weeks
 * apart have to agree. These tests pin the parts that would fail silently: a payload
 * that cannot be read, or one from a newer phone that an older watch should ignore
 * rather than half-apply.
 */
class WearProtocolTest {

    @Test
    fun `a config round-trips`() {
        val config = WatchConfig(
            serverUrl = "https://child.nvlf.uk",
            accessToken = "phone-access-token",
            email = "parent@test.local",
            displayName = "Avi",
            language = "he",
        )

        val decoded = WearProtocol.decodeConfig(WearProtocol.encodeConfig(config))

        assertNotNull(decoded)
        assertEquals(config, decoded)
    }

    @Test
    fun `a config from a newer phone is ignored`() {
        // Half-understanding a future payload is worse than declining it: the watch
        // would burn the phone's one access token on an exchange it may not need.
        val json = """
            {"v":99,"server_url":"https://child.nvlf.uk","access_token":"token-token-token"}
        """.trimIndent()

        assertNull(WearProtocol.decodeConfig(json))
    }

    @Test
    fun `a config without a server or token is ignored`() {
        assertNull(WearProtocol.decodeConfig("""{"v":1,"server_url":"","access_token":"x"}"""))
        assertNull(WearProtocol.decodeConfig("""{"v":1,"server_url":"https://x","access_token":""}"""))
        assertNull(WearProtocol.decodeConfig("not json"))
    }

    @Test
    fun `an acknowledgement round-trips both ways`() {
        val ok = WearProtocol.decodeAck(
            WearProtocol.encodeAck(WatchConfigAck(ok = true, deviceId = "watch-1"))
        )
        assertTrue(ok!!.ok)
        assertEquals("watch-1", ok.deviceId)

        val failed = WearProtocol.decodeAck(
            WearProtocol.encodeAck(WatchConfigAck(ok = false, error = "hand-off expired"))
        )
        assertFalse(failed!!.ok)
        assertEquals("hand-off expired", failed.error)
    }

    @Test
    fun `unknown fields are tolerated`() {
        // The phone may be updated before the watch. A field it does not know must not
        // make the whole hand-off unreadable.
        val json = """
            {"v":1,"server_url":"https://child.nvlf.uk","access_token":"token-token-token",
             "language":"en","future_field":{"nested":true}}
        """.trimIndent()

        val decoded = WearProtocol.decodeConfig(json)
        assertNotNull(decoded)
        assertEquals("en", decoded!!.language)
    }
}
