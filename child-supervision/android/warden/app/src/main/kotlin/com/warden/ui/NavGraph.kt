package com.warden.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.warden.ParentSession
import com.warden.Prefs
import com.warden.service.ServiceState
import com.warden.ui.child.ChildStatusScreen
import com.warden.ui.onboarding.ChildPairScreen
import com.warden.ui.onboarding.LadderScreen
import com.warden.ui.onboarding.LoginScreen
import com.warden.ui.onboarding.ParentPairScreen
import com.warden.ui.onboarding.RolePickScreen
import com.warden.ui.parent.DeviceDetailScreen
import com.warden.ui.parent.DeviceListScreen
import com.warden.ui.parent.ListenScreen
import com.warden.ui.parent.MapScreen
import com.warden.ui.parent.SettingsScreen
import kotlinx.coroutines.runBlocking

object Routes {
    const val ROLE_PICK = "rolePick"
    const val LOGIN = "login"
    const val CHILD_PAIR = "childPair"
    const val PARENT_PAIR = "parentPair"
    const val LADDER = "ladder"
    const val CHILD_STATUS = "childStatus"
    const val PARENT_DEVICES = "parentDevices"
    const val PARENT_MAP = "parentMap"
    const val PARENT_DEVICE = "parentDevice"
    const val PARENT_SETTINGS = "parentSettings"
    const val PARENT_LISTEN = "parentListen"

    fun map(deviceId: String) = "$PARENT_MAP/$deviceId"
    fun device(deviceId: String) = "$PARENT_DEVICE/$deviceId"
    fun listen(deviceId: String) = "$PARENT_LISTEN/$deviceId"
}

/**
 * One graph, two roles.
 *
 * The start destination is resolved once, from persisted state, so a child's phone
 * never briefly renders the parent's device list (or vice versa) while a redirect
 * settles.
 */
@Composable
fun NavGraph(
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    val ctx = LocalContext.current

    val startRoute = remember {
        val role = Prefs.roleBlocking(ctx)
        when {
            role == null -> Routes.ROLE_PICK

            role == Prefs.ROLE_PARENT ->
                if (Prefs.accessTokenBlocking(ctx).isNullOrBlank()) Routes.LOGIN else Routes.PARENT_DEVICES

            role == Prefs.ROLE_CHILD -> {
                val paired = !Prefs.deviceTokenBlocking(ctx).isNullOrBlank()
                when {
                    !paired -> Routes.CHILD_PAIR
                    // Paired but never armed — finish setup rather than showing a
                    // status screen for a service that isn't running.
                    !ServiceState.isArmed(ctx) -> Routes.LADDER
                    else -> Routes.CHILD_STATUS
                }
            }

            else -> Routes.ROLE_PICK
        }
    }

    fun go(route: String) {
        navController.navigate(route) {
            // Onboarding is not somewhere to come back to once it is done.
            popUpTo(startRoute) { inclusive = true }
            launchSingleTop = true
        }
    }

    NavHost(
        navController = navController,
        startDestination = startRoute,
        modifier = modifier,
    ) {
        // ── Onboarding ────────────────────────────────────────────────────────
        composable(Routes.ROLE_PICK) {
            RolePickScreen(
                onPickParent = {
                    runCatching { runBlocking { Prefs.setRole(ctx, Prefs.ROLE_PARENT) } }
                    go(Routes.LOGIN)
                },
                onPickChild = {
                    runCatching { runBlocking { Prefs.setRole(ctx, Prefs.ROLE_CHILD) } }
                    go(Routes.CHILD_PAIR)
                },
            )
        }

        composable(Routes.LOGIN) {
            LoginScreen(onSignedIn = { go(Routes.PARENT_DEVICES) })
        }

        composable(Routes.CHILD_PAIR) {
            ChildPairScreen(onPaired = { go(Routes.LADDER) })
        }

        composable(Routes.LADDER) {
            LadderScreen(
                onDone = {
                    navController.navigate(Routes.CHILD_STATUS) {
                        popUpTo(Routes.LADDER) { inclusive = true }
                        launchSingleTop = true
                    }
                }
            )
        }

        // ── Child ─────────────────────────────────────────────────────────────
        composable(Routes.CHILD_STATUS) {
            ChildStatusScreen(
                onOpenSetup = {
                    navController.navigate(Routes.LADDER) { launchSingleTop = true }
                }
            )
        }

        // ── Parent ────────────────────────────────────────────────────────────
        composable(Routes.PARENT_DEVICES) {
            DeviceListScreen(
                onOpenDevice = { id -> navController.navigate(Routes.device(id)) },
                onOpenMap = { id -> navController.navigate(Routes.map(id)) },
                onAddDevice = { navController.navigate(Routes.PARENT_PAIR) },
                onOpenSettings = { navController.navigate(Routes.PARENT_SETTINGS) },
                onSignOut = {
                    // Signing out has to tear the socket down, not just navigate away.
                    // ParentSession is a process-wide singleton: a manager left in a
                    // terminal state — which is exactly why this button exists — would
                    // still be there, and still terminal, when the next sign-in lands
                    // on this screen, so the app would go on saying "session expired"
                    // with a brand new session in hand.
                    ParentSession.stop()
                    runCatching { runBlocking { Prefs.clearSession(ctx) } }
                    navController.navigate(Routes.ROLE_PICK) {
                        popUpTo(Routes.PARENT_DEVICES) { inclusive = true }
                    }
                },
            )
        }

        composable(Routes.PARENT_PAIR) {
            ParentPairScreen(
                onPaired = {
                    navController.navigate(Routes.PARENT_DEVICES) {
                        popUpTo(Routes.PARENT_PAIR) { inclusive = true }
                    }
                }
            )
        }

        composable(
            route = "${Routes.PARENT_MAP}/{deviceId}",
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { entry ->
            MapScreen(
                deviceId = entry.arguments?.getString("deviceId").orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = "${Routes.PARENT_DEVICE}/{deviceId}",
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { entry ->
            val id = entry.arguments?.getString("deviceId").orEmpty()
            DeviceDetailScreen(
                deviceId = id,
                onBack = { navController.popBackStack() },
                onOpenMap = { navController.navigate(Routes.map(id)) },
                onOpenListen = { navController.navigate(Routes.listen(id)) },
            )
        }

        composable(
            route = "${Routes.PARENT_LISTEN}/{deviceId}",
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { entry ->
            ListenScreen(
                deviceId = entry.arguments?.getString("deviceId").orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }

        composable(Routes.PARENT_SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onSignedOut = {
                    navController.navigate(Routes.ROLE_PICK) {
                        popUpTo(Routes.PARENT_DEVICES) { inclusive = true }
                    }
                },
            )
        }
    }
}
