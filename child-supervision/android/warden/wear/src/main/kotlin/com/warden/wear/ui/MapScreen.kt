package com.warden.wear.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.warden.wear.BuildConfig
import com.warden.models.LocationPointDto
import com.warden.wear.Lang
import com.warden.wear.viewmodel.WatchMapViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * The child's live position, on a Google Maps Night image.
 *
 * There is no Maps SDK for Wear OS, so the watch asks the Static Maps REST API for a
 * 640 px image around the newest fix, styled with the same palette as the phone's
 * `map_night.json`, and draws the avatar pin itself on top. The recent trail rides along
 * as a `path=` parameter so the wrist shows where the child came from, like the phone.
 *
 * A display, not an atlas: the image is centred on the fix and the only interactions are
 * the two chips.
 */
@Composable
fun MapScreen(deviceId: String, onBack: () -> Unit) {
    val vm: WatchMapViewModel = viewModel()
    val state by vm.state.collectAsState()

    LaunchedEffect(deviceId) { vm.bind(deviceId) }

    val context = LocalContext.current.applicationContext
    var refreshKey by remember { mutableStateOf(0) }
    val dark = isSystemInDarkTheme()

    val device = state.device
    val lat = device?.takeIf { it.hasFix }?.lastLat
    val lon = device?.takeIf { it.hasFix }?.lastLon
    val address = rememberAddress(lat, lon)

    // Kept outside the effect so a moving fix does not blank the map while the next
    // image is loading.
    var result by remember { mutableStateOf(StaticMapResult(loading = true)) }

    LaunchedEffect(lat, lon, state.trail, refreshKey, dark) {
        if (lat == null || lon == null) {
            result = StaticMapResult(loading = false)
            return@LaunchedEffect
        }
        result = result.copy(loading = true)
        result = withContext(Dispatchers.IO) { fetchStaticMap(context, lat, lon, state.trail, dark) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WearBg),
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
        if (result.bitmap != null && device != null) {
            MapPin(label = device.label, deviceId = device.deviceId)
        }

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
                device?.label ?: Lang.t("מיקום", "Location"),
                color = WearTextPrimary,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
            address?.let {
                Text(
                    it,
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
            Text(
                device?.lastLocAt?.let { Lang.t("עודכן ", "Updated ") + timeOf(it) }
                    ?: Lang.t("אין מיקום עדיין", "No location yet"),
                color = WearTextSecondary,
                style = MaterialTheme.typography.caption1,
                textAlign = TextAlign.Center,
            )
        }

        result.error?.let { message ->
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 20.dp)
                    .background(WearSurface.copy(alpha = 0.94f), RoundedCornerShape(14.dp))
                    .padding(12.dp),
            ) {
                Text(
                    message,
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }
        }

        if (lat == null && !state.loading && result.error == null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .background(WearBg.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
                    .padding(10.dp),
            ) {
                Text(
                    Lang.t(
                        "המכשיר טרם דיווח מיקום. ייתכן שהרשאות המיקום טרם אושרו.",
                        "This device hasn't reported a location yet. Its location permission may not be granted.",
                    ),
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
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
                label = { Text(Lang.t("חזרה", "Back")) },
            )
            CompactChip(
                onClick = { refreshKey++ },
                label = { Text(Lang.t("רענון", "Refresh")) },
            )
        }
    }
}

/** The avatar pin: the child's initial on their fixed colour, ringed like the phone's. */
@Composable
private fun MapPin(label: String, deviceId: String) {
    val color = AvatarColors[Math.floorMod(deviceId.hashCode(), AvatarColors.size)]
    val initial = label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(
        modifier = Modifier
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

private data class StaticMapResult(
    val bitmap: Bitmap? = null,
    val error: String? = null,
    val loading: Boolean = false,
)

private fun fetchStaticMap(
    context: Context,
    lat: Double,
    lon: Double,
    trail: List<LocationPointDto>,
    dark: Boolean,
): StaticMapResult {
    val key = BuildConfig.MAPS_API_KEY
    if (key.isBlank()) {
        return StaticMapResult(
            error = Lang.t(
                "מפתח המפות חסר בהרכבה הזו. הוסיפו MAPS_API_KEY ל-local.properties ובנו מחדש.",
                "This build has no maps key. Add MAPS_API_KEY to local.properties and rebuild.",
            ),
        )
    }

    val conn = (URL(staticMapUrl(lat, lon, trail, key, dark)).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 10_000
        setRequestProperty("User-Agent", "Warden-Wear/${BuildConfig.VERSION_NAME}")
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
                    StaticMapResult(
                        error = Lang.t("תמונת המפה לא התפענחה.", "The map image could not be decoded."),
                    )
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
        StaticMapResult(
            error = Lang.t(
                "אין חיבור לשירות המפות. בדקו את הרשת בשעון.",
                "Couldn't reach the map service. Check the watch's connection.",
            ),
        )
    } finally {
        conn.disconnect()
    }
}

/** A 403 from Static Maps is plain text saying why; turn it into something a wrist can say. */
private fun mapError(code: Int, body: String): String = when {
    body.contains("not activated", ignoreCase = true) -> Lang.t(
        "המפה דורשת הפעלה של Maps Static API בפרויקט Google Cloud של המפתח.",
        "The map needs the Maps Static API enabled on the key's Google Cloud project.",
    )
    body.contains("billing", ignoreCase = true) -> Lang.t(
        "לפרויקט Google Cloud אין חשבון חיוב פעיל.",
        "The Google Cloud project has no active billing account.",
    )
    body.contains("API key", ignoreCase = true) || body.contains("REQUEST_DENIED") -> Lang.t(
        "מפתח המפות נדחה. בדקו את ההגבלות שלו בקונסולת Google Cloud.",
        "The maps key was rejected. Check its restrictions in the Google Cloud console.",
    )
    else -> Lang.t("שגיאת מפות ($code).", "Map error ($code).")
}

private fun staticMapUrl(
    lat: Double,
    lon: Double,
    trail: List<LocationPointDto>,
    key: String,
    dark: Boolean,
): String {
    val sb = StringBuilder("https://maps.googleapis.com/maps/api/staticmap")
    sb.append("?center=").append(String.format(Locale.US, "%.5f,%.5f", lat, lon))
    sb.append("&zoom=16&size=320x320&scale=2&maptype=roadmap")
    // Light mode is Google's own light cartography, exactly as the reference app.
    if (dark) NIGHT_STYLES.forEach { rule -> sb.append("&style=").append(enc(rule)) }

    val points = sampleTrail(trail)
    if (points.size >= 2) {
        val path = "color:0x0085FFFF|weight:4|" + points.joinToString("|") {
            String.format(Locale.US, "%.5f,%.5f", it.lat, it.lon)
        }
        sb.append("&path=").append(enc(path))
    }

    sb.append("&key=").append(enc(key))
    return sb.toString()
}

private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

/** The API accepts long paths but the URL is finite (8 KB); keep the shape, cap the points. */
private fun sampleTrail(trail: List<LocationPointDto>): List<LocationPointDto> {
    if (trail.size <= MAX_PATH_POINTS) return trail
    val step = (trail.size + MAX_PATH_POINTS - 1) / MAX_PATH_POINTS
    val out = trail.filterIndexed { i, _ -> i % step == 0 }.toMutableList()
    if (out.lastOrNull() != trail.last()) out.add(trail.last())
    return out
}

/**
 * "Where is the child" in words — the label the map image cannot draw.
 *
 * The server sends coordinates only, so the street comes from OpenStreetMap's Nominatim
 * reverse lookup. Its usage policy asks for an identifying User-Agent and about one
 * request a second; the small LRU covers repeats and a fix that keeps moving, and a
 * failure just leaves the line off rather than blanking the map.
 */
@Composable
private fun rememberAddress(lat: Double?, lon: Double?): String? {
    var address by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(lat, lon) {
        address = null
        if (lat != null && lon != null) {
            address = withContext(Dispatchers.IO) { reverseGeocode(lat, lon) }
        }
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

    val language = if (Lang.code == "he") "he" else "en"
    val url = URL(
        "https://nominatim.openstreetmap.org/reverse?format=jsonv2" +
            "&lat=" + String.format(Locale.US, "%.5f", lat) +
            "&lon=" + String.format(Locale.US, "%.5f", lon) +
            "&zoom=18&accept-language=$language",
    )
    val conn = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 8_000
        readTimeout = 8_000
        setRequestProperty("User-Agent", "Warden-Watch/${BuildConfig.VERSION_NAME} (personal parental app)")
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

/** Street and city out of Nominatim's address block; "Dizengoff 12, Tel Aviv", not a paragraph. */
private fun compactAddress(json: org.json.JSONObject): String? {
    val a = json.optJSONObject("address")
    if (a != null) {
        val road = a.optString("road").takeIf { it.isNotBlank() }
        val number = a.optString("house_number").takeIf { it.isNotBlank() }
        val place = listOf("city", "town", "village", "suburb", "municipality")
            .firstNotNullOfOrNull { field -> a.optString(field).takeIf { it.isNotBlank() } }

        val street = when {
            road != null && number != null ->
                if (Lang.code == "he") "$road $number" else "$number $road"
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

private fun timeOf(epochMs: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        .format(java.util.Date(epochMs))

/** The phone's `map_night.json`, in the Static Maps `style=` syntax. Keep the two in step. */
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

/** The phone's avatar palette (Find My Kids' own); keep in step with `ChildPin.kt`. */
private val AvatarColors = longArrayOf(
    0xFF0085FF, 0xFFFA7500, 0xFFAF52DE, 0xFF34C759, 0xFFFF2D55, 0xFFFFD60A,
)

private const val MAX_PATH_POINTS = 60
