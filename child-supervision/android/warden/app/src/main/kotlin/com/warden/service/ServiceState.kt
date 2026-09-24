package com.warden.service

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.warden.Prefs
import kotlinx.coroutines.runBlocking

/**
 * What the monitoring service currently is, and whether it is running at all.
 *
 * The distinction between [isArmed] and [isRunning] matters: armed means "this device
 * should be monitored" (persisted, survives reboots), running means the service object
 * is alive right now. The watchdog compares the two to detect an unexplained kill.
 */
object ServiceState {

    private const val TAG = "ServiceState"

    fun isArmed(ctx: Context): Boolean = Prefs.isArmedBlocking(ctx)

    fun setArmed(ctx: Context, armed: Boolean) {
        runCatching { runBlocking { Prefs.setArmed(ctx, armed) } }
            .onFailure { Log.w(TAG, "could not persist armed=$armed: ${it.message}") }
    }

    fun isMicReady(ctx: Context): Boolean = Prefs.isMicReadyBlocking(ctx)

    fun setMicReady(ctx: Context, ready: Boolean) {
        runCatching { runBlocking { Prefs.setMicReady(ctx, ready) } }
    }

    fun setFgsTypes(ctx: Context, types: Int) {
        runCatching { runBlocking { Prefs.setFgsTypes(ctx, types) } }
    }

    fun setFgsTypesBlocking(ctx: Context, types: Int) {
        runCatching { runBlocking { Prefs.setFgsTypes(ctx, types) } }
    }

    /**
     * Whether a Warden Activity is currently visible.
     *
     * This is the precondition for acquiring the microphone type: the while-in-use
     * exemption only applies when the user can see the app. It is not a permission
     * check — `PermissionChecker.checkSelfPermission` returns GRANTED for a while-in-use
     * permission even when the app is in the background, which is exactly the trap.
     */
    fun hasVisibleActivity(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        @Suppress("DEPRECATION")
        val processes = runCatching { am.runningAppProcesses }.getOrNull() ?: return false
        val myPid = android.os.Process.myPid()
        return processes.any {
            it.pid == myPid &&
                it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
        }
    }

    /**
     * Whether the service object is alive right now.
     *
     * [MonitorService.isRunning] is set in onCreate and cleared in onDestroy, so this
     * answers "did the process get killed out from under us", not "is it supposed to
     * be running".
     */
    fun isRunning(): Boolean = MonitorService.isRunning

    fun describe(ctx: Context): String = buildList {
        add("armed=${isArmed(ctx)}")
        add("running=${isRunning()}")
        add("micReady=${isMicReady(ctx)}")
    }.joinToString(" ")
}
