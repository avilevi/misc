package com.warden

/**
 * The few pieces of build information the shared code needs.
 *
 * They live here rather than in `BuildConfig` because the shared module is compiled once
 * and included by two APKs. `com.warden.core.BuildConfig.VERSION_NAME` would be the
 * library's version, not the phone's or the watch's — and reporting the wrong app version
 * to the server makes the parent's "that device runs an old build" diagnosis wrong.
 *
 * Each app sets these in its `Application.onCreate`, before anything can read them. The
 * defaults only matter to a unit test that constructs an ApiClient without an app.
 */
object WardenEnv {
    /** Where [Prefs] points when the user has not chosen a server. */
    @Volatile
    var defaultServerUrl: String = "https://child.nvlf.uk"

    /** The running APK's version, sent in login/register/hello. */
    @Volatile
    var appVersion: String = "0"

    /** "android" on the phone, "wear" on the watch. */
    @Volatile
    var platform: String = "android"
}
