package com.avilevi.settingssync.wear

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import com.avilevi.settingssync.shared.DeviceEffects
import com.google.wear.Sdk
import com.google.wear.modes.BedtimeMode
import com.google.wear.modes.DoNotDisturbMode
import com.google.wear.modes.ModeManager

/**
 * The watch's two real modes.
 *
 * On Wear OS 6 the focus-mode permissions are split: READ_FOCUS_MODES is a **normal**
 * install-time permission (granted), while WRITE_FOCUS_MODES is **signature|privileged**
 * — a normally-signed app cannot hold it. So:
 *
 *  - DND is written through NotificationManager (ACCESS_NOTIFICATION_POLICY, granted
 *    over adb) and read from that same active filter. Reading the Wear mode's
 *    *configured* value would be a different source and produces a read/write flip.
 *  - Bedtime Mode is readable through the Wear SDK (isActive) but not writable. The
 *    old Settings.Global `bedtime_mode` keys are gone on Wear OS 6, so there is no
 *    fallback; [canWriteSleep] is false and the UI disables its Sleep control. The
 *    watch still mirrors bedtime transitions to the phone, and Sleep's DND coupling
 *    still runs.
 */
class WearEffects(private val ctx: Context) : DeviceEffects {
    private val modeManager: ModeManager? by lazy {
        runCatching { Sdk.getWearManager(ctx, ModeManager::class.java) }
            .onFailure { Log.w(TAG, "Wear SDK unavailable: ${it.message}") }
            .getOrNull()
    }

    private fun bedtime(): BedtimeMode? =
        runCatching { modeManager?.bedtimeMode }.getOrNull()

    private fun dndMode(): DoNotDisturbMode? =
        runCatching { modeManager?.doNotDisturbMode }.getOrNull()

    override fun readDnd(): Boolean? {
        // Read the same value we write. The Wear mode's configured value is trusted
        // only when we could actually set it.
        if (hasFocusWrite()) {
            try {
                dndMode()?.let { return it.isConfigured }
            } catch (_: Throwable) {
                // Fall through to the system filter.
            }
        }
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return null
        return nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }

    override fun setDnd(value: Boolean): Boolean {
        if (hasFocusWrite()) {
            try {
                dndMode()?.let {
                    it.setConfigured(value)
                    Log.i(TAG, "setDnd($value) via mode manager")
                    return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "mode DND write refused: ${t.message}")
            }
        }

        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.isNotificationPolicyAccessGranted) {
            Log.w(TAG, "setDnd($value): no DND access")
            return false
        }
        val ok = runCatching {
            nm.setInterruptionFilter(
                if (value) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL,
            )
            true
        }.getOrDefault(false)
        Log.i(TAG, "setDnd($value) via NotificationManager -> $ok")
        return ok
    }

    override fun readSleep(): Boolean? {
        try {
            bedtime()?.let { return it.isActive }
        } catch (_: Throwable) {
            // Fall through to the old settings (absent on Wear OS 6).
        }
        val resolver = ctx.contentResolver
        val bedtime = Settings.Global.getInt(resolver, "bedtime_mode", -1)
        if (bedtime == 0 || bedtime == 1) return bedtime == 1
        val running = Settings.Global.getInt(resolver, "setting_bedtime_mode_running_state", -1)
        return if (running == 0 || running == 1) running == 1 else null
    }

    override fun setSleep(value: Boolean): Boolean {
        if (!hasFocusWrite()) {
            Log.i(TAG, "setSleep($value) refused: WRITE_FOCUS_MODES is not grantable")
            return false
        }
        return try {
            bedtime()?.let {
                it.setConfigured(value)
                Log.i(TAG, "setSleep($value) via mode manager")
                true
            } ?: false
        } catch (t: Throwable) {
            Log.w(TAG, "mode bedtime write refused: ${t.message}")
            false
        }
    }

    override fun canWriteDnd(): Boolean = hasFocusWrite() || dndAccess()

    override fun canWriteSleep(): Boolean = hasFocusWrite()

    private fun hasFocusWrite(): Boolean =
        ctx.checkSelfPermission("com.google.wear.permission.WRITE_FOCUS_MODES") ==
            PackageManager.PERMISSION_GRANTED

    private fun dndAccess(): Boolean =
        ctx.getSystemService(NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted == true

    private companion object {
        const val TAG = "SettingsSyncWear"
    }
}
