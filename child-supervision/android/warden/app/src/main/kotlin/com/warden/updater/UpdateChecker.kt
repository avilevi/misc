package com.warden.updater

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.warden.BuildConfig
import com.warden.Prefs
import com.warden.models.VersionInfo
import com.warden.service.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * In-app updates, from the Warden server rather than a store.
 *
 * The app checks `<serverUrl>/downloads/version.json` against its own `versionCode`,
 * downloads the APK if it is newer, and hands it to the package installer. Same
 * arrangement as NovaLife, and the reasons carry over: one artifact serves every
 * instance, there is no private-repo token to manage, and distribution stays inside
 * infrastructure we control.
 *
 * ## Two things that are easy to get wrong
 *
 * **The APK URL carries `?v=<versionCode>`.** Cloudflare caches by extension, so a
 * republished `app-release.apk` stays invisible at the plain URL until the cache
 * expires — NovaLife hit exactly this, with a fresh APK unseen for hours while the
 * origin already had it. A version-scoped query string is guaranteed to be a cache miss.
 * The server sends `Cache-Control: no-store` as well; both are needed.
 *
 * **An update kills the process.** On a child's phone the monitoring service comes back
 * DEGRADED — no microphone — and only a tap restores it. So the re-arm prompt is raised
 * *before* the installer is launched, and is already waiting on screen when the phone
 * comes back. That is not a nicety: without it, updating the app would silently end a
 * parent's ability to listen until the child next opened Warden by hand.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"

    private val moshi: Moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()

    /** Short timeouts: this is a tiny file, and it runs on launch. */
    private val versionClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Long timeout: a 12 MB APK on a bad mobile connection is not a failure yet. */
    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    fun versionUrl(serverUrl: String): String = serverUrl.trimEnd('/') + "/downloads/version.json"

    /**
     * The download URL for a specific version.
     *
     * The `?v=` is load-bearing — see the note above about Cloudflare caching by
     * extension. Without it, a republished APK can be invisible for hours.
     */
    fun apkUrl(serverUrl: String, versionCode: Int): String =
        serverUrl.trimEnd('/') + "/downloads/app-release.apk?v=$versionCode"

    /**
     * Is there a newer build than the one running?
     *
     * Strictly greater, not merely different: installing a lower `versionCode` is
     * refused by Android, so offering it would be offering a download that cannot work.
     */
    fun isNewer(remote: VersionInfo, currentVersionCode: Int = BuildConfig.VERSION_CODE): Boolean =
        remote.isValid && remote.versionCode > currentVersionCode

    /** Check the server. Returns null when up to date, unreachable, or the reply is nonsense. */
    suspend fun check(ctx: Context): VersionInfo? = withContext(Dispatchers.IO) {
        try {
            val url = versionUrl(Prefs.getServerUrl(ctx))
            val request = Request.Builder().url(url).build()

            val body = downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "version check returned HTTP ${response.code}")
                    return@withContext null
                }
                response.body?.string()
            } ?: return@withContext null

            val info = moshi.adapter(VersionInfo::class.java).fromJson(body)
            if (info == null || !info.isValid) {
                Log.w(TAG, "version.json was not usable: ${body.take(120)}")
                return@withContext null
            }

            // A server that has rolled back, or that we cannot parse, must not be
            // treated as an update — a downgrade is rejected by the installer anyway.
            if (!isNewer(info)) {
                Log.d(TAG, "up to date (running ${BuildConfig.VERSION_CODE}, server ${info.versionCode})")
                return@withContext null
            }

            Log.i(TAG, "update available: ${info.versionName} (${info.versionCode})")
            info
        } catch (e: Exception) {
            // Offline, DNS failure, server down — none of which is worth bothering the
            // user about. An update check must never be able to break the app's launch.
            Log.d(TAG, "update check failed: ${e.message}")
            null
        }
    }

    /**
     * Download the APK and hand it to the installer.
     *
     * Returns true if the installer was launched. The caller's process is typically
     * killed moments later, so nothing after this point is guaranteed to run.
     */
    suspend fun downloadAndInstall(
        ctx: Context,
        info: VersionInfo,
        onProgress: (Int) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val outDir = File(ctx.cacheDir, "apk_download").apply { mkdirs() }
            // A fixed name, deliberately: a stale partial download from an interrupted
            // attempt must not be mistaken for a complete one.
            val outFile = File(outDir, "warden-update.apk")
            if (outFile.exists()) outFile.delete()

            val request = Request.Builder().url(apkUrl(Prefs.getServerUrl(ctx), info.versionCode)).build()

            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "APK download returned HTTP ${response.code}")
                    return@withContext false
                }

                val body = response.body ?: return@withContext false
                val total = body.contentLength()
                var downloaded = 0L
                var lastPercent = -1

                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buffer = ByteArray(16_384)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (total > 0) {
                                val percent = (downloaded * 100 / total).toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent)
                                }
                            }
                        }
                    }
                }
            }

            if (!outFile.exists() || outFile.length() == 0L) {
                Log.w(TAG, "downloaded APK is empty")
                return@withContext false
            }

            // Before handing over, not after. Installing kills this process, and on a
            // child's phone the service returns without the microphone type — so the
            // prompt that restores it has to already be on screen when the phone comes
            // back, or the parent silently loses the ability to listen.
            if (Prefs.roleBlocking(ctx) == Prefs.ROLE_CHILD) {
                Log.i(TAG, "raising the re-arm prompt before the update restarts monitoring")
                Notifications.showRearmPrompt(ctx)
            }

            launchInstaller(ctx, outFile)
            true
        } catch (e: Exception) {
            Log.w(TAG, "update failed: ${e.message}")
            false
        }
    }

    private fun launchInstaller(ctx: Context, apk: File) {
        val authority = "${ctx.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(ctx, authority, apk)

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }

}
