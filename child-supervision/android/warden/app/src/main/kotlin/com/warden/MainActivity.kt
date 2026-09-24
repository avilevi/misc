package com.warden

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.warden.service.MonitorController
import com.warden.service.ServiceState
import com.warden.ui.LocalLanguage
import com.warden.ui.NavGraph
import com.warden.ui.theme.WardenTheme
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * The single Activity. Both roles live here; the navigation graph branches on the role
 * chosen during onboarding.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Required before Compose can receive WindowInsets.ime, and the manifest's
        // adjustNothing is the other half of that pair.
        enableEdgeToEdge()

        setContent {
            val language by Prefs.observeLanguage(this).collectAsState(initial = "he")

            LaunchedEffect(language) {
                val applied = runCatching { runBlocking { Prefs.getLanguage(this@MainActivity) } }
                    .getOrDefault("he")
                if (language != applied) {
                    applyLocale(language)
                    recreate()
                }
            }

            CompositionLocalProvider(
                LocalLanguage provides language,
                LocalLayoutDirection provides
                    if (language == "he") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WardenTheme {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        // Insets go on the ROOT only — putting imePadding on individual
                        // screens is how you get double padding on some and none on
                        // others. Same rule as NovaLife.
                        NavGraph(
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .imePadding(),
                        )
                    }
                }
            }
        }
    }

    /**
     * Re-arm the microphone while an Activity is visible.
     *
     * This is the free half of the re-arm story: any time the child happens to open
     * Warden — to check something, or because they tapped the notification — the
     * service gets its microphone type back automatically, with no extra tap.
     *
     * onStart rather than onCreate so returning from a Settings detour also counts.
     */
    override fun onStart() {
        super.onStart()

        if (Prefs.roleBlocking(this) != Prefs.ROLE_CHILD) return
        if (!ServiceState.isArmed(this)) return

        if (!ServiceState.isMicReady(this)) {
            Log.i(TAG, "visible — attempting to restore microphone capability")
            MonitorController.rearmFull(this)
        }
    }

    private fun applyLocale(language: String) {
        val locale = Locale(language)
        Locale.setDefault(locale)

        val config = Configuration(resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        @Suppress("DEPRECATION")
        resources.updateConfiguration(config, resources.displayMetrics)
    }

    override fun attachBaseContext(newBase: Context) {
        // The saved language has to be applied before the first frame or the app opens
        // in the wrong direction and re-lays itself out visibly.
        val language = runCatching { runBlocking { Prefs.getLanguage(newBase) } }.getOrDefault("he")
        val locale = Locale(language)
        val config = Configuration(newBase.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
