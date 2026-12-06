package com.warden.api

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.warden.Prefs
import com.warden.models.DeviceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The REST client's actual request behaviour, against a real HTTP server.
 *
 * This exists because of a bug that unit tests of parsing could never have caught: the
 * client was picking its OkHttp instance based on whether the request already carried an
 * `Authorization` header — but that header is added by the interceptor on the other
 * instance. The result was that **no authenticated request ever sent a token**, and the
 * 401-refresh path never ran at all.
 *
 * It stayed hidden for a while because the parent's device list comes from the WebSocket
 * handshake rather than REST, so the app looked healthy. Adding a device was the first
 * thing that made it visible.
 *
 * The lesson encoded here: assert on what goes over the wire, not on what the code
 * appears to do.
 */
@RunWith(RobolectricTestRunner::class)
class ApiClientTest {

    private lateinit var ctx: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()

        runBlocking {
            Prefs.clearAll(ctx)
            Prefs.setServerUrl(ctx, server.url("/").toString().trimEnd('/'))
            Prefs.setRole(ctx, Prefs.ROLE_PARENT)
            Prefs.saveParentSession(
                ctx,
                accessToken = "the-access-token",
                refreshToken = "the-refresh-token",
                email = "parent@test.local",
                displayName = null,
                deviceId = "device-1",
            )
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(body: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    // ── The bug ───────────────────────────────────────────────────────────────

    @Test
    fun `an authenticated request carries the bearer token`() {
        server.enqueue(json("""{"devices":[]}"""))

        runBlocking { ApiClient(ctx).listDevices() }

        val sent = server.takeRequest()
        assertEquals(
            "no Authorization header was sent — this is the bug that made every " +
                "authenticated endpoint return 401",
            "Bearer the-access-token",
            sent.getHeader("Authorization"),
        )
        assertEquals("/api/v1/devices", sent.path)
    }

    @Test
    fun `the token is sent on every kind of authenticated call`() {
        // Not just GETs. The original bug affected all of them equally, and a fix that
        // only covered one verb would be worse than useless.
        runBlocking {
            server.enqueue(json("""{"devices":[]}"""))
            ApiClient(ctx).listDevices()

            server.enqueue(json("""{"code":"ABCD-1234","expires_at":1}"""))
            ApiClient(ctx).createPairingCode(null)

            server.enqueue(json("""{"status":"pending"}"""))
            ApiClient(ctx).pairingStatus("ABCD-1234")
        }

        repeat(3) { index ->
            val sent = server.takeRequest()
            assertEquals(
                "request ${index + 1} (${sent.method} ${sent.path}) sent no token",
                "Bearer the-access-token",
                sent.getHeader("Authorization"),
            )
        }
    }

    // ── Refresh ───────────────────────────────────────────────────────────────

    @Test
    fun `a 401 rotates the session and replays the request with the new token`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"expired"}"""))
        server.enqueue(
            json("""{"access_token":"fresh-token","refresh_token":"new-refresh","expires_in":1800,"account":{"account_id":1,"email":"parent@test.local"}}""")
        )
        server.enqueue(json("""{"devices":[]}"""))

        val devices = runBlocking { ApiClient(ctx).listDevices() }

        assertTrue("the call should have succeeded after refreshing", devices.isEmpty())

        val first = server.takeRequest()
        assertEquals("/api/v1/devices", first.path)
        assertEquals("Bearer the-access-token", first.getHeader("Authorization"))

        val refresh = server.takeRequest()
        assertEquals("/api/v1/auth/refresh", refresh.path)

        val replay = server.takeRequest()
        assertEquals("/api/v1/devices", replay.path)
        assertEquals(
            "the replay must use the rotated token, not the dead one",
            "Bearer fresh-token",
            replay.getHeader("Authorization"),
        )
    }

    @Test
    fun `the rotated token is persisted for the next call`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        server.enqueue(
            json("""{"access_token":"fresh-token","refresh_token":"new-refresh","expires_in":1800}""")
        )
        server.enqueue(json("""{"devices":[]}"""))

        runBlocking {
            ApiClient(ctx).listDevices()
            server.takeRequest() // original
            server.takeRequest() // refresh
            server.takeRequest() // replay

            server.enqueue(json("""{"devices":[]}"""))
            ApiClient(ctx).listDevices()

            val next = server.takeRequest()
            assertEquals(
                "the refreshed token must be stored, or every later call re-refreshes",
                "Bearer fresh-token",
                next.getHeader("Authorization"),
            )
        }
    }

    @Test
    fun `a refused refresh and an unreachable server are different answers`() {
        // The distinction the socket's recovery depends on: "the server says no" ends the
        // session, "we never asked" says nothing at all. Collapsing them is how a network
        // blip told a parent with a live session to sign in again.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Session expired."}"""))

        val refused = runBlocking { ApiClient(ctx).refresh() }

        assertEquals(RefreshOutcome.Rejected, refused)
    }

    @Test
    fun `a refresh that cannot reach the server is unavailable, not rejected`() {
        // Nothing is listening on port 1, so the failure is a connection error rather
        // than an answer.
        runBlocking {
            Prefs.setServerUrl(ctx, "http://127.0.0.1:1")
            val outcome = ApiClient(ctx).refresh()
            assertTrue(
                "expected Unavailable, got $outcome",
                outcome is RefreshOutcome.Unavailable,
            )
        }
    }

    @Test
    fun `concurrent refreshes rotate the token once`() {
        // The live bug behind "session expired": refresh tokens are single-use, and every
        // screen had its own client, so a burst of refresh attempts rotated the same
        // token several times over. The losers presented a token revoked microseconds
        // earlier, got a 401, and reported the session as dead — while the winner's fresh
        // tokens sat unused in storage.
        //
        // One client per process, and a rotation that just happened is shared rather than
        // repeated, so the burst costs the server exactly one request.
        server.enqueue(
            json("""{"access_token":"fresh-token","refresh_token":"new-refresh","expires_in":1800}""")
        )

        val client = ApiClient(ctx)
        val outcomes = runBlocking {
            coroutineScope {
                (1..3).map { async(Dispatchers.IO) { client.refresh() } }.awaitAll()
            }
        }

        assertEquals("three callers, one rotation", 1, server.requestCount)
        assertTrue(
            "every caller should get the live token, got $outcomes",
            outcomes.all { it is RefreshOutcome.Refreshed && it.accessToken == "fresh-token" },
        )
    }

    @Test
    fun `a dead refresh token surfaces the original 401`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Unauthorized"}"""))
        // The refresh itself fails.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Invalid token"}"""))

        val error = runCatching { runBlocking { ApiClient(ctx).listDevices() } }.exceptionOrNull()

        assertNotNull("the caller must see a failure, not silent emptiness", error)
        assertTrue(error is ApiException)
        assertEquals(401, (error as ApiException).statusCode)
        assertEquals(
            "the original 401 should be returned rather than re-fetched",
            2,
            server.requestCount,
        )
    }

    // ── Credential endpoints must not be retried ──────────────────────────────

    @Test
    fun `a failed login is reported without attempting a refresh`() {
        // A 401 here means the password is wrong. Retrying after a token refresh would
        // send the same wrong password again and replace a clear error with a confusing
        // one — and for /auth/refresh itself, it would recurse.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Email or password is incorrect."}"""))

        val error = runCatching {
            runBlocking { ApiClient(ctx).login("parent@test.local", "wrong-password") }
        }.exceptionOrNull()

        assertNotNull(error)
        assertEquals(401, (error as ApiException).statusCode)
        assertEquals("only the login request should have been made", 1, server.requestCount)
    }

    @Test
    fun `login still sends no token when there is a stale one stored`() {
        // A login must not be attributed to the previous session.
        server.enqueue(json("""{"access_token":"a","refresh_token":"b","expires_in":1}"""))

        runBlocking { ApiClient(ctx).login("parent@test.local", "hunter2two-two") }

        val sent = server.takeRequest()
        assertNull(
            "a login carrying the old session's bearer token is wrong",
            sent.getHeader("Authorization"),
        )
    }

    // ── The watch hand-off ────────────────────────────────────────────────────

    @Test
    fun `a watch session carries the phone token, not the stored one`() {
        // The watch has no session of its own when it makes this call. If the interceptor
        // attached (or overwrote with) a token from Prefs, the exchange would either be
        // unauthenticated or authorised by the wrong install entirely.
        server.enqueue(
            json("""{"access_token":"watch-access","refresh_token":"watch-refresh","expires_in":1800,"device_id":"watch-1"}""")
        )

        runBlocking {
            ApiClient(ctx).watchSession(
                phoneAccessToken = "phone-access-token",
                device = DeviceInfo(installId = "watch-install-123", label = "Watch"),
            )
        }

        val sent = server.takeRequest()
        assertEquals("/api/v1/auth/watch-session", sent.path)
        assertEquals("Bearer phone-access-token", sent.getHeader("Authorization"))
        val body = sent.body.readUtf8()
        assertTrue(
            "the watch's own install id must be in the body, got $body",
            body.contains("\"install_id\":\"watch-install-123\""),
        )
    }

    @Test
    fun `a rejected watch session is reported without a refresh`() {
        // A 401 here means the phone's hand-off token expired. Refreshing this install's
        // token would not help — the watch may not even have one yet — so it must be
        // reported, exactly like a failed login.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Invalid token"}"""))

        val error = runCatching {
            runBlocking {
                ApiClient(ctx).watchSession(
                    phoneAccessToken = "expired",
                    device = DeviceInfo(installId = "watch-install-123"),
                )
            }
        }.exceptionOrNull()

        assertNotNull(error)
        assertEquals(401, (error as ApiException).statusCode)
        assertEquals("only the exchange should have been attempted", 1, server.requestCount)
    }

    // ── Request bodies ────────────────────────────────────────────────────────

    @Test
    fun `renaming a device sends the label the server expects`() {
        // These used to be built by handing a raw `Map` to `Moshi.adapter(body.javaClass)`,
        // which has no type parameters to work from. The serialisation was accidental at
        // best — the same class of bug as the bearer token that never went out, and just
        // as invisible.
        server.enqueue(json("""{"device_id":"d1","label":"Daniel","role":"child"}"""))

        runBlocking { ApiClient(ctx).renameDevice("d1", "Daniel") }

        val sent = server.takeRequest()
        assertEquals("PATCH", sent.method)
        assertEquals("/api/v1/devices/d1", sent.path)
        assertEquals("""{"label":"Daniel"}""", sent.body.readUtf8())
    }

    @Test
    fun `renaming yourself sends the display name`() {
        server.enqueue(json("""{"account_id":1,"email":"p@test.local","display_name":"Ami"}"""))

        val account = runBlocking { ApiClient(ctx).updateProfile("Ami") }

        val sent = server.takeRequest()
        assertEquals("PATCH", sent.method)
        assertEquals("/api/v1/auth/me", sent.path)
        assertEquals("""{"display_name":"Ami"}""", sent.body.readUtf8())
        assertEquals("Ami", account.displayName)
    }

    @Test
    fun `clearing a name sends an explicit empty string, not an omission`() {
        // Moshi omits nulls, so a null would send `{}`. On a PATCH an omitted field reads
        // as "leave it alone" — the opposite of clearing. An explicit "" says what is
        // meant, and survives the server later deciding omissions mean "unchanged".
        server.enqueue(json("""{"account_id":1,"email":"p@test.local","display_name":null}"""))

        runBlocking { ApiClient(ctx).updateProfile("   ") }

        assertEquals("""{"display_name":""}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun `a name is trimmed before it is stored`() {
        server.enqueue(json("""{"account_id":1,"display_name":"Ami"}"""))

        runBlocking { ApiClient(ctx).updateProfile("  Ami  ") }

        assertEquals("""{"display_name":"Ami"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun `removing a device issues a delete to that device`() {
        server.enqueue(MockResponse().setResponseCode(204))

        runBlocking { ApiClient(ctx).revokeDevice("d1") }

        val sent = server.takeRequest()
        assertEquals("DELETE", sent.method)
        assertEquals("/api/v1/devices/d1", sent.path)
        assertEquals("Bearer the-access-token", sent.getHeader("Authorization"))
    }

    @Test
    fun `an unauthenticated request sends no token when none is stored`() {
        runBlocking {
            Prefs.clearAll(ctx)
            Prefs.setServerUrl(ctx, server.url("/").toString().trimEnd('/'))
        }

        server.enqueue(json("""{"code":"ABCD-1234","expires_at":1}"""))
        runBlocking { ApiClient(ctx).createPairingCode(null) }

        assertNull(server.takeRequest().getHeader("Authorization"))
    }
}
