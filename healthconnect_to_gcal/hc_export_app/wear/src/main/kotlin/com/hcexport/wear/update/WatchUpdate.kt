package com.hcexport.wear.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.hcexport.wear.live.WatchLiveSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** A newer wear build than the one on this watch. */
data class WatchUpdateInfo(
    val versionCode: Int,
    val versionName: String,
)

/** The outcome of one version check. */
sealed interface WatchUpdateCheck {
    data class Available(val info: WatchUpdateInfo) : WatchUpdateCheck
    data object UpToDate : WatchUpdateCheck
    data object Failed : WatchUpdateCheck
}

/**
 * The watch's own copy of the phone's updater.
 *
 * The phone downloads `app-release.apk`; the watch downloads
 * `wear-release.apk` from the same host. The APK URL carries the version code
 * so Cloudflare (which caches by extension) cannot hand back the previous
 * build after a publish. The file is verified against this package and its
 * signing certificate before the system installer is opened — an update that
 * arrives over the network is executable code, so it must prove it is ours.
 *
 * The download runs from the watch itself: over Wi-Fi, or through the phone
 * over Bluetooth. No adb, no phone-side relay.
 */
object WatchUpdate {

    private const val BASE_URL = "https://downloads.nvlf.uk/hc-sync"
    private const val VERSION_URL = "$BASE_URL/wear-version.json"

    /** The APK URL for one build; `?v=` makes every version a new URL. */
    internal fun apkUrl(versionCode: Int): String =
        "$BASE_URL/wear-release.apk?v=$versionCode"

    /**
     * The remote version, when it is newer than [installedCode]. A malformed
     * document returns null, and the caller treats that as a failed check.
     */
    internal fun parseVersionJson(json: String, installedCode: Int): WatchUpdateInfo? {
        val code = Regex(""""versionCode"\s*:\s*(\d+)""")
            .find(json)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (code <= installedCode) return null
        val name = Regex(""""versionName"\s*:\s*"([^"]+)"""")
            .find(json)?.groupValues?.get(1) ?: code.toString()
        return WatchUpdateInfo(code, name)
    }

    fun installedVersionCode(ctx: Context): Int = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        info.longVersionCode.toInt()
    }.getOrDefault(0)

    fun installedVersionName(ctx: Context): String = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        info.versionName ?: info.longVersionCode.toString()
    }.getOrDefault("")

    /**
     * Ask the publish host whether a newer watch build exists. Every network
     * failure is a [WatchUpdateCheck.Failed]: an update check must never be
     * able to break the app.
     */
    suspend fun check(ctx: Context): WatchUpdateCheck = withContext(Dispatchers.IO) {
        val json = runCatching { fetchText(VERSION_URL) }.getOrNull()
            ?: return@withContext WatchUpdateCheck.Failed
        val code = Regex(""""versionCode"\s*:\s*(\d+)""")
            .find(json)?.groupValues?.get(1)?.toIntOrNull()
            ?: return@withContext WatchUpdateCheck.Failed
        val name = Regex(""""versionName"\s*:\s*"([^"]+)"""")
            .find(json)?.groupValues?.get(1) ?: code.toString()
        if (code > installedVersionCode(ctx)) {
            WatchUpdateCheck.Available(WatchUpdateInfo(code, name))
        } else {
            WatchUpdateCheck.UpToDate
        }
    }

    /** Download the APK into the cache, reporting whole-percent progress. */
    suspend fun download(
        ctx: Context,
        info: WatchUpdateInfo,
        onProgress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val outDir = File(ctx.cacheDir, "apk_download").apply { mkdirs() }
        val outFile = File(outDir, "wear-update.apk").apply { delete() }
        withConnection(apkUrl(info.versionCode)) { conn ->
            if (conn.responseCode !in 200..299) {
                error("Download failed (HTTP ${conn.responseCode})")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastReported = -1
            conn.inputStream.use { input ->
                outFile.outputStream().use { output ->
                    val buffer = ByteArray(16_384)
                    var n: Int
                    while (input.read(buffer).also { n = it } != -1) {
                        output.write(buffer, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = (downloaded * 100 / total).toInt()
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        }
        outFile
    }

    /**
     * Is this an APK for this app, signed with the certificate this app was
     * installed with? Throws with a human-readable reason when it is not.
     */
    fun verify(ctx: Context, file: File) {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: error("The downloaded file is not an APK")
        if (archive.packageName != ctx.packageName) {
            error("The update is for another app")
        }
        val installed = pm.getPackageInfo(ctx.packageName, flags).signingInfo
        val incoming = archive.signingInfo
        if (installed == null || incoming == null) error("The update is not signed")
        val ours = installed.apkContentsSigners.map { it.toCharsString() }.toSet()
        val theirs = incoming.apkContentsSigners.map { it.toCharsString() }.toSet()
        if (ours.isEmpty() || ours != theirs) {
            error("The update is signed with a different key")
        }
    }

    /** Wear OS hides the Install-unknown-apps UI; grant this once, via adb. */
    fun canInstall(ctx: Context): Boolean =
        runCatching { ctx.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** Open the system package installer for a verified file. */
    fun install(ctx: Context, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            error("This watch has no package installer")
        }
    }

    private fun fetchText(urlStr: String): String? =
        withConnection(urlStr) { conn ->
            if (conn.responseCode !in 200..299) return@withConnection null
            conn.inputStream.bufferedReader().readText()
        }

    private fun <T> withConnection(urlStr: String, block: (HttpURLConnection) -> T): T {
        val conn = openFollowingRedirects(urlStr)
        try {
            return block(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(urlStr: String): HttpURLConnection {
        var url = urlStr
        repeat(10) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code in 300..399) {
                url = conn.getHeaderField("Location") ?: return conn
                conn.disconnect()
            } else {
                return conn
            }
        }
        return URL(url).openConnection() as HttpURLConnection
    }
}

/**
 * The update state behind the watch's one update row. It lives above the
 * screens so a download started on the home screen does not die when the
 * athlete opens the journal, and so the install can wait for a running
 * workout to end.
 */
@Stable
object WatchUpdates {

    var available by mutableStateOf<WatchUpdateInfo?>(null)
        private set
    var installedName by mutableStateOf("")
        private set
    var checking by mutableStateOf(false)
        private set
    var downloading by mutableStateOf(false)
        private set
    var progress by mutableIntStateOf(0)
        private set
    /** The APK is downloaded and verified; tap to open the installer. */
    var ready by mutableStateOf(false)
        private set
    var note by mutableStateOf<String?>(null)
        private set

    private var checked = false
    private var readyFile: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Check once per process, quietly; the home row shows what was found. */
    fun ensureChecked(ctx: Context) {
        if (checked) return
        checked = true
        installedName = WatchUpdate.installedVersionName(ctx)
        refresh(ctx, silent = true)
    }

    fun refresh(ctx: Context, silent: Boolean = false) {
        if (checking || downloading) return
        checking = true
        if (!silent) note = null
        scope.launch {
            when (val result = WatchUpdate.check(ctx)) {
                is WatchUpdateCheck.Available -> {
                    available = result.info
                    note = null
                }
                WatchUpdateCheck.UpToDate -> {
                    available = null
                    if (!silent) note = "Up to date"
                }
                WatchUpdateCheck.Failed -> {
                    if (!silent) note = "No connection"
                }
            }
            checking = false
        }
    }

    /** Download and verify, then open the installer (unless a workout runs). */
    fun downloadAndInstall(ctx: Context) {
        val target = available ?: return
        if (downloading) return
        if (!WatchUpdate.canInstall(ctx)) {
            note = "Allow installs once: watch-manager (adb appops)"
            return
        }
        downloading = true
        progress = -1
        note = null
        scope.launch {
            val result = runCatching {
                val file = WatchUpdate.download(ctx, target) { pct ->
                    scope.launch { progress = pct }
                }
                WatchUpdate.verify(ctx, file)
                file
            }
            downloading = false
            result.onSuccess { file ->
                readyFile = file
                ready = true
                installReady(ctx)
            }.onFailure {
                note = it.message ?: "Update failed"
            }
        }
    }

    /** Open the installer; a running live workout is never interrupted. */
    fun installReady(ctx: Context) {
        val file = readyFile ?: return
        if (WatchLiveSync.localActive) {
            note = "Update ready — install it after the workout"
            return
        }
        runCatching { WatchUpdate.install(ctx, file) }
            .onSuccess {
                ready = false
                readyFile = null
                available = null
                note = "Confirm the install on the watch"
            }
            .onFailure { note = it.message ?: "Could not open the installer" }
    }
}
