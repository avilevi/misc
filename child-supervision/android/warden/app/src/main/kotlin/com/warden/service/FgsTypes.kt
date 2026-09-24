package com.warden.service

import android.content.pm.ServiceInfo

/**
 * The foreground-service type bitmask.
 *
 * This is the single most constraint-loaded decision in the app.
 *
 * Android validates an FGS's type set **at `startForeground()`**, and a `microphone`
 * type cannot be added to an already-running background service — only removed.
 * So the service is started once, holding the union of every type it will ever need,
 * and then left alone forever.
 *
 * Getting this wrong is not a soft failure. If the service ever starts without
 * `microphone`, remote listen-in is dead until the child next opens the app, because
 * there is no supported way for a background app to acquire that type.
 */
object FgsTypes {

    const val LOCATION: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
    const val MICROPHONE: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

    /**
     * specialUse is included because it is the only relevant type with **no time cap**.
     * `dataSync` is limited to 6h in any 24h window on Android 15+, which would silently
     * stop monitoring partway through a day.
     */
    const val SPECIAL_USE: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

    /**
     * Started from a visible Activity, via the "Enable monitoring" button or the
     * "Restore listening" notification action. Everything the service will ever need.
     */
    const val FULL: Int = LOCATION or MICROPHONE or SPECIAL_USE

    /**
     * Started from a boot receiver, a post-update receiver, a sticky restart or the
     * watchdog.
     *
     * `microphone` is legally unavailable here: Android bars boot receivers from
     * launching mic-typed services on targetSdk 34+, and `PermissionChecker` is no help
     * because it returns GRANTED for a while-in-use permission even in the background.
     * `location` IS legitimate because ACCESS_BACKGROUND_LOCATION is held.
     */
    const val DEGRADED: Int = LOCATION or SPECIAL_USE

    fun describe(types: Int): String {
        val parts = buildList {
            if (types and LOCATION != 0) add("location")
            if (types and MICROPHONE != 0) add("microphone")
            if (types and SPECIAL_USE != 0) add("specialUse")
        }
        return if (parts.isEmpty()) "none" else parts.joinToString("|")
    }

    fun hasMic(types: Int): Boolean = types and MICROPHONE != 0
}
