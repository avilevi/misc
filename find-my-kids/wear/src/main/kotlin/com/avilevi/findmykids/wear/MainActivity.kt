package com.avilevi.findmykids.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import coil.compose.AsyncImage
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan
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
    var openChild by remember { mutableStateOf<ChildFix?>(null) }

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

    val child = openChild
    if (child == null) {
        ChildrenScreen(snapshot, onRefresh = ::requestRefresh, onOpen = { openChild = it })
    } else {
        MapScreen(child, onBack = { openChild = null }, onRefresh = ::requestRefresh)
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

@Composable
private fun MapScreen(child: ChildFix, onBack: () -> Unit, onRefresh: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactChip(label = { Text("Back") }, onClick = onBack)
            CompactChip(label = { Text("Refresh") }, onClick = onRefresh)
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            MapTiles(child.lat, child.lon)
        }
        Text(
            child.name + (child.battery?.let { " · $it%" } ?: "") + " · ±${child.accuracy} m",
            style = MaterialTheme.typography.caption1,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "seen " + child.seen.substringAfter(' ').substringBefore('+').take(5) + " · © OpenStreetMap",
            style = MaterialTheme.typography.caption1,
            color = Color.Gray,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * A 3×3 grid of OSM raster tiles, centred on the child with a dot on the fix. The tile
 * under the point is offset by the point's sub-tile position, so the dot lands dead
 * centre rather than at a tile corner.
 */
@Composable
private fun MapTiles(lat: Double, lon: Double, zoom: Int = 16) {
    val n = 1 shl zoom
    val latRad = Math.toRadians(lat)
    val xt = (lon + 180.0) / 360.0 * n
    val yt = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
    val x0 = floor(xt).toInt()
    val y0 = floor(yt).toInt()
    val fx = (xt - x0).toFloat()
    val fy = (yt - y0).toFloat()
    val tileSize = 96.dp

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().background(Color(0xFF10141A))) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val tilePx = with(density) { tileSize.toPx() }
        for (dx in -1..1) {
            for (dy in -1..1) {
                val tx = ((x0 + dx) % n + n) % n
                val ty = y0 + dy
                if (ty !in 0 until n) continue
                val left = widthPx / 2f - fx * tilePx + dx * tilePx
                val top = heightPx / 2f - fy * tilePx + dy * tilePx
                AsyncImage(
                    model = "https://tile.openstreetmap.org/$zoom/$tx/$ty.png",
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier
                        .offset(
                            x = with(density) { left.toDp() },
                            y = with(density) { top.toDp() },
                        )
                        .size(tileSize),
                )
            }
        }
        Box(
            Modifier.align(Alignment.Center)
                .size(10.dp)
                .background(Color(0xFFFF3B30), CircleShape),
        )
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
