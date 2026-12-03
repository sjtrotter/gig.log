package cloud.trotter.log.gig.ui.main.playbook

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.analytics.WeeklyPlanRepository
import cloud.trotter.log.gig.core.data.analytics.currentLocalDateFlow
import cloud.trotter.log.gig.domain.analytics.BestHours
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanGrader
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanSchedule
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import timber.log.Timber
import javax.inject.Inject

/**
 * State holder for the **Plan** tab (#1024 section C, #1513): UDF state out, no writes. Every surface is a read of the
 * driver's own record.
 *
 * **No new reads.** The hour-of-week samples are the Weekly Plan's own read (#981): the plan card grades this week's
 * saved plan against the whole record, and the best hours take the last 12 weeks of the same samples through
 * [BestHours.list], the planner's own windows and ranking. The store report cards are the retired Patterns tab's.
 * Nothing new is queried, no schema moves.
 *
 * **The grade is computed here, once.** Grading this week's plan against the record is exactly what the progress card
 * needs (see `PlanProgress`), and doing it in the ViewModel keeps the pure grader the single owner of "what happened
 * inside these windows".
 *
 * Reactive by construction: the read-model sources are Room-invalidation Flows (a shift folded while the screen is open
 * re-grades the week and re-ranks the hours), the plan store is a DataStore Flow, and the local-date flow re-anchors
 * the week and the 12 weeks at midnight.
 *
 * A failed read becomes [PlaybookUiState.failed] (one WARN, the failure class only) and [retry] re-subscribes; the
 * records status rides the same combine so REBUILDING holds the cards back.
 *
 * Privacy: aggregate economics, hour-of-week counts and merchant names only. No customer data of any kind reaches this
 * surface (Principle 6).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlaybookViewModel @Inject constructor(
    private val analyticsRepository: AnalyticsRepository,
    private val weeklyPlanRepository: WeeklyPlanRepository,
    private val recordsStatusRepository: RecordsStatusRepository,
) : ViewModel() {

    /** Bumped by [retry]; every bump re-subscribes the tab's reads. */
    private val attempts = MutableStateFlow(0)

    /** UDF intent: the failure pattern's Retry. */
    fun retry() {
        attempts.value++
    }

    val uiState: StateFlow<PlaybookUiState> = attempts.flatMapLatest { attempt ->
        playbookState()
            .onStart { if (attempt > 0) emit(PlaybookUiState()) }
            .catch { e ->
                if (e is CancellationException) throw e
                // P7: the failure class only, never record contents.
                Timber.tag(TAG).w(e, "playbook read failed")
                emit(PlaybookUiState(loading = false, failed = true))
            }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PlaybookUiState())

    private fun playbookState() = combine(
        currentLocalDateFlow(),
        weeklyPlanRepository.savedPlans,
        recordsStatusRepository.status,
        analyticsRepository.hourOfWeekSamples(),
        analyticsRepository.storeReportCards(),
    ) { day, savedPlans, records, samples, storeCards ->
        // The week the driver is IN — `weekStartOf`, not `planWeekStart`: on a Sunday evening those differ, and the
        // tab shows the plan being worked, not the one being drafted (the #981 Home-pointer rule).
        val weekStart = WeeklyPlanSchedule.weekStartOf(day)
        // F3 (#1024 review): a plan with NO windows is not a plan. `WeeklyPlanCodec.decode` drops structurally
        // impossible windows while keeping the plan row, so a corrupt or older-shaped blob can decode to a window-less
        // plan carrying a live `projectedKept`, which would render "Not started, 0 hours scheduled, $280 projected"
        // forever. Fail closed at the first consumer: it is the honest no-plan state.
        val plan = savedPlans.firstOrNull { it.weekStart == weekStart && it.windows.isNotEmpty() }
        PlaybookUiState(
            loading = false,
            records = records,
            bestHours = BestHours.list(samples, day),
            planGrade = plan?.let { WeeklyPlanGrader.grade(it, samples) },
            storeCards = storeCards,
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "PlaybookVm"
    }
}
