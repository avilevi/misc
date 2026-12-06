package com.warden.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.warden.models.DeviceDto
import com.warden.wear.session.WatchSession


/**
 * One child, and the only two things this watch does: their location and listening.
 */
@Composable
fun ChildScreen(
    deviceId: String,
    onOpenMap: () -> Unit,
    onOpenListen: () -> Unit,
    onBack: () -> Unit,
) {
    val devices by WatchSession.devices.collectAsState()
    val device = devices.firstOrNull { it.deviceId == deviceId }
    val hint = blockedHint(device)

    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 26.dp, bottom = 10.dp, start = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                Text(
                    device?.label ?: tr("מכשיר", "Device"),
                    color = WearTextPrimary,
                    style = MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                )
            }

            item {
                Text(
                    when {
                        device == null -> tr("המכשיר לא נמצא", "Device not found")
                        device.online -> tr("מחובר", "Online")
                        else -> tr("לא מחובר", "Offline")
                    },
                    color = if (device?.online == true) WearOnline else WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                )
            }

            if (device != null) {
                item {
                    Button(
                        onClick = onOpenMap,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    ) {
                        Text(tr("הצג במפה", "Show on map"))
                    }
                }

                item {
                    Button(
                        onClick = onOpenListen,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    ) {
                        Text(tr("האזן", "Listen in"))
                    }
                }

                if (hint != null) {
                    item {
                        Text(
                            hint,
                            color = WearWarning,
                            style = MaterialTheme.typography.caption1,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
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

/**
 * Why listening would be refused, shown before the tap rather than after it.
 *
 * The same three states the phone distinguishes. An older child reports no `mic_state`,
 * which reads as free — the server remains the authority on whether the request works.
 */
@Composable
private fun blockedHint(device: DeviceDto?): String? = when {
    device == null -> null
    !device.micReady -> tr(
        "האזנה אינה זמינה — נדרשת פתיחת Warden בטלפון של הילד.",
        "Listening unavailable — open Warden on the child's phone.",
    )
    device.micInCall && !device.callCapture -> tr(
        "הילד בשיחה — האזנה לשיחות כבויה.",
        "The child is on a call — call listening is off.",
    )
    device.micInUse && !device.callCapture -> tr(
        "אפליקציה אחרת משתמשת במיקרופון.",
        "Another app is using the microphone.",
    )
    else -> null
}
