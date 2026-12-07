package cloud.trotter.log.gig.ui.main

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import cloud.trotter.log.gig.core.designsystem.motion.rememberReducedMotion
import cloud.trotter.log.gig.feature.settings.CapabilityConsentScreen
import cloud.trotter.log.gig.feature.settings.CensusScreen
import cloud.trotter.log.gig.feature.settings.CensusSentScreen
import cloud.trotter.log.gig.feature.settings.ContributorReviewScreen
import cloud.trotter.log.gig.feature.settings.ContributorScreen
import cloud.trotter.log.gig.feature.settings.DataExportScreen
import cloud.trotter.log.gig.feature.settings.DeveloperSettingsScreen
import cloud.trotter.log.gig.feature.settings.EvidenceSettingsScreen
import cloud.trotter.log.gig.feature.settings.GeneralSettingsScreen
import cloud.trotter.log.gig.feature.settings.PlatformSettingsScreen
import cloud.trotter.log.gig.feature.settings.RulesUpdatesScreen
import cloud.trotter.log.gig.feature.settings.PrivacyScreen
import cloud.trotter.log.gig.feature.settings.StrategySettingsScreen
import cloud.trotter.log.gig.ui.main.analytics.AnalyticsScreen
import cloud.trotter.log.gig.ui.main.analytics.SessionDetailScreen
import cloud.trotter.log.gig.ui.main.analytics.day.DayScreen
import cloud.trotter.log.gig.ui.main.analytics.month.MonthScreen
import cloud.trotter.log.gig.ui.main.analytics.search.SearchScreen
import cloud.trotter.log.gig.ui.main.analytics.shifts.ShiftsScreen
import cloud.trotter.log.gig.ui.main.analytics.spending.SpendingScreen
import cloud.trotter.log.gig.ui.main.dashboard.DashboardScreen
import cloud.trotter.log.gig.ui.main.navigation.MainNavActions
import cloud.trotter.log.gig.ui.main.navigation.Screen
import cloud.trotter.log.gig.ui.main.navigation.ScreenTransition
import cloud.trotter.log.gig.ui.main.navigation.enter
import cloud.trotter.log.gig.ui.main.navigation.exit
import cloud.trotter.log.gig.ui.main.navigation.mainGraph
import cloud.trotter.log.gig.ui.main.navigation.screenTransition
import cloud.trotter.log.gig.ui.main.plan.WeeklyPlanScreen
import cloud.trotter.log.gig.ui.main.playbook.BestHoursWeekdayScreen
import cloud.trotter.log.gig.ui.main.playbook.PlaybookScreen
import cloud.trotter.log.gig.ui.main.playbook.StoresScreen
import cloud.trotter.log.gig.ui.main.ratings.RatingsScreen
import cloud.trotter.log.gig.ui.main.settings.AboutScreen
import cloud.trotter.log.gig.ui.main.settings.EconomySettingsScreen
import cloud.trotter.log.gig.ui.main.settings.SettingsHomeScreen
import cloud.trotter.log.gig.ui.main.settings.garage.GarageScreen
import cloud.trotter.log.gig.ui.main.settings.garage.VehicleAddScreen
import cloud.trotter.log.gig.ui.main.settings.garage.VehicleDetailsScreen
import cloud.trotter.log.gig.ui.main.setup.wizard.WizardScreen

/**
 * The app's NavHost (#1447, moved out of `MainActivity`): the one flat [mainGraph], start destination
 * Home, each screen wired only to [MainNavActions]. Route changes animate through [screenTransition] (#1524).
 * Each screen's exits are bound to its own back-stack entry (#1494), so a late one cannot close another screen.
 */
@Composable
fun MainNavHost(navController: NavHostController, actions: MainNavActions, modifier: Modifier = Modifier) {
    val reducedMotion = rememberReducedMotion()
    fun AnimatedContentTransitionScope<NavBackStackEntry>.transition(isPop: Boolean): ScreenTransition =
        screenTransition(initialState.destination.route, targetState.destination.route, isPop, reducedMotion)
    NavHost(
        navController = navController,
        startDestination = Screen.Dashboard.route,
        modifier = modifier,
        enterTransition = { transition(isPop = false).enter() },
        exitTransition = { transition(isPop = false).exit() },
        popEnterTransition = { transition(isPop = true).enter() },
        popExitTransition = { transition(isPop = true).exit() },
    ) {
        mainGraph { route, entry -> MainScreen(route, entry, actions) }
    }
}

/** The real screen for [route], shown on [entry]. */
@Composable
private fun MainScreen(route: String, entry: NavBackStackEntry, actions: MainNavActions) {
    val back: () -> Unit = { actions.back(entry.id) }
    // For a callback a screen can run after an awaited write.
    val afterWrite: (() -> Unit) -> () -> Unit = { move -> { actions.afterWrite(entry.id, move) } }
    when (route) {
        // --- The three tabs ---
        Screen.Dashboard.route -> DashboardScreen(
            onOpenAnalytics = actions::openRecap,
            onOpenShift = actions::openRecapShift,
            onOpenPlan = actions::openPlan,
            onOpenRatings = actions::openRatings,
            onOpenSettings = actions::openSettings,
            onOpenWizard = actions::openWizard,
            onOpenPrivacy = actions::openPrivacy,
        )
        Screen.Analytics.route -> AnalyticsScreen(
            onOpenSettings = actions::openSettings,
            onOpenSession = actions::openSession,
            onOpenDay = actions::openDay,
            onOpenShifts = actions::openShifts,
            onOpenSpending = actions::openSpending,
            onOpenMonth = actions::openMonth,
            onOpenSearch = { actions.openSearch() },
        )
        Screen.Playbook.route -> PlaybookScreen(
            onOpenSettings = actions::openSettings,
            onOpenPlan = actions::openPlaybookPlan,
            onOpenWeekday = actions::openBestHoursByWeekday,
            onOpenStores = actions::openStores,
        )

        // --- Below a tab ---
        Screen.Ratings.route -> RatingsScreen(onBack = back)
        Screen.WeeklyPlan.route -> WeeklyPlanScreen(onBack = back)
        Screen.BestHoursByWeekday.route -> BestHoursWeekdayScreen(onBack = back)
        Screen.Stores.route -> StoresScreen(onBack = back)
        Screen.SessionDetail.route -> SessionDetailScreen(onBack = back, onSearchAll = actions::openSearch)
        Screen.Day.route -> DayScreen(onBack = back, onOpenSession = { actions.openSession(it) })
        Screen.Shifts.route -> ShiftsScreen(
            onBack = back,
            onOpenSession = actions::openSession,
            onOpenSearch = { actions.openSearch() },
        )
        Screen.Spending.route -> SpendingScreen(
            onBack = back,
            onAddVehicle = { actions.open(Screen.VehicleAdd.route) },
        )
        Screen.Search.route -> SearchScreen(onBack = back, onOpenSession = actions::openSession)
        Screen.Month.route -> MonthScreen(onBack = back, onOpenRecapWeek = { actions.backToRecap(entry.id) })
        Screen.Wizard.route -> WizardScreen(onComplete = afterWrite(back), onExit = back)

        // --- Settings ---
        Screen.SettingsHome.route -> SettingsHomeScreen(onNavigate = actions::open, onBack = back)
        Screen.AboutSettings.route -> AboutScreen(onBack = back)
        Screen.StrategySettings.route -> StrategySettingsScreen(onBack = back)
        Screen.EvidenceSettings.route -> EvidenceSettingsScreen(onBack = back)
        Screen.DataExport.route -> DataExportScreen(onBack = back)
        Screen.PrivacySettings.route -> PrivacyScreen(onBack = back)
        Screen.CensusSettings.route -> CensusScreen(
            onBack = back,
            onOpenSent = { actions.open(Screen.CensusSent.route) },
            onOpenReviewer = { actions.open(Screen.CensusReviewer.route) },
        )
        Screen.CensusSent.route -> CensusSentScreen(onBack = back)
        Screen.CensusReviewer.route -> ContributorScreen(
            onBack = back,
            onOpenReview = { actions.open(Screen.CensusReview.route(it)) },
        )
        Screen.CensusReview.route -> ContributorReviewScreen(onBack = back)
        Screen.ConsentSettings.route -> CapabilityConsentScreen(
            onBack = back,
            onOpenPrivacy = actions::openPrivacy,
        )
        Screen.EconomySettings.route -> EconomySettingsScreen(
            onBack = afterWrite(back),
            onOpenGarage = afterWrite { actions.open(Screen.Garage.route) },
            onOpenVehicle = { id -> actions.afterWrite(entry.id) { actions.openVehicle(id) } },
        )
        Screen.Garage.route -> GarageScreen(
            onBack = back,
            onAdd = { actions.open(Screen.VehicleAdd.route) },
            onEdit = actions::openVehicle,
        )
        Screen.VehicleAdd.route -> VehicleAddScreen(onDone = afterWrite(back))
        Screen.VehicleEdit.route -> VehicleDetailsScreen(
            onDone = afterWrite(back),
            onAddVehicle = afterWrite { actions.open(Screen.VehicleAdd.route) },
        )
        Screen.GeneralSettings.route -> GeneralSettingsScreen(onBack = back)
        Screen.DeveloperSettings.route -> DeveloperSettingsScreen(onBack = back)
        Screen.PlatformSettings.route -> PlatformSettingsScreen(onBack = back)
        Screen.RulesUpdates.route -> RulesUpdatesScreen(onBack = back)
    }
}
