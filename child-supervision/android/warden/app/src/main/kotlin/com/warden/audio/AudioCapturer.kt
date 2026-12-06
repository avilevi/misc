package com.warden.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log

/**
 * Reads the microphone.
 *
 * ## Why MIC rather than VOICE_COMMUNICATION
 *
 * The platform's voice-communication source is tuned for near-field speech: it applies
 * echo cancellation, noise suppression and automatic gain. For a phone call that is
 * exactly right. For listening to a room it is exactly wrong — the whole point is to hear
 * what is happening around the child, and those filters actively remove ambience and
 * suppress anything that does not look like a voice close to the microphone.
 *
 * `MIC` is the same source every voice recorder on the platform uses, and `UNPROCESSED`
 * is better still where the device offers it. Neither promises studio fidelity, but they
 * do not try to decide what is worth hearing.
 *
 * ## One recording at a time
 *
 * The microphone is a single resource. [start] throws if an instance is already open
 * rather than letting two captures interleave into nonsense — the server already
 * guarantees one session per child, and this is the backstop for the case where it does
 * not.
 */
interface AudioSource {
    /** Bytes in one read. Matched to one codec frame so nothing is repacked. */
    val bytesPerFrame: Int

    val isRunning: Boolean

    /**
     * True when the platform is feeding this capture silence because another app
     * (usually a call) has priority. Only meaningful on API 29+.
     */
    val isSilenced: Boolean get() = false

    /** The AudioRecord's session id, used by the mic-state probe to exclude us. */
    val ownSessionId: Int? get() = null

    fun start()

    /** Blocking read of exactly [bytesPerFrame] bytes. Negative values are errors. */
    fun readFrame(into: ByteArray): Int

    fun stop()
}

class AudioCapturer(
    private val sampleRate: Int = SAMPLE_RATE,
    private val channels: Int = CHANNELS,
    /**
     * Call capture is only allowed with VOICE_RECOGNITION; MIC and UNPROCESSED
     * are returned silence by the concurrent-capture policy while a call runs.
     * Falling back to them would look successful and deliver nothing.
     */
    private val forceVoiceRecognition: Boolean = false,
) : AudioSource {
    private var record: AudioRecord? = null

    /** Samples per read, chosen to match one AAC frame exactly. */
    val samplesPerFrame: Int get() = SAMPLES_PER_FRAME

    override val bytesPerFrame: Int get() = SAMPLES_PER_FRAME * channels * BYTES_PER_SAMPLE

    override val isRunning: Boolean
        get() = record?.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override val isSilenced: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // getActiveRecordingConfiguration() is filtered to this record, so it
            // answers "am I the client being muted?" without identifying anyone.
            runCatching { record?.activeRecordingConfiguration?.isClientSilenced == true }
                .getOrDefault(false)
        } else {
            false
        }

    override val ownSessionId: Int?
        get() = record?.audioSessionId

    /** The source actually obtained, so it can be reported and logged. */
    var source: Int = MediaRecorder.AudioSource.MIC
        private set

    override fun start() {
        if (record != null) {
            throw IllegalStateException("a capture is already open")
        }

        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelMask, ENCODING)
        if (minBuffer <= 0) {
            throw IllegalStateException("this device reports no usable microphone buffer ($minBuffer)")
        }

        // Several frames of slack. The read loop runs on its own thread and a buffer that
        // is too tight turns a momentary scheduling delay into dropped audio, which the
        // listener hears as a gap.
        val bufferBytes = maxOf(minBuffer, bytesPerFrame * BUFFER_FRAMES)

        var created: AudioRecord? = null
        var lastError: Exception? = null

        for (candidate in candidateSources()) {
            try {
                val candidateRecord = build(candidate, bufferBytes)
                if (candidateRecord != null) {
                    created = candidateRecord
                    source = candidate
                    break
                }
            } catch (e: Exception) {
                lastError = e
                Log.d(TAG, "audio source $candidate unavailable: ${e.message}")
            }
        }

        if (created == null) {
            throw IllegalStateException(
                "could not open a microphone: ${lastError?.message ?: "no usable source"}",
                lastError,
            )
        }

        created.startRecording()
        if (created.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            created.release()
            throw IllegalStateException("the microphone refused to start recording")
        }

        record = created
        Log.i(TAG, "capture started: ${sourceName(source)} @ ${sampleRate}Hz, ${bufferBytes}B buffer")
    }

    /**
     * Read exactly one frame's worth of PCM.
     *
     * Returns the number of bytes read, or a negative value on failure. Blocking, so the
     * caller owns a thread — that is deliberate, since a non-blocking read loop would
     * spin.
     */
    @SuppressLint("MissingPermission") // gated on RECORD_AUDIO by the caller
    override fun readFrame(into: ByteArray): Int {
        val active = record ?: return ERROR_NOT_STARTED
        if (into.size < bytesPerFrame) return ERROR_BUFFER_TOO_SMALL

        val read = active.read(into, 0, bytesPerFrame)
        if (read > 0) return read

        return when (read) {
            AudioRecord.ERROR_INVALID_OPERATION -> ERROR_INVALID_OPERATION
            AudioRecord.ERROR_BAD_VALUE -> ERROR_BAD_VALUE
            // The microphone was taken away — a call arrived, or another app grabbed it.
            // The session should end rather than spin on a dead handle.
            AudioRecord.ERROR_DEAD_OBJECT -> ERROR_DEAD_OBJECT
            else -> read
        }
    }

    override fun stop() {
        val active = record ?: return
        record = null
        try {
            if (active.recordingState == AudioRecord.RECORDSTATE_RECORDING) active.stop()
        } catch (e: Exception) {
            Log.w(TAG, "stopping the capture failed: ${e.message}")
        }
        try {
            active.release()
        } catch (e: Exception) {
            Log.w(TAG, "releasing the microphone failed: ${e.message}")
        }
    }

    private fun candidateSources(): List<Int> = buildList {
        if (forceVoiceRecognition) {
            // The concurrent-capture policy only allows this source for an
            // accessibility service. Anything else is silence with no error.
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            return@buildList
        }

        // Truly unprocessed audio, where the device advertises it. This is what a listener
        // actually wants: the room, not the platform's idea of a useful part of it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            hasUnprocessedSupport()
        ) {
            add(MediaRecorder.AudioSource.UNPROCESSED)
        }
        add(MediaRecorder.AudioSource.MIC)
        // Last resort. Heavily processed and tuned for near-field speech, so it will sound
        // wrong for this — but it is better than no audio at all on a device that refuses
        // the other two.
        add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
    }

    private fun build(source: Int, bufferBytes: Int): AudioRecord? {
        val candidate = AudioRecord(
            source, sampleRate, channelMask, ENCODING, bufferBytes,
        )
        if (candidate.state != AudioRecord.STATE_INITIALIZED) {
            candidate.release()
            return null
        }
        return candidate
    }

    /**
     * Whether the device advertises raw audio support.
     *
     * The property is the documented test; a device without it will refuse an UNPROCESSED
     * capture, and trying anyway produces an uninitialised record and a wasted attempt.
     */
    private fun hasUnprocessedSupport(): Boolean =
        AudioManagerCompat.supportsProperty(PROPERTY_UNPROCESSED)

    companion object {
        private const val TAG = "AudioCapturer"

        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1

        /** One AAC frame is 1024 samples; matching it avoids repacking audio twice. */
        const val SAMPLES_PER_FRAME = 1024

        private const val BYTES_PER_SAMPLE = 2 // PCM16

        /** Frames of slack in the record buffer. */
        private const val BUFFER_FRAMES = 6

        private val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private val channelMask: Int =
            if (CHANNELS == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO

        private const val PROPERTY_UNPROCESSED = "android.media.property.SUPPORT_AUDIO_SOURCE_UNPROCESSED"

        const val ERROR_NOT_STARTED = -100
        const val ERROR_BUFFER_TOO_SMALL = -101
        const val ERROR_INVALID_OPERATION = -102
        const val ERROR_BAD_VALUE = -103
        const val ERROR_DEAD_OBJECT = -104

        fun sourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.UNPROCESSED -> "unprocessed"
            MediaRecorder.AudioSource.MIC -> "mic"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "voice-recognition"
            else -> "source-$source"
        }
    }
}

/** Reading a system property without the whole of androidx. */
private object AudioManagerCompat {
    fun supportsProperty(name: String): Boolean =
        runCatching {
            val clazz = Class.forName("android.media.AudioManager")
            val method = clazz.getMethod("getProperty", String::class.java)
            (method.invoke(null, name) as? String) == "true"
        }.getOrDefault(false)
}
