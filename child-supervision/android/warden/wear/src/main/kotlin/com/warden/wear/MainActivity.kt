package com.warden.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import com.warden.Prefs
import com.warden.wear.link.WatchLinker
import com.warden.wear.session.WatchSession
import com.warden.wear.ui.LinkScreen
import com.warden.wear.ui.LoadingScreen
import com.warden.wear.ui.LocalLanguage
import com.warden.wear.ui.WardenWearTheme
import com.warden.wear.ui.WearBg
import com.warden.wear.ui.WearNavGraph
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * One Activity. Three possible roots: the link instructions, the children list, or the
 * screens behind a child.
 *
 * The root is chosen from stored session state rather than a role picker — a watch is
 * parent-only, and it has exactly one way to be set up (the phone sends it a config).
 */
class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The listening notification and the link prompt are both notifications. On a
        // watch that permission is not obvious, so it is asked for on first open rather
        // than leaving the cards silently missing.
        askForNotifications()

        setContent {
            val language by Prefs.observeLanguage(this).collectAsState(initial = Lang.code)

            LaunchedEffect(language) { Lang.code = language }

            CompositionLocalProvider(
                LocalLanguage provides language,
                LocalLayoutDirection provides
                    if (language == "he") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WardenWearTheme {
                    Box(modifier = Modifier.fillMaxSize().background(WearBg)) {
                        Root()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()

        WatchLinker.start(this)

        // A parent's socket does not survive the app being closed, so coming back has to
        // rebuild it rather than assume it is still there. onResume does the whole job —
        // starting from nothing, or refreshing and reconnecting a stopped socket — and
        // calling start() here as well would only make it reconnect twice.
        if (Prefs.accessTokenBlocking(this) != null) {
            WatchSession.onResume(this)
        }
    }

    override fun onStop() {
        // If a session is live the foreground service keeps the socket; otherwise the
        // socket is only useful while someone is looking, and a watch battery is small.
        WatchSession.onAppBackgrounded()
        super.onStop()
    }

    @Composable
    private fun Root() {
        val ctx = this@MainActivity

        // null while the first DataStore read is in flight. Rendering the link screen
        // before knowing would flash it on every cold start of a linked watch.
        var linked by remember { mutableStateOf<Boolean?>(null) }

        LaunchedEffect(Unit) {
            Prefs.observeHasParentSession(ctx).collect { linked = it }
        }

        // Linking happens in the Application, not here, so the root may switch while the
        // Activity is already composed. Start the session the moment there is one.
        LaunchedEffect(linked) {
            if (linked == true) WatchSession.start(ctx)
        }

        when (linked) {
            null -> LoadingScreen()
            false -> LinkScreen()
            true -> WearNavGraph()
        }
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * Apply the stored language before the first frame.
     *
     * Deliberately not `LocaleManager`: it restarts the Activity, and an Activity that
     * restarts on a value it read back from the system is a restart loop waiting to
     * happen. This is the same approach the parking watch app settled on.
     */
    override fun attachBaseContext(newBase: Context) {
        val language = runCatching { runBlocking { Prefs.getLanguage(newBase) } }.getOrDefault("he")
        val locale = Locale(language)
        Locale.setDefault(locale)

        val config = Configuration(newBase.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }
}
