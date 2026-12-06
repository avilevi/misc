package com.avilevi.scanner

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.avilevi.scanner.ui.AppNavigation
import com.avilevi.scanner.ui.Nav
import com.avilevi.scanner.ui.Screen
import com.avilevi.scanner.ui.theme.LocalScannerColors
import com.avilevi.scanner.ui.theme.ScannerTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            var dark by remember { mutableStateOf(true) }
            LaunchedEffect(Unit) { dark = Prefs.isDark(this@MainActivity) }

            ScannerTheme(dark = dark) {
                val colors = LocalScannerColors.current

                // A hand-rolled back stack, as in the reference projects, rather than
                // navigation-compose: every destination carries its own arguments, so there
                // is no route table to keep in step and nothing to serialise.
                //
                // The list is state here; what a navigation *does* to it lives in `Nav`, so
                // the rules are testable without a device. See NavTest.
                val stack = remember { mutableStateListOf<Screen>(Screen.Library) }
                val onSetStack: (List<Screen>) -> Unit = { next ->
                    stack.clear()
                    stack.addAll(next)
                }

                BackHandler(enabled = stack.size > 1) {
                    onSetStack(Nav.pop(stack))
                }

                AppNavigation(
                    stack = stack,
                    onSetStack = onSetStack,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.bg)
                        .statusBarsPadding()
                        .navigationBarsPadding(),
                )
            }
        }
    }
}
