package com.warden.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.ui.components.Card
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenSurface
import com.warden.ui.theme.WardenTeal
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.viewmodel.MapViewModel
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline

/**
 * Live position and recent trail, on OpenStreetMap tiles.
 *
 * osmdroid rather than Google Maps deliberately: no API key, no GCP project, and no
 * Play Services — which is what keeps this app's location path free of Google
 * entirely. The cost is no satellite imagery; for "where is my child" a street map is
 * the right default anyway.
 */
@Composable
fun MapScreen(
    deviceId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: MapViewModel = viewModel()
    val state by vm.state.collectAsState()

    LaunchedEffect(deviceId) { vm.bind(deviceId) }

    // osmdroid needs the Activity lifecycle forwarded or tiles never load and the map
    // silently renders blank.
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapView by remember { mutableStateOf<MapView?>(null) }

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

    // Redraw whenever either the live fix or the trail changes. osmdroid overlays are
    // imperative, so this is the bridge from Compose state to the map.
    LaunchedEffect(current, state.trail) {
        val map = mapView ?: return@LaunchedEffect

        map.overlays.clear()

        if (state.trail.size >= 2) {
            val line = Polyline(map).apply {
                setPoints(state.trail.map { GeoPoint(it.lat, it.lon) })
                outlinePaint.color = 0xFF00D4C3.toInt()
                outlinePaint.strokeWidth = 6f
            }
            map.overlays.add(line)
        }

        if (current != null) {
            val marker = Marker(map).apply {
                position = current
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = device.label
                snippet = device.lastLocAt?.let { "עודכן: ${stamp(it)}" } ?: ""
            }
            map.overlays.add(marker)

            if (state.follow) {
                map.controller.animateTo(current)
            }
        }

        map.invalidate()
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.screenPadding, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    device?.label ?: hebrew("מיקום", "Location"),
                    color = WardenTextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    device?.lastLocAt?.let { hebrew("עודכן ", "Updated ") + stamp(it) }
                        ?: hebrew("אין מיקום עדיין", "No location yet"),
                    color = WardenTextSecondary,
                    fontSize = 12.sp,
                )
            }
            Row {
                TextButton(onClick = { vm.setFollow(!state.follow) }) {
                    Text(
                        if (state.follow) hebrew("עקוב ✓", "Follow ✓") else hebrew("עקוב", "Follow"),
                        color = WardenTeal,
                        fontSize = 13.sp,
                    )
                }
                TextButton(onClick = onBack) {
                    Text(hebrew("חזרה", "Back"), color = WardenTextSecondary, fontSize = 13.sp)
                }
            }
        }

        if (device != null && !device.canAttemptListen) {
            Box(modifier = Modifier.padding(horizontal = Dimens.screenPadding)) {
                WarningBanner(
                    when {
                        !device.micReady -> hebrew(
                            "האזנה אינה זמינה — נדרשת הקשה על ההתראה בטלפון של הילד.",
                            "Listening unavailable — needs a tap on the notification on the child's phone.",
                        )

                        device.micInCall -> hebrew(
                            "הילד נמצא בשיחה — האזנה לשיחות כבויה.",
                            "The child is on a call — call listening is off.",
                        )

                        else -> hebrew(
                            "אפליקציה אחרת משתמשת במיקרופון.",
                            "Another app is using the microphone.",
                        )
                    }
                )
            }
            VSpace(8)
        }

        Box(modifier = Modifier.fillMaxSize().padding(top = 4.dp)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    MapView(context).apply {
                        setTileSource(TileSourceFactory.MAPNIK)
                        setMultiTouchControls(true)
                        // Below this the trail is unreadable; above it, a device with no
                        // fix would show an arbitrary patch of ocean.
                        controller.setZoom(16.0)
                        controller.setCenter(current ?: GeoPoint(DEFAULT_LAT, DEFAULT_LON))
                        mapView = this
                    }
                },
            )

            if (current == null && !state.loading) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(Dimens.screenPadding),
                ) {
                    Card {
                        Column {
                            Text(
                                hebrew(
                                    "המכשיר טרם דיווח מיקום. ייתכן שהרשאות המיקום טרם אושרו בטלפון שלו.",
                                    "This device hasn't reported a location yet. Its location permissions may not be granted.",
                                ),
                                color = WardenTextSecondary,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun stamp(epochMs: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        .format(java.util.Date(epochMs))

private const val DEFAULT_LAT = 32.0853
private const val DEFAULT_LON = 34.7818
