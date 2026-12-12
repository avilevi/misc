package com.warden.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import com.warden.BuildConfig
import com.warden.models.VersionInfo
import com.warden.ui.hebrew
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextSecondary
import com.warden.updater.UpdateChecker

/**
 * Checks for an update and offers it.
 *
 * Silent when there is nothing to say. An update check that produces a dialog on every
 * launch is one people learn to dismiss without reading, which defeats the single time
 * it matters.
 *
 * Used on both roles. A child's phone matters more, not less: an out-of-date client
 * there is one whose monitoring behaviour is not the behaviour being tested.
 */
@Composable
fun UpdatePrompt(
    /**
     * Bump this to force a manual check. The initial composition runs the automatic
     * check, which stays quiet when up to date; a manual check says so either way,
     * because a button that appears to do nothing is worse than one that reports "no
     * change".
     */
    manualCheckKey: Int = 0,
) {
    val ctx = LocalContext.current

    var available by remember { mutableStateOf<VersionInfo?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    var upToDate by remember { mutableStateOf(false) }

    val isManualCheck = manualCheckKey > 0

    // Resolved here rather than where it is used: `hebrew()` is @Composable, so it
    // cannot be called from inside the coroutine that sets the failure.
    val downloadFailedText = hebrew(
        "ההורדה נכשלה. אפשר לנסות שוב.",
        "The download failed. You can try again.",
    )

    LaunchedEffect(manualCheckKey) {
        val info = UpdateChecker.check(ctx)
        if (info != null) {
            available = info
        } else if (isManualCheck) {
            upToDate = true
        }
    }

    // Downloading is driven by its own effect keyed on the flag, so the dialog's Install
    // button only has to set the flag. Keying an effect on "is the progress non-null"
    // would re-run the download every time progress ticks.
    LaunchedEffect(downloading) {
        if (!downloading) return@LaunchedEffect
        val info = available ?: return@LaunchedEffect

        failure = null
        val started = UpdateChecker.downloadAndInstall(ctx, info) { progress = it }
        if (started) {
            // The installer is opening and this process is about to be killed. There is
            // deliberately nothing to do here — that is the normal path.
            downloading = false
        } else {
            failure = downloadFailedText
            downloading = false
        }
    }

    val info = available
    if (info != null) {
        AlertDialog(
            // Not dismissable mid-download: backing out halfway leaves a partial file and
            // no clear way to tell the user what happened.
            onDismissRequest = { if (!downloading) available = null },
            title = {
                Text(
                    if (downloading) {
                        hebrew("מוריד עדכון", "Downloading update")
                    } else {
                        hebrew("עדכון זמין", "Update available")
                    }
                )
            },
            text = {
                if (downloading) {
                    Text(
                        buildString {
                            append("$progress%")
                            failure?.let { append("\n\n$it") }
                        },
                        fontSize = 14.sp,
                    )
                } else {
                    Text(
                        hebrew(
                            "גרסה ${info.versionName} זמינה (במכשיר: ${BuildConfig.VERSION_NAME}).\n" +
                                "נבנה: ${info.buildDate.take(10)}\n\n" +
                                "במכשיר של הילד, העדכון מפסיק את הניטור לרגע — אחריו תופיע התראה " +
                                "שמבקשת הקשה אחת כדי להחזיר את ההאזנה.",
                            "Version ${info.versionName} is available (you have ${BuildConfig.VERSION_NAME}).\n" +
                                "Built: ${info.buildDate.take(10)}\n\n" +
                                "On the child's phone the update briefly stops monitoring — afterwards " +
                                "a notification asks for one tap to restore listening.",
                        ),
                        fontSize = 14.sp,
                    )
                }
            },
            confirmButton = {
                when {
                    failure != null -> TextButton(onClick = { available = null; failure = null }) {
                        Text(hebrew("סגור", "Close"), color = WardenTextSecondary)
                    }

                    downloading -> Unit // nothing to press while it is running

                    else -> TextButton(onClick = { downloading = true }) {
                        Text(hebrew("התקן", "Install"), color = WardenAccent)
                    }
                }
            },
            dismissButton = {
                if (!downloading) {
                    TextButton(onClick = { available = null }) {
                        Text(hebrew("אחר כך", "Later"), color = WardenTextSecondary)
                    }
                }
            },
        )
    }

    if (upToDate) {
        AlertDialog(
            onDismissRequest = { upToDate = false },
            title = { Text(hebrew("מעודכן", "Up to date")) },
            text = {
                Text(
                    hebrew(
                        "גרסה ${BuildConfig.VERSION_NAME} היא הגרסה האחרונה.",
                        "Version ${BuildConfig.VERSION_NAME} is the latest.",
                    ),
                    fontSize = 14.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = { upToDate = false }) {
                    Text(hebrew("אישור", "OK"), color = WardenAccent)
                }
            },
        )
    }
}
