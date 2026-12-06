package com.warden.child

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.warden.service.CallCaptureAccessibilityService
import com.warden.service.ServiceState

/**
 * The onboarding steps, as data rather than as a sequence of screens.
 *
 * Modelling this way means every step's `isSatisfied` can be re-evaluated on resume,
 * so a detour into Settings and back lands on the correct next step without any state
 * machine to keep in sync — which matters because four of the seven steps ARE detours
 * into Settings.
 */
data class LadderStep(
    val id: String,
    val titleHe: String,
    val titleEn: String,
    val rationaleHe: String,
    val rationaleEn: String,
    val action: StepAction,
    val isSatisfied: (Context) -> Boolean,
    val isRequired: Boolean = true,
)

sealed interface StepAction {
    /** A normal runtime permission dialog. */
    data class Runtime(val permissions: List<String>) : StepAction

    /** Hands off to a Settings page the user must find themselves. */
    data class Settings(val intent: Intent) : StepAction

    /** The one tap that starts the foreground service and acquires the mic type. */
    data object EnableMonitoring : StepAction
}

object PermissionLadder {

    private const val TAG = "PermissionLadder"

    // ── Child ─────────────────────────────────────────────────────────────────

    /**
     * Order is not cosmetic — each step depends on the one before it.
     *
     * Notifications come first because without POST_NOTIFICATIONS the foreground-service
     * notification AND the re-arm notification are both invisible, which makes every
     * later failure silent. Background location must follow the foreground grant, and
     * the microphone re-arm can only happen once the service exists.
     */
    fun childLadder(ctx: Context): List<LadderStep> = listOf(
        LadderStep(
            id = "notifications",
            titleHe = "התראות",
            titleEn = "Notifications",
            rationaleHe = "כדי להציג את סרגל הניטור, וכדי שתוכלו לבקש להחזיר את ההאזנה לאחר הפעלה מחדש.",
            rationaleEn = "Needed to show the monitoring notification, and to ask for listening to be restored after a restart.",
            action = StepAction.Runtime(listOf(Manifest.permission.POST_NOTIFICATIONS)),
            isSatisfied = { c -> granted(c, Manifest.permission.POST_NOTIFICATIONS) },
        ),
        LadderStep(
            id = "location_foreground",
            titleHe = "מיקום",
            titleEn = "Location",
            rationaleHe = "כדי לדעת איפה המכשיר נמצא.",
            rationaleEn = "So the device's position is known.",
            // Requested together: asking for fine alone on Android 12+ yields an
            // approximate-only grant.
            action = StepAction.Runtime(
                listOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            ),
            isSatisfied = { c ->
                granted(c, Manifest.permission.ACCESS_FINE_LOCATION) ||
                    granted(c, Manifest.permission.ACCESS_COARSE_LOCATION)
            },
        ),
        LadderStep(
            id = "microphone",
            titleHe = "מיקרופון",
            titleEn = "Microphone",
            rationaleHe = "כדי לאפשר האזנה حين תתבקש. האפליקציה מקליטה רק כשמאזינים בפועל.",
            rationaleEn = "Allows listening when it is asked for. The app records only while actually listening.",
            action = StepAction.Runtime(listOf(Manifest.permission.RECORD_AUDIO)),
            isSatisfied = { c -> granted(c, Manifest.permission.RECORD_AUDIO) },
        ),
        LadderStep(
            id = "location_background",
            titleHe = "מיקום ברקע",
            titleEn = "Background location",
            rationaleHe = "אנדרואיד דורש לאשר בנפרד מיקום \"בכל זמן\". בוחרים \"אשר תמיד\" במסך ההגדרות שנפתח.",
            rationaleEn = "Android requires \"Allow all the time\" to be chosen separately, on the settings page this opens.",
            // A Runtime request, deliberately: on API 30+ requesting this permission
            // opens the settings page rather than showing a dialog. LadderScreen
            // detects the case where it no longer routes anywhere — after a denial it
            // stops — and falls back to app details.
            action = StepAction.Runtime(listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)),
            isSatisfied = { c -> LocationSource.hasBackgroundLocation(c) },
        ),
        LadderStep(
            id = "notification_policy",
            titleHe = "גישת מדיניות התראות",
            titleEn = "Notification policy access",
            rationaleHe = "נדרש כדי לשנות מצב צלצול (שקט/רטט/רגיל). בלי זה אנדרואיד חוסם את השינוי.",
            rationaleEn = "Required to change the ringer mode. Android blocks silent<->normal changes without it, and no app can grant this to itself.",
            action = StepAction.Settings(
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ),
            isSatisfied = { c -> hasNotificationPolicyAccess(c) },
        ),
        LadderStep(
            id = "battery",
            titleHe = "פטור מחיסכון בסוללה",
            titleEn = "Battery optimisation exemption",
            rationaleHe = "בלעדיו אנדרואיד מפסיק את החיבור לרשת בשינה עמוקה, והפקודות מתעכבות.",
            rationaleEn = "Without it Android suspends network access during deep sleep and commands are delayed indefinitely.",
            action = StepAction.Settings(batteryOptimisationIntent(ctx)),
            isSatisfied = { c -> isIgnoringBatteryOptimisations(c) },
        ),
        LadderStep(
            id = "accessibility_call_capture",
            titleHe = "האזנה לשיחות",
            titleEn = "Call listening",
            rationaleHe = "כדי להאזין כשהילד בשיחה. אנדרואיד מאפשרת הקלטה שנייה בזמן שיחה רק לשירות נגישות — ההקלטה היא של הצד של הילד והחדר, לא של הצד השני. אם המתג אפור, יש לאשר \"הגדרות מוגבלות\" בפרטי האפליקציה.",
            rationaleEn = "To listen while the child is on a call. Android allows a second capture during a call only for an accessibility service — it captures the child's side and the room, not the other party. If the toggle is greyed out, allow restricted settings in App info.",
            action = StepAction.Settings(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ),
            isSatisfied = { c -> CallCaptureAccessibilityService.isEnabled(c) },
            isRequired = false,
        ),
        LadderStep(
            id = "oem_autostart",
            titleHe = "הפעלה אוטומטית של היצרן",
            titleEn = "Manufacturer autostart",
            rationaleHe = "חלק מהיצרנים חוסמים אפליקציות מלפעול ברקע. מומלץ לאשר גם כאן.",
            rationaleEn = "Some manufacturers block apps from running in the background. Recommended, not required.",
            action = StepAction.Settings(OemAutostart.intentFor(ctx)),
            isSatisfied = { c ->
                // No reliable way to read another vendor's autostart allowlist, and the
                // step is optional — treat it as satisfied once the user has been shown
                // the screen, which the UI records.
                OemAutostart.isSatisfied(c)
            },
            isRequired = false,
        ),
        LadderStep(
            id = "enable",
            titleHe = "הפעלת הניטור",
            titleEn = "Enable monitoring",
            rationaleHe = "השלב האחרון. חייב להתבצע כשהמסך פתוח — זו ההזדמנות היחידה שאנדרואיד מאפשרת לקבל את הרשאת המיקרופון ברקע.",
            rationaleEn = "The last step. Must happen with the screen open — it is the only chance Android gives to acquire background microphone access.",
            action = StepAction.EnableMonitoring,
            isSatisfied = { c -> ServiceState.isArmed(c) },
        ),
    )

    /**
     * A parent device needs almost nothing: no location, no microphone, no service.
     *
     * Takes no Context — unlike the child ladder, nothing here depends on device state.
     */
    fun parentLadder(): List<LadderStep> = listOf(
        LadderStep(
            id = "notifications",
            titleHe = "התראות",
            titleEn = "Notifications",
            rationaleHe = "כדי לקבל התראות על המכשירים במשפחה.",
            rationaleEn = "To receive alerts about devices in the family.",
            action = StepAction.Runtime(listOf(Manifest.permission.POST_NOTIFICATIONS)),
            isSatisfied = { c -> granted(c, Manifest.permission.POST_NOTIFICATIONS) },
            isRequired = false,
        ),
    )

    // ── Checks ────────────────────────────────────────────────────────────────

    fun granted(ctx: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    fun hasNotificationPolicyAccess(ctx: Context): Boolean =
        ctx.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true

    fun isIgnoringBatteryOptimisations(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(ctx.packageName) == true

    /** The last-resort target when a Settings detour no longer routes anywhere. */
    fun appDetailsIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", ctx.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun batteryOptimisationIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.fromParts("package", ctx.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/**
 * OEM autostart managers.
 *
 * Every one of these is undocumented, ROM-specific and may disappear between versions,
 * so each candidate is probed with `resolveActivity` before use and the fallback is
 * always the app's own settings page. The `<queries>` block in the manifest is what
 * makes these probes resolvable on API 30+ — QUERY_ALL_PACKAGES is deliberately not used.
 */
object OemAutostart {

    private const val TAG = "OemAutostart"
    private const val PREFS = "warden_oem"
    private const val KEY_SHOWN = "autostart_shown"

    private data class Candidate(val pkg: String, val cls: String)

    private val TABLE: Map<String, List<Candidate>> = mapOf(
        "xiaomi" to listOf(
            Candidate("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        ),
        "redmi" to listOf(
            Candidate("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        ),
        "poco" to listOf(
            Candidate("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        ),
        "samsung" to listOf(
            Candidate("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            Candidate("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        ),
        "oppo" to listOf(
            Candidate("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            Candidate("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
        ),
        "realme" to listOf(
            Candidate("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
        ),
        "oneplus" to listOf(
            Candidate("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
        ),
        "vivo" to listOf(
            Candidate("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        ),
        "iqoo" to listOf(
            Candidate("com.iqoo.secure", "com.iqoo.secure.safeguard.PurviewTabActivity"),
        ),
        "huawei" to listOf(
            Candidate("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            Candidate("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
        ),
        "honor" to listOf(
            Candidate("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        ),
        "asus" to listOf(
            Candidate("com.asus.mobilemanager", "com.asus.mobilemanager.powersaver.PowerSaverSettings"),
        ),
        "nokia" to listOf(
            Candidate("com.evenwell.powersaving.g3", "com.evenwell.powersaving.g3.exception.PowerSaverExceptionActivity"),
        ),
    )

    /** True when this device has a vendor autostart screen worth offering. */
    fun isSupported(ctx: Context): Boolean = findActivity(ctx) != null

    /**
     * The vendor screen if one resolves, otherwise the app's own settings page. Never
     * returns null, so the ladder step can always be tapped.
     */
    fun intentFor(ctx: Context): Intent {
        val resolved = findActivity(ctx)
        if (resolved != null) {
            return Intent().setComponent(resolved).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", ctx.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun findActivity(ctx: Context): ComponentName? {
        val manufacturer = Build.MANUFACTURER.lowercase()
        val candidates = TABLE[manufacturer]
            ?: TABLE.entries.firstOrNull { manufacturer.contains(it.key) }?.value
            ?: return null

        for (candidate in candidates) {
            val component = ComponentName(candidate.pkg, candidate.cls)
            val resolved = runCatching {
                ctx.packageManager.resolveActivity(
                    Intent().setComponent(component),
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }.getOrNull()

            if (resolved != null) {
                Log.d(TAG, "autostart screen for $manufacturer: ${candidate.cls}")
                return component
            }
        }

        Log.d(TAG, "no autostart screen resolved for $manufacturer")
        return null
    }

    /**
     * Autostart has no readable state — the allowlist lives inside another vendor app.
     * Treat it as done once the user has been shown the screen, so the ladder can be
     * completed rather than trapping them on an optional step forever.
     */
    fun markShown(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SHOWN, true).apply()
    }

    fun isSatisfied(ctx: Context): Boolean =
        !isSupported(ctx) ||
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHOWN, false)
}
