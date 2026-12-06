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
     * Frames that produced audio.
     *
     * The counter that tells "nothing is arriving" apart from "everything is arriving and
     * decoding to nothing" — which is what a mis-framed stream looks like, and it looks
     * exactly like a room with nobody in it.
     */
    val decodedFrames = AtomicLong(0)

    /** Frames handed to the player at all. Compared against [decodedFrames]. */
    val receivedFrames = AtomicLong(0)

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

    /**
     * Playback volume, 0..1, applied to the track.
     *
     * Kept here rather than read once at start because the parent can move it mid-session,
     * and because a new session builds a new track that has to inherit it.
     */
    @Volatile
    private var volume: Float = 1f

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

            // A volume set before the session started must survive into the new track.
            track?.setVolume(volume)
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
        receivedFrames.incrementAndGet()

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

    /**
     * Set how loud the child's room is played back, 0..1.
     *
     * Scales **this track only**, deliberately. The watch's media-stream volume is the
     * wrong instrument: Wear devices may declare media volume fixed, in which case
     * `setStreamVolume` silently does nothing, and moving it would move every sound on
     * the watch — including an alarm — rather than just the parent's listening. Track
     * volume needs no permission and takes effect on the next frame, so it is also the
     * one control that works the same on a speaker and on Bluetooth.
     *
     * Safe to call before [start]: the value is held and applied to the track it builds.
     */
    fun setVolume(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        volume = clamped

        // A track released underneath us is an ordinary stop, not a failure; the stored
        // value is what the next track will use.
        val audio = track ?: return
        runCatching { audio.setVolume(clamped) }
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

    /**
     * Decode one received frame into PCM.
     *
     * **The ADTS header comes off first.** The child wraps each access unit in ADTS so
     * the stream is self-describing on the wire, but the decoder wants bare access units:
     * ADTS is a transmission container and is not part of the codec's input. Feeding it
     * framed bytes decodes to nothing at all — not an error, just silence, which is the
     * worst way for it to fail.
     */
    private fun decode(encoded: ByteArray): ByteArray? {
        val codec = decoder ?: return null

        val accessUnit = Adts.payloadOf(encoded)
        if (accessUnit == null) {
            // The frame does not describe itself consistently — the stream has lost sync.
            decodeFailures.incrementAndGet()
            return null
        }

        val inputIndex = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (inputIndex < 0) {
            // The decoder is still working through the last frame. Dropping one here is
            // preferable to stalling the loop.
            decodeFailures.incrementAndGet()
            return null
        }

        codec.getInputBuffer(inputIndex)?.let { buffer ->
            buffer.clear()
            buffer.put(accessUnit)
        }
        codec.queueInputBuffer(inputIndex, 0, accessUnit.size, 0, 0)

        // Drain everything the decoder will give us. An input released does not mean an
        // output is ready — the codec buffers internally — so this collects whatever has
        // appeared since the last call rather than assuming one in, one out.
        val info = MediaCodec.BufferInfo()
        var collected: ByteArray? = null

        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(info, 0)

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                outputIndex < 0 -> continue
            }

            try {
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(outputIndex)
                    if (buffer != null) {
                        val pcm = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(pcm)

                        // Concatenate, so several frames' worth in one pass is not lost.
                        collected = collected?.let { it + pcm } ?: pcm
                    }
                }
            } finally {
                codec.releaseOutputBuffer(outputIndex, false)
            }
        }

        if (collected != null) decodedFrames.incrementAndGet()
        return collected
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

        // The decoder needs an AudioSpecificConfig up front. It is not sent on the wire —
        // ADTS carries the same information in every frame — so it is built from the rate
        // and channel count the child reported. A config that disagrees with the stream
        // decodes to noise rather than failing, which is why it is derived from the same
        // values the frames are checked against.
        val csd = Adts.audioSpecificConfig(sampleRate, channels)
        if (csd == null) {
            // The child reported a rate AAC cannot express. Failing here is better than
            // configuring a decoder that will produce noise.
            throw IllegalArgumentException("cannot configure an AAC decoder for ${sampleRate}Hz")
        }
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))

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
                    // MEDIA, not VOICE_COMMUNICATION.
                    //
                    // Voice-communication usage routes to the earpiece, because that is
                    // where a phone call belongs. This is not a phone call: the parent is
                    // listening to a room, at arm's length, and wants it to come out of
                    // the speaker at media volume. Routing it to the earpiece is
                    // indistinguishable from silence unless the phone is held to your ear.
                    //
                    // The speech content type is kept — it tells the platform what the
                    // audio is, which affects tuning but not routing.
                    .setUsage(AudioAttributes.USAGE_MEDIA)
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
