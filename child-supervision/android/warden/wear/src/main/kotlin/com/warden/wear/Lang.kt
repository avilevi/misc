package com.warden.wear

/**
 * The watch follows the phone's language, sent with the config.
 *
 * It is a plain object rather than a resource lookup because the watch is a second
 * surface of one app with two languages, not a translated APK: the same `hebrew(he, en)`
 * convention the phone uses, applied to the wrist. [code] is kept in step by the
 * Activity's language flow and by [com.warden.wear.link.WatchLinker] when a config
 * arrives.
 */
object Lang {
    @Volatile
    var code: String = "he"

    fun t(hebrew: String, english: String): String = if (code == "he") hebrew else english
}
