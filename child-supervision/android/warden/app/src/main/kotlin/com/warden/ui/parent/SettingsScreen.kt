package com.warden.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import com.warden.ParentSession
import com.warden.api.ApiClient
import com.warden.ui.components.StatusDot
import com.warden.ui.theme.WardenDanger
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import com.warden.ui.theme.WardenAccent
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

    val displayName by Prefs.observeAccountName(ctx).collectAsState(initial = null)
    val members by ParentSession.devices.collectAsState()

    var nameDraft by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var nameError by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()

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
                KeyValueRow(
                    hebrew("השם שלי", "My name"),
                    displayName?.takeIf { it.isNotBlank() } ?: hebrew("לא הוגדר", "not set"),
                )
                VSpace(8)
                KeyValueRow(hebrew("אימייל", "Email"), email ?: "—")
                VSpace(8)
                KeyValueRow(hebrew("גרסה", "Version"), BuildConfig.VERSION_NAME)
                VSpace(12)
                SecondaryButton(
                    text = hebrew("שנה את השם שלי", "Change my name"),
                    onClick = { nameDraft = displayName.orEmpty() },
                )
                VSpace(8)
                SecondaryButton(
                    text = hebrew("בדיקת עדכונים", "Check for updates"),
                    onClick = { manualCheck++ },
                )
            }
        }

        VSpace(24)
        SectionTitle(hebrew("בני המשפחה", "Family members"))
        VSpace(10)
        Card {
            Column {
                // Everyone with a device in this family, named where a name has been
                // given. The server's list is the source: another parent's name is set on
                // their own phone, not here.
                members.forEach { member ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(member.online)
                            Text(
                                // A parent device's label is its phone model, which is
                                // nobody's name. Every parent device in a family shares
                                // one account, so the account's own name is the right
                                // thing to show for those rows.
                                "  " + if (member.isChild) {
                                    member.label
                                } else {
                                    displayName?.takeIf { it.isNotBlank() } ?: email ?: member.label
                                },
                                color = WardenTextPrimary,
                                fontSize = 14.sp,
                            )
                        }
                        Text(
                            if (member.isChild) hebrew("ילד", "child") else hebrew("הורה", "parent"),
                            color = WardenTextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                }

                if (members.isEmpty()) {
                    Text(
                        hebrew("אין עדיין מכשירים.", "No devices yet."),
                        color = WardenTextSecondary,
                        fontSize = 13.sp,
                    )
                }

                VSpace(10)
                Text(
                    hebrew(
                        "שם של מכשיר משתנה מהמסך של אותו מכשיר. הורים אחרים משנים את שמם בעצמם.",
                        "A device's name is changed from that device's own screen. Other parents rename themselves.",
                    ),
                    color = WardenTextSecondary,
                    fontSize = 12.sp,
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
        SectionTitle(hebrew("שעון Wear OS", "Wear OS watch"))
        VSpace(10)
        WatchSettingsCard()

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
                // The session only. Wiping everything took the server address and the
                // language with it, so a self-hosted family signed back in to the
                // default server and an app in the wrong language.
                kotlinx.coroutines.runBlocking { Prefs.clearSession(ctx) }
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

    nameDraft?.let { draft ->
        AlertDialog(
            onDismissRequest = { if (!saving) nameDraft = null },
            title = { Text(hebrew("השם שלי", "My name")) },
            text = {
                Column {
                    Text(
                        hebrew(
                            "איך תופיע לבני המשפחה האחרים. אפשר להשאיר ריק כדי להסתיר.",
                            "How you appear to the rest of the family. Leave it empty to go by your email.",
                        ),
                        color = WardenTextSecondary,
                        fontSize = 12.sp,
                    )
                    VSpace(12)
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { nameDraft = it.take(80) },
                        singleLine = true,
                    )
                    nameError?.let {
                        VSpace(8)
                        Text(it, color = WardenDanger, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        saving = true
                        nameError = null
                        scope.launch {
                            runCatching {
                                val updated = ApiClient.get(ctx).updateProfile(draft)
                                Prefs.setAccountName(ctx, updated.displayName)
                            }.onFailure { nameError = it.message ?: "failed" }
                            saving = false
                            nameDraft = null
                        }
                    },
                ) {
                    Text(hebrew("שמור", "Save"), color = WardenAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { nameDraft = null }) {
                    Text(hebrew("ביטול", "Cancel"), color = WardenTextSecondary)
                }
            },
        )
    }
}
