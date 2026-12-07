package cloud.trotter.log.gig.ui.main.navigation

import android.annotation.SuppressLint
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.data.analytics.RecapRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.data.state.AppStateRepository
import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.core.data.vehicle.DashVehicleRepository
import cloud.trotter.log.gig.core.data.vehicle.Garage
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.core.data.vehicle.OdometerReadingRepository
import cloud.trotter.log.gig.core.data.vehicle.VehicleRepository
import cloud.trotter.log.gig.core.datastore.settings.StoredPreference
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.state.StateManagerV2
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindow
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindowSelection
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.recap.DayFacts
import cloud.trotter.log.gig.domain.analytics.recap.DayShift
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import cloud.trotter.log.gig.domain.analytics.recap.ShiftWeeks
import cloud.trotter.log.gig.domain.evaluation.SharedEconomy
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.model.vehicle.GasCar
import cloud.trotter.log.gig.domain.model.vehicle.Vehicle
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.feature.setup.wizard.WizardViewModel
import cloud.trotter.log.gig.state.vehicle.VehicleSwapLock
import cloud.trotter.log.gig.ui.main.MainShellViewModel
import cloud.trotter.log.gig.ui.main.PendingRouteEffect
import cloud.trotter.log.gig.ui.main.analytics.month.MonthScreen
import cloud.trotter.log.gig.ui.main.analytics.month.MonthViewModel
import cloud.trotter.log.gig.ui.main.settings.EconomySettingsScreen
import cloud.trotter.log.gig.ui.main.settings.EconomySettingsViewModel
import cloud.trotter.log.gig.ui.main.settings.fuelPricesStub
import cloud.trotter.log.gig.ui.main.settings.garage.GarageWriteFailure
import cloud.trotter.log.gig.ui.main.settings.garage.VehicleAddScreen
import cloud.trotter.log.gig.ui.main.settings.garage.VehicleAddViewModel
import cloud.trotter.log.gig.ui.main.settings.garage.VehicleDetailsScreen
import cloud.trotter.log.gig.ui.main.settings.garage.VehicleDetailsViewModel
import cloud.trotter.log.gig.ui.main.settings.stubFuelPrice
import cloud.trotter.log.gig.ui.main.setup.wizard.WizardScreen
import cloud.trotter.log.gig.ui.main.setup.wizard.wizardViewModelForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * #1494 — two races that could close a screen a deep link had just opened, on the real [mainGraph] and the
 * production [PendingRouteEffect], with placeholder screens unless a test puts a real one in [realScreens]:
 *  1. a save that finishes after a link pushed over its screen, whose exit is bound to its own entry;
 *  2. a link that arrives during a predictive-back gesture, held until the stack settles.
 * The late-save tests hold the link's push transition on a stopped frame clock, so the saving screen is still
 * composed (and its own coroutines alive) when its write finishes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainNavigationRaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController
    private lateinit var actions: MainNavActions
    private var shell = MainShellViewModel(SavedStateHandle())
    private var blocked by mutableStateOf(false)
    private var realScreens: Map<String, @Composable (NavBackStackEntry) -> Unit> = emptyMap()

    private val plan = Screen.WeeklyPlan.route
    private val dashboard = Screen.Dashboard.route
    private val playbook = Screen.Playbook.route
    private val ratings = Screen.Ratings.route

    // ── Harness ─────────────────────────────────────────────────────────

    private fun show() = compose.setContent {
        GigLogTheme {
            val navController = rememberNavController()
            nav = navController
            actions = remember(navController) { MainNavActions(navController) }
            // MainActivity's debug gate: the effect is composed only once the shell can navigate.
            if (!blocked) PendingRouteEffect(shell, navController)
            NavHost(navController = navController, startDestination = dashboard) {
                mainGraph { route, entry ->
                    val real = realScreens[route]
                    if (real != null) real(entry) else Text(route)
                }
            }
        }
    }

    private fun ui(block: () -> Unit) {
        compose.runOnUiThread(block)
        compose.waitForIdle()
    }

    private fun currentId(): String = nav.currentBackStackEntry!!.id

    /** The back stack's routes, the graph's first. Test-only use of the library-restricted getter. */
    @SuppressLint("RestrictedApi")
    private fun stack(): List<String?> = nav.currentBackStack.value.map { it.destination.route }

    private fun stackOf(vararg routes: String): List<String?> = listOf(nav.graph.route) + routes

    private fun back() = ui { compose.activity.onBackPressedDispatcher.onBackPressed() }

    // ── The late save ───────────────────────────────────────────────────

    /** Holds the screen's write until the link is in. */
    private val gate = CompletableDeferred<Unit>()

    /**
     * The plan link pushes over the saving screen; one frame starts the push transition and the clock stops
     * there, then the held write finishes and its exit arrives. Returns the plan entry's id.
     */
    private fun linkThenFinishWrite(): String {
        compose.mainClock.autoAdvance = false
        ui { routeTarget(plan)?.let { nav.deliver(it) } }
        compose.mainClock.advanceTimeByFrame()
        val linked = currentId()
        ui { gate.complete(Unit) }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        return linked
    }

    private fun assertLinkSurvives(linked: String, under: String) {
        assertEquals(linked, currentId())
        assertEquals(stackOf(dashboard, under, plan), stack())
    }

    private val vehicle = Vehicle("car", "Original", 1, GasCar())

    private fun vehicleDetails(stored: Vehicle, garage: GarageRepository, created: MutableList<VehicleDetailsViewModel>) {
        whenever(garage.garage).thenReturn(flowOf(Garage(listOf(stored), null, true)))
        val preferences: AppPreferencesRepository = mock {
            on { userEconomy } doReturn flowOf(UserEconomy())
            on { sharedEconomy } doReturn flowOf(SharedEconomy())
            on { vehicleLookupAllowed } doReturn flowOf(false)
        }
        val dashVehicles: DashVehicleRepository = mock { on { stamps } doReturn flowOf(emptyList()) }
        val readings: OdometerReadingRepository = mock { on { readings } doReturn flowOf(emptyList()) }
        val odometer: OdometerRepository = mock { on { totalMilesFlow } doReturn flowOf(null) }
        val lock: VehicleSwapLock = mock()
        realScreens = mapOf(Screen.VehicleEdit.route to { entry ->
            val vm = viewModel {
                VehicleDetailsViewModel(createSavedStateHandle(), garage, preferences,
                    Clock.fixed(Instant.ofEpochMilli(1234), ZoneOffset.UTC), lock, dashVehicles, readings, odometer)
                    .also { created += it }
            }
            VehicleDetailsScreen(onDone = { actions.afterWrite(entry.id) { actions.back(entry.id) } }, onAddVehicle = {}, viewModel = vm)
        })
        show()
        ui { actions.openVehicle(stored.id) }
        compose.waitUntil { created.isNotEmpty() && created[0].loaded.value && created[0].vehicle.value != null }
    }

    @Test fun `a vehicle Add that finishes after a link leaves the link open`() {
        val garage: GarageRepository = mock { on { garage } doReturn flowOf(Garage(emptyList(), null, true)) }
        runBlocking {
            doSuspendableAnswer { gate.await(); Vehicle("new", null, 1) }
                .whenever(garage).addVehicle(anyOrNull(), any(), any(), any())
        }
        val preferences: AppPreferencesRepository = mock {
            on { sharedEconomy } doReturn flowOf(SharedEconomy())
            on { vehicleLookupAllowed } doReturn flowOf(false)
        }
        val created = mutableListOf<VehicleAddViewModel>()
        realScreens = mapOf(Screen.VehicleAdd.route to { entry ->
            val vm = viewModel {
                VehicleAddViewModel(garage, mock<VehicleRepository>(), preferences, Clock.systemUTC()).also { created += it }
            }
            VehicleAddScreen(onDone = { actions.afterWrite(entry.id) { actions.back(entry.id) } }, viewModel = vm)
        })
        show()
        ui { actions.open(Screen.VehicleAdd.route) }
        compose.waitUntil { created.isNotEmpty() && created[0].loaded.value && !created[0].busy.value }
        val vm = created.single()
        val origin = currentId()
        ui { vm.save { actions.afterWrite(origin) { actions.back(origin) } } }

        assertLinkSurvives(linkThenFinishWrite(), under = Screen.VehicleAdd.route)
        runBlocking { verify(garage).addVehicle(anyOrNull(), any(), any(), any()) }
        assertEquals(GarageWriteFailure.NONE, vm.failure.value)
    }

    @Test fun `a retire that finishes after a link leaves the link open`() {
        val garage: GarageRepository = mock()
        runBlocking { doSuspendableAnswer { gate.await(); true }.whenever(garage).retire(any(), any()) }
        val created = mutableListOf<VehicleDetailsViewModel>()
        vehicleDetails(vehicle, garage, created)
        val vm = created.single()
        val origin = currentId()
        ui { vm.retire { actions.afterWrite(origin) { actions.back(origin) } } }

        assertLinkSurvives(linkThenFinishWrite(), under = Screen.VehicleEdit.route)
        runBlocking { verify(garage).retire(eq(vehicle.id), any()) }
    }

    @Test fun `a restore that finishes after a link leaves the link open`() {
        val garage: GarageRepository = mock()
        runBlocking { doSuspendableAnswer { gate.await(); true }.whenever(garage).restore(any()) }
        val created = mutableListOf<VehicleDetailsViewModel>()
        val retired = vehicle.copy(retiredAt = 5L)
        vehicleDetails(retired, garage, created)
        val vm = created.single()
        compose.waitUntil { vm.retired.value }
        val origin = currentId()
        ui { vm.restore { actions.afterWrite(origin) { actions.back(origin) } } }

        assertLinkSurvives(linkThenFinishWrite(), under = Screen.VehicleEdit.route)
        runBlocking { verify(garage).restore(retired.id) }
    }

    @Test fun `a wizard Skip that finishes after a link leaves the link open`() {
        val appState: AppStateRepository = mock()
        runBlocking { doSuspendableAnswer { gate.await() }.whenever(appState).setFirstRunComplete() }
        val created = mutableListOf<WizardViewModel>()
        realScreens = mapOf(Screen.Wizard.route to { entry ->
            val vm = viewModel { wizardViewModelForTest(appState).also { created += it } }
            WizardScreen(
                viewModel = vm,
                onComplete = { actions.afterWrite(entry.id) { actions.back(entry.id) } },
                onExit = { actions.back(entry.id) },
            )
        })
        show()
        ui { actions.openWizard() }
        val origin = currentId()
        ui { created.single().skipAndFinish { actions.afterWrite(origin) { actions.back(origin) } } }

        assertLinkSurvives(linkThenFinishWrite(), under = Screen.Wizard.route)
        runBlocking { verify(appState).setFirstRunComplete() }
    }

    private val costsPreferences: AppPreferencesRepository = mock {
        on { userEconomy } doReturn flowOf(UserEconomy())
        on { isGasPriceAuto } doReturn flowOf(true)
    }

    /** Costs with no vehicle, exits wired as MainNavHost wires them, and a phone-lines write held at [gate]. */
    private fun costsWithHeldWrite(): EconomySettingsViewModel {
        val garage: GarageRepository = mock { on { garage } doReturn flowOf(Garage(emptyList(), null, true)) }
        runBlocking {
            doSuspendableAnswer { gate.await(); StoredPreference(3, true) }
                .whenever(costsPreferences).updatePhoneLines(any(), anyOrNull())
        }
        val strategy: StrategyRepository = mock { on { evaluationConfig } doReturn MutableStateFlow(null) }
        val created = mutableListOf<EconomySettingsViewModel>()
        realScreens = mapOf(Screen.EconomySettings.route to { entry ->
            val vm = viewModel {
                EconomySettingsViewModel(costsPreferences.stubFuelPrice(), strategy, garage, fuelPricesStub())
                    .also { created += it }
            }
            EconomySettingsScreen(
                onBack = { actions.afterWrite(entry.id) { actions.back(entry.id) } },
                onOpenGarage = { actions.afterWrite(entry.id) { actions.open(Screen.Garage.route) } },
                onOpenVehicle = {},
                viewModel = vm,
            )
        })
        show()
        ui { actions.open(Screen.EconomySettings.route) }
        compose.waitUntil { created.isNotEmpty() }
        val vm = created.single()
        ui { vm.setPhoneLines(3) }
        return vm
    }

    @Test fun `leaving Costs with a write still running, then a link, leaves the link open`() {
        val vm = costsWithHeldWrite()
        // Back waits for the running write before it leaves.
        back()
        assertEquals(Screen.EconomySettings.route, nav.currentDestination?.route)

        assertLinkSurvives(linkThenFinishWrite(), under = Screen.EconomySettings.route)
        runBlocking { verify(costsPreferences).updatePhoneLines(eq(3), anyOrNull()) }
        assertEquals(GarageWriteFailure.NONE, vm.failure.value)
    }

    @Test fun `Costs' Garage link that waits on a write does not push over a deep link`() {
        val vm = costsWithHeldWrite()
        // The vehicle row waits for the running write before it opens the Garage.
        compose.onNodeWithText(compose.activity.getString(R.string.economy_settings_vehicle_empty)).performClick()
        compose.waitForIdle()
        assertEquals(Screen.EconomySettings.route, nav.currentDestination?.route)

        assertLinkSurvives(linkThenFinishWrite(), under = Screen.EconomySettings.route)
        assertEquals(GarageWriteFailure.NONE, vm.failure.value)
    }

    @Test fun `a Month row whose week write finishes after a link leaves the link open`() {
        val recap: RecapRepository = mock()
        whenever(recap.days(any<AnalyticsWindow>(), any<ZoneId>())).thenAnswer { inv ->
            val start = inv.getArgument<AnalyticsWindow>(0).startDate!!
            flowOf((0L..6L).map { offset ->
                val date = start.plusDays(offset)
                DayFacts(date, listOf(DayShift("s-$date", Platform.DoorDash, 0L, 1L, 20.0, 12.0, paySeen = true)))
            })
        }
        val records: RecordsStatusRepository = mock { on { status } doReturn MutableStateFlow(RecordsStatus.UP_TO_DATE) }
        val stateManager: StateManagerV2 = mock { on { state } doReturn MutableStateFlow(AppState()) }
        val preferences: AppPreferencesRepository = mock()
        val written = mutableListOf<AnalyticsWindowSelection>()
        runBlocking {
            doSuspendableAnswer { gate.await(); written += it.getArgument<AnalyticsWindowSelection>(0); Unit }
                .whenever(preferences).setAnalyticsWindow(any())
        }
        realScreens = mapOf(Screen.Month.route to { entry ->
            val vm = viewModel { MonthViewModel(createSavedStateHandle(), recap, records, preferences, stateManager) }
            MonthScreen(
                onBack = { actions.back(entry.id) }, onOpenRecapWeek = { actions.backToRecap(entry.id) }, viewModel = vm,
            )
        })
        show()
        ui { nav.selectTab(TopLevel.ANALYTICS) }
        val month = YearMonth.from(LocalDate.now()).minusMonths(1)
        ui { actions.openMonth(month, RecapMeasure.EARNED) }
        val monday = ShiftWeeks.weekStart(month.atDay(1)).plusWeeks(1)
        compose.onNodeWithTag("month-week-$monday").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()

        val linked = linkThenFinishWrite()
        assertEquals(linked, currentId())
        assertEquals(stackOf(dashboard, Screen.Analytics.route, Screen.Month.route, plan), stack())
        assertEquals(1, written.size)
    }

    // ── An exit names its entry ─────────────────────────────────────────

    @Test fun `an exit pops only its own entry, never another with the same route or a removed one`() {
        show()
        ui { actions.openSettings() }
        val covered = currentId()
        ui { routeTarget(plan)?.let { nav.deliver(it) } }
        ui { actions.openSettings() }
        val top = currentId()
        assertNotEquals(covered, top)

        ui { actions.back(covered) }
        assertEquals(top, currentId())

        ui { actions.back(top) }
        assertEquals(stackOf(dashboard, Screen.SettingsHome.route, plan), stack())

        ui { actions.back(top) }
        assertEquals(stackOf(dashboard, Screen.SettingsHome.route, plan), stack())
    }

    // ── Predictive back ─────────────────────────────────────────────────

    private val dispatcher get() = compose.activity.onBackPressedDispatcher

    private fun swipe(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private fun startGesture() = ui {
        dispatcher.dispatchOnBackStarted(swipe(0f))
        dispatcher.dispatchOnBackProgressed(swipe(0.4f))
    }

    private fun commitGesture() = ui { dispatcher.onBackPressed() }

    private fun cancelGesture() = ui { dispatcher.dispatchOnBackCancelled() }

    private fun link(route: String) = ui { shell.offer(route) }

    @Test fun `a move after a write is dropped during a predictive-back gesture, and runs once it is cancelled`() {
        show()
        ui { actions.openRatings() }
        val origin = currentId()
        startGesture()
        ui { actions.afterWrite(origin) { actions.back(origin) } }
        assertEquals(stackOf(dashboard, ratings), stack())

        cancelGesture()
        ui { actions.afterWrite(origin) { actions.back(origin) } }
        assertEquals(stackOf(dashboard), stack())
    }

    @Test fun `a Back tap during the enter animation pops the screen`() {
        show()
        compose.mainClock.autoAdvance = false
        ui { actions.openRatings() }
        compose.mainClock.advanceTimeByFrame()
        val entering = nav.currentBackStackEntry!!
        assertNotEquals(Lifecycle.State.RESUMED, entering.lifecycle.currentState)

        ui { actions.back(entering.id) }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(stackOf(dashboard), stack())
    }

    @Test fun `a link during a committed gesture waits, then opens from the screen the gesture returned to`() {
        show()
        ui { actions.openRatings() }
        startGesture()
        link(plan)
        assertEquals(stackOf(dashboard, ratings), stack())
        assertEquals(plan, shell.pendingRoute.value)

        commitGesture()
        // Home is a tab root, so the plan opens in Plan, fresh.
        assertEquals(stackOf(dashboard, playbook, plan), stack())
        assertNull(shell.pendingRoute.value)
        back()
        assertEquals(stackOf(dashboard, playbook), stack())
        back()
        assertEquals(stackOf(dashboard), stack())
    }

    @Test fun `a link during a cancelled gesture waits, then opens over the screen that stayed`() {
        show()
        ui { actions.openRatings() }
        startGesture()
        link(plan)
        assertEquals(stackOf(dashboard, ratings), stack())

        cancelGesture()
        assertEquals(stackOf(dashboard, ratings, plan), stack())
        assertNull(shell.pendingRoute.value)
        back()
        assertEquals(stackOf(dashboard, ratings), stack())
        back()
        assertEquals(stackOf(dashboard), stack())
    }

    // ── The pending route ───────────────────────────────────────────────

    @Test fun `a newer link replaces one waiting on a gesture`() {
        show()
        ui { actions.openRatings() }
        startGesture()
        link(Screen.SettingsHome.route)
        link(plan)
        commitGesture()
        assertEquals(stackOf(dashboard, playbook, plan), stack())
        assertNull(shell.pendingRoute.value)
    }

    @Test fun `a link parked behind the debug gate opens once the gate lifts`() {
        blocked = true
        show()
        link(Screen.SettingsHome.route)
        assertEquals(stackOf(dashboard), stack())
        assertEquals(Screen.SettingsHome.route, shell.pendingRoute.value)

        ui { blocked = false }
        assertEquals(stackOf(dashboard, Screen.SettingsHome.route), stack())
        assertNull(shell.pendingRoute.value)
    }

    @Test fun `a link restored with the shell after recreation opens once`() {
        shell = MainShellViewModel(SavedStateHandle(mapOf(MainShellViewModel.KEY_PENDING_ROUTE to plan)))
        show()
        compose.waitForIdle()
        assertEquals(stackOf(dashboard, playbook, plan), stack())
        assertNull(shell.pendingRoute.value)
    }

    @Test fun `an unknown route is dropped and cleared`() {
        show()
        link("not/a/route")
        assertEquals(stackOf(dashboard), stack())
        assertNull(shell.pendingRoute.value)
    }
}
