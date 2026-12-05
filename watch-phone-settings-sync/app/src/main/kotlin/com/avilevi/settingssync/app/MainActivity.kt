package com.avilevi.settingssync.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PhoneSync.get(this)
        setContent { SettingsSyncTheme { PhoneScreen() } }
    }

    override fun onResume() {
        super.onResume()
        // The system state may have changed while this screen was in the background,
        // and the watch may have pushed something while the process was cold.
        PhoneSync.get(this).refreshFromSystem()
        PhoneSync.pull(this)
    }
}

@Composable
private fun SettingsSyncTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
        content = content,
    )
}

@Composable
private fun PhoneScreen() {
    val context = LocalContext.current
    val controller = remember { PhoneSync.get(context) }
    val state by controller.ui.collectAsState()

    val grantLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        controller.refreshFromSystem()
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().padding(top = 40.dp, bottom = 24.dp)) {
            Text(
                "Settings Sync",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(6.dp))
            ConnectionRow(
                connected = state.peerConnected,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(20.dp))

            ToggleRow(
                title = "Do Not Disturb",
                checked = state.dnd,
                onCheckedChange = { wanted ->
                    if (state.canWriteDnd) {
                        controller.userSetDnd(wanted)
                        PhoneSync.refreshSoon(context)
                    } else {
                        grantLauncher.launch(dndAccessIntent(context))
                    }
                },
            )
            if (!state.canWriteDnd) {
                TextButton(
                    onClick = { grantLauncher.launch(dndAccessIntent(context)) },
                    modifier = Modifier.padding(horizontal = 12.dp),
                ) {
                    Text("Grant Do Not Disturb access")
                }
            }

            ToggleRow(
                title = "Sleep",
                subtitle = if (state.sleepWritable) {
                    "Bedtime Mode on the watch"
                } else {
                    "Controlled on the watch"
                },
                checked = state.sleep,
                enabled = state.sleepWritable,
                onCheckedChange = {
                    controller.userSetSleep(it)
                    PhoneSync.refreshSoon(context)
                },
            )

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ConnectionRow(connected: Boolean, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(
                    if (connected) Color(0xFF2E9E5B) else MaterialTheme.colorScheme.outline,
                ),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            if (connected) "Watch connected" else "Watch not connected",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
