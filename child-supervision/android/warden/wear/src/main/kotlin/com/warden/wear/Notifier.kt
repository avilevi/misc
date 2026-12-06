package com.warden.wear

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.warden.wear.session.ListenStopReceiver

/**
 * The watch's notifications: the listening foreground service, and the link hand-off.
 *
 * The link ones exist because the WearableListenerService can be woken with nobody
 * looking at the app. A message arriving is not the same as the watch being linked — the
 * token exchange still has to happen — so there is a card that says so and opens the app.
 * If POST_NOTIFICATIONS has not been granted, these are on the system to drop; the app
 * still works when opened by hand.
 */
object Notifier {

    private const val TAG = "Notifier"

    const val CHANNEL_LINK = "warden_link"
    const val CHANNEL_LISTEN = "warden_listen"

    const val LISTEN_NOTIFICATION_ID = 41
    private const val LINK_NOTIFICATION_ID = 42

    fun ensureChannels(ctx: Context) {
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LINK,
                Lang.t("קישור", "Linking"),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                setShowBadge(false)
            }
        )

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LISTEN,
                Lang.t("האזנה", "Listening"),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                // An ongoing state, not an alert. The child's phone is the one that must
                // show a conspicuous indicator; the parent's watch only needs to say
                // what it is doing.
                setShowBadge(false)
                setSound(null, null)
            }
        )
    }

    /** A config arrived but the app was not visible to act on it. */
    fun pendingLink(ctx: Context) {
        post(
            ctx,
            LINK_NOTIFICATION_ID,
            base(ctx, CHANNEL_LINK)
                .setContentTitle(Lang.t("קישור Warden", "Link Warden"))
                .setContentText(
                    Lang.t(
                        "פתחו את האפליקציה כדי לסיים את הקישור לטלפון.",
                        "Open the app to finish linking to your phone.",
                    )
                )
                .setAutoCancel(true)
                .build(),
        )
    }

    fun linked(ctx: Context) {
        cancelLink(ctx)
        post(
            ctx,
            LINK_NOTIFICATION_ID,
            base(ctx, CHANNEL_LINK)
                .setContentTitle(Lang.t("Warden מקושר", "Warden linked"))
                .setContentText(
                    Lang.t(
                        "השעון פועל עצמאית מעכשיו.",
                        "The watch now works on its own.",
                    )
                )
                .setAutoCancel(true)
                .build(),
        )
    }

    fun linkFailed(ctx: Context, reason: String?) {
        cancelLink(ctx)
        post(
            ctx,
            LINK_NOTIFICATION_ID,
            base(ctx, CHANNEL_LINK)
                .setContentTitle(Lang.t("הקישור נכשל", "Linking failed"))
                .setContentText(
                    reason ?: Lang.t(
                        "שלחו את ההגדרות שוב מהטלפון.",
                        "Send the settings again from the phone.",
                    )
                )
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        reason ?: Lang.t(
                            "שלחו את ההגדרות שוב מהטלפון.",
                            "Send the settings again from the phone.",
                        )
                    )
                )
                .setAutoCancel(true)
                .build(),
        )
    }

    /** The foreground-service notification. Ongoing for as long as audio is flowing. */
    fun listening(ctx: Context, deviceLabel: String) =
        base(ctx, CHANNEL_LISTEN)
            .setContentTitle(
                Lang.t("מאזין ל$deviceLabel", "Listening to $deviceLabel")
            )
            .setContentText(
                Lang.t(
                    "שמע חי — לא נשמר בשום מקום",
                    "Live audio — stored nowhere",
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(
                0,
                Lang.t("עצור", "Stop"),
                PendingIntent.getBroadcast(
                    ctx,
                    0,
                    Intent(ctx, ListenStopReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    fun cancel(ctx: Context, id: Int) {
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(id) }
    }

    /** Clear the link prompt whether or not a replacement result is posted. */
    fun cancelLink(ctx: Context) = cancel(ctx, LINK_NOTIFICATION_ID)

    private fun base(ctx: Context, channel: String): NotificationCompat.Builder =
        NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_warden_notification)
            .setContentIntent(
                PendingIntent.getActivity(
                    ctx,
                    0,
                    Intent(ctx, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )

    private fun post(ctx: Context, id: Int, notification: android.app.Notification) {
        runCatching {
            ctx.getSystemService(NotificationManager::class.java)?.notify(id, notification)
        }.onFailure { Log.w(TAG, "could not post notification $id: ${it.message}") }
    }
}
