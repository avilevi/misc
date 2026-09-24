package com.warden.child

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager

/**
 * Location updates from the framework, with no Google dependency.
 *
 * On API 31+ this prefers the AOSP on-device fused provider
 * (`LocationManager.FUSED_PROVIDER`), which ships in the location mainline module and
 * needs no Play Services. It is both more accurate and better for battery than driving
 * GPS directly.
 *
 * Where that provider is absent — some heavily-modified OEM ROMs — it falls back to
 * registering GPS and NETWORK separately and letting them race; the higher-quality fix
 * simply arrives first and wins on timestamp downstream.
 *
 * `play-services-location`'s FusedLocationProviderClient would be better still for
 * battery, and the whole point of keeping this behind one class is that swapping to it
 * would touch only this file. That trade was declined deliberately: it would make
 * location unavailable on a de-Googled device, and Play Services is otherwise absent
 * from this app entirely.
 */
class LocationSource(
    private val ctx: Context,
    private val onFix: (Location) -> Unit,
) {
    private val manager = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private var listener: LocationListener? = null
    private var registeredProviders: MutableList<String> = mutableListOf()

    @Volatile
    private var started = false

    /** Last fix handed upstream, for the minimum-distance filter. */
    private var lastLocation: Location? = null

    @SuppressLint("MissingPermission") // callers gate on hasPermission() first
    fun start(intervalMs: Long, minDistanceM: Float) {
        if (started) return
        val mgr = manager ?: run {
            Log.w(TAG, "no LocationManager")
            return
        }
        if (!hasPermission()) {
            Log.w(TAG, "location permission not granted — not registering")
            return
        }

        val l = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                lastLocation = location
                onFix(location)
            }

            // Required on API < 30; harmless no-ops above it.
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {
                Log.i(TAG, "provider disabled: $provider")
            }
        }
        listener = l

        val providers = selectProviders(mgr)
        if (providers.isEmpty()) {
            Log.w(TAG, "no usable location provider")
            return
        }

        for (provider in providers) {
            try {
                mgr.requestLocationUpdates(
                    provider,
                    intervalMs,
                    minDistanceM,
                    l,
                    Looper.getMainLooper(),
                )
                registeredProviders += provider
                Log.i(TAG, "registered $provider (interval ${intervalMs}ms, minDist ${minDistanceM}m)")
            } catch (e: Exception) {
                // A provider can be present but refuse registration — a disabled GPS
                // radio, or an OEM that gates it. Trying the next one is the right
                // response; failing the whole pipeline is not.
                Log.w(TAG, "could not register $provider: ${e.message}")
            }
        }

        started = registeredProviders.isNotEmpty()
    }

    fun stop() {
        val mgr = manager ?: return
        listener?.let { l ->
            runCatching { mgr.removeUpdates(l) }
        }
        listener = null
        registeredProviders.clear()
        started = false
    }

    fun isRunning(): Boolean = started

    /** One-shot fix for a `device.request_location` command (M5). */
    @SuppressLint("MissingPermission")
    fun requestSingleFix() {
        if (!hasPermission()) return
        val mgr = manager ?: return
        runCatching {
            val provider = when {
                mgr.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                mgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> return
            }
            // A cached fix is acceptable here: the point of the command is "where is
            // the phone roughly now", and waiting for a cold GPS lock would take longer
            // than the parent's patience.
            mgr.getLastKnownLocation(provider)?.let(onFix)
        }.onFailure { Log.w(TAG, "single fix failed: ${it.message}") }
    }

    private fun selectProviders(mgr: LocationManager): List<String> {
        val available = mgr.allProviders.orEmpty()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                if (mgr.getProvider(LocationManager.FUSED_PROVIDER) != null &&
                    available.contains(LocationManager.FUSED_PROVIDER)
                ) {
                    return listOf(LocationManager.FUSED_PROVIDER)
                }
            }.onFailure { Log.d(TAG, "AOSP fused provider unavailable: ${it.message}") }
        }

        // Fall back to GPS + network and let them race. PASSIVE_PROVIDER is deliberately
        // excluded: it only replays fixes other apps requested, so relying on it would
        // mean reporting nothing when nothing else is using location.
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { available.contains(it) }
    }

    private fun hasPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "LocationSource"

        /**
         * True when background location is actually granted.
         *
         * Worth checking separately because the boot-time service start is only legal
         * with it, and because on API 30+ it is not offered in the runtime dialog at
         * all — the user has to find it on a settings page.
         */
        fun hasBackgroundLocation(ctx: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true // implicitly granted with foreground location below Q
            }
    }
}
