package com.avilevi.findmykids.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avilevi.findmykids.shared.ChildFix
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                AppRoot()
            }
        }
    }
}

@Composable
private fun AppRoot() {
    val context = LocalContext.current
    val store = remember { SecretStore(context) }
    val api = remember { FmkApi(store) }
    var session by remember { mutableStateOf(api.session()) }
    if (session.legacy.isNullOrEmpty()) {
        LoginScreen(api) { session = api.session() }
    } else {
        HomeScreen(
            email = session.email ?: "",
            onLogout = {
                store.clear()
                session = FmkApi.Session()
            },
        )
    }
}

@Composable
private fun LoginScreen(api: FmkApi, onLoggedIn: () -> Unit) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var sent by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Find My Kids", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Sign in with the account's email — the code arrives by email.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text("Email") },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                busy = true
                error = null
                scope.launch {
                    runCatching { api.sendCode(email.trim()) }
                        .onSuccess { sent = true }
                        .onFailure { error = friendly(it) }
                    busy = false
                }
            },
            enabled = !busy && email.isNotBlank() && !sent,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (sent) "Code sent" else "Send code")
        }
        if (sent) {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("Code from email") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { api.login(email.trim(), code.trim()) }
                            .onSuccess { onLoggedIn() }
                            .onFailure { error = friendly(it) }
                        busy = false
                    }
                },
                enabled = !busy && code.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Sign in")
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun HomeScreen(email: String, onLogout: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember { RefreshEngine(context) }
    var children by remember { mutableStateOf<List<ChildFix>>(emptyList()) }
    var status by remember { mutableStateOf("Not synced yet") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            runCatching { engine.refresh() }
                .onSuccess { snapshot ->
                    children = snapshot.children
                    status = "Sent to watch at " + hhmm(snapshot.ts)
                }
                .onFailure { error = friendly(it) }
            busy = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Find My Kids",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onLogout) { Text("Sign out") }
        }
        Text(email, style = MaterialTheme.typography.bodySmall)
        Text(status, style = MaterialTheme.typography.bodySmall)
        Button(
            onClick = { refresh() },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (busy) "Refreshing…" else "Refresh & send to watch")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(children, key = { it.id }) { child ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            child.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val bits = buildList {
                            child.battery?.let { add("battery $it%") }
                            add("±${child.accuracy} m")
                            if (child.seen.isNotEmpty()) {
                                add(child.seen.substringAfter(' ').substringBefore('+').take(8))
                            }
                        }
                        Text(bits.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun friendly(error: Throwable): String = when (error) {
    is UnauthorizedException -> "Session expired — sign in again"
    is ApiException -> "Server: ${error.message}"
    else -> error.message ?: error.toString()
}

private fun hhmm(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("HH:mm"))
