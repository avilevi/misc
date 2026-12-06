package com.warden.audio

import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log

/**
 * What the microphone is doing right now.
 *
 * This is deliberately separate from `mic_ready`. `mic_ready` means the foreground
 * service holds the microphone *type* (which survives until a reboot). This means
 * the microphone is actually usable: free, occupied by a call, or occupied by
 * another app. A parent who taps Listen when this says `IN_CALL` would otherwise
 * get a session that looks healthy and produces silence.
 */
enum class MicState(val wire: String) {
    FREE("free"),
    IN_CALL("in_call"),
    IN_USE("in_use");

    companion object {
        fun fromWire(value: String?): MicState? = entries.firstOrNull { it.wire == value }
    }
}

/** One active recording, reduced to what the classifier needs. */
data class RecordingView(
    val sessionId: Int,
    val source: Int,
    val silenced: Boolean,
)

/**
 * The decision, with no Android in it.
 *
 * `IN_CALL` wins over `IN_USE` because a call is the more specific and more useful
 * answer to give a parent. Virtual sources are ignored: they describe the call
 * audio path, not an app holding the microphone.
 */
object MicStateRule {

    /** `AudioSource.HOTWORD` is hidden from the public SDK but stable. */
    private const val SOURCE_HOTWORD = 1999

    private val VIRTUAL_SOURCES = setOf(
        MediaRecorder.AudioSource.VOICE_CALL,
        MediaRecorder.AudioSource.VOICE_UPLINK,
        MediaRecorder.AudioSource.VOICE_DOWNLINK,
        MediaRecorder.AudioSource.REMOTE_SUBMIX,
    )

    fun evaluate(mode: Int, recordings: List<RecordingView>, ownSessionId: Int?): MicState {
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
            return MicState.IN_CALL
        }

        val candidates = recordings.filter { recording ->
            !recording.silenced &&
                recording.source != SOURCE_HOTWORD &&
                recording.source !in VIRTUAL_SOURCES
        }

        val matchedOwn = ownSessionId != null && candidates.any { it.sessionId == ownSessionId }
        val others = when {
            ownSessionId == null -> candidates
            matchedOwn -> candidates.filterNot { it.sessionId == ownSessionId }
            // The platform may hand a non-privileged caller an anonymised session
            // id. We know one of the active captures is ours, so drop one rather
            // than reporting ourselves as another app and stopping the session.
            else -> candidates.drop(1)
        }

        return if (others.isNotEmpty()) MicState.IN_USE else MicState.FREE
    }
}

fun interface MicStateProbe {
    /** [ownSessionId] excludes this app's own capture from the IN_USE decision. */
    fun current(ownSessionId: Int?): MicState
}

class AndroidMicStateProbe(context: Context) : MicStateProbe {

    private val audioManager = context.getSystemService(AudioManager::class.java)

    override fun current(ownSessionId: Int?): MicState {
        val manager = audioManager ?: return MicState.FREE
        return runCatching {
            val recordings = manager.activeRecordingConfigurations.orEmpty().map { config ->
                RecordingView(
                    sessionId = config.clientAudioSessionId,
                    source = config.clientAudioSource,
                    silenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        config.isClientSilenced
                    } else {
                        false
                    },
                )
            }
            MicStateRule.evaluate(manager.mode, recordings, ownSessionId)
        }.getOrElse {
            // A probe failure must never crash the monitoring service. Treat it
            // as "free" and let the capture itself decide.
            Log.w(TAG, "microphone probe failed: ${it.message}")
            MicState.FREE
        }
    }

    companion object {
        private const val TAG = "MicState"
    }
}
