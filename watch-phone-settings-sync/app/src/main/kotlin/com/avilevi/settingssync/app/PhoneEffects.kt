package com.avilevi.settingssync.app

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import com.avilevi.settingssync.shared.DeviceEffects

/**
 * The phone's real DND. Reading the filter needs no permission; writing it needs
 * Do Not Disturb access.
 *
 * A caveat learned on One UI 8 / Android 17: an app's `setInterruptionFilter(ALL)`
 * disables the app-owned implicit rule but does **not** clear a *manual* DND rule the
 * user (or the system) switched on. A notification listener is allowed to "request" a
 * filter instead, so that is attempted too; if the manual rule still wins, the delayed
 * refresh corrects the synced state back to what the phone is actually doing.
 *
 * Sleep extras: when the watch enters Bedtime Mode, the phone follows into grayscale by
 * driving the system color correction (monochromacy), and restores the previous
 * color-correction state on wake. This needs WRITE_SECURE_SETTINGS (granted over adb for
 * a sideloaded app).
 *
 * The phone has no sleep mode a third-party app can read or set — Samsung's Sleep mode
 * is closed. Sleep is the watch's Bedtime Mode; the phone shows the synced state.
 */
class PhoneEffects(private val ctx: Context) : DeviceEffects {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    override fun readDnd(): Boolean? {
        val manager = nm ?: return null
        return manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }

    override fun setDnd(value: Boolean): Boolean {
        val manager = nm ?: return false
        if (!manager.isNotificationPolicyAccessGranted) {
            Log.w(TAG, "setDnd($value): no DND access")
            return false
        }
        val ok = runCatching {
            manager.setInterruptionFilter(
                if (value) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL,
            )
            true
        }.getOrDefault(false)
        Log.i(TAG, "setDnd($value) via NotificationManager -> $ok, filter=${manager.currentInterruptionFilter}")

        if (!value) {
            DndListenerService.instance?.let { listener ->
                runCatching { listener.requestFilter(false) }
                    .onFailure { Log.w(TAG, "listener DND request failed: ${it.message}") }
                Log.i(TAG, "setDnd(false) listener request sent, filter=${manager.currentInterruptionFilter}")
            }
        }
        return ok
    }

    override fun readSleep(): Boolean? = null
    override fun setSleep(value: Boolean): Boolean = false

    override fun canWriteDnd(): Boolean = nm?.isNotificationPolicyAccessGranted == true

    // Always possible from the phone's side: the switch publishes a request the watch
    // applies when it is reachable.
    override fun canWriteSleep(): Boolean = true

    // ── sleep extras: grayscale ──────────────────────────────────────────────

    override fun onSleepEnter() = applySleepColor(enter = true)

    override fun onSleepExit() = applySleepColor(enter = false)

    private fun applySleepColor(enter: Boolean) {
        if (!hasWriteSecureSettings()) {
            Log.w(TAG, "sleep color skipped: WRITE_SECURE_SETTINGS not granted")
            return
        }
        val prefs = ctx.getSharedPreferences(EFFECTS_PREFS, Context.MODE_PRIVATE)
        val cr = ctx.contentResolver

        if (enter) {
            val enabled = Settings.Secure.getInt(cr, KEY_DALTONIZER_ENABLED, 0)
            val mode = Settings.Secure.getInt(cr, KEY_DALTONIZER, DEFAULT_DALTONIZER)
            prefs.edit()
                .putBoolean(P_SAVED, true)
                .putInt(P_ENABLED, enabled)
                .putInt(P_MODE, mode)
                .commit()
            Settings.Secure.putInt(cr, KEY_DALTONIZER, DALTONIZER_MONOCHROMACY)
            Settings.Secure.putInt(cr, KEY_DALTONIZER_ENABLED, 1)
            Log.i(TAG, "sleep enter: grayscale on (was enabled=$enabled mode=$mode)")
        } else {
            if (!prefs.getBoolean(P_SAVED, false)) return
            val enabled = prefs.getInt(P_ENABLED, 0)
            val mode = prefs.getInt(P_MODE, DEFAULT_DALTONIZER)
            if (enabled == 0) {
                Settings.Secure.putInt(cr, KEY_DALTONIZER_ENABLED, 0)
                Settings.Secure.putInt(cr, KEY_DALTONIZER, mode)
            } else {
                Settings.Secure.putInt(cr, KEY_DALTONIZER, mode)
                Settings.Secure.putInt(cr, KEY_DALTONIZER_ENABLED, 1)
            }
            prefs.edit().remove(P_SAVED).commit()
            Log.i(TAG, "sleep exit: color restored enabled=$enabled mode=$mode")
        }
    }

    private fun hasWriteSecureSettings(): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "SettingsSyncPhone"

        const val KEY_DALTONIZER = "accessibility_display_daltonizer"
        const val KEY_DALTONIZER_ENABLED = "accessibility_display_daltonizer_enabled"
        const val DALTONIZER_MONOCHROMACY = 0
        const val DEFAULT_DALTONIZER = 12

        const val EFFECTS_PREFS = "settings_sync_effects"
        const val P_SAVED = "pre_sleep_color_saved"
        const val P_ENABLED = "pre_sleep_color_enabled"
        const val P_MODE = "pre_sleep_color_mode"
    }
}

fun dndAccessIntent(ctx: Context): Intent {
    val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
    return if (ctx.packageManager.resolveActivity(intent, 0) != null) {
        intent
    } else {
        Intent(Settings.ACTION_SETTINGS)
    }
}
