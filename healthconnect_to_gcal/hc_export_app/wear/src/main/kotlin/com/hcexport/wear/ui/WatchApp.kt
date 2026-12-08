package com.hcexport.wear.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.hcexport.shared.DEVICE_PHONE
import com.hcexport.shared.Snapshot
import com.hcexport.wear.live.WatchLiveSync

data class WatchJoinRequest(
    val date: String,
    val typeKey: String,
    val nonce: Long,
)

/**
 * The watch app's navigation.
 *
 * The start destination is the four-widget pager. Entries open their own
 * swipeable detail screens, classes open the booking screen, and the live
 * workout keeps its full-screen route. A workout started on the phone still
 * pulls the watch straight into the live screen.
 */
@Composable
fun WatchApp(
    snapshot: Snapshot?,
    refreshing: Boolean,
    joinRequest: WatchJoinRequest?,
    ambient: Boolean = false,
    onJoinHandled: () -> Unit,
    onRefresh: () -> Unit,
) {
    val nav = rememberNavController()

    // A workout started on the phone while the watch is on screen: join it.
    val remote by WatchLiveSync.remote.collectAsState()
    val backStack by nav.currentBackStackEntryAsState()
    var autoJoined by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(joinRequest?.nonce) {
        val request = joinRequest ?: return@LaunchedEffect
        val current = remote
        if (current != null && current.date == request.date &&
            current.typeKey == request.typeKey && WatchLiveSync.isClosed(current)
        ) {
            onJoinHandled()
            return@LaunchedEffect
        }
        autoJoined = current?.sessionId
        nav.navigate("live/${request.date}/${request.typeKey}?join=true")
        onJoinHandled()
    }
    LaunchedEffect(remote?.sessionId, remote?.updatedAt, remote?.open) {
        val session = remote ?: return@LaunchedEffect
        if (!session.open || session.origin != DEVICE_PHONE) return@LaunchedEffect
        if (WatchLiveSync.isClosed(session)) return@LaunchedEffect
        if (WatchLiveSync.localActive) return@LaunchedEffect
        if (session.sessionId == autoJoined) return@LaunchedEffect
        if (System.currentTimeMillis() - session.updatedAt > 10 * 60_000L) {
            return@LaunchedEffect
        }
        if (backStack?.destination?.route.orEmpty().startsWith("live/")) {
            return@LaunchedEffect
        }
        autoJoined = session.sessionId
        nav.navigate("live/${session.date}/${session.typeKey}?join=true")
    }

    Box(Modifier.fillMaxSize().background(Obsidian)) {
        NavHost(navController = nav, startDestination = "home") {
            composable("home") {
                HomeScreen(
                    snapshot = snapshot,
                    refreshing = refreshing,
                    onJournal = { nav.navigate("journal") },
                    onWorkouts = { nav.navigate("workouts") },
                    onRecords = { nav.navigate("records") },
                    onSettings = { nav.navigate("settings") },
                    onRefresh = onRefresh,
                )
            }

            composable("journal") {
                JournalScreen(
                    snapshot = snapshot,
                    refreshing = refreshing,
                    onBack = { nav.popBackStack() },
                    onEntry = { date, key ->
                        nav.navigate("entry/$date/${Uri.encode(key)}")
                    },
                    onRefresh = onRefresh,
                )
            }

            composable("workouts") {
                WorkoutsScreen(
                    snapshot = snapshot,
                    refreshing = refreshing,
                    onBack = { nav.popBackStack() },
                    onEntry = { date, key ->
                        nav.navigate("entry/$date/${Uri.encode(key)}")
                    },
                    onRefresh = onRefresh,
                )
            }

            composable("records") {
                RecordsScreen(
                    snapshot = snapshot,
                    refreshing = refreshing,
                    onBack = { nav.popBackStack() },
                    onRefresh = onRefresh,
                )
            }

            composable("settings") {
                SettingsScreen(
                    snapshot = snapshot,
                    refreshing = refreshing,
                    onBack = { nav.popBackStack() },
                    onRefresh = onRefresh,
                )
            }

            composable(
                route = "entry/{date}/{key}",
                arguments = listOf(
                    navArgument("date") { type = NavType.StringType },
                    navArgument("key") { type = NavType.StringType },
                ),
            ) { entry ->
                EntryDetailScreen(
                    snapshot = snapshot,
                    date = entry.arguments?.getString("date").orEmpty(),
                    entryKey = entry.arguments?.getString("key").orEmpty(),
                    onBack = { nav.popBackStack() },
                    onClass = { date, source, classId ->
                        nav.navigate("class/$date/$source/$classId")
                    },
                    onStartLive = { date, typeKey ->
                        nav.navigate("live/$date/$typeKey")
                    },
                )
            }

            composable(
                route = "class/{date}/{source}/{id}",
                arguments = listOf(
                    navArgument("date") { type = NavType.StringType },
                    navArgument("source") { type = NavType.StringType },
                    navArgument("id") { type = NavType.LongType },
                ),
            ) { entry ->
                ClassDetailScreen(
                    snapshot = snapshot,
                    date = entry.arguments?.getString("date").orEmpty(),
                    source = entry.arguments?.getString("source").orEmpty(),
                    classId = entry.arguments?.getLong("id") ?: 0L,
                    onBack = { nav.popBackStack() },
                )
            }

            composable(
                route = "live/{date}/{typeKey}?join={join}",
                arguments = listOf(
                    navArgument("date") { type = NavType.StringType },
                    navArgument("typeKey") { type = NavType.StringType },
                    navArgument("join") { type = NavType.BoolType; defaultValue = false },
                ),
            ) { entry ->
                LiveScreen(
                    snapshot = snapshot,
                    date = entry.arguments?.getString("date").orEmpty(),
                    typeKey = entry.arguments?.getString("typeKey").orEmpty(),
                    join = entry.arguments?.getBoolean("join") ?: false,
                    ambient = ambient,
                    onExit = { nav.popBackStack() },
                    onRefresh = onRefresh,
                )
            }
        }
    }
}
