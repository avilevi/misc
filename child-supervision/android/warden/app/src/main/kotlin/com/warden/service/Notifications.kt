package com.warden.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.warden.MainActivity
import com.warden.R

/**
 * Notification channels and the permanent monitoring notification.
 *
 * **Android caches channel properties across app updates.** Changing a channel's
 * importance or name in code has no effect on an installed app until the channel is
 * deleted and recreated — which is why [ensureChannels] does exactly that rather than
 * the more obvious create-if-absent. NovaLife documents the same workaround; it is a
 * platform quirk, not belt-and-braces.
 */
object Notifications {

    const val CHANNEL_MONITOR = "warden_monitor"
    const val CHANNEL_REARM = "warden_rearm"
    const val CHANNEL_ALERTS = "warden_alerts"

    const val ID_MONITOR = 1001
    const val ID_REARM = 1002

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return

        // Delete-then-create, per the caching rule above.
        listOf(CHANNEL_MONITOR, CHANNEL_REARM, CHANNEL_ALERTS).forEach { nm.deleteNotificationChannel(it) }

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_MONITOR,
                ctx.getString(R.string.monitor_channel_name),
                // LOW: the notification is mandatory and always present, so it should
                // not make a sound or interrupt anything. It is a status indicator.
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = ctx.getString(R.string.monitor_channel_description)
                setShowBadge(false)
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_REARM,
                ctx.getString(R.string.rearm_channel_name),
                // HIGH: this is the one notification that needs the child to act, and
                // until they do, the parent cannot hear anything.
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = ctx.getString(R.string.rearm_channel_description)
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                ctx.getString(R.string.alert_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = ctx.getString(R.string.alert_channel_description)
            }
        )
    }

    /**
     * The permanent notification.
     *
     * It cannot be dismissed (on Android 14+ a user *can* swipe it away, but the
     * service keeps running and it reappears) and it cannot be hidden. That is
     * deliberate and the app does not fight it: a monitoring app that hides its own
     * presence is stalkerware, and Android's privacy indicator would expose the
     * microphone anyway.
     *
     * The text is honest about the current capability. When [micReady] is false it says
     * so, and offers the one-tap fix — rather than implying audio works when it does
     * not.
     */
    fun buildMonitor(ctx: Context, micReady: Boolean): Notification {
        val contentIntent = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = NotificationCompat.Builder(ctx, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_warden_notification)
            .setContentTitle(ctx.getString(R.string.monitor_title))
            .setContentText(
                ctx.getString(
                    if (micReady) R.string.monitor_text_full else R.string.monitor_text_degraded
                )
            )
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        // Only offered when it would do something. An action that is a no-op when
        // listening already works is just confusing.
        if (!micReady) {
            builder.addAction(
                0,
                ctx.getString(R.string.monitor_action_rearm),
                rearmPendingIntent(ctx),
            )
        }

        return builder.build()
    }

    /**
     * High-importance prompt, raised after a reboot or an app update — the two events
     * that cost the microphone type.
     *
     * The parent cannot fix this remotely. Android requires a visible context to
     * reacquire a while-in-use permission, so the honest design is to make that tap
     * as easy as possible rather than to pretend the capability survived.
     */
    fun showRearmPrompt(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return

        val notification = NotificationCompat.Builder(ctx, CHANNEL_REARM)
            .setSmallIcon(R.drawable.ic_warden_notification)
            .setContentTitle(ctx.getString(R.string.rearm_title))
            .setContentText(ctx.getString(R.string.rearm_text))
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(ctx.getString(R.string.rearm_text))
            )
            .setContentIntent(rearmPendingIntent(ctx))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, ctx.getString(R.string.monitor_action_rearm), rearmPendingIntent(ctx))
            .build()

        runCatching { nm.notify(ID_REARM, notification) }
    }

    fun cancelRearmPrompt(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_REARM)
    }

    private fun rearmPendingIntent(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx,
        1,
        Intent(ctx, RearmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
