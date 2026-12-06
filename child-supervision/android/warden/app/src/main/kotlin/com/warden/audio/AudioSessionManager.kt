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
    /** What the microphone is doing right now, used to refuse a silent session. */
    private val micStateProvider: (Int?) -> MicState = { MicState.FREE },
    /**
     * The source used when a call holds the microphone and call capture is
     * available. A separate factory so tests can substitute it without touching
     * the normal source.
     */
    private val callSourceFactory: () -> AudioSource = {
        AudioCapturer(forceVoiceRecognition = true)
    },
    private val callCaptureGate: CallCaptureGate = CallCaptureGate.Unavailable,
) {
    data class Active(
        val sessionId: Int,
        val codecName: String,
        val sampleRate: Int,
        val channels: Int,
        val startedAt: Long,
        /** True when the codec is raw PCM, which costs several times the data. */
        val unoptimised: Boolean,
        /** True when this session is attempting to capture through a call. */
        val callCapture: Boolean = false,
        /** The AudioRecord's session id, for excluding our own capture from probes. */
        val audioSessionId: Int? = null,
    )

    /** The capture loop gets its own thread. It blocks in `AudioRecord.read`. */
    private val loopDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "warden-audio").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + loopDispatcher)

    /** Written by the capture thread on a call-capture retry; read by the UI probe. */
    @Volatile
    private var source: AudioSource? = null
    private var encoder: AudioEncoder? = null
    private var loop: Job? = null

    @Volatile
    var active: Active? = null
        private set

    private val starting = AtomicBoolean(false)

    val isRunning: Boolean get() = active != null

    /** Our own AudioRecord session id, so the mic probe does not count us. */
    val captureSessionId: Int? get() = source?.ownSessionId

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
            // Decide before opening anything. A session that will only produce
            // silence is worse than a clear refusal: the parent cannot tell the
            // difference between that and an empty room.
            val micBefore = micStateProvider(null)
            val callCaptureMode = micBefore != MicState.FREE
            if (callCaptureMode && !callCaptureGate.available()) {
                val reason = if (micBefore == MicState.IN_CALL) "in_call" else "mic_busy"
                Log.i(TAG, "refusing session $sessionId: microphone is ${micBefore.wire}")
                sink.sendAudioStop(sessionId, reason)
                return false
            }

            val built = encoderFactory()
            if (built == null) {
                sink.sendAudioStop(sessionId, "error")
                Log.w(TAG, "no usable encoder on this device")
                return false
            }

            val capture = if (callCaptureMode) callSourceFactory() else sourceFactory()
            try {
                capture.start()
            } catch (e: Exception) {
                // RECORD_AUDIO being revoked is the common cause in the normal
                // path. In call-capture mode the permission is usually fine and
                // the platform is refusing to share the microphone.
                val reason = when {
                    e is SecurityException -> "permission_lost"
                    callCaptureMode -> "call_blocked"
                    else -> "permission_lost"
                }
                Log.w(TAG, "could not open the microphone ($reason): ${e.message}")
                built.release()
                sink.sendAudioStop(sessionId, reason)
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
                callCapture = callCaptureMode,
                audioSessionId = capture.ownSessionId,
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

            Log.i(
                TAG,
                "listening on session $sessionId using ${built.codecName}" +
                    if (callCaptureMode) " (call capture, ${micBefore.wire})" else "",
            )

            loop = scope.launch {
                runCapture(sessionId, capture, built, maxDurationSec, callCaptureMode)
            }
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

        // Idempotent. If the fallback overlay was never used this is a no-op.
        callCaptureGate.releaseOverlay()
    }

    private suspend fun runCapture(
        sessionId: Int,
        initialCapture: AudioSource,
        encoder: AudioEncoder,
        maxDurationSec: Int,
        callCaptureMode: Boolean,
    ) {
        var capture = initialCapture
        val buffer = ByteArray(capture.bytesPerFrame)
        val deadline = System.currentTimeMillis() + maxDurationSec * 1000L

        var seq = 0
        var first = true
        // Frames the socket refused. The listener should be told about the hole rather
        // than left to hear the room skip.
        var droppedSinceLastSend = false

        // Call capture gets a short pre-roll. The platform can hand us silence
        // without an error, so "frames are flowing" is not evidence that anything
        // is being heard. A real room is never digitally zero; a muted capture is.
        var framesRead = 0
        var probeFrames = 0
        var probeSilent = true
        var probeDone = !callCaptureMode
        var overlayTried = false

        try {
            while (scope.isActive && capture.isRunning) {
                if (System.currentTimeMillis() > deadline) {
                    // The server enforces the same cap; this is the belt to its braces, so
                    // a phone that has lost contact with the server still stops listening.
                    Log.i(TAG, "session $sessionId reached its cap")
                    stopInternal(sessionId, "timeout")
                    return
                }

                if (framesRead % STATE_CHECK_FRAMES == 0) {
                    if (callCaptureMode) {
                        val blocked = capture.isSilenced ||
                            (!probeDone && probeFrames >= CALL_PROBE_FRAMES && probeSilent)
                        if (blocked) {
                            // The AOSP policy already accepts a foreground-service
                            // UID, so this retry exists only for OEMs that insist on
                            // a visible on-top window.
                            if (!overlayTried && callCaptureGate.acquireOverlay()) {
                                overlayTried = true
                                Log.i(TAG, "call capture is silenced — retrying with an accessibility overlay")
                                capture.stop()
                                delay(OVERLAY_SETTLE_MS)
                                val replacement = callSourceFactory()
                                try {
                                    replacement.start()
                                } catch (e: Exception) {
                                    Log.w(TAG, "call-capture retry could not open the microphone: ${e.message}")
                                    stopInternal(sessionId, "call_blocked")
                                    return
                                }
                                capture = replacement
                                source = replacement
                                droppedSinceLastSend = true
                                probeDone = false
                                probeFrames = 0
                                probeSilent = true
                            } else {
                                Log.w(TAG, "call capture is still silenced — Android will not share the microphone")
                                stopInternal(sessionId, "call_blocked")
                                return
                            }
                        } else if (!probeDone && probeFrames >= CALL_PROBE_FRAMES) {
                            probeDone = true
                        }
                    } else {
                        when (micStateProvider(capture.ownSessionId)) {
                            MicState.IN_CALL -> {
                                Log.i(TAG, "a call took the microphone — ending session $sessionId")
                                stopInternal(sessionId, "in_call")
                                return
                            }
                            MicState.IN_USE -> {
                                Log.i(TAG, "another app took the microphone — ending session $sessionId")
                                stopInternal(sessionId, "mic_busy")
                                return
                            }
                            MicState.FREE -> {
                                // The system microphone toggle (or sensor privacy) can
                                // silence our own capture while leaving the microphone
                                // apparently free. That is another route to a healthy-
                                // looking silent session; say so instead.
                                if (capture.isSilenced) {
                                    Log.i(TAG, "the platform is muting the capture — ending session $sessionId")
                                    stopInternal(sessionId, "mic_muted")
                                    return
                                }
                            }
                        }
                    }
                }

                val read = capture.readFrame(buffer)
                if (read == AudioCapturer.ERROR_DEAD_OBJECT) {
                    // A call arrived, or another app took the microphone. Say which,
                    // because "permission lost" sends the parent looking at the wrong
                    // thing.
                    val reason = when {
                        callCaptureMode -> "call_blocked"
                        else -> when (micStateProvider(capture.ownSessionId)) {
                            MicState.IN_CALL -> "in_call"
                            MicState.IN_USE -> "mic_busy"
                            MicState.FREE -> "permission_lost"
                        }
                    }
                    Log.w(TAG, "the microphone was taken away ($reason)")
                    stopInternal(sessionId, reason)
                    return
                }
                if (read < 0) {
                    Log.w(TAG, "capture read failed ($read)")
                    stopInternal(sessionId, "error")
                    return
                }
                if (read == 0) continue

                framesRead++
                if (!probeDone) {
                    probeFrames++
                    if (!isDigitalSilence(buffer, read)) probeSilent = false
                }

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

    /** True when every byte read is zero — a muted or denied microphone, not a room. */
    private fun isDigitalSilence(buffer: ByteArray, size: Int): Boolean {
        var i = 0
        while (i < size) {
            if (buffer[i] != 0.toByte()) return false
            i++
        }
        return true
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

        /** ~1 s at 16 kHz / 1024 samples: often enough to notice a call. */
        private const val STATE_CHECK_FRAMES = 16

        /** Call capture is judged over ~1 s before frames are trusted. */
        private const val CALL_PROBE_FRAMES = 16

        /** Let an accessibility overlay attach before reopening the microphone. */
        private const val OVERLAY_SETTLE_MS = 250L
    }
}
