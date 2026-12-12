package com.warden.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.warden.AppShare
import com.warden.ui.components.Card
import com.warden.ui.components.ErrorText
import com.warden.ui.components.KeyValueRow
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.SecondaryButton
import com.warden.ui.components.VSpace
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenOnline
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import com.warden.ui.theme.WardenWarning
import com.warden.viewmodel.ChildPairViewModel
import com.warden.viewmodel.ParentPairViewModel

// ═══════════════════════════════════════════════════════════════════════════════
// Parent side — show a code, wait for the child to redeem it.
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
fun ParentPairScreen(
    onPaired: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val vm: ParentPairViewModel = viewModel()
    val state by vm.state.collectAsState()

    // Codes are single-use and short-lived, so one is minted on arrival. A persisted
    // code would just be an expired code most of the time.
    LaunchedEffect(Unit) { vm.createCode() }

    LaunchedEffect(state.status) {
        if (state.status == "redeemed") {
            kotlinx.coroutines.delay(900)
            onPaired()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(Dimens.screenPadding),
    ) {
        VSpace(40)
        Text(
            hebrew("הוספת מכשיר", "Add a device"),
            color = WardenTextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(6)
        Text(
            hebrew(
                "פתחו את Warden בטלפון של הילד, בחרו \"זה הטלפון של הילד\", והקלידו את הקוד.",
                "Open Warden on your child's phone, choose \"This is my child's phone\", and type the code.",
            ),
            color = WardenTextSecondary,
            fontSize = 14.sp,
        )

        VSpace(32)

        Card {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    hebrew("הקוד", "Code"),
                    color = WardenTextSecondary,
                    fontSize = 13.sp,
                )
                VSpace(10)
                Text(
                    text = state.code ?: "• • • •  • • • •",
                    color = WardenAccent,
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    letterSpacing = 4.sp,
                )
                VSpace(12)

                when (state.status) {
                    "pending" -> Text(
                        hebrew("ממתין לטלפון של הילד…", "Waiting for the child's phone…"),
                        color = WardenTextSecondary,
                        fontSize = 13.sp,
                    )

                    "redeemed" -> Text(
                        hebrew("צומד! ✓", "Paired! ✓"),
                        color = WardenOnline,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )

                    "expired" -> Text(
                        hebrew("פג תוקף — נסו שוב", "Expired — generate a new one"),
                        color = WardenWarning,
                        fontSize = 13.sp,
                    )
                }
            }
        }

        VSpace(16)
        ErrorText(state.error)

        VSpace(16)
        Card {
            Column {
                KeyValueRow(
                    hebrew("בתוקף עד", "Valid until"),
                    formatTime(state.expiresAt),
                )
            }
        }

        // Offered here rather than only in Settings because this is the screen where the
        // problem actually appears: the parent is holding a code and now has to get the
        // app onto another phone. Sending the link and the code together means the other
        // end needs nothing else.
        if (state.code != null) {
            VSpace(16)
            PrimaryButton(
                text = hebrew("שלח קישור וקוד", "Send link and code"),
                onClick = { AppShare.share(ctx, state.code) },
            )
        }

        VSpace(12)
        SecondaryButton(
            text = hebrew("קוד חדש", "Generate a new code"),
            onClick = { vm.createCode() },
        )

        VSpace(10)
        Text(
            hebrew(
                "הקוד חד-פעמי ופג כעבור 15 דקות.",
                "The code is single-use and expires after 15 minutes.",
            ),
            color = WardenTextSecondary,
            fontSize = 12.sp,
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Child side — enter the code.
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
fun ChildPairScreen(
    onPaired: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: ChildPairViewModel = viewModel()
    val state by vm.state.collectAsState()

    LaunchedEffect(state.done) {
        if (state.done) onPaired()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(Dimens.screenPadding),
    ) {
        VSpace(40)
        Text(
            hebrew("צימוד המכשיר", "Pair this device"),
            color = WardenTextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(6)
        Text(
            hebrew(
                "באפליקציה של ההורה: \"הוספת מכשיר\", ואז הקלידו כאן את הקוד שמופיע שם.",
                "In the parent's app: \"Add a device\", then type the code shown there.",
            ),
            color = WardenTextSecondary,
            fontSize = 14.sp,
        )

        VSpace(32)

        WardenField(
            value = state.code,
            onValueChange = vm::setCode,
            label = hebrew("קוד", "Code"),
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
        )

        VSpace(16)
        ErrorText(state.error)

        VSpace(20)
        PrimaryButton(
            text = hebrew("צימוד", "Pair"),
            onClick = vm::redeem,
            loading = state.isLoading,
        )

        VSpace(24)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(WardenWarning.copy(alpha = 0.12f))
                .padding(14.dp),
        ) {
            Text(
                hebrew(
                    "בשלב הבא תתבקשו לאשר הרשאות. האחרונה שבהן חייבת להתבצע כשהמסך פתוח — זו ההזדמנות היחידה שאנדרואיד נותנת לאפליקציה לקבל גישה למיקרופון ברקע.",
                    "Next you will be asked to grant permissions. The last one must happen with the screen open — it is the only chance Android gives an app to hold background microphone access.",
                ),
                color = WardenWarning,
                fontSize = 12.sp,
            )
        }
    }
}

private fun formatTime(epochMs: Long): String {
    if (epochMs <= 0) return "—"
    val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
    return fmt.format(java.util.Date(epochMs))
}
