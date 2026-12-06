package com.warden.api

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.warden.Prefs
import com.warden.models.LocationPointDto
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections

/**
 * The socket's handshake discipline.
 *
 * The server refuses a client whose first frame is not `hello`, and it is right to: an
 * unidentified socket should not be able to do anything. The client has to hold up its
 * end, and it did not — a heartbeat left over from a previous connection could fire in
 * the window between a new socket opening and its `hello` going out, landing a `ping`
 * first. The server closed it with 4401, the connection churned, and the phone reported
 * "monitoring is on" throughout while sending nothing.
 *
 * The fix is an invariant rather than tighter timing: **nothing is sent on a socket
 * until that socket has completed its handshake**. These tests hold it in place.
 */
@RunWith(RobolectricTestRunner::class)
class WebSocketManagerTest {

    private lateinit var ctx: Context
    private lateinit var server: MockWebServer
    private var manager: WebSocketManager? = null

    /** Every frame the server actually received, in order. */
    private val received: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
        received.clear()

        runBlocking {
            Prefs.clearAll(ctx)
            Prefs.setServerUrl(ctx, server.url("/").toString().trimEnd('/'))
            Prefs.setRole(ctx, Prefs.ROLE_CHILD)
            Prefs.saveChildSession(ctx, deviceToken = "device-token-abcdefghij", deviceId = "d1", label = "Test")
        }
    }

    @After
    fun tearDown() {
        manager?.shutdown()
        manager = null

        // MockWebServer's shutdown waits for its connection queue to drain, and a
        // WebSocket that the client dropped abruptly can leave it waiting. That is a
        // teardown artefact, not a statement about the code under test — the assertions
        // above already ran — so it is swallowed rather than allowed to fail a passing
        // test.
        try {
            server.shutdown()
        } catch (_: Exception) {
        }
    }

    /** Frames received that were not the opening hello. */
    private fun framesAfterHello(): List<String> =
        received.toList().filter { JSONObject(it).optString("t") != "hello" }

    private fun firstFrameType(): String? =
        received.firstOrNull()?.let { JSONObject(it).optString("t") }

    /**
     * A server that answers `hello` after [ackDelayMs], so a test can attempt a send
     * inside the window where the socket is open but not yet acknowledged.
     */
    private fun upgradeDelayingAck(ackDelayMs: Long) {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.add(text)
                    if (JSONObject(text).optString("t") != "hello") return

                    Thread {
                        Thread.sleep(ackDelayMs)
                        webSocket.send(
                            """{"v":1,"t":"hello_ack","id":"a","ts":0,"d":{
                                 "session_id":1,"server_time":1,"device_id":"d1","account_id":1,
                                 "role":"child","heartbeat_interval_s":25,
                                 "settings":{"location_interval_sec":30,"location_min_distance_m":25},
                                 "peers":[],"pending_commands":[]}}"""
                        )
                    }.start()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    // Expected on teardown.
                }
            })
        )
    }

    /** Null models a device that has been unpaired — there is nothing to connect with. */
    private var token: String? = "device-token-abcdefghij"

    private fun start(role: String = Prefs.ROLE_CHILD): WebSocketManager {
        val socket = WebSocketManager(ctx, role) { token }
        manager = socket
        socket.start()
        return socket
    }

    private fun samplePoint() = LocationPointDto(
        capturedAt = System.currentTimeMillis(),
        lat = 32.0853,
        lon = 34.7818,
        accuracyM = 10.0,
    )

    // ── The invariant ─────────────────────────────────────────────────────────

    @Test
    fun `hello is the very first frame on a new socket`() {
        upgradeDelayingAck(0)
        start()

        Thread.sleep(600)

        assertEquals("hello", firstFrameType())
    }

    @Test
    fun `nothing is sent while the handshake is still in flight`() {
        // The window the bug lived in: the socket is open and hello has gone out, but
        // the server has not acknowledged. Anything sent here is refused and takes the
        // connection down.
        upgradeDelayingAck(700)
        val socket = start()

        Thread.sleep(300) // hello sent, ack deliberately still pending

        assertFalse(
            "a location must not be sent before the handshake completes",
            socket.sendLocation(samplePoint()),
        )
        assertFalse("nor a state update", socket.sendState(mapOf("battery_pct" to 50)))
        assertFalse("nor a ping", socket.sendEvent("info", "test"))

        assertEquals(
            "only hello should have reached the server, got: $received",
            listOf("hello"),
            received.map { JSONObject(it).optString("t") },
        )
    }

    @Test
    fun `sending works once the handshake has completed`() {
        upgradeDelayingAck(0)
        val socket = start()

        Thread.sleep(600)

        assertTrue("a location should go out after hello_ack", socket.sendLocation(samplePoint()))
        Thread.sleep(200)

        assertEquals(listOf("hello", "location"), received.map { JSONObject(it).optString("t") })
    }

    @Test
    fun `a ping is never the first frame, even when the connection is reset`() {
        // The exact shape of the failure: reset the connection and immediately try to
        // send something that a stale heartbeat would have sent.
        upgradeDelayingAck(300)
        val socket = start()

        Thread.sleep(120)
        socket.reconnectNow() // supersedes the in-flight socket
        Thread.sleep(150)
        socket.sendLocation(samplePoint())

        Thread.sleep(500)

        for (frame in received) {
            val type = JSONObject(frame).optString("t")
            if (type != "hello") continue
            // Every hello must be at the head of its connection. If a non-hello ever
            // precedes one, the server will refuse that connection.
            val index = received.indexOf(frame)
            if (index > 0) {
                val previous = JSONObject(received[index - 1]).optString("t")
                assertTrue(
                    "a $previous frame was sent before a hello — that connection will be refused",
                    previous == "hello",
                )
            }
        }

        assertTrue(
            "the first frame of the whole test must be hello, was ${firstFrameType()}",
            firstFrameType() == "hello",
        )
    }

    @Test
    fun `nothing is sent, and no socket opened, when there is no credential`() {
        // An unpaired device. Trying to connect anyway would be a busy loop against a
        // server that can only refuse it.
        token = null
        upgradeDelayingAck(0)

        val socket = start()
        Thread.sleep(400)

        assertFalse(socket.sendLocation(samplePoint()))
        assertTrue("no socket should even have been opened: $received", received.isEmpty())

        val link = socket.link.value
        assertTrue("expected a terminal sign-in state, got $link", link is LinkState.Fatal)
        assertTrue((link as LinkState.Fatal).needsSignIn)
    }

    // ── Authentication rejections ─────────────────────────────────────────────

    /** The real server's refusal: a 4401 the moment hello arrives. */
    private fun refusingHandshake(): MockResponse =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received.add(text)
                if (JSONObject(text).optString("t") == "hello") {
                    webSocket.close(4401, "invalid or expired token")
                }
            }
        })

    private fun parentSocket(recovery: RefreshOutcome): WebSocketManager {
        val socket = WebSocketManager(ctx, Prefs.ROLE_PARENT) { "a-parent-access-token" }
        manager = socket
        socket.onAuthRejected = { recovery }
        socket.start()
        return socket
    }

    /** The first link state matching [predicate], or the last one seen on timeout. */
    private fun awaitLink(
        socket: WebSocketManager,
        timeoutMs: Long = 3_000,
        predicate: (LinkState) -> Boolean,
    ): LinkState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val link = socket.link.value
            if (predicate(link)) return link
            Thread.sleep(20)
        }
        return socket.link.value
    }

    @Test
    fun `a refresh that could not be attempted backs off instead of ending the session`() {
        // Seen live on a parent's phone: a rotation that lost a race to another one came
        // back looking like a dead session, the app announced "session expired" and
        // stopped reconnecting for good — through two fresh sign-ins. Nothing had been
        // wrong with the session, and a person had to force-quit the app to find that out.
        server.enqueue(refusingHandshake())
        val socket = parentSocket(RefreshOutcome.Unavailable("connection reset"))

        val link = awaitLink(socket) { it is LinkState.Backoff || it is LinkState.Fatal }

        assertTrue("expected a retry, got $link", link is LinkState.Backoff)
    }

    @Test
    fun `a manager that gave up can be started again`() {
        // What the family screen does when it is reopened after a terminal state. The
        // verdict is not permanent — it was about a credential the phone may have since
        // replaced — but only start() can revive a manager whose loop has returned;
        // ensureRunning() refuses on purpose. If this stopped working, the app would be
        // dead until force-quit, which is the shape of the bug this is here to prevent.
        server.enqueue(refusingHandshake())
        val socket = parentSocket(RefreshOutcome.Rejected)
        assertTrue(awaitLink(socket) { it is LinkState.Fatal } is LinkState.Fatal)

        upgradeDelayingAck(0)
        socket.start()

        val link = awaitLink(socket) { it is LinkState.Connected }
        assertTrue("the socket never reconnected, got $link", link is LinkState.Connected)
        assertEquals(
            "a second socket should have been opened, not the refused one reused",
            2,
            received.count { JSONObject(it).optString("t") == "hello" },
        )
    }

    @Test
    fun `a refresh the server refused is terminal`() {
        // The other half of the distinction, and it has to survive: a refused refresh
        // token cannot be rotated into a working one, so the loop stops and says so
        // instead of spinning against the server.
        server.enqueue(refusingHandshake())
        val socket = parentSocket(RefreshOutcome.Rejected)

        val link = awaitLink(socket) { it is LinkState.Fatal }

        assertTrue("expected a terminal state, got $link", link is LinkState.Fatal)
        assertTrue((link as LinkState.Fatal).needsSignIn)
    }

    // ── Device parsing ────────────────────────────────────────────────────────

    @Test
    fun `device parsing carries the live microphone fields`() {
        // The live device list is built by this parser, not by Moshi. A field the
        // DTO knows about but the parser forgets is null on every push, and the
        // parent's Listen button silently keeps the old behaviour.
        val device = parseDeviceJson(
            JSONObject(
                """{"device_id":"abc","mic_ready":true,"mic_state":"in_call","call_capture":true}"""
            )
        )

        assertEquals("abc", device.deviceId)
        assertTrue(device.micReady)
        assertEquals("in_call", device.micState)
        assertTrue(device.callCapture)
        assertTrue(device.micInCall)
    }

    @Test
    fun `device parsing defaults an omitted live state`() {
        val device = parseDeviceJson(JSONObject("""{"device_id":"abc"}"""))

        assertNull(device.micState)
        assertFalse(device.callCapture)
        assertFalse("an older child keeps the mic_ready rule", device.canAttemptListen)
    }
}
