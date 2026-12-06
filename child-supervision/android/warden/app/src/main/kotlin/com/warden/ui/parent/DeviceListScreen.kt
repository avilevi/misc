package com.warden.ui.parent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.ParentSession
import com.warden.api.LinkState
import com.warden.models.DeviceDto
import com.warden.ui.components.Card
import com.warden.ui.components.EmptyState
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.StatusDot
import com.warden.ui.components.UpdatePrompt
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenDanger
import com.warden.ui.theme.WardenTeal
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.ui.theme.WardenWarning
import com.warden.viewmodel.DeviceListViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DeviceListScreen(
    onOpenDevice: (String) -> Unit,
    onOpenMap: (String) -> Unit,
    onAddDevice: () -> Unit,
    onSignOut: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: DeviceListViewModel = viewModel()
    val state by vm.state.collectAsState()

    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // A parent's socket is expected to be dead after any real absence — no
                // foreground service on a parent's phone, deliberately — so coming back
                // has to actively rebuild it rather than assume it survived.
                ParentSession.onResume(ctx)
                vm.refresh()
                vm.watchChildren()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) { vm.watchChildren() }

    val children = state.devices.filter { it.isChild }

    Column(modifier = modifier.fillMaxSize().padding(Dimens.screenPadding)) {
        VSpace(28)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    hebrew("המשפחה", "Family"),
                    color = WardenTextPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )
                VSpace(2)
                Text(
                    state.accountEmail ?: "",
                    color = WardenTextSecondary,
                    fontSize = 12.sp,
                )
            }
            TextButton(onClick = onOpenSettings) {
                Text(hebrew("הגדרות", "Settings"), color = WardenTeal, fontSize = 14.sp)
            }
        }

        VSpace(8)
        LinkIndicator(state.link)

        // A terminal failure needs to look terminal. Showing it as just another status
        // line is how "reconnecting" ends up meaning "will never reconnect" — the app
        // was previously retrying a dead credential forever and saying nothing useful.
        val fatal = state.link
        if (fatal is LinkState.Fatal) {
            VSpace(12)
            WarningBanner(
                text = fatal.reason,
                color = WardenDanger,
            )
            if (fatal.needsSignIn) {
                VSpace(8)
                PrimaryButton(
                    text = hebrew("התחברות מחדש", "Sign in again"),
                    onClick = onSignOut,
                )
            }
        }

        VSpace(16)

        if (children.isEmpty()) {
            EmptyState(
                hebrew(
                    "אין עדיין מכשירים. הוסיפו את הטלפון של הילד כדי להתחיל.",
                    "No devices yet. Add your child's phone to get started.",
                )
            )
            PrimaryButton(
                text = hebrew("הוספת מכשיר", "Add a device"),
                onClick = onAddDevice,
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(Dimens.itemGap)) {
                items(children, key = { it.deviceId }) { device ->
                    ChildCard(
                        device = device,
                        onClick = { onOpenMap(device.deviceId) },
                        onDetails = { onOpenDevice(device.deviceId) },
                    )
                }

                item {
                    VSpace(8)
                    PrimaryButton(
                        text = hebrew("הוספת מכשיר", "Add a device"),
                        onClick = onAddDevice,
                    )
                    VSpace(8)
                    TextButton(
                        onClick = onSignOut,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            hebrew("התנתקות", "Sign out"),
                            color = WardenTextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
        }
    }
    // Checks on launch, silently when there is nothing new. Reached on every cold start
    // of the parent app, which is the natural cadence for a self-hosted update.
    UpdatePrompt()
}

/**
 * The connection state, shown because "no data" and "no connection" look identical on
 * this screen and they need very different responses from the parent.
 */
@Composable
private fun LinkIndicator(link: LinkState) {
    val (text, ok) = when (link) {
        is LinkState.Connected -> hebrew("מחובר", "Connected") to true
        is LinkState.Connecting -> hebrew("מתחבר…", "Connecting…") to false
        is LinkState.Backoff -> hebrew("מתחבר מחדש…", "Reconnecting…") to false
        // The reason is shown in the banner below; this is just the status chip.
        is LinkState.Fatal -> hebrew("החיבור נעצר", "Stopped") to false
        LinkState.Idle -> hebrew("לא מחובר", "Not connected") to false
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(online = ok)
        Text(
            "  $text",
            color = if (ok) WardenTextSecondary else WardenWarning,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun ChildCard(
    device: DeviceDto,
    onClick: () -> Unit,
    onDetails: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.cardRadius))
            .background(com.warden.ui.theme.WardenSurface)
            .clickable(onClick = onClick)
            .padding(Dimens.cardPadding),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(online = device.online)
                    Text(
                        "  ${device.label}",
                        color = WardenTextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                device.batteryPct?.let { pct ->
                    Text(
                        "$pct%",
                        color = WardenTextSecondary,
                        fontSize = 13.sp,
                    )
                }
            }

            VSpace(8)

            // Captured into a local: DeviceDto now comes from the shared module, and
            // Kotlin cannot smart-cast a public property across a module boundary.
            val lastLocAt = device.lastLocAt
            Text(
                when {
                    device.hasFix && lastLocAt != null ->
                        hebrew("מיקום עודכן ", "Location updated ") + relativeTime(lastLocAt)
                    else -> hebrew("אין מיקום עדיין", "No location yet")
                },
                color = WardenTextSecondary,
                fontSize = 12.sp,
            )

            if (device.hasFix) {
                VSpace(2)
                Text(
                    String.format(Locale.US, "%.5f, %.5f", device.lastLat, device.lastLon),
                    color = WardenTextSecondary,
                    fontSize = 11.sp,
                )
            }

            // Surfaced in the list, not buried on a detail screen: it is the difference
            // between "tap Listen and hear the room" and "tap Listen and get silence".
            if (!device.micReady) {
                VSpace(10)
                WarningBanner(
                    hebrew(
                        "האזנה אינה זמינה — נדרשת הקשה על ההתראה בטלפון של הילד.",
                        "Listening unavailable — needs a tap on the notification on the child's phone.",
                    )
                )
            } else if ((device.micInCall || device.micInUse) && !device.callCapture) {
                VSpace(10)
                WarningBanner(
                    if (device.micInCall) {
                        hebrew(
                            "הילד נמצא בשיחה — האזנה לשיחות כבויה.",
                            "The child is on a call — call listening is off.",
                        )
                    } else {
                        hebrew(
                            "אפליקציה אחרת משתמשת במיקרופון.",
                            "Another app is using the microphone.",
                        )
                    }
                )
            }

            VSpace(10)
            TextButton(onClick = onDetails) {
                Text(
                    hebrew("פרטים ובקרות", "Details & controls"),
                    color = WardenTeal,
                    fontSize = 13.sp,
                )
            }
        }
    }
}

private fun relativeTime(epochMs: Long): String {
    val delta = System.currentTimeMillis() - epochMs
    return when {
        delta < 60_000 -> hebrewNow()
        delta < 3_600_000 -> "${delta / 60_000} דק'"
        delta < 86_400_000 -> "${delta / 3_600_000} שע'"
        else -> SimpleDateFormat("d/M HH:mm", Locale.getDefault()).format(Date(epochMs))
    }
}

private fun hebrewNow(): String = "עכשיו"
