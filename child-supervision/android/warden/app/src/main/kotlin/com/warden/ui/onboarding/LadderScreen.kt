package com.warden.ui.onboarding

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.child.PermissionLadder
import com.warden.child.StepAction
import com.warden.ui.components.Card
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.SecondaryButton
import com.warden.ui.components.VSpace
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenBg
import com.warden.ui.theme.WardenOnline
import com.warden.ui.theme.WardenSurfaceAlt
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.ui.theme.WardenWarning
import com.warden.viewmodel.LadderViewModel

/**
 * The permission ladder.
 *
 * Every step is re-evaluated from scratch on resume, which is what makes the four
 * Settings detours work: the user leaves for a permission page, comes back, and the
 * list recomputes. No callback to miss, no state machine to keep in sync.
 */
@Composable
fun LadderScreen(
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val vm: LadderViewModel = viewModel()
    val state by vm.state.collectAsState()

    // Shown when a runtime request no longer routes anywhere — after a denial on API
    // 30+, requesting ACCESS_BACKGROUND_LOCATION stops opening the settings page, and
    // the user has to be sent to app details by hand.
    var needsSettingsFallback by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        // A "denied" result with no rationale left means the system will no longer show
        // the dialog — the only remaining route is app settings.
        needsSettingsFallback = denied.any { permission ->
            !ActivityCompat.shouldShowRequestPermissionRationale(
                (ctx as? android.app.Activity) ?: return@any false,
                permission,
            )
        }
        vm.refresh()
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        vm.refresh()
    }

    // Recompute on every resume: this is the mechanism, not a nicety.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Dimens.screenPadding),
    ) {
        VSpace(32)
        Text(
            hebrew("הגדרת הניטור", "Set up monitoring"),
            color = WardenTextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(6)
        Text(
            hebrew(
                "כל שלב נדרש כדי שהניטור יעבוד. אפשר לחזור אחורה בכל שלב.",
                "Each step is needed for monitoring to work. You can come back to any of them.",
            ),
            color = WardenTextSecondary,
            fontSize = 14.sp,
        )

        VSpace(24)

        state.steps.forEachIndexed { index, view ->
            val step = view.step
            StepCard(
                index = index + 1,
                title = hebrew(step.titleHe, step.titleEn),
                rationale = hebrew(step.rationaleHe, step.rationaleEn),
                satisfied = view.satisfied,
                optional = !step.isRequired,
                isFinalStep = step.action is StepAction.EnableMonitoring,
                busy = state.busy && step.action is StepAction.EnableMonitoring,
                onClick = {
                    when (val action = step.action) {
                        is StepAction.Runtime -> permissionLauncher.launch(action.permissions.toTypedArray())

                        is StepAction.Settings -> {
                            if (step.id == "oem_autostart") vm.markAutostartSeen()
                            runCatching { settingsLauncher.launch(action.intent) }
                                .onFailure {
                                    // Some OEMs expose a component that resolves but then
                                    // refuses to start. App details always works.
                                    settingsLauncher.launch(PermissionLadder.appDetailsIntent(ctx))
                                }
                        }

                        StepAction.EnableMonitoring -> vm.enableMonitoring { onDone() }
                    }
                },
            )
            VSpace(10)
        }

        if (needsSettingsFallback) {
            VSpace(4)
            Card {
                Column {
                    Text(
                        hebrew(
                            "אם ההרשאה לא מופיעה יותר בחלון — צריך לאשר אותה ידנית במסך ההגדרות של האפליקציה.",
                            "If the permission no longer appears in a dialog, it has to be granted by hand on the app's settings page.",
                        ),
                        color = WardenWarning,
                        fontSize = 13.sp,
                    )
                    VSpace(10)
                    SecondaryButton(
                        text = hebrew("פתח הגדרות אפליקציה", "Open app settings"),
                        onClick = { settingsLauncher.launch(PermissionLadder.appDetailsIntent(ctx)) },
                    )
                }
            }
        }

        VSpace(28)
    }
}

@Composable
private fun StepCard(
    index: Int,
    title: String,
    rationale: String,
    satisfied: Boolean,
    optional: Boolean,
    isFinalStep: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val background = if (isFinalStep && !satisfied) WardenAccent.copy(alpha = 0.14f) else WardenSurfaceAlt

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.cardRadius))
            .background(background)
            // A satisfied step stays tappable: permissions can be revoked later, and a
            // parent re-running the ladder should be able to see and fix that.
            .clickable(enabled = !busy, onClick = onClick)
            .padding(Dimens.cardPadding),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (satisfied) WardenOnline else WardenSurfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (satisfied) "✓" else index.toString(),
                    color = if (satisfied) WardenBg else WardenTextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            Column(modifier = Modifier.padding(start = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        color = WardenTextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (optional && !satisfied) {
                        Text(
                            "  " + hebrew("(מומלץ)", "(recommended)"),
                            color = WardenTextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                }
                VSpace(4)
                Text(rationale, color = WardenTextSecondary, fontSize = 12.sp)

                if (isFinalStep && !satisfied) {
                    VSpace(12)
                    PrimaryButton(
                        text = hebrew("הפעל ניטור", "Enable monitoring"),
                        onClick = onClick,
                        loading = busy,
                    )
                }
            }
        }
    }
}
