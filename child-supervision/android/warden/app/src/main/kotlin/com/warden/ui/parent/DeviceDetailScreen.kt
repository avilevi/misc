package com.warden.ui.parent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.ui.components.Card
import com.warden.ui.components.KeyValueRow
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.ErrorText
import com.warden.ui.components.SecondaryButton
import com.warden.ui.components.SectionTitle
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenDanger
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.viewmodel.DeviceListViewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Device state and, from M3, the remote controls.
 *
 * For M2 this is a read-only view plus the one-shot "request location" action, which is
 * worth having on its own: a parent opening the app wants to know where the phone is
 * now, not where it was up to a reporting interval ago.
 */
@Composable
fun DeviceDetailScreen(
    deviceId: String,
    onBack: () -> Unit,
    onOpenMap: () -> Unit,
    onOpenListen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: DeviceListViewModel = viewModel()
    val state by vm.state.collectAsState()
    val device = state.devices.firstOrNull { it.deviceId == deviceId }

    val scope = rememberCoroutineScope()
    var nameDraft by remember { mutableStateOf<String?>(null) }
    var confirmingRemove by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Dimens.screenPadding),
    ) {
        VSpace(28)

        Text(
            device?.label ?: hebrew("מכשיר", "Device"),
            color = WardenTextPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(4)
        Text(
            if (device?.online == true) hebrew("מחובר", "Online") else hebrew("לא מחובר", "Offline"),
            color = WardenTextSecondary,
            fontSize = 13.sp,
        )

        if (device == null) {
            VSpace(24)
            Text(hebrew("המכשיר לא נמצא", "Device not found"), color = WardenTextSecondary, fontSize = 14.sp)
            return@Column
        }

        VSpace(20)

        if (!device.micReady) {
            WarningBanner(
                hebrew(
                    "האזנה אינה זמינה כרגע. אנדרואיד דורשת פתיחה של Warden בטלפון של הילד לאחר הפעלה מחדש או עדכון. אפשר לבקש מהמכשיר להציג תזכורת.",
                    "Listening is unavailable. Android requires Warden to be opened on the child's phone after a restart or update. You can ask the device to show a reminder.",
                )
            )
            VSpace(12)
            PrimaryButton(
                text = hebrew("בקש החזרת האזנה", "Ask to restore listening"),
                onClick = { vm.requestLocation(deviceId) },
            )
        } else if (device.micInCall) {
            WarningBanner(
                if (device.callCapture) {
                    hebrew(
                        "הילד נמצא בשיחה. אפשר להאזין לצד של הילד ולחדר — לא לצד השני בשיחה.",
                        "The child is on a call. You can listen to the child's side and the room — not the other party.",
                    )
                } else {
                    hebrew(
                        "הילד נמצא בשיחה. כדי להאזין בזמן שיחה יש להפעיל את שירות הנגישות בטלפון של הילד.",
                        "The child is on a call. To listen during a call, enable the accessibility service on the child's phone.",
                    )
                }
            )
            VSpace(12)
        } else if (device.micInUse) {
            WarningBanner(
                hebrew(
                    "אפליקציה אחרת משתמשת במיקרופון.",
                    "Another app is using the microphone.",
                )
            )
            VSpace(12)
        }

        VSpace(20)
        SectionTitle(hebrew("מצב", "State"))
        VSpace(10)

        Card {
            Column {
                KeyValueRow(hebrew("סוללה", "Battery"), device.batteryPct?.let { "$it%" } ?: "—")
                VSpace(8)
                KeyValueRow(
                    hebrew("בטעינה", "Charging"),
                    if (device.isCharging == true) "✓" else "—",
                )
                VSpace(8)
                KeyValueRow(hebrew("דגם", "Model"), device.model ?: "—")
                VSpace(8)
                KeyValueRow(hebrew("גרסה", "App version"), device.appVersion ?: "—")
                VSpace(8)
                KeyValueRow(
                    hebrew("נראה לאחרונה", "Last seen"),
                    device.lastSeenAt?.let { fmt(it) } ?: "—",
                )
                VSpace(8)
                KeyValueRow(
                    hebrew("מיקום אחרון", "Last fix"),
                    device.lastLocAt?.let { fmt(it) } ?: "—",
                )
            }
        }

        VSpace(24)
        // Only offered when it would actually work. The server refuses when the phone
        // cannot hold the microphone, and a button that leads to a refusal is worse than
        // one that explains itself.
        if (device.role == "child" && device.canAttemptListen) {
            PrimaryButton(
                text = hebrew("האזן עכשיו", "Listen now"),
                onClick = onOpenListen,
            )
            VSpace(10)
        }

        PrimaryButton(text = hebrew("הצג במפה", "Show on map"), onClick = onOpenMap)

        VSpace(24)
        SectionTitle(hebrew("שם", "Name"))
        VSpace(10)
        Card {
            Column {
                Text(
                    hebrew(
                        "כרגע מוצג הדגם של הטלפון. שם אמיתי הופך את הרשימה לקריאה.",
                        "The phone's model is shown now. A real name makes the list readable.",
                    ),
                    color = WardenTextSecondary,
                    fontSize = 13.sp,
                )
                VSpace(12)
                SecondaryButton(
                    text = hebrew("שנה שם", "Change name"),
                    onClick = { nameDraft = device.label },
                )
            }
        }

        VSpace(24)
        SectionTitle(hebrew("הסרה", "Removal"))
        VSpace(10)
        Card {
            Column {
                Text(
                    hebrew(
                        "הסרת המכשיר מפסיקה את הניטור שלו ומנתקת אותו מיד. " +
                            "היסטוריית המיקום והאזנה נשמרת ביומן.",
                        "Removing the device stops its monitoring and disconnects it immediately. " +
                            "Its location history and activity log are kept.",
                    ),
                    color = WardenTextSecondary,
                    fontSize = 12.sp,
                )
                VSpace(12)
                SecondaryButton(
                    text = hebrew("הסר את המכשיר", "Remove this device"),
                    onClick = { confirmingRemove = true },
                )
            }
        }

        ErrorText(error)

        VSpace(10)
        TextButton(onClick = onBack) {
            Text(hebrew("חזרה", "Back"), color = WardenTextSecondary, fontSize = 13.sp)
        }

        VSpace(28)
    }

    // ── Rename ────────────────────────────────────────────────────────────────

    nameDraft?.let { draft ->
        AlertDialog(
            onDismissRequest = { if (!busy) nameDraft = null },
            title = { Text(hebrew("שם המכשיר", "Device name")) },
            text = {
                Column {
                    Text(
                        hebrew(
                            "לדוגמה: הטלפון של דניאל. עד 64 תווים.",
                            "For example: Daniel's phone. Up to 64 characters.",
                        ),
                        color = WardenTextSecondary,
                        fontSize = 12.sp,
                    )
                    VSpace(12)
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { nameDraft = it.take(64) },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && draft.isNotBlank(),
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            vm.rename(deviceId, draft.trim())
                                .onFailure { error = it.message }
                            busy = false
                            nameDraft = null
                        }
                    },
                ) {
                    Text(hebrew("שמור", "Save"), color = WardenAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { nameDraft = null }) {
                    Text(hebrew("ביטול", "Cancel"), color = WardenTextSecondary)
                }
            },
        )
    }

    // ── Remove ────────────────────────────────────────────────────────────────

    if (confirmingRemove && device != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmingRemove = false },
            title = { Text(hebrew("להסיר את המכשיר?", "Remove this device?")) },
            text = {
                Text(
                    hebrew(
                        "‏\"${device.label}\" יפסיק לשלוח מיקום ולא ניתן יהיה להאזין לו. " +
                            "כדי לחבר אותו שוב יהיה צורך בקוד צימוד חדש.",
                        "\"${device.label}\" will stop reporting location and can no longer be " +
                            "listened to. Reconnecting it will need a new pairing code.",
                    ),
                    fontSize = 14.sp,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            vm.revoke(deviceId)
                                .onSuccess {
                                    // The device is gone from the list; staying on its
                                    // detail screen would leave a page about nothing.
                                    onBack()
                                }
                                .onFailure { error = it.message }
                            busy = false
                            confirmingRemove = false
                        }
                    },
                ) {
                    Text(hebrew("הסר", "Remove"), color = WardenDanger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemove = false }) {
                    Text(hebrew("ביטול", "Cancel"), color = WardenTextSecondary)
                }
            },
        )
    }
}

private fun fmt(epochMs: Long): String =
    SimpleDateFormat("d/M HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
