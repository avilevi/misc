package com.warden

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.runBlocking

/**
 * Sharing the download link, so the app can get onto a second phone without anyone
 * copying a URL across by hand.
 *
 * The URL is built from the *configured* server rather than hardcoded, so an install
 * pointed at a different instance shares the link that actually works for it.
 *
 * The message text is a pure function so it can be tested — it ends up in someone's
 * WhatsApp, which is not somewhere a malformed string gets caught by anything else.
 */
object AppShare {

    private const val TAG = "AppShare"
    private const val APK_PATH = "/downloads/app-release.apk"

    /** The URL this install would download from. */
    fun downloadUrl(serverUrl: String): String =
        serverUrl.trimEnd('/') + APK_PATH

    /**
     * The message body.
     *
     * One URL, at the top of its own line — messaging clients that auto-link text are
     * unreliable about picking a URL out of a paragraph, and a link nobody can tap is
     * the whole point failing.
     */
    fun message(
        serverUrl: String,
        pairingCode: String? = null,
        language: String = "he",
    ): String {
        val url = downloadUrl(serverUrl)

        val body = if (language == "he") {
            buildString {
                appendLine("התקנת Warden — אפליקציית ניטור הורים:")
                appendLine()
                appendLine(url)
                if (pairingCode != null) {
                    appendLine()
                    appendLine("קוד צימוד: $pairingCode")
                    append("אם הקוד פג תוקף, אפשר להפיק חדש במסך \"הוספת מכשיר\".")
                }
            }
        } else {
            buildString {
                appendLine("Install Warden:")
                appendLine()
                appendLine(url)
                if (pairingCode != null) {
                    appendLine()
                    appendLine("Pairing code: $pairingCode")
                    append("If the code has expired, generate a new one from \"Add a device\".")
                }
            }
        }

        // `appendLine` leaves a newline at the end of whichever line happened to be last,
        // and some clients render a trailing newline as an empty bubble line. Trailing
        // rather than trimming in place because only the very end matters.
        return body.trimEnd()
    }

    /** Open the system share sheet. */
    fun share(ctx: Context, pairingCode: String? = null) {
        val language = runCatching { runBlocking { Prefs.getLanguage(ctx) } }.getOrDefault("he")
        val text = message(Prefs.serverUrlBlocking(ctx), pairingCode, language)

        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            putExtra(Intent.EXTRA_SUBJECT, "Warden")
        }

        val chooser = Intent.createChooser(send, null)
        // A chooser started from a non-Activity context needs its own task or it is
        // silently dropped. In Compose the context is usually the Activity, so this is
        // only for the cases where it isn't.
        if (ctx !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        runCatching { ctx.startActivity(chooser) }
            .onFailure { Log.w(TAG, "no app to share with: ${it.message}") }
    }

    /**
     * Copy the link to the clipboard.
     *
     * Offered alongside sharing because the destination is often the *same* phone —
     * pasting into a chat with the child, or into a browser on a tablet being set up.
     */
    fun copyLink(ctx: Context, pairingCode: String? = null) {
        val language = runCatching { runBlocking { Prefs.getLanguage(ctx) } }.getOrDefault("he")
        val text = message(Prefs.serverUrlBlocking(ctx), pairingCode, language)

        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Warden", text))
    }
}
