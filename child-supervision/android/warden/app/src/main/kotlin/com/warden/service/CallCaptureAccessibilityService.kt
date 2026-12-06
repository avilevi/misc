package com.warden.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The accessibility service that lets Warden attempt a second microphone capture
 * while a call owns it.
 *
 * ## It does nothing else, on purpose
 *
 * Android's concurrent-capture policy only shares the microphone with an
 * accessibility service (and only for `VOICE_RECOGNITION`, with the service's UID
 * in the top..bound-foreground-service range — Warden's monitoring foreground
 * service already qualifies). This service reads no screen content and handles no
 * events. It exists solely to put the app in that policy's accessibility branch.
 *
 * ## The overlay is a fallback, not the mechanism
 *
 * AOSP's `isA11yOnTop()` accepts a foreground-service process, so no window is
 * needed there. Some OEMs implement the docs' literal "UI on top" wording, so a
 * 1x1 transparent, non-touchable accessibility overlay can be added if the first
 * capture comes back silenced. It is never pre-armed.
 */
class CallCaptureAccessibilityService : AccessibilityService() {

    private var overlayView: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "call-capture accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        removeOverlay()
        Log.i(TAG, "call-capture accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        removeOverlay()
        Log.i(TAG, "call-capture accessibility service destroyed")
        super.onDestroy()
    }

    private fun addOverlay(): Boolean {
        if (overlayView != null) return true
        return runCatching {
            val windowManager = getSystemService(WindowManager::class.java)
                ?: return false
            val view = View(this)
            val params = WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            windowManager.addView(view, params)
            overlayView = view
            Log.i(TAG, "call-capture overlay added")
            true
        }.getOrElse {
            Log.w(TAG, "could not add call-capture overlay: ${it.message}")
            false
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        overlayView = null
        runCatching {
            getSystemService(WindowManager::class.java)?.removeView(view)
        }.onFailure { Log.w(TAG, "could not remove call-capture overlay: ${it.message}") }
    }

    companion object {
        private const val TAG = "CallCaptureA11y"

        @Volatile
        private var instance: CallCaptureAccessibilityService? = null

        /** Enabled in Settings → Accessibility. The user has done their part. */
        fun isEnabled(context: Context): Boolean {
            val manager = context.getSystemService(AccessibilityManager::class.java)
                ?: return false
            if (!manager.isEnabled) return false

            val expected = ComponentName(context, CallCaptureAccessibilityService::class.java)
            return runCatching {
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    .any { info ->
                        val serviceInfo = info.resolveInfo.serviceInfo
                        ComponentName(serviceInfo.packageName, serviceInfo.name) == expected
                    }
            }.getOrDefault(false)
        }

        /**
         * Enabled *and* bound. The audio policy only grants the accessibility
         * branch while the service is actually connected.
         */
        fun isReady(context: Context): Boolean = isEnabled(context) && instance != null

        /** Fallback for OEMs that require a visible on-top window. */
        fun acquireOverlay(): Boolean {
            val service = instance ?: return false
            if (Looper.myLooper() == Looper.getMainLooper()) return service.addOverlay()

            val latch = CountDownLatch(1)
            var result = false
            service.mainHandler.post {
                result = service.addOverlay()
                latch.countDown()
            }
            runCatching { latch.await(1, TimeUnit.SECONDS) }
                .onFailure { Log.w(TAG, "waiting for the overlay failed: ${it.message}") }
            return result
        }

        fun releaseOverlay() {
            val service = instance ?: return
            service.mainHandler.post { service.removeOverlay() }
        }
    }
}
