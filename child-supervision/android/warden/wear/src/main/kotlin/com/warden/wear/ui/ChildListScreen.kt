package com.warden.wear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.warden.api.LinkState
import com.warden.models.DeviceDto
import com.warden.wear.session.WatchSession
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The family's children — the watch's home screen.
 *
 * It shows children only. A parent device is not something this screen acts on, and the
 * phone already filters the same way; keeping the two surfaces consistent matters more
 * than the one row it would add.
 */
@Composable
fun ChildListScreen(onOpenChild: (String) -> Unit) {
    val devices by WatchSession.devices.collectAsState()
    val link by WatchSession.link.collectAsState()

    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            // The Wear Scaffold's content is full-screen; the time text is an overlay.
            // The top padding is what keeps the first row out from under it.
            contentPadding = PaddingValues(top = 26.dp, bottom = 10.dp, start = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                Text(
                    tr("המשפחה", "Family"),
                    color = WearTextPrimary,
                    style = MaterialTheme.typography.title3,
                )
            }

            if (devices.isEmpty()) {
                item {
                    Text(
                        if (link is LinkState.Connected) {
                            tr("אין ילדים במשפחה עדיין.", "No children in the family yet.")
                        } else {
                            linkText(link)
                        },
                        color = WearTextSecondary,
                        style = MaterialTheme.typography.body1,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                items(devices, key = { it.deviceId }) { device ->
                    ChildRow(device = device, onClick = { onOpenChild(device.deviceId) })
                }
            }

            // Said on the list rather than only on the map: "no data" and "no connection"
            // look identical on a watch, and they need different responses.
            item {
                Text(
                    linkText(link),
                    color = if (link is LinkState.Connected) WearTextSecondary else WearWarning,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ChildRow(device: DeviceDto, onClick: () -> Unit) {
    Chip(
        label = {
            Text(
                device.label.ifBlank { tr("מכשיר", "Device") },
                maxLines = 1,
            )
        },
        secondaryLabel = {
            Text(relativeFix(device), maxLines = 1)
        },
        icon = { StatusDot(device.online) },
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun StatusDot(online: Boolean) {
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(if (online) WearOnline else WearTextSecondary.copy(alpha = 0.45f))
    )
}

@Composable
private fun linkText(link: LinkState): String = when (link) {
    is LinkState.Connected -> tr("מחובר", "Connected")
    is LinkState.Connecting -> tr("מתחבר…", "Connecting…")
    is LinkState.Backoff -> tr("מתחבר מחדש…", "Reconnecting…")
    is LinkState.Fatal -> tr(
        "החיבור נעצר — שלחו הגדרות מחדש מהטלפון.",
        "Stopped — send the settings again from the phone.",
    )
    LinkState.Idle -> tr("לא מחובר", "Not connected")
}

@Composable
private fun relativeFix(device: DeviceDto): String {
    val at = device.lastLocAt ?: return tr("אין מיקום עדיין", "No location yet")
    val delta = System.currentTimeMillis() - at

    return when {
        delta < 60_000 -> tr("עכשיו", "now")
        delta < 3_600_000 -> "${delta / 60_000} ${tr("דק'", "min")}"
        delta < 86_400_000 -> "${delta / 3_600_000} ${tr("שע'", "hr")}"
        else -> SimpleDateFormat("d/M HH:mm", Locale.getDefault()).format(Date(at))
    }
}
