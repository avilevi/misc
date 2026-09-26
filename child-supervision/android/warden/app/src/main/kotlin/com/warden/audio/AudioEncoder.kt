package com.warden.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer

/**
 * Turns PCM from the microphone into frames ready for the wire.
 *
 * "Ready for the wire" is the contract: whatever comes out of [encode] is the payload of
 * an [AudioFrame], with any container the decoder will need already applied. The AAC
 * encoder prepends ADTS; the PCM one does nothing, because raw samples need no container.
 * Keeping that decision here means the session manager never has to know which codec is
 * in use.
 */
interface AudioEncoder {

    /** The [AudioFrame.Codec] id to stamp on each frame. */
    val codecId: Int

    /** A short name for logs and for telling the server what was chosen. */
    val codecName: String

    /** The bitrate actually configured, for the session record. */
    val bitrate: Int

    /** True when the audio costs several times the data it needs to. */
    val unoptimised: Boolean

    /**
     * Encode one block of PCM.
     *
     * Returns zero or more frames: an encoder buffers internally, so the first call or
     * two may produce nothing while it primes, and a later call may produce several. A
     * caller that assumed one-in-one-out would drop audio at the start of every session.
     */
    fun encode(pcm: ByteArray, size: Int): List<ByteArray>

    fun release()
}

/**
 * Raw PCM, passed through.
 *
 * The fallback when a device has no AAC encoder. It costs eight times the data — 256
 * kbit/s against 32 — which is real money on a child's mobile plan, but it always works,
 * and a listener who is told the stream is unoptimised is better served than one who gets
 * silence.
 */
class PcmEncoder(
    private val sampleRate: Int,
    override val bitrate: Int = sampleRate * 16,
) : AudioEncoder {

    override val codecId = AudioFrame.Codec.PCM_S16LE
    override val codecName = "pcm_s16le"
    override val unoptimised = true

    override fun encode(pcm: ByteArray, size: Int): List<ByteArray> =
        listOf(pcm.copyOf(size))

    override fun release() = Unit
}

/**
 * AAC-LC in ADTS.
 *
 * The `audio/mp4a-latm` encoder is the one every voice recorder on the platform has
 * exercised for a decade, which is why it leads over Opus despite Opus being mandated by
 * the CDD: "required by the spec" and "works on the phone in your hand" are different
 * claims, and MediaCodec's Opus path has a history of `csd-0` and frame-size quirks on
 * OEM builds.
 */
class AacEncoder(
    private val sampleRate: Int = AudioCapturer.SAMPLE_RATE,
    private val channels: Int = AudioCapturer.CHANNELS,
    override val bitrate: Int = DEFAULT_BITRATE,
) : AudioEncoder {

    override val codecId = AudioFrame.Codec.AAC_ADTS
    override val codecName = "aac_adts"
    override val unoptimised = false

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val bufferInfo = MediaCodec.BufferInfo()

    /** Samples fed so far, for presentation timestamps. */
    private var samplesQueued = 0L

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
        ).apply {
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }

        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    override fun encode(pcm: ByteArray, size: Int): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()

        feed(pcm, size)
        drain(frames)

        return frames
    }

    private fun feed(pcm: ByteArray, size: Int) {
        val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) {
            // No input buffer free this instant. The encoder is still draining the last
            // block; the caller's next call will feed this one. Losing a block here would
            // be a gap the listener hears, so the caller is expected to keep the rate low
            // enough that this does not happen often.
            Log.w(TAG, "no input buffer available — a block was not queued")
            return
        }

        val buffer: ByteBuffer = codec.getInputBuffer(index) ?: return
        buffer.clear()
        if (size > buffer.capacity()) {
            Log.w(TAG, "block of $size bytes exceeds the input buffer")
            return
        }
        buffer.put(pcm, 0, size)

        val presentationTimeUs = samplesQueued * 1_000_000L / sampleRate
        codec.queueInputBuffer(index, 0, size, presentationTimeUs, 0)
        samplesQueued += (size / (channels * 2)).toLong()
    }

    private fun drain(frames: MutableList<ByteArray>) {
        while (true) {
            val index = codec.dequeueOutputBuffer(bufferInfo, 0)

            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                index < 0 -> continue
            }

            try {
                if (bufferInfo.size > 0) {
                    // The codec configuration block is not audio — it is the sequence
                    // header, and wrapping it in ADTS would put a frame of nonsense at the
                    // head of the stream.
                    val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig) {
                        val raw = readOutput(index)
                        if (raw != null) {
                            // ADTS makes the stream self-describing, which is what lets the
                            // server relay it without a codec and a browser decode it later.
                            Adts.frame(raw, sampleRate, channels)?.let(frames::add)
                        }
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
        }
    }

    private fun readOutput(index: Int): ByteArray? {
        val buffer = codec.getOutputBuffer(index) ?: return null
        val data = ByteArray(bufferInfo.size)
        buffer.position(bufferInfo.offset)
        buffer.limit(bufferInfo.offset + bufferInfo.size)
        buffer.get(data)
        return data
    }

    override fun release() {
        try {
            codec.stop()
        } catch (e: Exception) {
            Log.d(TAG, "stopping the encoder failed: ${e.message}")
        }
        try {
            codec.release()
        } catch (e: Exception) {
            Log.d(TAG, "releasing the encoder failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AacEncoder"

        /**
         * 32 kbit/s at 16 kHz mono.
         *
         * Transparent for speech, which is the band this listens to, and a quarter of what
         * a phone call uses. On a child's mobile plan the difference between this and raw
         * PCM is the difference between listening occasionally and worrying about it.
         */
        const val DEFAULT_BITRATE = 32_000

        private const val INPUT_TIMEOUT_US = 10_000L
        private const val MAX_INPUT_BYTES = 16_384
    }
}

/**
 * Which encoder this device will actually give us.
 *
 * Split into a pure decision and a device query so the decision can be tested. The
 * alternative — trusting the CDD, which mandates Opus and AAC — is how you find out on a
 * child's phone that "mandated" and "present in MediaCodec" are not the same thing.
 */
object CodecProbe {

    data class Choice(
        val codecId: Int,
        val codecName: String,
        val mime: String?,
        /** True when the audio will cost several times the data it needs to. */
        val unoptimised: Boolean,
    )

    val AAC: Choice = Choice(
        codecId = AudioFrame.Codec.AAC_ADTS,
        codecName = "aac_adts",
        mime = MediaFormat.MIMETYPE_AUDIO_AAC,
        unoptimised = false,
    )

    val PCM: Choice = Choice(
        codecId = AudioFrame.Codec.PCM_S16LE,
        codecName = "pcm_s16le",
        mime = null,
        unoptimised = true,
    )

    /**
     * Choose from the encoders a device advertises.
     *
     * AAC if it is there, raw PCM if it is not. There is no third option: Opus is
     * deliberately not preferred, for the reason given on [AacEncoder].
     */
    fun choose(availableMimeTypes: Set<String>): Choice =
        if (availableMimeTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) }) {
            AAC
        } else {
            PCM
        }

    /** Ask the device. */
    fun probe(): Choice {
        val available = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder }
                .flatMap { info -> info.supportedTypes.toList() }
                .toSet()
        }.getOrElse {
            Log.w("CodecProbe", "could not enumerate encoders: ${it.message}")
            emptySet()
        }

        val choice = choose(available)
        Log.i("CodecProbe", "chose ${choice.codecName} from ${available.size} advertised types")
        return choice
    }

    /** Build the encoder for a choice, falling back to PCM if AAC cannot be constructed. */
    fun createEncoder(
        choice: Choice,
        sampleRate: Int = AudioCapturer.SAMPLE_RATE,
        channels: Int = AudioCapturer.CHANNELS,
    ): AudioEncoder? = try {
        when (choice.codecId) {
            AudioFrame.Codec.AAC_ADTS -> AacEncoder(sampleRate, channels)
            else -> PcmEncoder(sampleRate)
        }
    } catch (e: Exception) {
        // The type was advertised and the codec refused to configure. Falling back here
        // rather than failing means a session still starts, with a worse codec.
        Log.w("CodecProbe", "${choice.codecName} failed to start (${e.message})")
        if (choice.codecId == AudioFrame.Codec.AAC_ADTS) PcmEncoder(sampleRate) else null
    }
}
