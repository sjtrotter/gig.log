package cloud.trotter.log.gig.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import cloud.trotter.log.gig.ui.main.navigation.deliver
import cloud.trotter.log.gig.ui.main.navigation.routeTarget
import timber.log.Timber

/**
 * Delivers [shell]'s pending deep link (#693) once the current back-stack entry is RESUMED (#1494). During a screen
 * transition or a predictive-back gesture the entry is only STARTED, so a link that arrives then stays parked, and
 * [routeTarget] places it against the stack the transition or gesture leaves behind. A gesture's commit pops every
 * entry above the one it captured, so a link pushed mid-gesture would be popped with it.
 *
 * Compose it only where the shell can navigate: composition order is the gate (a route waits behind the debug block).
 */
@Composable
fun PendingRouteEffect(shell: MainShellViewModel, navController: NavController) {
    val route by shell.pendingRoute.collectAsStateWithLifecycle()
    val current = navController.currentBackStackEntryAsState().value ?: return
    val state by current.lifecycle.currentStateAsState()
    LaunchedEffect(route, current, state) {
        if (route == null || state != Lifecycle.State.RESUMED) return@LaunchedEffect
        // The effect runs after the composition that keyed it; a gesture may have started in between.
        if (navController.currentBackStackEntry !== current || current.lifecycle.currentState != Lifecycle.State.RESUMED) {
            return@LaunchedEffect
        }
        shell.deliver {
            // MainActivity is exported, so a forged extra can carry any string: navigate only to known routes.
            routeTarget(it)?.let(navController::deliver)
                ?: Timber.tag("Main").w("Dropped unknown deep-link route (#693)")
        }
    }
}
