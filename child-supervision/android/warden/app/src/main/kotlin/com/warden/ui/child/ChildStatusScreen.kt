package com.warden.ui.child

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.api.LinkState
import com.warden.ui.components.Card
import com.warden.ui.components.KeyValueRow
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.SectionTitle
import com.warden.ui.components.UpdatePrompt
import com.warden.ui.components.VSpace
import com.warden.ui.components.WarningBanner
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenOnline
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.viewmodel.ChildStatusViewModel
import kotlinx.coroutines.launch

/**
 * What the child's phone shows.
 *
 * Deliberately minimal and deliberately honest: no map, no history, no parent controls
 * — the child's device holds none of the parent's data. Its job is to say whether
 * monitoring is actually working and, when listening is unavailable, to offer the one
 * tap that fixes it.
 *
 * The re-arm button lives here as well as on the notification, because a child who has
 * opened the app is exactly the person who can restore the capability.
 */
@Composable
fun ChildStatusScreen(
    onOpenSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: ChildStatusViewModel = viewModel()
    val state by vm.state.collectAsState()
    val link by vm.link.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) scope.launch { vm.refresh() }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) { vm.refresh() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Dimens.screenPadding),
    ) {
        VSpace(32)
        Text(
            hebrew("מצב הניטור", "Monitoring status"),
            color = WardenTextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(6)
        Text(
            hebrew("המכשיר הזה", "This device"),
            color = WardenTextSecondary,
            fontSize = 14.sp,
        )

        VSpace(24)

        Card {
            Column {
                // Both facts, because either alone is misleading: the service can be
                // running perfectly while nothing reaches the server, and that is
                // exactly the combination that looked healthy from this screen.
                Text(
                    when {
                        state.armed && state.running && link is LinkState.Connected ->
                            hebrew("הניטור פעיל ומחובר", "Monitoring is on and connected")
                        state.armed && state.running ->
                            hebrew("הניטור פעיל אך אינו מחובר", "Monitoring is on but not connected")
                        state.armed ->
                            hebrew("הניטור אמור לפעול אך אינו רץ", "Monitoring should be on but is not running")
                        else -> hebrew("הניטור כבוי", "Monitoring is off")
                    },
                    color = if (state.armed && state.running && link is LinkState.Connected) {
                        WardenOnline
                    } else {
                        WardenTextPrimary
                    },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )

                if (!state.armed || !state.running || link !is LinkState.Connected) {
                    VSpace(8)
                    WarningBanner(
                        hebrew(
                            "הטלפון לא מצליח לתקשר עם השרת. מיקום לא יישלח עד שהחיבור יחזור.",
                            "The phone cannot reach the server. Location will not be sent until the connection returns.",
                        )
                    )
                }

                VSpace(10)
                KeyValueRow(hebrew("חיבור", "Connection"), describeLink(link))
                KeyValueRow(
                    hebrew("הרצות פעילות", "Active types"),
                    vm.describeTypes(state.fgsTypes),
                )
                VSpace(6)
                KeyValueRow(
                    hebrew("ממתין לשליחה", "Queued fixes"),
                    state.queuedFixes.toString(),
                )
                // Captured to a local: `state` is a delegated property, so the compiler
                // can't smart-cast `state.label` at the call site.
                val label = state.label
                if (label != null) {
                    VSpace(6)
                    KeyValueRow(hebrew("שם", "Name"), label)
                }
            }
        }

        VSpace(16)

        // The microphone state is the one thing worth shouting about, because the
        // parent cannot fix it and a silent failure means they hear nothing.
        if (!state.micReady) {
            WarningBanner(
                hebrew(
                    "ההאזנה אינה זמינה כרגע. אנדרואיד דורשת פתיחה של האפליקציה לאחר הפעלה מחדש או עדכון לפני שאפשר להאזין שוב.",
                    "Listening is unavailable right now. Android requires the app to be opened after a restart or an update before it can listen again.",
                )
            )
            VSpace(12)
            PrimaryButton(
                text = hebrew("החזר האזנה", "Restore listening"),
                onClick = { scope.launch { vm.rearm() } },
            )
        } else {
            Card {
                Text(
                    hebrew("ההאזנה מוכנה. המיקרופון מוקלט רק כשמאזינים בפועל.", "Listening is ready. The microphone records only while actually listening."),
                    color = WardenTextSecondary,
                    fontSize = 13.sp,
                )
            }
        }

        VSpace(24)
        SectionTitle(hebrew("הרשאות", "Permissions"))
        VSpace(10)

        Card {
            Column {
                KeyValueRow(
                    hebrew("מיקום ברקע", "Background location"),
                    yesNo(state.hasBackgroundLocation),
                )
                VSpace(8)
                KeyValueRow(
                    hebrew("גישת מדיניות התראות", "Notification policy access"),
                    yesNo(state.hasNotificationPolicy),
                )
                VSpace(8)
                KeyValueRow(
                    hebrew("פטור מסוללה", "Battery exemption"),
                    yesNo(state.batteryExempt),
                )
                VSpace(8)
                KeyValueRow(
                    hebrew("האזנה לשיחות", "Call listening"),
                    yesNo(state.callCapture),
                )
            }
        }

        if (!state.callCapture) {
            VSpace(12)
            PrimaryButton(
                text = hebrew("הפעל האזנה לשיחות", "Enable call listening"),
                onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
            )
            VSpace(6)
            Text(
                hebrew(
                    "אם המתג אפור: פרטי האפליקציה → ⋮ → אפשר הגדרות מוגבלות.",
                    "If the toggle is greyed out: App info → ⋮ → Allow restricted settings.",
                ),
                color = WardenTextSecondary,
                fontSize = 12.sp,
            )
        }

        VSpace(20)
        PrimaryButton(
            text = hebrew("פתח הגדרה מחדש", "Re-run setup"),
            onClick = onOpenSetup,
        )

        VSpace(28)
    }

    // Also on the child's phone. An out-of-date client there is one whose monitoring
    // behaviour is not the behaviour being tested — and this is the screen a child opens
    // when something already looks wrong, so it is a good place to catch it.
    UpdatePrompt()
}

private fun yesNo(value: Boolean): String = if (value) "✓" else "—"

private fun describeLink(link: LinkState): String = when (link) {
    is LinkState.Connected -> "✓"
    LinkState.Connecting -> "מתחבר…"
    is LinkState.Backoff -> "מנסה שוב…"
    is LinkState.Fatal -> "נעצר"
    LinkState.Idle -> "—"
}
