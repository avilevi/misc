package com.avilevi.scanner.ui

import android.app.Application
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.avilevi.scanner.ui.capture.CaptureScreen
import com.avilevi.scanner.ui.document.DocumentScreen
import com.avilevi.scanner.ui.edit.EditScreen
import com.avilevi.scanner.ui.library.LibraryScreen

/**
 * Where the app is.
 *
 * A sealed interface rather than an enum, because every screen past the library is *about*
 * something — a document, a page — and threading that through a side channel would let the
 * back stack and the arguments disagree. Here they cannot: the destination carries its own
 * arguments, so going back to a document re-reads the document it came from.
 */
sealed interface Screen {
    data object Library : Screen
    data class Document(val docId: Long) : Screen

    /** The camera, adding a page to [docId]. */
    data class Capture(val docId: Long) : Screen

    /** Crop, rotate and enhance one page. */
    data class Edit(val docId: Long, val page: String) : Screen
}

/**
 * Builds a ViewModel that needs constructor arguments.
 *
 * There is no DI framework in this app, and the alternative for a ViewModel that takes an
 * id is a factory object per screen. This is the factory, once, for all of them.
 */
inline fun <reified T : ViewModel> vmFactory(
    crossinline create: (Application) -> T,
): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as Application
        create(app)
    }
}

/**
 * Whether this destination is further "in" than the one before it, so the transition knows
 * which way to slide. The library is the root; everything else is a step in.
 */
private fun depth(screen: Screen): Int = when (screen) {
    is Screen.Library -> 0
    is Screen.Document -> 1
    is Screen.Capture -> 2
    is Screen.Edit -> 3
}

/**
 * Renders the top of [stack], and hands every navigation decision to [Nav].
 *
 * The stack is passed in whole rather than as a single destination plus callbacks, so that
 * `Nav` — which is where the rules live, and where they are tested — is the only thing that
 * decides what a navigation does. An earlier version took `onNavigate` and `onReplace` and
 * made those decisions at each call site, which is how the camera ended up somewhere the
 * editor could pop back to.
 */
@Composable
fun AppNavigation(
    stack: List<Screen>,
    onSetStack: (List<Screen>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val current = stack.last()
    val back: () -> Unit = { onSetStack(Nav.pop(stack)) }

    AnimatedContent(
        targetState = current,
        modifier = modifier,
        transitionSpec = {
            if (depth(targetState) > depth(initialState)) {
                slideInHorizontally { it } togetherWith slideOutHorizontally { -it / 3 }
            } else {
                slideInHorizontally { -it } togetherWith slideOutHorizontally { it / 3 }
            }
        },
        label = "screen",
    ) { screen ->
        when (screen) {
            is Screen.Library -> LibraryScreen(
                onOpenDocument = { onSetStack(Nav.push(stack, Screen.Document(it))) },
                onNewScan = { doc -> onSetStack(Nav.newScan(doc.id)) },
                modifier = Modifier,
            )

            is Screen.Document -> DocumentScreen(
                docId = screen.docId,
                onBack = back,
                onAddPage = { onSetStack(Nav.push(stack, Screen.Capture(screen.docId))) },
                onEditPage = { onSetStack(Nav.push(stack, Screen.Edit(screen.docId, it))) },
            )

            is Screen.Capture -> CaptureScreen(
                docId = screen.docId,
                onBack = back,
                onPageCaptured = { onSetStack(Nav.afterCapture(stack, screen.docId, it)) },
            )

            is Screen.Edit -> EditScreen(
                docId = screen.docId,
                page = screen.page,
                onBack = back,
            )
        }
    }
}
