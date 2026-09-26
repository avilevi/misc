package com.warden.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * The listening loop.
 *
 * This is where a session fails silently. Everything around it is server-orchestrated
 * and the server knows whether a session exists — but whether audio actually comes out
 * depends entirely on this loop: sequence numbers so the listener can tell a gap from a
 * quiet room, the drop flag so a stalled socket does not look like silence, the cap so a
 * forgotten session does not listen forever, and a reason on every failure so a parent
 * staring at nothing is told something.
 *
 * None of that needs a real microphone, so none of it is excused from testing.
 */
class AudioSessionManagerTest {

    // ── Doubles ───────────────────────────────────────────────────────────────

    /** Produces a fixed number of frames, then reports itself stopped. */
    private class FakeSource(
        private val frames: Int = 3,
        override val bytesPerFrame: Int = 2048,
        private val failWith: Int? = null,
        private val throwOnStart: Exception? = null,
    ) : AudioSource {
        var startedCount = 0
        var stoppedCount = 0
        private var served = 0

        override var isRunning: Boolean = false
            private set

        override fun start() {
            throwOnStart?.let { throw it }
            startedCount++
            isRunning = true
        }

        override fun readFrame(into: ByteArray): Int {
            failWith?.let { return it }
            if (served >= frames) {
                isRunning = false
                return 0
            }
            served++
            return bytesPerFrame
        }

        override fun stop() {
            stoppedCount++
            isRunning = false
        }
    }

    /** One fixed frame out per call, countable. */
    private class FakeEncoder(
        override val codecId: Int = AudioFrame.Codec.AAC_ADTS,
        override val codecName: String = "aac_adts",
        override val bitrate: Int = 32_000,
        override val unoptimised: Boolean = false,
        private val payload: ByteArray = byteArrayOf(1, 2, 3),
    ) : AudioEncoder {
        var released = false
            private set

        override fun encode(pcm: ByteArray, size: Int): List<ByteArray> = listOf(payload)

        override fun release() {
            released = true
        }
    }

    private class RecordingSink(
        /** When true, every frame send is refused — a socket that is down. */
        @Volatile var refuseFrames: Boolean = false,
    ) : AudioSink {
        val frames: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
        val ready: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val stops: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun sendAudioFrame(frame: ByteArray): Boolean {
            if (refuseFrames) return false
            frames.add(frame)
            return true
        }

        override fun sendAudioReady(
            sessionId: Int,
            codec: String,
            sampleRate: Int,
            channels: Int,
        ): Boolean {
            ready.add("$sessionId:$codec:$sampleRate:$channels")
            return true
        }

        override fun sendAudioStop(sessionId: Int, reason: String): Boolean {
            stops.add("$sessionId:$reason")
            return true
        }
    }

    private val managers = mutableListOf<AudioSessionManager>()

    @After
    fun tearDown() {
        managers.forEach { it.shutdown() }
        managers.clear()
    }

    private fun manager(
        sink: AudioSink,
        source: FakeSource = FakeSource(),
        encoder: AudioEncoder? = FakeEncoder(),
        onState: (AudioSessionManager.Active?) -> Unit = {},
    ): AudioSessionManager =
        AudioSessionManager(
            sink = sink,
            onStateChanged = onState,
            sourceFactory = { source },
            encoderFactory = { encoder },
        ).also(managers::add)

    /** The loop runs on its own thread; wait for it rather than sleeping blindly. */
    private fun awaitUntil(timeoutMs: Long = 3000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    // ── Starting ──────────────────────────────────────────────────────────────

    @Test
    fun `starting tells the server what it is about to receive`() {
        // The parent's player is configured from this, so it has to arrive before the
        // first frame or the parent is guessing at the codec.
        val sink = RecordingSink()
        val manager = manager(sink)

        assertTrue(manager.start(4242))
        assertTrue(awaitUntil { sink.ready.isNotEmpty() })

        assertEquals("4242:aac_adts:16000:1", sink.ready.single())
    }

    @Test
    fun `a device with no encoder reports an error instead of going silent`() {
        // Silence with no explanation is the failure this whole design keeps trying to
        // avoid: a parent would have no way to tell it from a quiet room.
        val sink = RecordingSink()
        val manager = manager(sink, encoder = null)

        assertFalse(manager.start(1))
        assertEquals("1:error", sink.stops.single())
        assertTrue(sink.ready.isEmpty())
    }

    @Test
    fun `a microphone that will not open is reported as a permission problem`() {
        // The realistic cause is RECORD_AUDIO having been revoked, and the parent should
        // be told that rather than "something went wrong".
        val sink = RecordingSink()
        val encoder = FakeEncoder()
        val manager = manager(
            sink,
            source = FakeSource(throwOnStart = SecurityException("no permission")),
            encoder = encoder,
        )

        assertFalse(manager.start(7))
        assertEquals("7:permission_lost", sink.stops.single())
        assertTrue("the encoder must not be left open", encoder.released)
    }

    @Test
    fun `a second start while listening is refused`() {
        // Two captures on one microphone would interleave into nonsense. The server
        // already guarantees one session per child; this is the backstop.
        val sink = RecordingSink()
        val manager = manager(sink, source = FakeSource(frames = 1_000_000))

        assertTrue(manager.start(1))
        assertFalse("a second session must not start", manager.start(2))

        assertTrue(awaitUntil { sink.frames.isNotEmpty() })
        assertEquals(1, sink.ready.size)
    }

    // ── Streaming ─────────────────────────────────────────────────────────────

    @Test
    fun `frames go out with incrementing sequence numbers`() {
        val sink = RecordingSink()
        val manager = manager(sink, source = FakeSource(frames = 5))

        manager.start(11)
        assertTrue(awaitUntil { sink.frames.size >= 5 })

        val sequences = sink.frames.take(5).map { AudioFrame.parse(it)!!.seq }
        assertEquals(listOf(0, 1, 2, 3, 4), sequences)
    }

    @Test
    fun `the first frame is marked as the start`() {
        // The listener can discard anything before it, which matters because an encoder
        // may emit a partial frame as it primes.
        val sink = RecordingSink()
        val manager = manager(sink, source = FakeSource(frames = 3))

        manager.start(11)
        assertTrue(awaitUntil { sink.frames.size >= 3 })

        val flags = sink.frames.map { AudioFrame.parse(it)!!.flags }
        assertTrue("the first frame should carry MARK_START", flags[0] and AudioFrame.Flags.MARK_START != 0)
        assertTrue("and only the first", flags.drop(1).all { it and AudioFrame.Flags.MARK_START == 0 })
    }

    @Test
    fun `frames carry the session id and the encoder's codec`() {
        val sink = RecordingSink()
        val manager = manager(sink, source = FakeSource(frames = 2))

        manager.start(987)
        assertTrue(awaitUntil { sink.frames.size >= 2 })

        for (frame in sink.frames) {
            val parsed = AudioFrame.parse(frame)!!
            assertEquals(987, parsed.sessionId)
            assertEquals(AudioFrame.Codec.AAC_ADTS, parsed.codec)
            assertEquals(AudioFrame.DIRECTION_UPLINK, parsed.direction)
        }
    }

    @Test
    fun `a stalled socket does not end the session`() {
        // Losing the socket for a moment should cost the listener a moment of audio, not
        // the whole listen-in.
        val sink = RecordingSink(refuseFrames = true)
        val manager = manager(sink, source = FakeSource(frames = 40))

        manager.start(3)
        assertTrue(awaitUntil { manager.isRunning })

        Thread.sleep(300)
        assertTrue("the session must survive a socket that is down", manager.isRunning)
        assertEquals(0, sink.frames.size)
    }

    @Test
    fun `the frame after a dropped one says so`() {
        // The transport is TCP, so a gap means the sender could not keep up. Marking it
        // is what stops a listener mistaking a hole for silence.
        val sink = RecordingSink(refuseFrames = true)
        val manager = manager(sink, source = FakeSource(frames = 1000))

        manager.start(4)
        assertTrue(awaitUntil { manager.isRunning })
        Thread.sleep(250) // let it drop several

        sink.refuseFrames = false
        assertTrue(awaitUntil { sink.frames.isNotEmpty() })

        val firstDelivered = AudioFrame.parse(sink.frames.first())!!
        assertTrue(
            "the first frame after a stall must carry DISCONTINUITY",
            firstDelivered.flags and AudioFrame.Flags.DISCONTINUITY != 0,
        )
    }

    // ── Stopping ──────────────────────────────────────────────────────────────

    @Test
    fun `stopping releases the microphone and tells the server why`() {
        val sink = RecordingSink()
        val source = FakeSource(frames = 1_000_000)
        val encoder = FakeEncoder()
        val manager = manager(sink, source = source, encoder = encoder)

        manager.start(5)
        assertTrue(awaitUntil { manager.isRunning })

        manager.stop("parent_stop")

        assertEquals("5:parent_stop", sink.stops.single())
        assertFalse(manager.isRunning)
        assertTrue("the microphone must be released", source.stoppedCount >= 1)
        assertTrue("and the encoder", encoder.released)
    }

    @Test
    fun `stopping something that is not running does nothing`() {
        val sink = RecordingSink()
        val manager = manager(sink)

        manager.stop()

        assertTrue(sink.stops.isEmpty())
    }

    @Test
    fun `the capture cap ends the session by itself`() {
        // The server enforces the same cap. This is the belt to its braces: a phone that
        // has lost contact with the server must still stop listening.
        val sink = RecordingSink()
        val manager = manager(sink, source = FakeSource(frames = 1_000_000))

        // A cap already in the past, so the first check trips.
        manager.start(6, maxDurationSec = -1)

        assertTrue(awaitUntil { sink.stops.isNotEmpty() })
        assertEquals("6:timeout", sink.stops.single())
        assertFalse(manager.isRunning)
    }

    @Test
    fun `losing the microphone to another app ends the session`() {
        // A call arriving, or another app grabbing the microphone. Spinning on a dead
        // handle would hold the service awake for nothing.
        val sink = RecordingSink()
        val manager = manager(
            sink,
            source = FakeSource(failWith = AudioCapturer.ERROR_DEAD_OBJECT),
        )

        manager.start(8)

        assertTrue(awaitUntil { sink.stops.isNotEmpty() })
        assertEquals("8:permission_lost", sink.stops.single())
        assertFalse(manager.isRunning)
    }

    @Test
    fun `a read failure other than a dead object reports an error`() {
        val sink = RecordingSink()
        val manager = manager(
            sink,
            source = FakeSource(failWith = AudioCapturer.ERROR_BAD_VALUE),
        )

        manager.start(9)

        assertTrue(awaitUntil { sink.stops.isNotEmpty() })
        assertEquals("9:error", sink.stops.single())
    }

    // ── Reporting ─────────────────────────────────────────────────────────────

    @Test
    fun `the listening state is reported both ways`() {
        // The child's screen shows this, and it is the same fact as the status-bar
        // indicator. If it diverged, one of the two would be lying.
        val states = Collections.synchronizedList(mutableListOf<AudioSessionManager.Active?>())
        val sink = RecordingSink()
        val manager = manager(
            sink,
            source = FakeSource(frames = 1_000_000),
            onState = { states.add(it) },
        )

        manager.start(12)
        assertTrue(awaitUntil { states.any { it != null } })

        val active = states.first { it != null }!!
        assertEquals(12, active.sessionId)
        assertEquals("aac_adts", active.codecName)
        assertFalse("AAC is not the expensive fallback", active.unoptimised)

        manager.stop()
        assertTrue(awaitUntil { states.lastOrNull() == null })
        assertTrue(states.last() == null)
    }

    @Test
    fun `a raw PCM session is reported as unoptimised`() {
        // The parent should be able to say "this will use more data" rather than let it
        // quietly cost eight times as much on a child's mobile plan.
        val states = Collections.synchronizedList(mutableListOf<AudioSessionManager.Active?>())
        val sink = RecordingSink()
        val manager = manager(
            sink,
            source = FakeSource(frames = 1_000_000),
            encoder = PcmEncoder(AudioCapturer.SAMPLE_RATE),
            onState = { states.add(it) },
        )

        manager.start(13)
        assertTrue(awaitUntil { states.any { it != null } })

        assertTrue(states.first { it != null }!!.unoptimised)
        manager.stop()
    }

    @Test
    fun `the state is cleared even when the session ends on its own`() {
        // A capture that ends by itself must not leave the screen saying someone is
        // listening after the microphone has closed.
        val states = Collections.synchronizedList(mutableListOf<AudioSessionManager.Active?>())
        val sink = RecordingSink()
        val manager = manager(
            sink,
            source = FakeSource(frames = 3),
            onState = { states.add(it) },
        )

        manager.start(14)
        assertTrue(awaitUntil { sink.frames.size >= 3 })
        manager.stop("child_stop")

        assertNotNull(states.first { it != null })
        assertNull(states.last())
    }
}
