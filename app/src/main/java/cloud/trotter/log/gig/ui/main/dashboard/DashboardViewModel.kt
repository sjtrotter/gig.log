package cloud.trotter.log.gig.ui.main.dashboard

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.analytics.WeeklyPlanRepository
import cloud.trotter.log.gig.core.data.analytics.currentLocalDateFlow
import cloud.trotter.log.gig.core.data.settings.AppPreferencesRepository
import cloud.trotter.log.gig.core.data.state.AppStateRepository
import cloud.trotter.log.gig.domain.analytics.AnalyticsPeriod
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindowSelection
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmap
import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SavedWeeklyPlan
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanSchedule
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncidents
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.focusedPlatform
import cloud.trotter.log.gig.core.state.StateManagerV2
import cloud.trotter.log.gig.state.shiftRunning
import cloud.trotter.log.gig.ui.bubble.BubbleManager
import cloud.trotter.log.gig.ui.main.analytics.recap.RecapWeekReader
import cloud.trotter.log.gig.ui.main.analytics.writeRecapWeek
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Clock
import java.time.LocalDate
import javax.inject.Inject

/**
 * State holder for the home screen — **"Today"** since #977 (redesign stage 4 of #969, brief §2).
 * Exposes one immutable [DashboardUiState] (Principle 1 — UDF) assembled reactively from:
 *  - [StateManagerV2] `AppState` — the status pill's vocabulary + the "session active" pointer,
 *  - [AppStateRepository.isFirstRun] — the setup gate,
 *  - [AnalyticsRepository] — the rolling `TODAY` economics ("So far today"), the **lifetime**
 *    hour×day heatmap (the plan strip's only source), and the current week's Earned,
 *  - [RecapWeekReader] — the week card's comparison and shifts to check, read the way Recap reads them,
 *  - [RecognitionIncidents] — the open recognition incidents (#1560), one card each.
 *
 * **Each card loads and fails on its own (#1448).** The Today card's reads (today's economics, the heatmap) and the
 * week card's reads each ride their own attempt counter ([retryToday], [retryWeek]), apart from the live state, so a
 * failed read never holds back the status pill, the setup gate, the end-shift button or the recognition cards.
 *
 * **The day anchor.** Everything week- or weekday-shaped resolves against [currentLocalDateFlow],
 * which emits and then sleeps until the next local midnight — so the week window re-anchors and the
 * plan strip changes weekday without a restart, and without a per-second ticker (Reactive UI rule 4:
 * this anchor changes once a day, so its flow ticks once a day). The *within-day* tick — the clock
 * and the strip's spent hours — is derived in the composables from `rememberNow()`, per rule 2.
 *
 * The focused platform is resolved through the [Platform] registry (flow's active platform, else
 * most-recent activity) — never a `== DoorDash` literal (Principle 8).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val appStateRepository: AppStateRepository,
    private val stateManager: StateManagerV2,
    private val analyticsRepository: AnalyticsRepository,
    private val recapWeekReader: RecapWeekReader,
    private val recordsStatusRepository: RecordsStatusRepository,
    private val appPreferencesRepository: AppPreferencesRepository,
    private val bubbleManager: BubbleManager,
    private val weeklyPlanRepository: WeeklyPlanRepository,
    private val clock: Clock,
    recognitionIncidents: RecognitionIncidents,
) : ViewModel() {

    /** The device's local date, re-emitting at midnight — the anchor the week + weekday resolve against. */
    private val today: StateFlow<LocalDate> = currentLocalDateFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, LocalDate.now())

    /**
     * The saved plan for the week the driver is IN (`weekStartOf`), not the week a plan saved right now would target:
     * on a Sunday those differ, and Home is describing today (#981).
     */
    private val weeklyPlan: StateFlow<SavedWeeklyPlan?> =
        today.flatMapLatest { day -> weeklyPlanRepository.planFor(WeeklyPlanSchedule.weekStartOf(day)) }
            .catch { e ->
                warnReadFailed("weekly plan", e)
                emit(null)
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * The records status both record cards join. A failed status read falls back to UP_TO_DATE with one WARN, so it
     * never fails a card or Home.
     */
    private val recordsStatus: kotlinx.coroutines.flow.Flow<RecordsStatus> = recordsStatusRepository.status
        .catch { e ->
            warnReadFailed("records status", e)
            emit(RecordsStatus.UP_TO_DATE)
        }

    private val running = stateManager.state.map { shiftRunning(it) }.distinctUntilChanged()

    /** Bumped by [retryWeek]; every bump re-subscribes the week card's reads. */
    private val weekAttempts = MutableStateFlow(0)

    /**
     * The week card: this week's Earned, and the comparison and shifts to check from [RecapWeekReader], the reader
     * Recap uses. The comparison waits while a shift runs ([shiftRunning], Recap's owner of that rule), and re-emits
     * when the shift starts or ends. The card loads and fails on its own, so a failed week read leaves the rest of
     * Home standing.
     */
    private val week: StateFlow<HomeWeek> = weekAttempts.flatMapLatest { _ ->
        today.flatMapLatest { day ->
            val window = AnalyticsWindows.current(WindowGranularity.WEEK, day)
            combine(
                analyticsRepository.periodEconomics(window),
                recapWeekReader.read(window, day),
                running,
            ) { economics, recap, isRunning ->
                HomeWeek(
                    loaded = true,
                    earned = economics.grossEarnings,
                    comparison = recap.comparison(RecapMeasure.EARNED, isRunning),
                    noShift = recap.noShift,
                    shiftsToCheck = recap.shiftsToCheck,
                )
            }
        }
            .onStart { emit(HomeWeek()) }
            .catch { e ->
                warnReadFailed("week", e)
                emit(HomeWeek(failed = true))
            }
            // Joined after the reads' catch, so a failed read keeps the real status.
            .combine(recordsStatus) { state, records -> state.copy(records = records) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HomeWeek())

    /** Bumped by [retryToday]; every bump re-subscribes the Today card's reads. */
    private val todayAttempts = MutableStateFlow(0)

    /**
     * The Today card's reads, or how they stand: loading, failed, then loaded with the records status beside them.
     * Held as a StateFlow so the live state never waits for them, and a return to Home keeps the last figures until
     * the reads answer again.
     */
    private val todayRecords: StateFlow<TodayRecords> = todayAttempts.flatMapLatest { attempt ->
        combine(
            // The rolling enum overload, deliberately: "so far today" wants the *current* day with the
            // repository's own midnight re-anchoring, not a window pinned at collection time.
            analyticsRepository.periodEconomics(AnalyticsPeriod.TODAY),
            analyticsRepository.earningsHeatmap(),
        ) { economics, heatmap -> TodayRecords(HomeRecordsRead.LOADED, economics, heatmap) }
            .onStart { if (attempt > 0) emit(TodayRecords()) }
            .catch { e ->
                warnReadFailed("today", e)
                emit(TodayRecords(HomeRecordsRead.FAILED))
            }
            // Joined after the reads' catch, so a failed read keeps the real status.
            .combine(recordsStatus) { records, status -> records.copy(status = status) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TodayRecords())

    /** UDF intent: the Today card's Retry. */
    fun retryToday() {
        todayAttempts.value++
    }

    /** One WARN for a failed read, rethrowing cancellation. P7: the failure class only, never its message or contents. */
    private fun warnReadFailed(what: String, e: Throwable) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).w("%s read failed: %s", what, e.javaClass.simpleName)
    }

    /** UDF intent: the week card's Retry. */
    fun retryWeek() {
        weekAttempts.value++
    }

    /**
     * #1533: every live shift (any platform, any mode, any day), each with its last recorded activity from
     * the read model. Re-subscribes only when the set of shifts changes, not on every state emission. Empty until
     * the activity reads answer, and empty with one WARN when one fails, until the set of shifts changes (#1448).
     */
    private val endShiftCandidates: StateFlow<List<EndShiftCandidate>> = stateManager.state
        .map { state -> state.regions.platforms.values.mapNotNull(EndShiftCandidate::of) }
        .distinctUntilChanged()
        .flatMapLatest { shifts ->
            if (shifts.isEmpty()) {
                flowOf(emptyList())
            } else {
                combine(shifts.map { shift ->
                    analyticsRepository.shiftLastActivityAt(shift.sessionId).map { shift.copy(lastActivityAt = it) }
                }) { it.toList() }.catch { e ->
                    warnReadFailed("shift activity", e)
                    emit(emptyList())
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val homeState: kotlinx.coroutines.flow.Flow<DashboardUiState> = combine(
        stateManager.state,
        appStateRepository.isFirstRun,
        todayRecords,
        combine(today, weeklyPlan) { day, plan -> day to plan },
    ) { state, firstRun, records, (day, plan) ->
        val region = focusedRegion(state)
        DashboardUiState(
            isFirstRun = firstRun,
            statusText = statusText(state.regions.flow.flow, region?.mode),
            isDashing = region != null && region.mode != Mode.Offline,
            today = day,
            todayRead = records.read,
            todayRecords = records.status,
            todayEconomics = records.economics,
            heatmap = records.heatmap,
            weeklyPlan = plan,
            // The live-dash anchor for Home's online figure (#1024 review item 12). Only while the
            // focused platform is actually dashing: a finished session's startedAt would tick a
            // duration that stopped being true when the driver went offline.
            sessionStartedAt = region?.takeIf { it.mode != Mode.Offline }?.session?.startedAt,
        )
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        homeState,
        week,
        endShiftCandidates,
        recognitionIncidents.open,
    ) { home, homeWeek, candidates, incidents ->
        home.copy(week = homeWeek, endShiftCandidates = candidates, recognitionIncidents = incidents)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DashboardUiState())

    /**
     * #1533 intent: end [candidate]'s shift at [endAt]. A journaled command naming the shift; the state
     * machine ignores it unless that exact shift is still live, and clamps [endAt] to its start and now.
     */
    fun endShift(candidate: EndShiftCandidate, endAt: Long) {
        stateManager.dispatch(
            Observation.UiInput(
                timestamp = clock.millis(),
                action = Observation.UiInput.ACTION_END_SHIFT,
                targetPlatform = candidate.platform,
                sessionId = candidate.sessionId,
                endAt = endAt,
            ),
        )
    }

    /**
     * UDF intent: the week card's tap. Sets Recap to this week, relative (offset 0), so it still means this week
     * tomorrow, before the caller navigates; the write goes through Recap's own [writeRecapWeek], and a failed write
     * leaves Recap on the week it last showed.
     */
    suspend fun selectWeekRecapWindow() {
        appPreferencesRepository.writeRecapWeek(AnalyticsWindowSelection.DEFAULT, TAG)
    }

    fun completeSetup() = viewModelScope.launch {
        appStateRepository.setFirstRunComplete()
    }

    fun showWelcomeBubble() {
        // #428 Half A: the copy itself is owned by BubbleManager (which has Context) — this
        // ViewModel stays Context-free.
        bubbleManager.postWelcomeMessage()
    }

    /** The platform the home status attributes to — registry-resolved, not a literal. */
    private fun focusedRegion(state: AppState): PlatformRegion? =
        state.focusedPlatform()?.let { state.regions.platforms[it] }

    @StringRes
    private fun statusText(flow: Flow, mode: Mode?): Int {
        if (mode == null || mode == Mode.Offline) {
            return when (flow) {
                Flow.SessionEnded -> R.string.dashboard_status_session_complete
                else -> R.string.dashboard_status_ready
            }
        }
        if (mode == Mode.Paused) return R.string.dashboard_status_paused

        return when (flow) {
            Flow.Idle -> R.string.dashboard_status_looking_for_offers
            Flow.OfferPresented -> R.string.dashboard_status_reviewing_offer
            Flow.TaskPickupNavigation, Flow.TaskPickupArrived -> R.string.dashboard_status_heading_to_pickup
            Flow.TaskDropoffNavigation, Flow.TaskDropoffArrived -> R.string.dashboard_status_heading_to_dropoff
            Flow.PostTask -> R.string.dashboard_status_delivery_complete
            // #762 D2: a coarse in-job surface (leg unknown) — honest "active job" status.
            Flow.TaskActive -> R.string.dashboard_status_active_job
            // #736: order unassigned mid-flow — Idle-equivalent (back to looking for offers).
            Flow.TaskUnassigned -> R.string.dashboard_status_looking_for_offers
            Flow.SessionEnded -> R.string.dashboard_status_session_complete
        }
    }

    /** The Today card's reads as one value: how they stand, and what they read once loaded. */
    private data class TodayRecords(
        val read: HomeRecordsRead = HomeRecordsRead.LOADING,
        val economics: PeriodEconomics = PeriodEconomics.EMPTY,
        val heatmap: EarningsHeatmap = EarningsHeatmap.EMPTY,
        val status: RecordsStatus = RecordsStatus.UP_TO_DATE,
    )

    private companion object {
        const val TAG = "DashboardVm"
    }
}
