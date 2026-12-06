package com.warden.wear.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument

private object Routes {
    const val CHILDREN = "children"
    const val CHILD = "child/{deviceId}"
    const val MAP = "map/{deviceId}"
    const val LISTEN = "listen/{deviceId}"

    fun child(deviceId: String) = "child/$deviceId"
    fun map(deviceId: String) = "map/$deviceId"
    fun listen(deviceId: String) = "listen/$deviceId"
}

/**
 * Three levels: the family's children, one child's two actions, and the action.
 *
 * Plain `NavHost` rather than the Wear swipe-to-dismiss host. The map is the one screen
 * that needs horizontal drags for panning, and a dismissal gesture on the same axis makes
 * it unusable; the watch's own back button and the explicit Back chips cover the rest.
 */
@Composable
fun WearNavGraph(modifier: Modifier = Modifier) {
    val navController = rememberNavController()

    NavHost(
        navController = navController,
        startDestination = Routes.CHILDREN,
        modifier = modifier.fillMaxSize(),
    ) {
        composable(Routes.CHILDREN) {
            ChildListScreen(
                onOpenChild = { id -> navController.navigate(Routes.child(id)) }
            )
        }

        composable(
            route = Routes.CHILD,
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { entry ->
            val id = entry.arguments?.getString("deviceId").orEmpty()
            ChildScreen(
                deviceId = id,
                onOpenMap = { navController.navigate(Routes.map(id)) },
                onOpenListen = { navController.navigate(Routes.listen(id)) },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = Routes.MAP,
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { entry ->
            MapScreen(
                deviceId = entry.arguments?.getString("deviceId").orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = Routes.LISTEN,
            arguments = listOf(navArgument("deviceId") { type = NavType.StringType }),
        ) { entry ->
            ListenScreen(
                deviceId = entry.arguments?.getString("deviceId").orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }
    }
}
