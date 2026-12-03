package cloud.trotter.log.gig.ui.main.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure

/**
 * The app's one flat graph (#1447): every [Screen.graphRoutes] entry, with the argument routes'
 * `navArgument`s, rendered by [render]. The NavHost passes the real screens and the navigation test
 * passes placeholders, so both run the same graph.
 */
fun NavGraphBuilder.mainGraph(render: @Composable (route: String, entry: NavBackStackEntry) -> Unit) {
    for (route in Screen.graphRoutes) {
        val arguments = when (route) {
            Screen.SessionDetail.route ->
                listOf(
                    navArgument(Screen.SessionDetail.ARG_SESSION_ID) { type = NavType.StringType },
                    navArgument(Screen.SessionDetail.ARG_ROW) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                )
            Screen.Day.route -> listOf(navArgument(Screen.Day.ARG_DATE) { type = NavType.StringType })
            Screen.Shifts.route ->
                listOf(
                    navArgument(Screen.Shifts.ARG_WEEK) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                )
            Screen.Spending.route ->
                listOf(
                    navArgument(Screen.Spending.ARG_WEEK) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                )
            Screen.Search.route ->
                listOf(
                    navArgument(Screen.Search.ARG_QUERY) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                )
            Screen.Month.route ->
                listOf(
                    navArgument(Screen.Month.ARG_MONTH) { type = NavType.StringType },
                    navArgument(Screen.Month.ARG_MEASURE) {
                        type = NavType.StringType
                        defaultValue = RecapMeasure.EARNED.name
                    },
                )
            Screen.VehicleEdit.route ->
                listOf(navArgument(Screen.VehicleEdit.ARG) { type = NavType.StringType })
            Screen.CensusReview.route ->
                listOf(navArgument(Screen.CensusReview.ARG) { type = NavType.StringType })
            else -> emptyList()
        }
        composable(route, arguments = arguments) { entry -> render(route, entry) }
    }
}
