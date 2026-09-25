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
}
