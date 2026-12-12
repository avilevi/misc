package com.warden.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.warden.wear.link.WatchLinker

/**
 * What a watch shows before it has been given a session.
 *
 * There is no login screen here on purpose: typing an email and password on a watch is
 * the wrong interaction, and the phone already holds the credential that can authorise
 * this. The one thing this screen has to do is tell the person where to tap on the phone.
 */
@Composable
fun LinkScreen() {
    val state by WatchLinker.state.collectAsState()

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            tr("קישור Warden", "Link Warden"),
            color = WearTextPrimary,
            style = MaterialTheme.typography.title2,
            textAlign = TextAlign.Center,
        )

        when (val current = state) {
            is WatchLinker.State.Linking -> {
                Text(
                    tr("מקשר…", "Linking…"),
                    color = WearAccent,
                    style = MaterialTheme.typography.body1,
                    textAlign = TextAlign.Center,
                )
            }

            is WatchLinker.State.Failed -> {
                Text(
                    tr("הקישור נכשל", "Linking failed"),
                    color = WearDanger,
                    style = MaterialTheme.typography.body1,
                    textAlign = TextAlign.Center,
                )
                Text(
                    current.reason,
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                )
                Text(
                    tr(
                        "שלחו את ההגדרות שוב מהטלפון.",
                        "Send the settings again from the phone.",
                    ),
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }

            else -> {
                Text(
                    tr(
                        "פתחו את Warden בטלפון → הגדרות → שליחת הגדרות לשעון.",
                        "Open Warden on your phone → Settings → Send settings to the watch.",
                    ),
                    color = WearTextPrimary,
                    style = MaterialTheme.typography.body1,
                    textAlign = TextAlign.Center,
                )
                Text(
                    tr(
                        "השאירו את השעון ליד הטלפון.",
                        "Keep the watch near the phone.",
                    ),
                    color = WearTextSecondary,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
