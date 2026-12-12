package com.warden.wear.ui

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.InlineSlider
import androidx.wear.compose.material.InlineSliderDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.warden.ListenState
import com.warden.ListenVolume
import com.warden.models.DeviceDto
import com.warden.wear.session.WatchSession
import kotlinx.coroutines.delay

/**
 * One button, the volume, and only what is true.
 *
 * The three states the user asked for are exactly the three that matter: listen now,
 * the child is on a call, stop. The extra blocked states (microphone in use, unavailable
 * until the child's phone is opened) exist because the phone already distinguishes them
 * and a watch that collapsed them into "Listen" would send the parent to a refusal.
 *
 * The volume slider exists so a parent does not have to leave this screen — and, on a
 * watch, hunt through Settings — to make a quiet room audible or a loud one bearable.
 * It is the app's own playback volume, so it never moves the watch's alarms.
 *
 * Audio is relayed and discarded; nothing is recorded on either end. That sentence is
 * not decoration — a parent who knows it listens differently.
 */
@Composable
fun ListenScreen(deviceId: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val state by WatchSession.listen.collectAsState()
    val devices by WatchSession.devices.collectAsState()
    val volume by WatchSession.volume.collectAsState()
    val device = devices.firstOrNull { it.deviceId == deviceId }
    val warning = warningFor(device)

    val action = listenAction(state, device)

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.phase) {
        while (state.isActive) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }

    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 26.dp, bottom = 10.dp, start = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                Text(
                    device?.label ?: tr("האזנה", "Listening"),
                    color = WearTextPrimary,
                    style = MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                )
            }

            item {
                Button(
                    onClick = {
                        when (action) {
                            ListenAction.Listen -> WatchSession.startListening(ctx, deviceId)
                            ListenAction.Stop, ListenAction.Connecting -> WatchSession.stopListening()
                            ListenAction.ChildOnCall,
                            ListenAction.MicrophoneInUse,
                            ListenAction.Unavailable,
                            -> Unit
                        }
                    },
                    // Connecting is a cancel, not a dead end: a child that never answers
                    // would otherwise leave this button disabled for the session's whole
                    // lifetime.
                    enabled = action == ListenAction.Listen ||
                        action == ListenAction.Stop ||
                        action == ListenAction.Connecting,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = when (action) {
                            ListenAction.Stop -> WearDanger
                            ListenAction.Listen -> WearAccent
                            else -> WearSurfaceAlt
                        },
                        contentColor = when (action) {
                            ListenAction.Stop -> WearTextPrimary
                            ListenAction.Listen -> WearBg
                            // Connecting is a cancel: a dark label on the dark surface
                            // would be unreadable.
                            else -> WearTextPrimary
                        },
                        disabledBackgroundColor = WearSurfaceAlt,
                        disabledContentColor = WearTextSecondary,
                    ),
                ) {
                    Text(labelFor(action), style = MaterialTheme.typography.title2)
                }
            }

            if (action == ListenAction.Stop && state.phase == ListenState.Phase.Listening) {
                item {
                    Text(
                        formatClock(state.startedAt, now),
                        color = WearTextPrimary,
                        style = MaterialTheme.typography.display3,
                    )
                }
                item {
                    Text(
                        tr("נותרו ", "Remaining ") + formatDuration(state.secondsRemaining(now)),
                        color = WearTextSecondary,
                        style = MaterialTheme.typography.caption1,
                    )
                }

                // Only while sound is actually playing: before that there is no track to
                // turn down, and after it there is nothing to turn down. The value is
                // remembered, so it is set once and holds for every later session.
                item {
                    Text(
                        if (volume == ListenVolume.MIN) {
                            tr("עוצמת שמע: שקט", "Volume: muted")
                        } else {
                            tr("עוצמת שמע: $volume%", "Volume: $volume%")
                        },
                        color = if (volume == ListenVolume.MIN) WearWarning else WearTextSecondary,
                        style = MaterialTheme.typography.caption1,
                    )
                }
                item {
                    InlineSlider(
                        value = ListenVolume.stepOf(volume),
                        onValueChange = { step ->
                            WatchSession.setVolume(ctx, ListenVolume.percentOf(step))
                        },
                        valueProgression = 0..ListenVolume.STEP_COUNT,
                        increaseIcon = {
                            Icon(
                                InlineSliderDefaults.Increase,
                                contentDescription = tr("הגברת השמע", "Louder"),
                            )
                        },
                        decreaseIcon = {
                            Icon(
                                InlineSliderDefaults.Decrease,
                                contentDescription = tr("הנמכת השמע", "Quieter"),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (action == ListenAction.Connecting) {
                item {
                    Text(
                        tr("מתחבר… הטלפון של הילד מכין את המיקרופון.", "Connecting… the child's phone is preparing its microphone."),
                        color = WearTextSecondary,
                        style = MaterialTheme.typography.caption1,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // The reason a session ended belongs on this screen, not only on a failure.
            // A server-ended session (`mic_muted`, `in_call`, `timeout`, …) returns to
            // Idle with a message; without this the button simply flipped back to
            // "Listen" and the parent was told nothing. That is exactly how a muted
            // microphone on the child's phone looked like a broken watch app.
            val endedMessage = state.message?.takeIf {
                state.phase == ListenState.Phase.Failed || state.phase == ListenState.Phase.Idle
            }
            if (endedMessage != null) {
                item {
                    Text(
                        text = endedMessage,
                        color = if (state.phase == ListenState.Phase.Failed) WearDanger else WearWarning,
                        style = MaterialTheme.typography.body1,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // The app's volume slider cannot lift a stream the watch has turned off.
            // Without this, 100% on the screen and silence in the ear looks like a
            // broken session — the same failure shape as undecodable audio below.
            if (state.phase == ListenState.Phase.Listening && mediaStreamMuted(ctx)) {
                item {
                    Text(
                        tr(
                            "עוצמת המדיה בשעון כבויה — לא יישמע קול.",
                            "The watch's media volume is down — nothing will be heard.",
                        ),
                        color = WearWarning,
                        style = MaterialTheme.typography.caption1,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (state.decodingProblem) {
                item {
                    Text(
                        tr(
                            "שמע מגיע אבל אינו מפוענח — לא יישמע קול.",
                            "Audio is arriving but not decoding — nothing will be heard.",
                        ),
                        color = WearDanger,
                        style = MaterialTheme.typography.caption1,
                        textAlign = TextAlign.Center,
                    )
                }
            } else if (state.phase == ListenState.Phase.Listening && (state.gaps > 0 || state.dropped > 0)) {
                item {
                    Text(
                        tr(
                            "חסרים קטעי שמע — הקול עשוי להישמע מקוטע.",
                            "Some audio was lost — the sound may break up.",
                        ),
                        color = WearWarning,
                        style = MaterialTheme.typography.caption1,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (warning != null) {
                item {
                    Text(
                        warning,
                        color = WearWarning,
                        style = MaterialTheme.typography.caption1,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            item {
                Text(
                    tr(
                        "הקול מועבר בשידור חי ואינו נשמר.",
                        "Audio is relayed live and stored nowhere.",
                    ),
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }

            item {
                CompactChip(
                    onClick = onBack,
                    label = { Text(tr("חזרה", "Back")) },
                )
            }
        }
    }
}

@Composable
private fun labelFor(action: ListenAction): String = when (action) {
    ListenAction.Listen -> tr("האזן", "Listen")
    ListenAction.Stop -> tr("הפסק", "Stop")
    ListenAction.Connecting -> tr("ביטול", "Cancel")
    ListenAction.ChildOnCall -> tr("הילד בשיחה", "Child on call")
    ListenAction.MicrophoneInUse -> tr("המיקרופון בשימוש", "Microphone in use")
    ListenAction.Unavailable -> tr("האזנה אינה זמינה", "Unavailable")
}

/**
 * The copy that stops a parent misunderstanding silence.
 *
 * The call-capture sentence is the important one: the feature captures the child's side
 * and the room, never the other party, and a parent expecting a phone call's far end
 * would hear only half a conversation and think it was broken.
 */
@Composable
private fun warningFor(device: DeviceDto?): String? {
    if (device == null) return null

    return when {
        !device.micReady -> tr(
            "פתחו את Warden בטלפון של הילד כדי לשחזר את ההאזנה.",
            "Open Warden on the child's phone to restore listening.",
        )
        device.micInCall && device.callCapture -> tr(
            "נשמע הצד של הילד והחדר — לא הצד השני בשיחה.",
            "You will hear the child's side and the room — not the other party.",
        )
        device.micInCall -> tr(
            "הילד בשיחה — לא ניתן להאזין.",
            "The child is on a call — listening is unavailable.",
        )
        device.micInUse -> tr(
            "אפליקציה אחרת משתמשת במיקרופון.",
            "Another app is using the microphone.",
        )
        else -> null
    }
}

/**
 * Whether the watch's own media stream is silent.
 *
 * The slider on this screen scales the app's track, not the stream, so it cannot lift a
 * stream the watch has turned down. A parent seeing 100% and hearing nothing would blame
 * the session; this is what lets the screen say where the sound actually stopped.
 */
private fun mediaStreamMuted(ctx: Context): Boolean {
    val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
    return runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 }
        .getOrDefault(false)
}
