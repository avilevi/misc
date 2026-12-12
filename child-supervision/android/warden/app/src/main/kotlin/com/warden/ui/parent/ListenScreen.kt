package com.warden.ui.parent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.warden.ListenState
import com.warden.ParentSession
import com.warden.models.DeviceDto
import com.warden.ui.components.Card
import com.warden.ui.components.KeyValueRow
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenDanger
import com.warden.ui.theme.WardenOnline
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.ui.theme.WardenWarning
import kotlinx.coroutines.delay

/**
 * Listen to the child's surroundings, live.
 *
 * ## Nothing is recorded, and the screen says so
 *
 * Audio is relayed frame by frame to this phone and discarded. There is no recording
 * path on either end, and a parent who knows that listens differently from one who is
 * wondering. The note is not decoration.
 *
 * ## The child's phone shows this too
 *
 * While this screen is listening, the child's status bar shows a green dot and their
 * screen says so. That is not a limitation being worked around — it is the reason the
 * feature can be built at all, and the copy here does not pretend otherwise.
 */
@Composable
fun ListenScreen(
    deviceId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by ParentSession.listen.collectAsState()
    val devices by ParentSession.devices.collectAsState()
    val device = devices.firstOrNull { it.deviceId == deviceId }

    // A parent's socket dies when the app leaves the foreground, and the screen
    // timing out is the usual way that happens mid-session. Keep it awake while
    // connecting or listening; release it the moment the session ends.
    val view = LocalView.current
    DisposableEffect(state.isActive) {
        view.keepScreenOn = state.isActive
        onDispose { view.keepScreenOn = false }
    }

    // The countdown and the elapsed time both need a tick. One shared timer rather than
    // two, and it stops when nothing is running.
    var now by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.phase) {
        while (state.isActive) {
            now = (System.currentTimeMillis() / 1000).toInt()
            delay(1_000)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(Dimens.screenPadding),
    ) {
        VSpace(28)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    hebrew("האזנה", "Listening"),
                    color = WardenTextPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )
                VSpace(2)
                Text(
                    device?.label ?: "",
                    color = WardenTextSecondary,
                    fontSize = 13.sp,
                )
            }
            TextButton(onClick = onBack) {
                Text(hebrew("חזרה", "Back"), color = WardenTextSecondary, fontSize = 13.sp)
            }
        }

        VSpace(28)

        ListenButton(
            state = state,
            device = device,
            nowSeconds = now,
            onStart = { ParentSession.startListening(deviceId) },
            onStop = { ParentSession.stopListening() },
        )

        VSpace(20)

        when (state.phase) {
            ListenState.Phase.Idle -> {
                state.message?.let {
                    WarningBanner(it, color = WardenWarning)
                    VSpace(16)
                }
            }

            ListenState.Phase.Connecting -> {
                Card {
                    Text(
                        hebrew(
                            "מתחבר… הטלפון של הילד מכין את המיקרופון.",
                            "Connecting… the child's phone is preparing its microphone.",
                        ),
                        color = WardenTextSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                VSpace(16)
            }

            ListenState.Phase.Listening -> {
                ListeningDetails(state, now)
                VSpace(16)
            }

            ListenState.Phase.Failed -> {
                Card {
                    Text(
                        state.message ?: hebrew("ההאזנה נכשלה", "Listening failed"),
                        color = WardenDanger,
                        fontSize = 14.sp,
                    )
                }
                VSpace(16)
            }
        }

        if (device != null && !device.micReady) {
            WarningBanner(
                hebrew(
                    "ההאזנה אינה זמינה כרגע. אנדרואיד דורשת פתיחה של Warden בטלפון של הילד לאחר הפעלה מחדש או עדכון — " +
                        "אפשר לבקש מהמכשיר להציג תזכורת במסך הפרטים.",
                    "Listening is unavailable right now. Android requires Warden to be opened on the child's " +
                        "phone after a restart or update — you can ask the device to show a reminder from its detail screen.",
                ),
            )
            VSpace(16)
        } else if (device != null) {
            // Why the button is blocked, or what call listening will actually be.
            // A parent who expects the other side of the call is being set up to
            // misunderstand silence, so this is not optional copy.
            when {
                device.micInCall && !device.callCapture -> {
                    WarningBanner(
                        hebrew(
                            "הילד נמצא בשיחה. כדי להאזין בזמן שיחה יש להפעיל את שירות הנגישות " +
                                "בטלפון של הילד (הגדרות → נגישות → Warden).",
                            "The child is on a call. To listen during a call, enable the accessibility " +
                                "service on the child's phone (Settings → Accessibility → Warden).",
                        ),
                    )
                    VSpace(16)
                }

                device.micInCall && device.callCapture -> {
                    WarningBanner(
                        hebrew(
                            "הילד בשיחה — ההאזנה היא לצד של הילד ולחדר, לא לצד השני בשיחה.",
                            "The child is on a call — call listening captures the child's side and the room, " +
                                "not the other party.",
                        ),
                    )
                    VSpace(16)
                }

                device.micInUse && !device.callCapture -> {
                    WarningBanner(
                        hebrew(
                            "אפליקציה אחרת משתמשת במיקרופון.",
                            "Another app is using the microphone.",
                        ),
                    )
                    VSpace(16)
                }

                device.micInUse && device.callCapture -> {
                    WarningBanner(
                        hebrew(
                            "המיקרופון בשימוש — Warden ינסה להאזין דרך שירות הנגישות.",
                            "The microphone is in use — Warden will try through the accessibility service.",
                        ),
                    )
                    VSpace(16)
                }
            }
        }

        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Text(
                hebrew(
                    "הקול מועבר בשידור חי ואינו נשמר בשום מקום — לא במכשיר ולא בשרת.",
                    "Audio is relayed live and stored nowhere — not on the device and not on the server.",
                ),
                color = WardenTextSecondary,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun ListenButton(
    state: ListenState,
    device: DeviceDto?,
    /** Ticks once a second while a session runs; drives the elapsed clock. */
    nowSeconds: Int,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val listening = state.phase == ListenState.Phase.Listening
    val connecting = state.phase == ListenState.Phase.Connecting
    // The server refuses when the phone cannot hold the microphone, and the
    // child refuses when a call or another app owns it. The button says so rather
    // than letting the parent tap it and be told afterwards.
    val blocked = device != null && !device.canAttemptListen

    val background = when {
        listening -> WardenDanger
        blocked -> WardenTextSecondary.copy(alpha = 0.2f)
        else -> WardenAccent
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(background)
            .clickable(enabled = !blocked && !connecting) {
                if (listening) onStop() else onStart()
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (listening) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(WardenTextPrimary),
                )
                VSpace(10)
            }

            Text(
                when {
                    connecting -> hebrew("מתחבר…", "Connecting…")
                    listening -> hebrew("הפסק", "Stop")
                    blocked -> when {
                        // The FGS microphone type is the precondition for everything;
                        // do not describe a call while the real problem is a missing tap.
                        device == null || !device.micReady ->
                            hebrew("האזנה אינה זמינה", "Listening unavailable")

                        device.micInCall -> hebrew("הילד בשיחה", "Child is on a call")
                        device.micInUse -> hebrew("המיקרופון בשימוש", "Microphone in use")
                        else -> hebrew("האזנה אינה זמינה", "Listening unavailable")
                    }
                    else -> hebrew("האזן עכשיו", "Listen now")
                },
                color = if (blocked) WardenTextSecondary else WardenTextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )

            if (listening) {
                VSpace(6)
                Text(
                    formatClock(state.startedAt, nowSeconds),
                    color = WardenTextPrimary,
                    fontSize = 15.sp,
                )
            }
        }
    }
}

@Composable
private fun ListeningDetails(state: ListenState, nowSeconds: Int) {
    Card {
        Column {
            KeyValueRow(
                hebrew("מצב", "Status"),
                if (state.gaps == 0L && state.dropped == 0L) {
                    // Deliberately not "hearing clearly": this only says frames are
                    // arriving intact. Whether there is sound is the parent's ears' job.
                    hebrew("השמע זורם", "Audio is flowing")
                } else {
                    hebrew("יש קטיעות", "Some breaks")
                },
                valueColor = if (state.gaps == 0L && state.dropped == 0L) WardenOnline else WardenWarning,
            )
            VSpace(8)
            KeyValueRow(
                hebrew("נותרו", "Remaining"),
                formatDuration(state.secondsRemaining(nowSeconds * 1000L)),
            )
            VSpace(8)
            KeyValueRow(hebrew("קידוד", "Codec"), state.codec ?: "—")
            VSpace(10)
            Text(
                hebrew(
                    "אם לא נשמע קול, בדקו שעוצמת המדיה מוגברת ושאין חיבור בלוטות' פעיל.",
                    "If you hear nothing, check that media volume is up and no Bluetooth output is active.",
                ),
                color = WardenTextSecondary,
                fontSize = 12.sp,
            )

            if (state.gaps > 0 || state.dropped > 0) {
                VSpace(10)
                // Said plainly rather than smoothed over: a gap and a quiet room sound the
                // same, and a parent should not have to guess which they are hearing.
                Text(
                    hebrew(
                        "חסרים ${state.gaps + state.dropped} קטעי שמע — ייתכן שהקול נשמע מקוטע.",
                        "${state.gaps + state.dropped} audio fragments were lost — the sound may break up.",
                    ),
                    color = WardenWarning,
                    fontSize = 12.sp,
                )
            }

            if (state.decodingProblem) {
                VSpace(12)
                // The failure that hid for a whole session: frames arriving perfectly, the
                // screen saying it was listening, and nothing coming out. Saying so turns a
                // silent mystery into a diagnosis.
                WarningBanner(
                    hebrew(
                        "מתקבלים קטעי שמע אבל אף אחד מהם אינו מפוענח — לא יישמע קול. " +
                            "זו תקלה בהקודק של המכשיר הזה.",
                        "Audio is arriving but none of it is decoding, so nothing will be heard. " +
                            "This is a problem with this phone's decoder.",
                    ),
                    color = WardenDanger,
                )
            }
        }
    }

    if (state.unoptimised) {
        VSpace(12)
        WarningBanner(
            hebrew(
                "המכשיר של הילד אינו תומך בקידוד חסכוני, ולכן השמע צורך בערך פי שמונה נתונים.",
                "The child's device has no efficient audio encoder, so this uses roughly eight times the data.",
            ),
        )
    }
}

private fun formatClock(startedAt: Long, nowSeconds: Int): String {
    if (startedAt == 0L) return "00:00"
    val elapsed = (nowSeconds - (startedAt / 1000).toInt()).coerceAtLeast(0)
    return formatDuration(elapsed)
}

private fun formatDuration(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    return "%02d:%02d".format(safe / 60, safe % 60)
}
