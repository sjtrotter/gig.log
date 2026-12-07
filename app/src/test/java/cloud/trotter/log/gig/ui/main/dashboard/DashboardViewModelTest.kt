package cloud.trotter.log.gig.ui.main.dashboard

import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecapRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.analytics.ShiftChecksRepository
import cloud.trotter.log.gig.core.data.analytics.WeeklyPlanRepository
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.data.state.AppStateRepository
import cloud.trotter.log.gig.core.state.StateManagerV2
import cloud.trotter.log.gig.domain.analytics.AnalyticsPeriod
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindow
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindowSelection
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmap
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmapCalculator
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmapCell
import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.analytics.PlanTarget
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SavedPlanWindow
import cloud.trotter.log.gig.domain.analytics.SavedWeeklyPlan
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanSchedule
import cloud.trotter.log.gig.domain.analytics.PeriodTotals
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.analytics.checks.MoneyCheck
import cloud.trotter.log.gig.domain.analytics.checks.ShiftCheck
import cloud.trotter.log.gig.domain.analytics.recap.DayFacts
import cloud.trotter.log.gig.domain.analytics.recap.DayShift
import cloud.trotter.log.gig.domain.analytics.recap.RecapComparisons
import cloud.trotter.log.gig.domain.analytics.recap.RecapDays
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncident
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncidents
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.PendingDestructive
import cloud.trotter.log.gig.domain.state.mintWakeId
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.ui.bubble.BubbleManager
import cloud.trotter.log.gig.ui.main.analytics.recap.RecapWeekReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.verify
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * #977 (redesign stage 4) — Home is **"Today"**: the ViewModel serves the rolling `TODAY` economics,
 * the lifetime hour×day heatmap the plan strip reads, and the week card (#1521): this week's Earned with
 * the comparison and shifts to check read through Recap's own [RecapWeekReader].
 *
 * The registry-resolved status vocabulary (#657) is unchanged and still asserted here.
 *
 * **Harness note — the midnight re-anchor is an unbounded virtual-time loop.** Since #977 this
 * ViewModel resolves its week window against `currentLocalDateFlow`, which emits and then sleeps
 * until the next local midnight, forever. Under a `StandardTestDispatcher` that delay is *virtual*,
 * so anything that drains the scheduler spins through midnight after midnight and never runs out of
 * work — the same hazard `AnalyticsViewModelTest` documents (a 12-minute CI hang was its receipt).
 * Two consequences, both load-bearing:
 *  1. settle with **`runCurrent()`**, never `advanceUntilIdle()` — it drains everything scheduled at
 *     the current instant (which is every real emission) and leaves the re-anchor pending;
 *  2. **cancel the ViewModel's scope before the test body ends** ([runWithViewModel] does it),
 *     because `runTest` finishes with its OWN `advanceUntilIdle()` and `viewModelScope` is not a
 *     child of the test scope — an uncancelled Home would stall that teardown instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModelTest {

    private val appStateRepository: AppStateRepository = mock()
    private val stateManager: StateManagerV2 = mock()
    private val analyticsRepository: AnalyticsRepository = mock()
    private val recapRepository: RecapRepository = mock()
    private val shiftChecksRepository: ShiftChecksRepository = mock()
    private val recordsStatus = MutableStateFlow(RecordsStatus.UP_TO_DATE)

    /** #1448: what the records status reads; a test swaps in a suspended or failing source before building. */
    private var statusSource: () -> kotlinx.coroutines.flow.Flow<RecordsStatus> = { recordsStatus }
    private val recordsStatusRepository: RecordsStatusRepository = mock { on { status } doAnswer { statusSource() } }
    private val appPreferencesRepository: AppPreferencesRepository = mock()
    private val bubbleManager: BubbleManager = mock()
    private val weeklyPlanRepository: WeeklyPlanRepository = mock()
    private val clock: Clock = Clock.fixed(Instant.ofEpochMilli(9_000_000L), ZoneOffset.UTC)

    /** #1560: the incident owner's open incidents, driven by the test. */
    private val openIncidents = MutableStateFlow<List<RecognitionIncident>>(emptyList())
    private val recognitionIncidents = object : RecognitionIncidents {
        override val open: StateFlow<List<RecognitionIncident>> = openIncidents
    }

    /** #1533: each shift's last recorded activity in the read model; unlisted shifts have none. */
    private val lastActivity = mutableMapOf<String, Long>()

    /** #1448: how a shift's activity is read; a test swaps in a suspended or failing read. */
    private var activityRead: (String) -> kotlinx.coroutines.flow.Flow<Long?> = { flowOf(lastActivity[it]) }

    /** The plan the stubbed repository serves for the current week; null ⇒ Home renders no pointer. */
    private var savedPlan: SavedWeeklyPlan? = null

    private val today: LocalDate get() = LocalDate.now()
    private val thisWeek: AnalyticsWindow get() = AnalyticsWindows.current(WindowGranularity.WEEK, today)
    private val lastWeek: AnalyticsWindow get() = AnalyticsWindows.step(thisWeek, -1)

    /** Per-window economics the stubbed repository serves; anything unlisted reads EMPTY. */
    private val economicsByWindow = mutableMapOf<AnalyticsWindow, PeriodEconomics>()
    private var todayEconomics: PeriodEconomics = PeriodEconomics.EMPTY

    /** #1448: what each subscription to today's economics reads; a retry subscribes again. */
    private var todaySource: () -> kotlinx.coroutines.flow.Flow<PeriodEconomics> = { flowOf(todayEconomics) }
    private var heatmap: EarningsHeatmap = EarningsHeatmap.EMPTY
    private val factsByWindow = mutableMapOf<AnalyticsWindow, List<DayFacts>>()
    private var checks: Map<String, List<ShiftCheck>> = emptyMap()
    private var failDays = false

    /** The persisted analytics selection, round-tripped by the mocked prefs repository. */
    private val selectionFlow = MutableStateFlow<AnalyticsWindowSelection>(
        AnalyticsWindowSelection(-3),
    )

    private fun stubRepositories() {
        whenever(analyticsRepository.periodEconomics(eq(AnalyticsPeriod.TODAY), anyOrNull()))
            .thenAnswer { todaySource() }
        whenever(analyticsRepository.periodEconomics(any<AnalyticsWindow>(), anyOrNull(), any<ZoneId>()))
            .thenAnswer { invocation ->
                flowOf(economicsByWindow[invocation.getArgument<AnalyticsWindow>(0)] ?: PeriodEconomics.EMPTY)
            }
        whenever(analyticsRepository.earningsHeatmap(any())).thenAnswer { flowOf(heatmap) }
        whenever(recapRepository.days(any<AnalyticsWindow>(), any<ZoneId>())).thenAnswer { invocation ->
            val window = invocation.getArgument<AnalyticsWindow>(0)
            if (failDays) flow<List<DayFacts>> { throw IllegalStateException("read failed") }
            else flowOf(factsByWindow[window].orEmpty())
        }
        whenever(shiftChecksRepository.checks(any<List<String>>())).thenAnswer { invocation ->
            val ids = invocation.getArgument<List<String>>(0)
            flowOf(checks.filterKeys { it in ids })
        }
        // #981 — the weekly-plan pointer row's source. No saved plan by default, which is the
        // state every pre-#981 assertion here was written against.
        whenever(weeklyPlanRepository.planFor(any())).thenAnswer { flowOf(savedPlan) }
        whenever(analyticsRepository.shiftLastActivityAt(any())).thenAnswer { invocation ->
            activityRead(invocation.getArgument(0))
        }
        whenever(appPreferencesRepository.analyticsWindow).thenReturn(selectionFlow)
        whenever(runBlocking { appPreferencesRepository.setAnalyticsWindow(any()) }).thenAnswer { invocation ->
            selectionFlow.value = invocation.getArgument(0)
            Unit
        }
    }

    private fun onlineState(): AppState = AppState(
        regions = Regions(
            flow = FlowRegion(flow = Flow.Idle, activePlatform = Platform.DoorDash),
            platforms = mapOf(
                Platform.DoorDash to PlatformRegion(
                    platform = Platform.DoorDash,
                    mode = Mode.Online,
                    session = Session(sessionId = "s1", startedAt = 1_000_000L),
                ),
            ),
        ),
    )

    private fun offlineState(): AppState = AppState(
        regions = Regions(
            flow = FlowRegion(flow = Flow.Idle, activePlatform = Platform.DoorDash),
            platforms = mapOf(
                Platform.DoorDash to PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline),
            ),
        ),
    )

    private fun economics(net: Double, miles: Double = 0.0, netPerHour: Double? = null): PeriodEconomics =
        PeriodEconomics(
            totals = PeriodTotals(earnings = net, miles = miles, deliveries = 1, jobs = 1, onlineDuration = 3_600_000L),
            grossEarnings = net,
            netProfit = net,
            unattributedPay = 0.0,
            netPerHour = netPerHour,
            netPerMile = null,
        )

    private fun buildViewModel() = DashboardViewModel(
        appStateRepository = appStateRepository,
        stateManager = stateManager,
        analyticsRepository = analyticsRepository,
        recapWeekReader = RecapWeekReader(recapRepository, shiftChecksRepository),
        recordsStatusRepository = recordsStatusRepository,
        appPreferencesRepository = appPreferencesRepository,
        bubbleManager = bubbleManager,
        weeklyPlanRepository = weeklyPlanRepository,
        clock = clock,
        recognitionIncidents = recognitionIncidents,
    )

    /**
     * Build + collect + settle with `runCurrent()`, then cancel — see the harness note above. Never
     * `advanceUntilIdle()`: the midnight re-anchor makes the virtual scheduler infinitely busy.
     */
    private fun TestScope.runWithViewModel(block: (DashboardViewModel) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        stubRepositories()
        val viewModel = buildViewModel()
        val collector = launch { viewModel.uiState.collect {} }
        testScheduler.runCurrent()
        try {
            block(viewModel)
        } finally {
            collector.cancel()
            viewModel.viewModelScope.cancel()
        }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `today and this week's Earned each land in their own field`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        todayEconomics = economics(net = 55.0, miles = 20.0, netPerHour = 27.5)
        economicsByWindow[thisWeek] = economics(net = 312.0, miles = 140.0, netPerHour = 24.0).copy(grossEarnings = 401.0)

        runWithViewModel { viewModel ->
            val ui = viewModel.uiState.value
            assertEquals(today, ui.today)
            assertEquals(55.0, ui.todayEconomics.netProfit, 1e-9)
            assertTrue(ui.week.loaded)
            assertEquals(401.0, ui.week.earned, 1e-9)
        }
    }

    /** The plan strip's only source — served straight through, lifetime-scoped, no window filter. */
    @Test
    fun `the lifetime heatmap reaches the state for the plan strip`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        heatmap = heatmapWithMondayEvening()

        runWithViewModel { viewModel ->
            val cell = viewModel.uiState.value.heatmap.cell(0, 18)
            assertEquals(22.0, cell.dollarsPerHour!!, 1e-9)
        }
    }

    private fun shift(id: String, earned: Double, ended: Boolean = true) =
        DayShift(id, Platform.DoorDash, startedAt = 0L, endedAt = if (ended) 1L else null, earned = earned, profit = earned * 0.6, paySeen = true)

    /** A shift on every day of [week] up to today, at [earned] each. */
    private fun seedWeek(week: AnalyticsWindow, earned: Double) {
        val start = week.startDate!!
        factsByWindow[week] = (0L..6L).map { start.plusDays(it) }.filter { !it.isAfter(today) }.map { date ->
            DayFacts(date, listOf(shift("s-$date", earned)))
        }
    }

    /** Recap's owner over the same facts: what Home's comparison must equal. */
    private fun recapComparison(running: Boolean) = RecapComparisons.of(
        RecapDays.of(thisWeek.startDate!!, today, factsByWindow[thisWeek].orEmpty()),
        RecapDays.of(lastWeek.startDate!!, today, factsByWindow[lastWeek].orEmpty()),
        RecapMeasure.EARNED,
        running,
    )

    @Test
    fun `the week card's comparison is Recap's on Earned, and waits while a shift runs`() = runTest {
        val appState = MutableStateFlow(offlineState())
        whenever(stateManager.state).thenReturn(appState)
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        seedWeek(thisWeek, earned = 30.0)
        seedWeek(lastWeek, earned = 20.0)

        runWithViewModel { viewModel ->
            assertEquals(recapComparison(running = false), viewModel.uiState.value.week.comparison)

            appState.value = onlineState()
            testScheduler.runCurrent()
            assertNull(viewModel.uiState.value.week.comparison)

            appState.value = offlineState()
            testScheduler.runCurrent()
            assertEquals(recapComparison(running = false), viewModel.uiState.value.week.comparison)
        }
    }

    @Test
    fun `a shift to check shows only for an ended shift ShiftChecks flags`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        val monday = thisWeek.startDate!!
        val reasons = listOf(ShiftCheck.MoneyDiffers(MoneyCheck.Higher.APP_TOTAL, 23.5))
        factsByWindow[thisWeek] = listOf(
            DayFacts(monday, listOf(shift("checked", 50.0), shift("clean", 20.0), shift("live", 5.0, ended = false))),
        )
        checks = mapOf("checked" to reasons, "clean" to emptyList(), "live" to listOf(ShiftCheck.NoDelivery(9)))

        runWithViewModel { viewModel ->
            val toCheck = viewModel.uiState.value.week.shiftsToCheck
            assertEquals(listOf("checked"), toCheck.map { it.shift.sessionId })
            assertEquals(reasons, toCheck.single().checks)
        }

        checks = mapOf("checked" to emptyList())
        runWithViewModel { viewModel -> assertTrue(viewModel.uiState.value.week.shiftsToCheck.isEmpty()) }
    }

    @Test
    fun `a week with no shift is told apart from a worked one`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        runWithViewModel { viewModel -> assertTrue(viewModel.uiState.value.week.noShift) }

        seedWeek(thisWeek, earned = 12.0)
        runWithViewModel { viewModel -> assertFalse(viewModel.uiState.value.week.noShift) }
    }

    @Test
    fun `a failed week read fails the card alone, and Retry reads again`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        failDays = true

        runWithViewModel { viewModel ->
            val failed = viewModel.uiState.value
            assertTrue(failed.week.failed)
            assertEquals(false, failed.isFirstRun)

            failDays = false
            viewModel.retryWeek()
            testScheduler.runCurrent()
            assertFalse(viewModel.uiState.value.week.failed)
            assertTrue(viewModel.uiState.value.week.loaded)
        }
    }

    /**
     * #1448: the Today card's reads stand apart from the live state and from the week card. A read still pending is
     * LOADING, a failed one is FAILED, and Retry subscribes again; the setup flag, the status and the week arrive
     * throughout.
     */
    @Test
    fun `a failed today read fails the Today card alone, and Retry reads again`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        todaySource = { MutableSharedFlow<PeriodEconomics>() }

        runWithViewModel { viewModel ->
            assertEquals(HomeRecordsRead.LOADING, viewModel.uiState.value.todayRead)
            assertEquals(false, viewModel.uiState.value.isFirstRun)
            assertTrue(viewModel.uiState.value.isDashing)

            todaySource = { flow<PeriodEconomics> { throw IllegalStateException("read failed") } }
            viewModel.retryToday()
            testScheduler.runCurrent()
            assertEquals(HomeRecordsRead.FAILED, viewModel.uiState.value.todayRead)
            assertEquals(false, viewModel.uiState.value.isFirstRun)
            assertTrue(viewModel.uiState.value.week.loaded)
            assertFalse(viewModel.uiState.value.week.failed)

            todaySource = { flowOf(economics(net = 55.0)) }
            viewModel.retryToday()
            testScheduler.runCurrent()
            assertEquals(HomeRecordsRead.LOADED, viewModel.uiState.value.todayRead)
            assertEquals(55.0, viewModel.uiState.value.todayEconomics.netProfit, 1e-9)
        }
    }

    /** #1448: reads that never answer hold back only their own card; the live controls arrive. */
    @Test
    fun `suspended status and activity reads do not hold back the live state`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        statusSource = { MutableSharedFlow<RecordsStatus>() }
        activityRead = { MutableSharedFlow<Long?>() }

        runWithViewModel { viewModel ->
            val ui = viewModel.uiState.value
            assertEquals(false, ui.isFirstRun)
            assertTrue(ui.isDashing)
            assertEquals(R.string.dashboard_status_looking_for_offers, ui.statusText)
            assertEquals(HomeRecordsRead.LOADING, ui.todayRead)
            assertFalse(ui.week.loaded)
            // End shift is offered while the activity read is pending; the read only adds the last activity.
            val candidate = ui.endShiftCandidates.single()
            assertEquals("s1", candidate.sessionId)
            assertNull(candidate.lastActivityAt)
        }
    }

    /**
     * #1448: a records status that cannot be read fails both cards (never a guess at UP_TO_DATE); a failed activity
     * read leaves End shift offered without the last activity. Home keeps emitting, and each Retry reads again.
     */
    @Test
    fun `failing status and activity reads fail their owners, not Home, and Retry still works`() = runTest {
        val state = MutableStateFlow(onlineState())
        whenever(stateManager.state).thenReturn(state)
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        statusSource = { flow<RecordsStatus> { throw IllegalStateException("status failed") } }
        activityRead = { flow<Long?> { throw IllegalStateException("activity failed") } }

        runWithViewModel { viewModel ->
            val ui = viewModel.uiState.value
            assertEquals(false, ui.isFirstRun)
            assertEquals(HomeRecordsRead.FAILED, ui.todayRead)
            assertTrue(ui.week.failed)
            val candidate = ui.endShiftCandidates.single()
            assertEquals("s1", candidate.sessionId)
            assertNull(candidate.lastActivityAt)

            statusSource = { recordsStatus }
            viewModel.retryToday()
            viewModel.retryWeek()
            testScheduler.runCurrent()
            assertEquals(HomeRecordsRead.LOADED, viewModel.uiState.value.todayRead)
            assertTrue(viewModel.uiState.value.week.loaded)
            assertFalse(viewModel.uiState.value.week.failed)

            state.value = offlineState()
            testScheduler.runCurrent()
            assertFalse(viewModel.uiState.value.isDashing)
        }
    }

    @Test
    fun `the records status rides the week card`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        runWithViewModel { viewModel ->
            recordsStatus.value = RecordsStatus.REBUILDING
            testScheduler.runCurrent()
            assertEquals(RecordsStatus.REBUILDING, viewModel.uiState.value.week.records)
            assertEquals(RecordsStatus.REBUILDING, viewModel.uiState.value.todayRecords)
        }
    }

    /**
     * The saved plan for the week the driver is IN reaches the state (#981), which is what makes the
     * merged week card's second row appear at all (#1024 D4 — no plan, no row: the card renders the
     * recap alone rather than an empty placeholder advertising a screen nobody asked for).
     */
    @Test
    fun `the saved plan for this week reaches the state for the week card's plan row`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        runWithViewModel { viewModel ->
            assertNull(viewModel.uiState.value.weeklyPlan)
        }

        savedPlan = SavedWeeklyPlan(
            weekStart = WeeklyPlanSchedule.weekStartOf(today),
            savedAtMillis = 0L,
            target = PlanTarget.Hours(2),
            windows = listOf(SavedPlanWindow(0, 9, 11, 25.0, 5)),
            projectedKept = 50.0,
            randomKept = null,
        )
        runWithViewModel { viewModel ->
            val plan = viewModel.uiState.value.weeklyPlan
            assertEquals(2, plan!!.totalHours)
            assertEquals(50.0, plan.projectedKept, 1e-9)
        }
    }

    /**
     * `Recap →` anchors the hub on THIS pay week before the caller navigates — and stores it as a
     * *relative* selection, so coming back tomorrow still means "this week" rather than a frozen span.
     */
    @Test
    fun `selecting the recap window persists the current week relatively`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        runWithViewModel { viewModel ->
            launch { viewModel.selectWeekRecapWindow() }
            testScheduler.runCurrent()

            assertEquals(
                AnalyticsWindowSelection.DEFAULT,
                selectionFlow.value,
            )
        }
    }

    /**
     * The live-dash anchor behind Home's online figure (#1024 review item 12). It is present ONLY
     * while the focused platform is dashing — a finished session's `startedAt` would tick a duration
     * that stopped being true the moment the driver went offline.
     */
    @Test
    fun `the session start anchor is exposed only while a dash is running`() = runTest {
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        runWithViewModel { viewModel ->
            assertEquals(1_000_000L, viewModel.uiState.value.sessionStartedAt)
        }

        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        runWithViewModel { viewModel ->
            assertNull(viewModel.uiState.value.sessionStartedAt)
        }
    }

    @Test
    fun `isDashing and statusText reflect the registry-resolved mode`() = runTest {
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        runWithViewModel { viewModel ->
            assertTrue(viewModel.uiState.value.isDashing)
            assertEquals(R.string.dashboard_status_looking_for_offers, viewModel.uiState.value.statusText)
        }

        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        runWithViewModel { viewModel ->
            assertFalse(viewModel.uiState.value.isDashing)
            assertEquals(R.string.dashboard_status_ready, viewModel.uiState.value.statusText)
        }
    }

    /** A Monday-evening heatmap: hour 18 carries a $22/hr cell, everything else is masked. */
    /** #1533 D5: every live shift is a candidate, an Offline one and another platform's included. */
    @Test
    fun `every live shift is an end-shift candidate with its suggested end`() = runTest {
        val wake = PlatformRegion(Platform.Uber, wakeSeq = 1L).mintWakeId().second
        val state = AppState(
            regions = Regions(
                flow = FlowRegion(flow = Flow.Idle, activePlatform = Platform.DoorDash),
                platforms = mapOf(
                    Platform.DoorDash to PlatformRegion(
                        platform = Platform.DoorDash, mode = Mode.Offline,
                        session = Session(sessionId = "s1", startedAt = 1_000_000L),
                    ),
                    Platform.Uber to PlatformRegion(
                        platform = Platform.Uber, mode = Mode.Online,
                        session = Session(sessionId = "u1", startedAt = 2_000_000L),
                        pendingDestructive = PendingDestructive(
                            kind = DestructiveKind.SESSION_END, since = 2_500_000L, deadline = 2_600_000L, wakeId = wake,
                        ),
                    ),
                ),
            ),
        )
        whenever(stateManager.state).thenReturn(MutableStateFlow(state))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        lastActivity["s1"] = 1_500_000L
        lastActivity["u1"] = 2_400_000L

        runWithViewModel { viewModel ->
            val byId = viewModel.uiState.value.endShiftCandidates.associateBy { it.sessionId }
            assertEquals(setOf("s1", "u1"), byId.keys)
            assertEquals("last recorded activity", 1_500_000L, byId.getValue("s1").suggestedEnd)
            assertEquals("a pending end wins", 2_500_000L, byId.getValue("u1").suggestedEnd)
        }
    }

    @Test
    fun `no live shift means no end-shift candidate`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(offlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        runWithViewModel { viewModel -> assertTrue(viewModel.uiState.value.endShiftCandidates.isEmpty()) }
    }

    @Test
    fun `ending a shift dispatches the command naming the shift and the chosen end`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))

        runWithViewModel { viewModel ->
            val candidate = viewModel.uiState.value.endShiftCandidates.single()
            viewModel.endShift(candidate, endAt = 1_200_000L)
            val captor = argumentCaptor<Observation.UiInput>()
            verify(stateManager).dispatch(captor.capture())
            val cmd = captor.firstValue
            assertEquals(Observation.UiInput.ACTION_END_SHIFT, cmd.action)
            assertEquals(Platform.DoorDash, cmd.targetPlatform)
            assertEquals("s1", cmd.sessionId)
            assertEquals(1_200_000L, cmd.endAt)
            assertEquals(9_000_000L, cmd.timestamp)
        }
    }

    @Test
    fun `open recognition incidents reach the state and leave it when they close`() = runTest {
        whenever(stateManager.state).thenReturn(MutableStateFlow(onlineState()))
        whenever(appStateRepository.isFirstRun).thenReturn(flowOf(false))
        val incident = RecognitionIncident(platformWire = Platform.DoorDash.wire, openedAt = 1_000L, screensUnrecognized = true)

        runWithViewModel { viewModel ->
            assertTrue(viewModel.uiState.value.recognitionIncidents.isEmpty())

            openIncidents.value = listOf(incident)
            testScheduler.runCurrent()
            assertEquals(listOf(incident), viewModel.uiState.value.recognitionIncidents)

            openIncidents.value = emptyList()
            testScheduler.runCurrent()
            assertTrue(viewModel.uiState.value.recognitionIncidents.isEmpty())
        }
    }

    private fun heatmapWithMondayEvening(): EarningsHeatmap {
        val cells = List(EarningsHeatmap.DAYS * EarningsHeatmap.HOURS) { index ->
            val day = index / EarningsHeatmap.HOURS
            val hour = index % EarningsHeatmap.HOURS
            val lit = day == 0 && hour == 18
            EarningsHeatmapCell(
                dayIndex = day,
                hour = hour,
                netDollars = if (lit) 22.0 else 0.0,
                coverageHours = if (lit) 1.0 else 0.0,
                dollarsPerHour = if (lit) 22.0 else null,
            )
        }
        return EarningsHeatmap(cells, EarningsHeatmapCalculator.DEFAULT_MIN_COVERAGE_HOURS)
    }
}
