package com.avilevi.findmykids.wear

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.avilevi.findmykids.shared.ChildFix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * One child's last fix on a Google Maps image — the same rendering as Warden's watch.
 *
 * There is no Maps SDK for Wear OS, so the watch asks the Static Maps REST API for a
 * 640 px image around the fix, styled with Warden's night palette when the watch is in
 * dark mode and with Google's own light cartography otherwise, and draws the avatar pin
 * itself on top. A display, not an atlas: the image is centred on the fix, and the
 * interactions are the two chips and zoom (the crown, or the +/− pill at the edge).
 */
@Composable
fun MapScreen(child: ChildFix, onBack: () -> Unit, onRefresh: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val dark = isSystemInDarkTheme()
    var refreshKey by remember(child.id) { mutableStateOf(0) }
    var zoom by remember(child.id) { mutableStateOf(DEFAULT_ZOOM) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(child.id) { runCatching { focusRequester.requestFocus() } }

    val bg = if (dark) Color(0xFF000000) else Color(0xFFF2F2F7)
    val surface = if (dark) Color(0xFF1A1A1A) else Color(0xFFFFFFFF)
    val textPrimary = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
    val textSecondary = Color(0xFF8E8E93)

    val address = rememberAddress(child.lat, child.lon)

    // Kept outside the effect so a moving fix does not blank the map while the next
    // image is loading.
    var result by remember(child.id) { mutableStateOf(StaticMapResult(loading = true)) }
    LaunchedEffect(child.id, child.lat, child.lon, zoom, dark, refreshKey) {
        result = result.copy(loading = true)
        // A spinning crown emits a stream of events; let it settle so one request
        // fetches the image it lands on, not every step on the way.
        delay(ZOOM_DEBOUNCE_MS)
        result = withContext(Dispatchers.IO) {
            fetchStaticMap(context, child.lat, child.lon, zoom, dark)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .onFocusChanged { Log.d("FmkMap", "focus=${it.isFocused}") }
            .onRotaryScrollEvent { event ->
                Log.d("FmkMap", "rotary ${event.verticalScrollPixels} at zoom $zoom")
                zoom = rotaryZoom(zoom, event.verticalScrollPixels)
                true
            }
            .focusRequester(focusRequester)
            .focusable(),
    ) {
        result.bitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // The pin sits where the map is centred. White ring and drop shadow so it reads
        // on both the dark streets and the green parks.
        if (result.bitmap != null) {
            MapPin(
                child = child,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // The name, where it is, and how fresh. A watch map with no label is a picture
        // of a pin.
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 8.dp)
                .background(bg.copy(alpha = 0.78f), RoundedCornerShape(50))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                child.name,
                color = textPrimary,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
            address?.let {
                Text(
                    it,
                    color = textSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
            Text(
                statusLine(child),
                color = textSecondary,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
        }

        result.error?.let { message ->
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 20.dp)
                    .background(surface.copy(alpha = 0.94f), RoundedCornerShape(14.dp))
                    .padding(12.dp),
            ) {
                Text(
                    message,
                    color = textSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // Zoom, at the widest part of the round screen. The crown does the same.
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 4.dp)
                .shadow(6.dp, RoundedCornerShape(50))
                .background(surface.copy(alpha = 0.92f), RoundedCornerShape(50)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ZoomButton("+", enabled = zoom < MAX_ZOOM, color = textPrimary) {
                zoom = (zoom + 1).coerceAtMost(MAX_ZOOM)
            }
            ZoomButton("−", enabled = zoom > MIN_ZOOM, color = textPrimary) {
                zoom = (zoom - 1).coerceAtLeast(MIN_ZOOM)
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompactChip(
                onClick = onBack,
                label = { Text("Back") },
            )
            CompactChip(
                onClick = {
                    refreshKey++
                    onRefresh()
                },
                label = { Text("Refresh") },
            )
        }
    }
}

/** One half of the zoom pill. Dimmed at the zoom limit rather than vanishing. */
@Composable
private fun ZoomButton(symbol: String, enabled: Boolean, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            symbol,
            color = if (enabled) color else color.copy(alpha = 0.35f),
            fontSize = 20.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** The avatar pin: the child's initial on their fixed colour, ringed like the phone's. */
@Composable
private fun MapPin(child: ChildFix, modifier: Modifier = Modifier) {
    val color = AvatarColors[Math.floorMod(child.id.hashCode(), AvatarColors.size)]
    val initial = child.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(
        modifier = modifier
            .size(46.dp)
            .shadow(8.dp, RoundedCornerShape(15.dp))
            .background(Color(color), RoundedCornerShape(15.dp))
            .border(2.dp, Color.White, RoundedCornerShape(15.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            initial,
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** "seen 21:13 · 69% · ±12 m" — everything the list showed, one line. */
private fun statusLine(child: ChildFix): String = buildList {
    if (child.seen.isNotEmpty()) {
        add("seen " + child.seen.substringAfter(' ').substringBefore('+').take(5))
    }
    child.battery?.let { add("$it%") }
    add("±${child.accuracy} m")
}.joinToString(" · ")

private data class StaticMapResult(
    val bitmap: Bitmap? = null,
    val error: String? = null,
    val loading: Boolean = false,
)

private fun fetchStaticMap(
    context: Context,
    lat: Double,
    lon: Double,
    zoom: Int,
    dark: Boolean,
): StaticMapResult {
    val key = BuildConfig.MAPS_API_KEY
    if (key.isBlank()) {
        return StaticMapResult(
            error = "This build has no maps key. Add MAPS_API_KEY to local.properties and rebuild.",
        )
    }

    val conn = (URL(staticMapUrl(lat, lon, zoom, key, dark)).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 10_000
        setRequestProperty("User-Agent", "find-my-kids-watch/${BuildConfig.VERSION_NAME}")
        // What an Android-app key restriction checks on a REST call. Harmless while the
        // key is unrestricted, required the day it is restricted.
        signingSha1(context)?.let { sha1 ->
            setRequestProperty("X-Android-Package", context.packageName)
            setRequestProperty("X-Android-Cert", sha1)
        }
    }

    return try {
        when (val code = conn.responseCode) {
            HttpURLConnection.HTTP_OK -> {
                val bytes = conn.inputStream.use { it.readBytes() }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp == null) {
                    StaticMapResult(error = "The map image could not be decoded.")
                } else {
                    StaticMapResult(bitmap = bmp)
                }
            }
            else -> {
                val body = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                StaticMapResult(error = mapError(code, body))
            }
        }
    } catch (_: Exception) {
        StaticMapResult(error = "Couldn't reach the map service. Check the watch's connection.")
    } finally {
        conn.disconnect()
    }
}

/** A 403 from Static Maps is plain text saying why; turn it into something a wrist can say. */
private fun mapError(code: Int, body: String): String = when {
    body.contains("not activated", ignoreCase = true) ->
        "The map needs the Maps Static API enabled on the key's Google Cloud project."
    body.contains("billing", ignoreCase = true) ->
        "The Google Cloud project has no active billing account."
    body.contains("API key", ignoreCase = true) || body.contains("REQUEST_DENIED") ->
        "The maps key was rejected. Check its restrictions in the Google Cloud console."
    else -> "Map error ($code)."
}

private fun staticMapUrl(lat: Double, lon: Double, zoom: Int, key: String, dark: Boolean): String {
    val sb = StringBuilder("https://maps.googleapis.com/maps/api/staticmap")
    sb.append("?center=").append(String.format(Locale.US, "%.5f,%.5f", lat, lon))
    sb.append("&zoom=").append(zoom)
    sb.append("&size=320x320&scale=2&maptype=roadmap")
    // Light mode is Google's own light cartography, exactly as Warden's watch.
    if (dark) NIGHT_STYLES.forEach { rule -> sb.append("&style=").append(enc(rule)) }

    sb.append("&key=").append(enc(key))
    return sb.toString()
}

private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

/**
 * "Where is the child" in words — the label the map image cannot draw.
 *
 * The phone sends coordinates only, so the street comes from OpenStreetMap's Nominatim
 * reverse lookup. Its usage policy asks for an identifying User-Agent and about one
 * request a second; the small LRU covers repeats and a fix that keeps moving, and a
 * failure just leaves the line off rather than blanking the map. English, matching the
 * rest of this app's UI.
 */
@Composable
private fun rememberAddress(lat: Double, lon: Double): String? {
    var address by remember(lat, lon) { mutableStateOf<String?>(null) }
    LaunchedEffect(lat, lon) {
        address = withContext(Dispatchers.IO) { reverseGeocode(lat, lon) }
    }
    return address
}

private val geocodeCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
}
private var lastGeocodeAt = 0L

private fun reverseGeocode(lat: Double, lon: Double): String? {
    val key = String.format(Locale.US, "%.4f,%.4f", lat, lon)
    synchronized(geocodeCache) { geocodeCache[key]?.let { return it } }

    synchronized(geocodeCache) {
        val wait = 1_100 - (System.currentTimeMillis() - lastGeocodeAt)
        if (wait > 0) Thread.sleep(wait)
        lastGeocodeAt = System.currentTimeMillis()
    }

    val url = URL(
        "https://nominatim.openstreetmap.org/reverse?format=jsonv2" +
            "&lat=" + String.format(Locale.US, "%.5f", lat) +
            "&lon=" + String.format(Locale.US, "%.5f", lon) +
            "&zoom=18&accept-language=en",
    )
    val conn = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 8_000
        readTimeout = 8_000
        setRequestProperty("User-Agent", "find-my-kids-watch/${BuildConfig.VERSION_NAME} (avilevi)")
    }

    return try {
        if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val label = compactAddress(org.json.JSONObject(body))
        label?.also { synchronized(geocodeCache) { geocodeCache[key] = it } }
    } catch (_: Exception) {
        null
    } finally {
        conn.disconnect()
    }
}

/** Street and city out of Nominatim's address block; "12 Dizengoff, Tel Aviv", not a paragraph. */
private fun compactAddress(json: org.json.JSONObject): String? {
    val a = json.optJSONObject("address")
    if (a != null) {
        val road = a.optString("road").takeIf { it.isNotBlank() }
        val number = a.optString("house_number").takeIf { it.isNotBlank() }
        val place = listOf("city", "town", "village", "suburb", "municipality")
            .firstNotNullOfOrNull { field -> a.optString(field).takeIf { it.isNotBlank() } }

        val street = when {
            road != null && number != null -> "$number $road"
            road != null -> road
            else -> null
        }
        val label = listOfNotNull(street, place).joinToString(", ")
        if (label.isNotBlank()) return label
    }
    return json.optString("display_name").takeIf { it.isNotBlank() }?.substringBefore(",")
}

/** The release certificate's SHA-1, the value an Android app restriction compares against. */
private fun signingSha1(context: Context): String? = try {
    @Suppress("DEPRECATION")
    val info = context.packageManager.getPackageInfo(
        context.packageName,
        PackageManager.GET_SIGNING_CERTIFICATES,
    )
    info.signingInfo?.apkContentsSigners?.firstOrNull()?.let { cert ->
        MessageDigest.getInstance("SHA-1").digest(cert.toByteArray())
            .joinToString(":") { b -> "%02X".format(b) }
    }
} catch (_: Exception) {
    null
}

/** Warden's watch night style (itself the phone's `map_night.json`). Keep the two in step. */
private val NIGHT_STYLES = listOf(
    "element:geometry|color:0x273942",
    "element:labels.text.fill|color:0x9FB6C6",
    "element:labels.text.stroke|color:0x1B2733",
    "feature:administrative.country|element:geometry.stroke|color:0x4B6878",
    "feature:administrative.land_parcel|element:labels.text.fill|color:0x64779E",
    "feature:administrative.province|element:geometry.stroke|color:0x4B6878",
    "feature:landscape.man_made|element:geometry.stroke|color:0x334E68",
    "feature:landscape.natural|element:geometry|color:0x20523E",
    "feature:poi|element:geometry|color:0x2C4557",
    "feature:poi|element:labels.text.fill|color:0x6F9BA5",
    "feature:poi|element:labels.text.stroke|color:0x1B2733",
    "feature:poi.park|element:geometry.fill|color:0x20523E",
    "feature:poi.park|element:labels.text.fill|color:0x5E9E7E",
    "feature:road|element:geometry|color:0x3A5568",
    "feature:road|element:labels.text.fill|color:0x98A5BE",
    "feature:road|element:labels.text.stroke|color:0x1B2733",
    "feature:road.highway|element:geometry|color:0x5B7C94",
    "feature:road.highway|element:geometry.stroke|color:0x40607A",
    "feature:road.highway|element:labels.text.fill|color:0xC3D6E2",
    "feature:road.highway|element:labels.text.stroke|color:0x1B2733",
    "feature:transit|element:labels.text.fill|color:0x98A5BE",
    "feature:transit|element:labels.text.stroke|color:0x1B2733",
    "feature:transit.line|element:geometry.fill|color:0x283D6A",
    "feature:transit.station|element:geometry|color:0x3A4762",
    "feature:water|element:geometry|color:0x173B52",
    "feature:water|element:labels.text.fill|color:0x4E8CA8",
)

/** The phone's avatar palette (Find My Kids' own); keep in step with Warden's `ChildPin.kt`. */
private val AvatarColors = longArrayOf(
    0xFF0085FF, 0xFFFA7500, 0xFFAF52DE, 0xFF34C759, 0xFFFF2D55, 0xFFFFD60A,
)

/** Street level by default (as before zoom existed); 11 is a city, 20 a few blocks. */
internal const val DEFAULT_ZOOM = 16
internal const val MIN_ZOOM = 11
internal const val MAX_ZOOM = 20

/** A spinning crown emits a stream of events; one fetch after it settles. */
private const val ZOOM_DEBOUNCE_MS = 250L

/**
 * One rotary event steps the zoom once, in the direction it turned.
 *
 * The pixel magnitude is the axis value times the device's horizontal/vertical scroll
 * factor (64 by default, but a device can override it), so it is not a reliable unit.
 * One event per detent is how the crown arrives — the same assumption the live-workout
 * steppers rely on. Clamped to the range.
 */
internal fun rotaryZoom(zoom: Int, scrollPixels: Float): Int {
    if (scrollPixels == 0f) return zoom
    val step = if (scrollPixels > 0f) 1 else -1
    return (zoom + step).coerceIn(MIN_ZOOM, MAX_ZOOM)
}
