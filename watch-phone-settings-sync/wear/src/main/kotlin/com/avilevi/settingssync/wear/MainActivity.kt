package com.avilevi.settingssync.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { WearSettingsTheme { WearScreen() } }
    }

    override fun onResume() {
        super.onResume()
        WearSync.get(this).refreshFromSystem()
        WearSync.pull(this)
        WearSync.publishCaps(this)
    }
}

@Composable
private fun WearScreen() {
    val context = LocalContext.current
    val controller = remember { WearSync.get(context) }
    val state by controller.ui.collectAsState()

    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = rememberScalingLazyListState(),
            contentPadding = PaddingValues(top = 26.dp, bottom = 10.dp, start = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                Text(
                    "Settings Sync",
                    color = WearTextPrimary,
                    style = MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                )
            }
            item {
                Text(
                    if (state.peerConnected) "Phone connected" else "Phone not connected",
                    color = if (state.peerConnected) WearOnline else WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }
            item {
                ModeButton(
                    label = "Do Not Disturb",
                    on = state.dnd,
                    enabled = state.canWriteDnd,
                ) {
                    controller.userSetDnd(!state.dnd)
                    WearSync.refreshSoon(context)
                }
            }
            item {
                // Read-only on Wear OS 6: WRITE_FOCUS_MODES is signature-only, so the
                // watch can show Bedtime Mode but neither our app nor the phone can
                // switch it. The button stays visible so the state is readable.
                ModeButton(
                    label = "Sleep",
                    on = state.sleep,
                    enabled = state.canWriteSleep,
                ) {
                    controller.userSetSleep(!state.sleep)
                    WearSync.refreshSoon(context)
                }
            }
        }
    }
}

@Composable
private fun ModeButton(
    label: String,
    on: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        colors = ButtonDefaults.buttonColors(
            backgroundColor = if (on) WearOn else WearSurfaceOff,
            contentColor = if (on) WearBg else WearTextPrimary,
            disabledBackgroundColor = WearSurface,
            disabledContentColor = WearTextSecondary,
        ),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.title2)
            Text(
                if (on) "On" else "Off",
                style = MaterialTheme.typography.caption2,
            )
        }
    }
}
