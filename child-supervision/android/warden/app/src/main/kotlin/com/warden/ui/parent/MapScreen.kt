package com.warden.ui.parent

import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView as GoogleMapView
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions
import com.warden.R
import com.warden.ui.components.Card
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.viewmodel.MapViewModel

/**
 * Live position and recent trail, on Google Maps with the Night style — the same
 * cartography as the reference app. The Night style JSON lives in res/raw/map_night.json; light mode loads an empty style, i.e. Google's own light cartography, matching the reference app's two modes.
 */
@Composable
fun MapScreen(
    deviceId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: MapViewModel = viewModel()
    val state by vm.state.collectAsState()
    val dark = isSystemInDarkTheme()

    LaunchedEffect(deviceId) { vm.bind(deviceId) }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapView by remember { mutableStateOf<GoogleMapView?>(null) }
    var googleMap by remember { mutableStateOf<GoogleMap?>(null) }
    var didCenter by remember { mutableStateOf(false) }

    // MapView carries its own lifecycle; skipping any of these leaves the map blank or
    // leaks its renderer.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView?.onStart()
                Lifecycle.Event.ON_RESUME -> mapView?.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView?.onPause()
                Lifecycle.Event.ON_STOP -> mapView?.onStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView?.onPause()
            mapView?.onStop()
            mapView?.onDestroy()
            mapView = null
            googleMap = null
        }
    }

    val device = state.device
    val current = device?.takeIf { it.hasFix }?.let { LatLng(it.lastLat!!, it.lastLon!!) }
    // Read outside the effect: the palette is composition state, the trail colour is not.
    val trailColor = WardenAccent.toArgb()

    LaunchedEffect(current, state.trail, googleMap, state.follow) {
        val map = googleMap ?: return@LaunchedEffect
        map.clear()

        if (state.trail.size >= 2) {
            map.addPolyline(
                PolylineOptions()
                    .addAll(state.trail.map { LatLng(it.lat, it.lon) })
                    .color(trailColor)
                    .width(10f),
            )
        }

        val d = device
        if (current != null && d != null) {
            map.addMarker(
                MarkerOptions()
                    .position(current)
                    .icon(
                        BitmapDescriptorFactory.fromBitmap(
                            childPinBitmap(context, d.deviceId, d.label, false),
                        ),
                    )
                    .anchor(0.5f, 1f)
                    .title(d.label),
            )
            if (state.follow || !didCenter) {
                map.animateCamera(
                    if (!didCenter) CameraUpdateFactory.newLatLngZoom(current, 16f)
                    else CameraUpdateFactory.newLatLng(current),
                )
                didCenter = true
            }
        }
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
                        color = WardenAccent,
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
                factory = { ctx ->
                    GoogleMapView(ctx).apply {
                        onCreate(null)
                        mapView = this
                        getMapAsync { map ->
                            map.setMapStyle(
                        MapStyleOptions.loadRawResourceStyle(
                            ctx, if (dark) R.raw.map_night else R.raw.map_light,
                        ),
                    )
                            map.uiSettings.isZoomControlsEnabled = false
                            map.uiSettings.isCompassEnabled = false
                            map.uiSettings.isMapToolbarEnabled = false
                            map.moveCamera(
                                CameraUpdateFactory.newLatLngZoom(
                                    current ?: LatLng(DEFAULT_LAT, DEFAULT_LON),
                                    16f,
                                ),
                            )
                            googleMap = map
                        }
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
