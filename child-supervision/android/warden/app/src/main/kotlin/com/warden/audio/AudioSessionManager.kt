package com.warden.audio

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Where frames go. Implemented against the socket by the service; faked in tests. */
interface AudioSink {
    fun sendAudioFrame(frame: ByteArray): Boolean
    fun sendAudioReady(sessionId: Int, codec: String, sampleRate: Int, channels: Int): Boolean
    fun sendAudioStop(sessionId: Int, reason: String): Boolean
}

/**
 * Runs a listen-in session on the child's phone.
 *
 * The server decides *whether* to listen; this decides *how*. It is told to start, picks
 * a codec, opens the microphone, and streams until told to stop, the cap is reached, or
 * something breaks.
 *
 * ## The microphone is held only while listening
 *
 * Nothing here runs outside a session. The foreground service holds the microphone
 * *type* permanently — that is what makes a remote start possible at all — but the
 * indicator only lights when an [android.media.AudioRecord] is actually open, and this
 * class is the only thing that opens one. So the green dot means "someone is listening
 * right now", which is the honest reading of it and the one the UI can safely repeat.
 */
class AudioSessionManager(
    private val sink: AudioSink,
    /** Reported so the child's screen can say whether anyone is listening. */
    private val onStateChanged: (Active?) -> Unit = {},
    /**
     * The microphone and the encoder are injected so the loop can be tested without
     * either. The streaming logic — sequence numbers, drop recovery, the cap, error
     * reporting — is where a listening session fails silently, and none of it needs real
     * hardware to exercise.
     */
    private val sourceFactory: () -> AudioSource = { AudioCapturer() },
    private val encoderFactory: () -> AudioEncoder? = {
        CodecProbe.createEncoder(CodecProbe.probe())
    },
) {
    data class Active(
        val sessionId: Int,
        val codecName: String,
        val sampleRate: Int,
        val channels: Int,
        val startedAt: Long,
        /** True when the codec is raw PCM, which costs several times the data. */
        val unoptimised: Boolean,
    )

    /** The capture loop gets its own thread. It blocks in `AudioRecord.read`. */
    private val loopDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "warden-audio").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + loopDispatcher)

    private var source: AudioSource? = null
    private var encoder: AudioEncoder? = null
    private var loop: Job? = null

    @Volatile
    var active: Active? = null
        private set

    private val starting = AtomicBoolean(false)

    val isRunning: Boolean get() = active != null

    /**
     * Begin a session.
     *
     * Returns true if it started. Any failure is reported to the server as an
     * `audio_stop` with a reason rather than swallowed — a parent staring at a silent
     * session needs to be told something, and the reason is the something.
     */
    fun start(sessionId: Int, maxDurationSec: Int = DEFAULT_MAX_SECONDS): Boolean {
        if (isRunning) {
            Log.w(TAG, "already listening on session ${active?.sessionId} — ignoring $sessionId")
            return false
        }
        if (!starting.compareAndSet(false, true)) return false

        try {
            val built = encoderFactory()
            if (built == null) {
                sink.sendAudioStop(sessionId, "error")
                Log.w(TAG, "no usable encoder on this device")
                return false
            }

            val capture = sourceFactory()
            try {
                capture.start()
            } catch (e: Exception) {
                // The overwhelmingly likely cause is RECORD_AUDIO having been revoked —
                // a permission is cheap to check but the exception is what actually gets
                // thrown, and it carries the reason.
                Log.w(TAG, "could not open the microphone: ${e.message}")
                built.release()
                sink.sendAudioStop(sessionId, "permission_lost")
                return false
            }

            source = capture
            encoder = built

            val state = Active(
                sessionId = sessionId,
                codecName = built.codecName,
                sampleRate = AudioCapturer.SAMPLE_RATE,
                channels = AudioCapturer.CHANNELS,
                startedAt = System.currentTimeMillis(),
                unoptimised = built.unoptimised,
            )
            active = state
            onStateChanged(state)

            // Tell the server what it is about to receive, so the parent's player can be
            // configured before the first frame arrives rather than guessing.
            sink.sendAudioReady(
                sessionId = sessionId,
                codec = built.codecName,
                sampleRate = state.sampleRate,
                channels = state.channels,
            )

            Log.i(TAG, "listening on session $sessionId using ${built.codecName}")

            loop = scope.launch { runCapture(sessionId, capture, built, maxDurationSec) }
            return true
        } finally {
            starting.set(false)
        }
    }

    /** Stop, telling the server why. */
    fun stop(reason: String = "child_stop") {
        val state = active ?: return
        Log.i(TAG, "stopping session ${state.sessionId} ($reason)")

        teardown()
        sink.sendAudioStop(state.sessionId, reason)
    }

    fun shutdown() {
        teardown()
        scope.cancel()
        loopDispatcher.close()
    }

    private fun teardown() {
        active = null
        onStateChanged(null)

        loop?.cancel()
        loop = null

        // Order matters. Closing the record first unblocks a read that is in flight; only
        // then is it safe to release the encoder the loop may still be using.
        source?.stop()
        source = null

        encoder?.release()
        encoder = null
    }

    private suspend fun runCapture(
        sessionId: Int,
        capture: AudioSource,
        encoder: AudioEncoder,
        maxDurationSec: Int,
    ) {
        val buffer = ByteArray(capture.bytesPerFrame)
        val deadline = System.currentTimeMillis() + maxDurationSec * 1000L

        var seq = 0
        var first = true
        // Frames the socket refused. The listener should be told about the hole rather
        // than left to hear the room skip.
        var droppedSinceLastSend = false

        try {
            while (scope.isActive && capture.isRunning) {
                if (System.currentTimeMillis() > deadline) {
                    // The server enforces the same cap; this is the belt to its braces, so
                    // a phone that has lost contact with the server still stops listening.
                    Log.i(TAG, "session $sessionId reached its cap")
                    stopInternal(sessionId, "timeout")
                    return
                }

                val read = capture.readFrame(buffer)
                if (read == AudioCapturer.ERROR_DEAD_OBJECT) {
                    // A call arrived, or another app took the microphone.
                    Log.w(TAG, "the microphone was taken away")
                    stopInternal(sessionId, "permission_lost")
                    return
                }
                if (read < 0) {
                    Log.w(TAG, "capture read failed ($read)")
                    stopInternal(sessionId, "error")
                    return
                }
                if (read == 0) continue

                for (encoded in encoder.encode(buffer, read)) {
                    var flags = 0
                    if (first) {
                        flags = flags or AudioFrame.Flags.MARK_START
                        first = false
                    }
                    if (droppedSinceLastSend) {
                        flags = flags or AudioFrame.Flags.DISCONTINUITY
                        droppedSinceLastSend = false
                    }

                    val frame = AudioFrame.pack(
                        codec = encoder.codecId,
                        sessionId = sessionId,
                        seq = seq,
                        captureMs = System.currentTimeMillis(),
                        payload = encoded,
                        flags = flags,
                    )

                    if (sink.sendAudioFrame(frame)) {
                        seq++
                    } else {
                        // The socket is down. Keep capturing so the session resumes in the
                        // right place when it returns — the alternative is tearing the
                        // session down for a momentary blip, which costs the parent the
                        // whole listen-in rather than a moment of it.
                        droppedSinceLastSend = true
                        delay(SOCKET_RETRY_DELAY_MS)
                    }
                }
            }
        } catch (e: Exception) {
            if (scope.isActive) {
                Log.w(TAG, "capture loop failed: ${e.message}")
                stopInternal(sessionId, "error")
            }
        }
    }

    private fun stopInternal(sessionId: Int, reason: String) {
        if (active?.sessionId != sessionId) return
        teardown()
        sink.sendAudioStop(sessionId, reason)
    }

    companion object {
        private const val TAG = "AudioSession"

        /** Matches the server's default. Whichever is lower wins. */
        const val DEFAULT_MAX_SECONDS = 300

        private const val SOCKET_RETRY_DELAY_MS = 250L
    }
}
