package com.warden.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.warden.ui.components.VSpace
import com.warden.ui.hebrew
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenSurface
import com.warden.ui.theme.WardenAccent
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary

/**
 * The first screen. One APK serves both roles, so this is where they diverge.
 *
 * The child option deliberately does not say "log in". A child device has no account and
 * cannot sign in — it pairs, using a code the parent reads off their own phone. Wording
 * it as a login would imply the child has credentials, which is both untrue and a worse
 * security story.
 */
@Composable
fun RolePickScreen(
    onPickParent: () -> Unit,
    onPickChild: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(Dimens.screenPadding),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "Warden",
            color = WardenAccent,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
        )
        VSpace(6)
        Text(
            hebrew("בקרת הורים", "Parental supervision"),
            color = WardenTextSecondary,
            fontSize = 15.sp,
        )

        VSpace(36)

        RoleCard(
            title = hebrew("זה הטלפון שלי", "This is my phone"),
            body = hebrew(
                "צפייה במיקום, שליטה בצלצול ובהאזנה של המכשירים במשפחה.",
                "See location, and control the ringer and listening for devices in the family.",
            ),
            onClick = onPickParent,
        )

        VSpace(12)

        RoleCard(
            title = hebrew("זה הטלפון של הילד", "This is my child's phone"),
            body = hebrew(
                "נדרש קוד בן 8 תווים מהאפליקציה בהורה. אין צורך בחשבון.",
                "Needs an 8-character code from the parent's app. No account required.",
            ),
            onClick = onPickChild,
        )

        VSpace(28)

        Text(
            hebrew(
                "המכשיר יראה התראה קבועה כל עוד הניטור פעיל. זו דרישה של אנדרואיד ואי אפשר להסתיר אותה.",
                "This device shows a permanent notification while monitoring is on. Android requires it and it cannot be hidden.",
            ),
            color = WardenTextSecondary,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun RoleCard(
    title: String,
    body: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.cardRadius))
            .background(WardenSurface)
            .clickable(onClick = onClick)
            .padding(Dimens.cardPadding),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(WardenAccent),
            )
            Column(modifier = Modifier.padding(start = 14.dp)) {
                Text(title, color = WardenTextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                VSpace(4)
                Text(body, color = WardenTextSecondary, fontSize = 13.sp)
            }
        }
    }
}
