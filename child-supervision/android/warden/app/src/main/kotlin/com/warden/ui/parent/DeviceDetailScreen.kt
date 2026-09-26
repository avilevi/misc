package com.warden.ui.parent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.ui.components.Card
import com.warden.ui.components.KeyValueRow
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.SectionTitle
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenTeal
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.viewmodel.DeviceListViewModel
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
        if (device.role == "child" && device.micReady) {
            PrimaryButton(
                text = hebrew("האזן עכשיו", "Listen now"),
                onClick = onOpenListen,
            )
            VSpace(10)
        }

        PrimaryButton(text = hebrew("הצג במפה", "Show on map"), onClick = onOpenMap)

        VSpace(10)
        TextButton(onClick = onBack) {
            Text(hebrew("חזרה", "Back"), color = WardenTextSecondary, fontSize = 13.sp)
        }

        VSpace(28)
    }
}

private fun fmt(epochMs: Long): String =
    SimpleDateFormat("d/M HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
