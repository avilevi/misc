package com.warden.wear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.warden.wear.viewmodel.WatchMapViewModel
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline

/**
 * The child's live position, on OpenStreetMap tiles.
 *
 * A display, not an atlas: the camera follows the newest fix and the only interaction is
 * pan/pinch and the two chips. osmdroid rather than Google Maps keeps the location path
 * free of any API key, exactly as on the phone.
 */
@Composable
fun MapScreen(deviceId: String, onBack: () -> Unit) {
    val vm: WatchMapViewModel = viewModel()
    val state by vm.state.collectAsState()

    LaunchedEffect(deviceId) { vm.bind(deviceId) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var mapView by remember { mutableStateOf<MapView?>(null) }

    // osmdroid needs the Activity lifecycle forwarded or tiles never load and the map
    // renders blank with no error.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView?.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView?.onDetach()
            mapView = null
        }
    }

    val device = state.device
    val current = device?.takeIf { it.hasFix }?.let { GeoPoint(it.lastLat!!, it.lastLon!!) }

    // Overlays are imperative; this is the bridge from Compose state to the map.
    LaunchedEffect(current, state.trail) {
        val map = mapView ?: return@LaunchedEffect
        map.overlays.clear()

        if (state.trail.size >= 2) {
            val line = Polyline(map).apply {
                setPoints(state.trail.map { GeoPoint(it.lat, it.lon) })
                outlinePaint.color = 0xFF00D4C3.toInt()
                outlinePaint.strokeWidth = 5f
            }
            map.overlays.add(line)
        }

        if (current != null) {
            val marker = Marker(map).apply {
                position = current
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                title = device?.label ?: "Warden"
            }
            map.overlays.add(marker)
            map.controller.animateTo(current)
        }

        map.invalidate()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                MapView(context).apply {
                    setTileSource(TileSourceFactory.MAPNIK)
                    setMultiTouchControls(true)
                    controller.setZoom(16.0)
                    controller.setCenter(current ?: GeoPoint(DEFAULT_LAT, DEFAULT_LON))
                    mapView = this
                }
            },
        )

        // The name and freshness. A watch map with no label is a picture of a pin.
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 8.dp)
                .background(WearBg.copy(alpha = 0.78f), RoundedCornerShape(50))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                device?.label ?: tr("מיקום", "Location"),
                color = WearTextPrimary,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
            Text(
                device?.lastLocAt?.let { tr("עודכן ", "Updated ") + timeOf(it) }
                    ?: tr("אין מיקום עדיין", "No location yet"),
                color = WearTextSecondary,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
        }

        if (current == null && !state.loading) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .background(WearBg.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
                    .padding(10.dp),
            ) {
                Text(
                    tr(
                        "המכשיר טרם דיווח מיקום. ייתכן שהרשאות המיקום טרם אושרו.",
                        "This device hasn't reported a location yet. Its location permission may not be granted.",
                    ),
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Text(
            "© OpenStreetMap",
            color = WearTextSecondary.copy(alpha = 0.75f),
            fontSize = 7.sp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 18.dp, bottom = 52.dp),
        )

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompactChip(
                onClick = onBack,
                label = { Text(tr("חזרה", "Back")) },
            )
            CompactChip(
                onClick = {
                    current?.let { mapView?.controller?.animateTo(it) }
                        ?: mapView?.controller?.setCenter(GeoPoint(DEFAULT_LAT, DEFAULT_LON))
                },
                label = { Text(tr("מרכז", "Center")) },
            )
        }
    }
}

private fun timeOf(epochMs: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        .format(java.util.Date(epochMs))

private const val DEFAULT_LAT = 32.0853
private const val DEFAULT_LON = 34.7818
