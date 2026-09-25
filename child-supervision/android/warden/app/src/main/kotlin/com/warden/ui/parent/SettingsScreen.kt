package com.warden.ui.parent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.warden.AppShare
import com.warden.BuildConfig
import com.warden.Prefs
import com.warden.ui.components.Card
import com.warden.ui.components.KeyValueRow
import com.warden.ui.components.PrimaryButton
import com.warden.ui.components.SecondaryButton
import com.warden.ui.components.SectionTitle
import com.warden.ui.components.UpdatePrompt
import com.warden.ui.components.VSpace
import com.warden.ui.hebrew
import com.warden.ui.onboarding.WardenField
import com.warden.ui.theme.Dimens
import com.warden.ui.theme.WardenTextPrimary
import com.warden.ui.theme.WardenTextSecondary
import kotlinx.coroutines.runBlocking

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onSignedOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val email by Prefs.observeAccountEmail(ctx).collectAsState(initial = null)
    val language by Prefs.observeLanguage(ctx).collectAsState(initial = "he")

    var serverUrl by remember {
        mutableStateOf(runCatching { runBlocking { Prefs.getServerUrl(ctx) } }.getOrDefault(""))
    }

    // Incremented by the button below; UpdatePrompt re-checks whenever it changes.
    var manualCheck by remember { mutableIntStateOf(0) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Dimens.screenPadding),
    ) {
        VSpace(28)
        Text(
            hebrew("הגדרות", "Settings"),
            color = WardenTextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )

        VSpace(24)
        SectionTitle(hebrew("חשבון", "Account"))
        VSpace(10)
        Card {
            Column {
                KeyValueRow(hebrew("אימייל", "Email"), email ?: "—")
                VSpace(8)
                KeyValueRow(hebrew("גרסה", "Version"), BuildConfig.VERSION_NAME)
                VSpace(12)
                SecondaryButton(
                    text = hebrew("בדיקת עדכונים", "Check for updates"),
                    onClick = { manualCheck++ },
                )
            }
        }

        VSpace(20)
        SectionTitle(hebrew("האפליקציה", "The app"))
        VSpace(10)
        Card {
            Column {
                Text(
                    hebrew(
                        "שליחת קישור ההורדה לטלפון נוסף — של ההורה השני, או של הילד.",
                        "Send the download link to another phone — the other parent's, or the child's.",
                    ),
                    color = WardenTextSecondary,
                    fontSize = 13.sp,
                )
                VSpace(12)
                PrimaryButton(
                    text = hebrew("שיתוף קישור ההורדה", "Share the download link"),
                    onClick = { AppShare.share(ctx) },
                )
                VSpace(8)
                SecondaryButton(
                    text = hebrew("העתקה ללוח", "Copy to clipboard"),
                    onClick = { AppShare.copyLink(ctx) },
                )
            }
        }

        VSpace(20)
        SectionTitle(hebrew("שרת", "Server"))
        VSpace(10)
        Card {
            Column {
                WardenField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = hebrew("כתובת השרת", "Server URL"),
                )
                VSpace(10)
                SecondaryButton(
                    text = hebrew("שמור", "Save"),
                    onClick = {
                        kotlinx.coroutines.runBlocking { Prefs.setServerUrl(ctx, serverUrl) }
                    },
                )
                VSpace(8)
                Text(
                    hebrew(
                        "שינוי הכתובת מחייב התחברות מחדש.",
                        "Changing the address requires signing in again.",
                    ),
                    color = WardenTextSecondary,
                    fontSize = 12.sp,
                )
            }
        }

        VSpace(20)
        SectionTitle(hebrew("שפה", "Language"))
        VSpace(10)
        Card {
            Column {
                SecondaryButton(
                    text = if (language == "he") "English" else "עברית",
                    onClick = {
                        val next = if (language == "he") "en" else "he"
                        kotlinx.coroutines.runBlocking { Prefs.setLanguage(ctx, next) }
                    },
                )
            }
        }

        VSpace(24)
        PrimaryButton(
            text = hebrew("התנתקות", "Sign out"),
            onClick = {
                com.warden.ParentSession.stop()
                kotlinx.coroutines.runBlocking { Prefs.clearAll(ctx) }
                onSignedOut()
            },
        )

        VSpace(10)
        TextButton(onClick = onBack) {
            Text(hebrew("חזרה", "Back"), color = WardenTextSecondary, fontSize = 13.sp)
        }

        VSpace(28)
    }

    // Checking here as well as on launch, so a parent can pull an update deliberately
    // rather than waiting to be offered one.
    UpdatePrompt(manualCheckKey = manualCheck)
}
