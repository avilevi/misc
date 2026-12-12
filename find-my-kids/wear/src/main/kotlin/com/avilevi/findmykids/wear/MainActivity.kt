package com.avilevi.findmykids.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.avilevi.findmykids.shared.ChildFix
import com.avilevi.findmykids.shared.Paths
import com.avilevi.findmykids.shared.Snapshot
import com.avilevi.findmykids.shared.SnapshotCodec
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchRepository.loadExisting(this)
        setContent {
            MaterialTheme {
                WatchRoot()
            }
        }
    }
}

@Composable
private fun WatchRoot() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by WatchRepository.snapshot.collectAsState()
    var openChildId by remember { mutableStateOf<String?>(null) }

    fun requestRefresh() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                Wearable.getDataClient(context.applicationContext).putDataItem(
                    PutDataRequest.create(Paths.REFRESH)
                        .setData(SnapshotCodec.encodeRefreshRequest(System.currentTimeMillis())),
                ).awaitTask()
            }
        }
    }

    // Resolve the open child from the latest snapshot, not the one that was tapped: a
    // refresh that moves the fix must move the map with it.
    val child = openChildId?.let { id -> snapshot?.children?.firstOrNull { it.id == id } }
    if (child == null) {
        ChildrenScreen(snapshot, onRefresh = ::requestRefresh, onOpen = { openChildId = it.id })
    } else {
        MapScreen(child, onBack = { openChildId = null }, onRefresh = ::requestRefresh)
    }
}

@Composable
private fun ChildrenScreen(
    snapshot: Snapshot?,
    onRefresh: () -> Unit,
    onOpen: (ChildFix) -> Unit,
) {
    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = rememberScalingLazyListState(),
            contentPadding = PaddingValues(top = 28.dp, bottom = 10.dp, start = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                Text(
                    "Find My Kids",
                    style = MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                )
            }
            val kids = snapshot?.children.orEmpty()
            if (kids.isEmpty()) {
                item {
                    Text(
                        "Waiting for the phone…",
                        style = MaterialTheme.typography.body2,
                        textAlign = TextAlign.Center,
                    )
                }
                item {
                    Text(
                        "Open Find My Kids on the phone and refresh",
                        style = MaterialTheme.typography.caption1,
                        color = Color.Gray,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                items(kids.size) { index ->
                    val child = kids[index]
                    Chip(
                        label = { Text(child.name) },
                        secondaryLabel = { Text(subtitle(child)) },
                        onClick = { onOpen(child) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                CompactChip(
                    label = { Text("Refresh") },
                    onClick = onRefresh,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            snapshot?.let {
                item {
                    Text(
                        "Updated " + hhmm(it.ts),
                        style = MaterialTheme.typography.caption1,
                        color = Color.Gray,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

private fun subtitle(child: ChildFix): String {
    val bits = buildList {
        child.battery?.let { add("$it%") }
        add("±${child.accuracy} m")
        if (child.seen.isNotEmpty()) {
            add(child.seen.substringAfter(' ').substringBefore('+').take(5))
        }
    }
    return bits.joinToString(" · ")
}

private fun hhmm(epochMillis: Long): String =
    java.time.Instant.ofEpochMilli(epochMillis)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.cancel() }
}
