package com.warden.ui.parent

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.ParentSession
import com.warden.api.LinkState
import com.warden.models.DeviceDto
import com.warden.ui.components.EmptyState
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.StatusDot
import com.warden.ui.components.UpdatePrompt
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenBg
import com.warden.ui.theme.WardenDanger
import com.warden.ui.theme.WardenSurface
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.ui.theme.WardenWarning
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView as GoogleMapView
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.MarkerOptions
import com.warden.R
import com.warden.viewmodel.DeviceListState
import com.warden.viewmodel.DeviceListViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The parent's home: every child on one map, their avatar pins live, and a sheet that
 * stays out of the way until it is wanted.
 *
 * The list-only version of this screen answered "is the service connected?" but not the
 * only question a parent actually opens the app with — where is everyone right now. The
 * connection state still exists, above the map, because "no data" and "no connection"
 * must not look the same.
 */
@Composable
fun DeviceListScreen(
    onOpenDevice: (String) -> Unit,
    onAddDevice: () -> Unit,
    onSignOut: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: DeviceListViewModel = viewModel()
    val state by vm.state.collectAsState()

    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // A parent's socket is expected to be dead after any real absence — no
                // foreground service on a parent's phone, deliberately — so coming back
                // has to actively rebuild it rather than assume it survived.
                ParentSession.onResume(ctx)
                vm.refresh()
                vm.watchChildren()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) { vm.watchChildren() }

    val children = state.devices.filter { it.isChild }

    if (children.isEmpty()) {
        EmptyHome(
            state = state,
            onAddDevice = onAddDevice,
            onSignOut = onSignOut,
            onOpenSettings = onOpenSettings,
            modifier = modifier,
        )
        UpdatePrompt()
        return
    }

    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(modifier.fillMaxSize()) {
        // The sheet has to reach the window edge, over the gesture bar; its content
        // stays clear of the bar instead.
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val sheetHeight by animateDpAsState(
            targetValue = if (expanded) maxHeight * 0.62f else 236.dp + navBottom,
            label = "childrenSheet",
        )

        ParentMap(
            devices = children,
            selectedId = selectedId,
            onSelect = { selectedId = it },
            modifier = Modifier.fillMaxSize(),
        )

        HeaderOverlay(
            state = state,
            selected = children.firstOrNull { it.deviceId == selectedId },
            onOpenSettings = onOpenSettings,
            onSignOut = onSignOut,
        )

        ChildrenSheet(
            children = children,
            selectedId = selectedId,
            expanded = expanded,
            height = sheetHeight,
            onToggle = { expanded = !expanded },
            onSelect = { selectedId = it },
            onOpenDevice = onOpenDevice,
            onAddDevice = onAddDevice,
            onSignOut = onSignOut,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
    UpdatePrompt()
}

// ── Map ──────────────────────────────────────────────────────────────────────

/**
 * All children on one Google map with the Night style. Pin colours and letters come
 * from [ChildPinStyle]; the camera fits everyone once, then follows whichever child is
 * selected without fighting the parent's own zoom.
 */
@Composable
private fun ParentMap(
    devices: List<DeviceDto>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapView by remember { mutableStateOf<GoogleMapView?>(null) }
    var googleMap by remember { mutableStateOf<GoogleMap?>(null) }
    var didFit by remember { mutableStateOf(false) }
    var lastCentredId by remember { mutableStateOf<String?>(null) }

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

    val fixes = devices.filter { it.hasFix }
    val selected = fixes.firstOrNull { it.deviceId == selectedId }

    // Keyed on the fixes' timestamps as well as the selection: a new fix for the
    // selected child re-centres, the same way the child's own map screen follows.
    LaunchedEffect(fixes.map { it.deviceId to it.lastLocAt }, selectedId, googleMap) {
        val map = googleMap ?: return@LaunchedEffect
        map.clear()

        for (device in fixes) {
            val lat = device.lastLat ?: continue
            val lon = device.lastLon ?: continue
            map.addMarker(
                MarkerOptions()
                    .position(LatLng(lat, lon))
                    .icon(
                        BitmapDescriptorFactory.fromBitmap(
                            childPinBitmap(context, device.deviceId, device.label, device.deviceId == selectedId),
                        ),
                    )
                    .anchor(0.5f, 1f)
                    .title(device.label),
            )?.tag = device.deviceId
        }

        if (selected != null) {
            val lat = selected.lastLat
            val lon = selected.lastLon
            if (lat != null && lon != null) {
                val target = LatLng(lat, lon)
                if (lastCentredId != selected.deviceId) {
                    // Street level on an explicit selection; afterwards the parent's
                    // own zoom wins.
                    map.animateCamera(CameraUpdateFactory.newLatLngZoom(target, 16f))
                    lastCentredId = selected.deviceId
                } else {
                    map.animateCamera(CameraUpdateFactory.newLatLng(target))
                }
            }
        } else if (!didFit && fixes.isNotEmpty()) {
            val points = fixes.mapNotNull { device ->
                val lat = device.lastLat ?: return@mapNotNull null
                val lon = device.lastLon ?: return@mapNotNull null
                LatLng(lat, lon)
            }
            when {
                // One fix is a zero-size bounds; street level is what a single child
                // means. (osmdroid answered that with its source's max zoom, which is
                // how the empty-tile grid appeared; this map has no such trap, but the
                // intent is the same.)
                points.size == 1 -> {
                    map.animateCamera(CameraUpdateFactory.newLatLngZoom(points.first(), 16f))
                }
                points.size > 1 -> {
                    val builder = LatLngBounds.Builder()
                    points.forEach(builder::include)
                    val bounds = builder.build()
                    val span = maxOf(
                        bounds.northeast.latitude - bounds.southwest.latitude,
                        bounds.northeast.longitude - bounds.southwest.longitude,
                    )
                    if (span < 0.001) {
                        // Two children in the same building are the same trap.
                        map.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(
                                LatLng(
                                    (bounds.northeast.latitude + bounds.southwest.latitude) / 2,
                                    (bounds.northeast.longitude + bounds.southwest.longitude) / 2,
                                ),
                                16f,
                            ),
                        )
                    } else {
                        map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 160))
                    }
                }
            }
            didFit = points.isNotEmpty()
        }
    }

    AndroidView(
        modifier = modifier,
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
                        CameraUpdateFactory.newLatLngZoom(LatLng(DEFAULT_LAT, DEFAULT_LON), 15f),
                    )
                    map.setOnMarkerClickListener { marker ->
                        (marker.tag as? String)?.let(onSelect)
                        true
                    }
                    googleMap = map
                }
            }
        },
    )
}

// ── Header over the map ──────────────────────────────────────────────────────

@Composable
private fun HeaderOverlay(
    state: DeviceListState,
    selected: DeviceDto?,
    onOpenSettings: () -> Unit,
    onSignOut: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(WardenBg.copy(alpha = 0.94f), WardenBg.copy(alpha = 0f)),
                ),
            )
            .padding(horizontal = Dimens.screenPadding),
    ) {
        VSpace(24)
        AccountHeader(state, onOpenSettings, onSignOut)
        if (selected != null) {
            VSpace(8)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                FocusPill(selected)
            }
        }
        VSpace(8)
    }
}

@Composable
private fun AccountHeader(
    state: DeviceListState,
    onOpenSettings: () -> Unit,
    onSignOut: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(
                hebrew("המשפחה", "Family"),
                color = WardenTextPrimary,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
            )
            VSpace(2)
            Text(
                state.accountEmail ?: "",
                color = WardenTextSecondary,
                fontSize = 12.sp,
            )
        }
        TextButton(onClick = onOpenSettings) {
            Text(hebrew("הגדרות", "Settings"), color = WardenAccent, fontSize = 14.sp)
        }
    }

    VSpace(8)
    LinkIndicator(state.link)

    // A terminal failure needs to look terminal. Showing it as just another status
    // line is how "reconnecting" ends up meaning "will never reconnect".
    val fatal = state.link
    if (fatal is LinkState.Fatal) {
        VSpace(12)
        WarningBanner(text = fatal.reason, color = WardenDanger)
        if (fatal.needsSignIn) {
            VSpace(8)
            PrimaryButton(
                text = hebrew("התחברות מחדש", "Sign in again"),
                onClick = onSignOut,
            )
        }
    }
}

@Composable
private fun FocusPill(device: DeviceDto) {
    Surface(
        color = WardenBg.copy(alpha = 0.92f),
        shape = RoundedCornerShape(50),
        shadowElevation = 6.dp,
    ) {
        Text(
            "${device.label} · ${locationLine(device)}",
            color = WardenTextPrimary,
            fontSize = 13.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

// ── Children sheet ───────────────────────────────────────────────────────────

@Composable
private fun ChildrenSheet(
    children: List<DeviceDto>,
    selectedId: String?,
    expanded: Boolean,
    height: Dp,
    onToggle: () -> Unit,
    onSelect: (String) -> Unit,
    onOpenDevice: (String) -> Unit,
    onAddDevice: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().height(height),
        color = WardenSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        shadowElevation = 18.dp,
    ) {
        Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 12.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .background(WardenTextSecondary.copy(alpha = 0.4f), CircleShape),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    hebrew("הילדים", "Children"),
                    color = WardenTextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onToggle) {
                    Text(
                        if (expanded) hebrew("מזער", "Collapse")
                        else hebrew("הצג הכול", "Show all"),
                        color = WardenAccent,
                        fontSize = 12.sp,
                    )
                }
            }

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                children.forEach { device ->
                    ChildRow(
                        device = device,
                        selected = device.deviceId == selectedId,
                        onClick = { onSelect(device.deviceId) },
                        onDetails = { onOpenDevice(device.deviceId) },
                    )
                }
                if (expanded) {
                    VSpace(8)
                    PrimaryButton(
                        text = hebrew("הוספת מכשיר", "Add a device"),
                        onClick = onAddDevice,
                    )
                    VSpace(4)
                    TextButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            hebrew("התנתקות", "Sign out"),
                            color = WardenTextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
                VSpace(12)
            }
        }
    }
}

@Composable
private fun ChildRow(
    device: DeviceDto,
    selected: Boolean,
    onClick: () -> Unit,
    onDetails: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) WardenAccent.copy(alpha = 0.10f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChildAvatar(deviceId = device.deviceId, label = device.label, size = 44.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(online = device.online)
                Text(
                    "  ${device.label}",
                    color = WardenTextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                device.batteryPct?.let { pct ->
                    Text(
                        "   $pct%" + if (device.isCharging == true) " ⚡" else "",
                        color = WardenTextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }
            Text(
                locationLine(device),
                color = WardenTextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
            )
        }
        TextButton(onClick = onDetails) {
            Text(hebrew("פרטים", "Details"), color = WardenAccent, fontSize = 12.sp)
        }
    }
}

// ── Empty state ──────────────────────────────────────────────────────────────

@Composable
private fun EmptyHome(
    state: DeviceListState,
    onAddDevice: () -> Unit,
    onSignOut: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().padding(Dimens.screenPadding)) {
        VSpace(28)
        AccountHeader(state, onOpenSettings, onSignOut)
        VSpace(16)

        EmptyState(
            hebrew(
                "אין עדיין מכשירים. הוסיפו את הטלפון של הילד כדי להתחיל.",
                "No devices yet. Add your child's phone to get started.",
            )
        )
        PrimaryButton(
            text = hebrew("הוספת מכשיר", "Add a device"),
            onClick = onAddDevice,
        )
        VSpace(8)
        TextButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
            Text(
                hebrew("התנתקות", "Sign out"),
                color = WardenTextSecondary,
                fontSize = 13.sp,
            )
        }
    }
}

// ── Shared bits ──────────────────────────────────────────────────────────────

/**
 * The connection state, shown because "no data" and "no connection" look identical on
 * this screen and they need very different responses from the parent.
 */
@Composable
private fun LinkIndicator(link: LinkState) {
    val (text, ok) = when (link) {
        is LinkState.Connected -> hebrew("מחובר", "Connected") to true
        is LinkState.Connecting -> hebrew("מתחבר…", "Connecting…") to false
        is LinkState.Backoff -> hebrew("מתחבר מחדש…", "Reconnecting…") to false
        // The reason is shown in the banner below; this is just the status chip.
        is LinkState.Fatal -> hebrew("החיבור נעצר", "Stopped") to false
        LinkState.Idle -> hebrew("לא מחובר", "Not connected") to false
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(online = ok)
        Text(
            "  $text",
            color = if (ok) WardenTextSecondary else WardenWarning,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun locationLine(device: DeviceDto): String {
    val lastLocAt = device.lastLocAt
    return when {
        device.hasFix && lastLocAt != null ->
            hebrew("עודכן ", "Updated ") + relativeTime(lastLocAt)
        else -> hebrew("אין מיקום עדיין", "No location yet")
    }
}

private fun relativeTime(epochMs: Long): String {
    val delta = System.currentTimeMillis() - epochMs
    return when {
        delta < 60_000 -> "עכשיו"
        delta < 3_600_000 -> "${delta / 60_000} דק'"
        delta < 86_400_000 -> "${delta / 3_600_000} שע'"
        else -> SimpleDateFormat("d/M HH:mm", Locale.getDefault()).format(Date(epochMs))
    }
}

private const val DEFAULT_LAT = 32.0853
private const val DEFAULT_LON = 34.7818
