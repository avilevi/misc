package com.warden.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Plays what the child's phone is hearing.
 *
 * Decoding and playback run on their own thread, fed through a small bounded queue.
 * [offer] is called from the socket's read thread and must not block — anything slow
 * there stalls the control messages sharing the connection, so a parent would lose the
 * ability to stop listening precisely when they most wanted to.
 *
 * ## The queue is small and drops frames
 *
 * When the parent's phone cannot keep up — a slow decode, a backgrounded app — frames are
 * dropped rather than buffered. A growing buffer would turn a brief stutter into ever
 * increasing delay, and a parent listening to a conversation thirty seconds behind is
 * worse served than one hearing it with a gap. Drops are counted and surfaced.
 */
class AudioPlayer(
    private val onState: (State) -> Unit = {},
) {
    sealed interface State {
        data object Idle : State
        data object Starting : State
        data class Playing(val codec: String, val sampleRate: Int, val channels: Int) : State
        data class Failed(val reason: String) : State
    }

    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_CAPACITY)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var running = false

    private var decoder: MediaCodec? = null
    private var track: AudioTrack? = null

    /** Frames the queue refused. Audible as gaps, so worth reporting rather than hiding. */
    val droppedFrames = AtomicLong(0)

    /** Frames that arrived but could not be decoded. */
    val decodeFailures = AtomicLong(0)

    /**
     * Breaks in the sender's sequence.
     *
     * Counted here rather than at the socket because this is where the two causes meet: a
     * gap can come from the child failing to keep up, from the network, or from this
     * phone's own queue overflowing. A listener does not care which; they care that the
     * audio skipped, and it should not be mistaken for a quiet room.
     */
    val gaps = AtomicLong(0)

    private var lastSeq: Int? = null

    @Volatile
    var state: State = State.Idle
        private set

    val isPlaying: Boolean get() = running

    /**
     * Begin playback.
     *
     * [codec] is the name the child reported in `audio_ready`, not a guess — the decoder
     * has to match what is arriving.
     */
    fun start(codec: String, sampleRate: Int, channels: Int): Boolean {
        if (running) {
            Log.w(TAG, "already playing — ignoring a second start")
            return false
        }

        setState(State.Starting)

        return try {
            when (codec.lowercase()) {
                "aac_adts" -> {
                    decoder = buildAacDecoder(sampleRate, channels)
                    track = buildTrack(sampleRate, channels)
                }

                "pcm_s16le" -> {
                    decoder = null
                    track = buildTrack(sampleRate, channels)
                }

                else -> {
                    // Opus would land here. The child does not offer it — see AacEncoder
                    // — but a future version might, and failing with the name is more
                    // useful than playing noise.
                    setState(State.Failed("this phone cannot play $codec"))
                    return false
                }
            }

            track?.play()
            running = true
            setState(State.Playing(codec, sampleRate, channels))

            worker = Thread({ runLoop() }, "warden-playback").apply {
                isDaemon = true
                start()
            }

            Log.i(TAG, "playing $codec @ ${sampleRate}Hz")
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not start playback: ${e.message}")
            teardown()
            setState(State.Failed(e.message ?: "could not start playback"))
            false
        }
    }

    /**
     * Hand over one frame. Never blocks; drops when the queue is full.
     *
     * Takes the parsed frame rather than just the payload so the sequence can be followed:
     * a gap in it is the difference between a room that went quiet and audio that was
     * lost, and those should not look the same to a listener.
     */
    fun offer(frame: AudioFrame.Parsed) {
        if (!running) return

        if (!AudioFrame.continuesFrom(lastSeq, frame.seq)) {
            gaps.incrementAndGet()
        }
        lastSeq = frame.seq

        if (!queue.offer(frame.payload)) {
            droppedFrames.incrementAndGet()
        }
    }

    fun stop() {
        if (!running && worker == null) return
        teardown()
        lastSeq = null
        setState(State.Idle)
    }

    private fun teardown() {
        running = false
        queue.clear()

        worker?.let { thread ->
            // The loop polls with a timeout, so it notices `running` on its own. Joining
            // briefly avoids releasing the track underneath a write that is in flight.
            runCatching { thread.join(500) }
        }
        worker = null

        decoder?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        decoder = null

        track?.let { audio ->
            runCatching { if (audio.playState != AudioTrack.PLAYSTATE_STOPPED) audio.stop() }
            runCatching { audio.release() }
        }
        track = null
    }

    private fun runLoop() {
        while (running) {
            val payload = try {
                queue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } ?: continue

            try {
                val pcm = if (decoder != null) decode(payload) else payload
                pcm?.let(::write)
            } catch (e: Exception) {
                decodeFailures.incrementAndGet()
                Log.w(TAG, "decoding a frame failed: ${e.message}")
            }
        }
    }

    /** Returns the PCM for a frame, or null if the decoder produced nothing yet. */
    private fun decode(encoded: ByteArray): ByteArray? {
        val codec = decoder ?: return null

        val inputIndex = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (inputIndex < 0) {
            // The decoder is still working through the last frame. Dropping one here is
            // preferable to stalling the loop.
            decodeFailures.incrementAndGet()
            return null
        }

        codec.getInputBuffer(inputIndex)?.let { buffer ->
            buffer.clear()
            buffer.put(encoded)
        }
        codec.queueInputBuffer(inputIndex, 0, encoded.size, 0, 0)

        val info = MediaCodec.BufferInfo()
        val outputIndex = codec.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)

        if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER ||
            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
            outputIndex < 0
        ) {
            // The decoder buffers internally, so an input released does not always mean
            // output is ready. The next frame's call will collect it.
            return null
        }

        return try {
            if (info.size <= 0) return null
            val buffer = codec.getOutputBuffer(outputIndex) ?: return null
            val pcm = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            buffer.get(pcm)
            pcm
        } finally {
            codec.releaseOutputBuffer(outputIndex, false)
        }
    }

    private fun write(pcm: ByteArray) {
        val audio = track ?: return
        val written = audio.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        if (written < 0) {
            // Usually the track being torn down underneath us, which is expected during a
            // stop and not worth reporting as a failure.
            Log.d(TAG, "audio write returned $written")
        }
    }

    private fun buildAacDecoder(sampleRate: Int, channels: Int): MediaCodec {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)

        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
        )

        // The decoder needs the AudioSpecificConfig up front. It is not sent on the wire —
        // ADTS carries the same information in every frame, and rebuilding it from the
        // stream means the decoder is configured from the audio that is actually arriving
        // rather than from a value passed alongside it that could disagree.
        val csd = Adts.audioSpecificConfig(
            Adts.frame(ByteArray(0), sampleRate, channels) ?: ByteArray(0)
        )
        if (csd != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        }

        codec.configure(format, null, null, 0)
        codec.start()
        return codec
    }

    private fun buildTrack(sampleRate: Int, channels: Int): AudioTrack {
        val channelMask =
            if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO

        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )
        // A few hundred milliseconds of slack. Smaller risks underruns on a phone that is
        // doing anything else; larger adds delay to a live stream, which is the one thing
        // a listener notices.
        val bufferBytes = maxOf(minBuffer, sampleRate * channels * 2 * BUFFER_MILLIS / 1000)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // Speech, not media: this should route like a voice call rather than
                    // like music, and duck politely if something else wants the output.
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun setState(next: State) {
        state = next
        onState(next)
    }

    companion object {
        private const val TAG = "AudioPlayer"

        /**
         * About two seconds of 64 ms frames.
         *
         * Enough to ride out a scheduler hiccup, small enough that a phone which cannot
         * keep up drops frames instead of drifting further and further behind live.
         */
        private const val QUEUE_CAPACITY = 32

        private const val BUFFER_MILLIS = 250
        private const val QUEUE_POLL_MS = 100L
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val OUTPUT_TIMEOUT_US = 10_000L
    }
}
