package com.warden.ui.parent

import com.google.android.gms.wearable.Wearable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.warden.WearBridge
import com.warden.ui.components.Card
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.VSpace
import com.warden.ui.hebrew
import com.warden.ui.theme.WardenDanger
import com.warden.ui.theme.WardenOnline
import com.warden.ui.theme.WardenTextSecondary
import kotlinx.coroutines.launch

/**
 * Sends the watch its one-time session.
 *
 * The watch has no login screen — typing an email and password on a wrist is the wrong
 * interaction — so the phone, which already holds the account, hands over a short-lived
 * access token over the Wearable Data Layer. The watch exchanges it for its own refresh
 * token and after that talks to the server directly.
 */
@Composable
fun WatchSettingsCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var status by remember { mutableStateOf<WatchStatus>(WatchStatus.Idle) }

    // The acknowledgement arrives while this screen is open, seconds after the send.
    // Registering it here rather than in a manifest service is deliberate: a result
    // nobody is looking at is not worth a second always-on component.
    DisposableEffect(Unit) {
        val client = Wearable.getMessageClient(ctx)
        val listener = WearBridge.ackListener { ack ->
            status = if (ack.ok) {
                WatchStatus.Linked
            } else {
                WatchStatus.Failed(ack.error ?: "the watch reported a failure")
            }
        }
        client.addListener(listener)
        onDispose { client.removeListener(listener) }
    }

    Card {
        androidx.compose.foundation.layout.Column {
            Text(
                hebrew(
                    "התקינו את אפליקציית Warden לשעון, פתחו אותה, ואז שלחו את ההגדרות. " +
                        "לאחר מכן השעון עובד עצמאית — הטלפון לא צריך להיות קרוב, אבל השעון צריך Wi-Fi או LTE.",
                    "Install the Warden watch app, open it, then send the settings. " +
                        "Afterwards the watch works on its own — the phone does not need to be nearby, " +
                        "but the watch needs Wi-Fi or LTE.",
                ),
                color = WardenTextSecondary,
                fontSize = 13.sp,
            )

            VSpace(12)

            PrimaryButton(
                text = hebrew("שליחת הגדרות לשעון", "Send settings to the watch"),
                loading = status is WatchStatus.Sending,
                onClick = {
                    if (status is WatchStatus.Sending) return@PrimaryButton
                    status = WatchStatus.Sending
                    scope.launch {
                        runCatching { WearBridge.sendConfig(ctx) }
                            .onSuccess { status = WatchStatus.Sent(it.nodes) }
                            .onFailure {
                                status = WatchStatus.Failed(it.message ?: "send failed")
                            }
                    }
                },
            )

            VSpace(8)

            val (text, color) = statusText(status)
            Text(text, color = color, fontSize = 12.sp)
        }
    }
}

private sealed interface WatchStatus {
    data object Idle : WatchStatus
    data object Sending : WatchStatus
    data class Sent(val nodes: Int) : WatchStatus
    data object Linked : WatchStatus
    data class Failed(val reason: String) : WatchStatus
}

@Composable
private fun statusText(status: WatchStatus): Pair<String, Color> = when (status) {
    WatchStatus.Idle -> hebrew(
        "השעון עדיין לא קושר.",
        "The watch has not been linked yet.",
    ) to WardenTextSecondary

    WatchStatus.Sending -> hebrew(
        "שולח…",
        "Sending…",
    ) to WardenTextSecondary

    is WatchStatus.Sent -> hebrew(
        "נשלח. אשרו בשעון — אם האפליקציה סגורה, הקישו על ההתראה שם.",
        "Sent. Confirm on the watch — if the app is closed, tap the notification there.",
    ) to WardenTextSecondary

    WatchStatus.Linked -> hebrew(
        "השעון מקושר ✓",
        "Watch linked ✓",
    ) to WardenOnline

    is WatchStatus.Failed -> hebrew(
        "השליחה נכשלה: ",
        "Sending failed: ",
    ) + status.reason to WardenDanger
}
