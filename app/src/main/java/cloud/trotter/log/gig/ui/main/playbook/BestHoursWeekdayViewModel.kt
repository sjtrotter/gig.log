package cloud.trotter.log.gig.ui.main.playbook

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.core.data.analytics.currentLocalDateFlow
import cloud.trotter.log.gig.domain.analytics.BestHours
import cloud.trotter.log.gig.domain.analytics.BestHoursByWeekday
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.WeekdayHours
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

/** The By weekday screen's state (#1513). */
data class BestHoursWeekdayUiState(
    /** True until the first read emits. */
    val loading: Boolean = true,
    val failed: Boolean = false,
    val records: RecordsStatus = RecordsStatus.UP_TO_DATE,
    /** Every weekday's hours over the last 12 weeks; null before the first read. */
    val week: BestHoursByWeekday? = null,
    /** The weekday the driver picked (0=Monday), or null until they pick one. */
    val chosenDay: Int? = null,
    /** Today's weekday (0=Monday): where the screen opens when nothing ranks. */
    val todayIndex: Int = 0,
) {
    /** The weekday shown: the one picked, else the top window's, else today's. */
    val dayIndex: Int get() = chosenDay ?: week?.bestDayIndex ?: todayIndex

    /** The shown weekday's hours, or null before the first read. */
    val day: WeekdayHours? get() = week?.days?.getOrNull(dayIndex)
}

/**
 * State holder for the By weekday screen (#1513), one tap below the Plan tab's best hours. It reads the same
 * hour-of-week samples the tab does and cuts them to the same 12 weeks through [BestHours.byWeekday], so each
 * weekday's best window is the window and rate the tab lists. The picked weekday lives in the [SavedStateHandle].
 * Follows the shared states: loading, updating, rebuilding, couldn't load.
 *
 * Privacy: aggregate economics by hour only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BestHoursWeekdayViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val analyticsRepository: AnalyticsRepository,
    private val recordsStatusRepository: RecordsStatusRepository,
) : ViewModel() {

    private val attempts = MutableStateFlow(0)

    private val chosen: StateFlow<Int?> = savedStateHandle.getStateFlow(KEY_DAY, null)

    /** UDF intent: the failure pattern's Retry. */
    fun retry() {
        attempts.value++
    }

    /** UDF intent: a weekday chip, 0=Monday. */
    fun selectDay(dayIndex: Int) {
        savedStateHandle[KEY_DAY] = dayIndex.coerceIn(0, DAYS - 1)
    }

    val uiState: StateFlow<BestHoursWeekdayUiState> = attempts.flatMapLatest { attempt ->
        combine(currentLocalDateFlow(), analyticsRepository.hourOfWeekSamples()) { today, samples ->
            BestHoursWeekdayUiState(
                loading = false,
                week = BestHours.byWeekday(samples, today),
                todayIndex = today.dayOfWeek.value - 1,
            )
        }
            .onStart { if (attempt > 0) emit(BestHoursWeekdayUiState()) }
            .catch { e -> emit(failedRead(e)) }
            // The records status joins after the read's catch, so a failed read keeps the real status.
            .combine(recordsStatusRepository.status) { state, records -> state.copy(records = records) }
            .catch { e -> emit(failedRead(e)) }
            .combine(chosen) { state, day -> state.copy(chosenDay = day) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), BestHoursWeekdayUiState())

    private fun failedRead(e: Throwable): BestHoursWeekdayUiState {
        if (e is CancellationException) throw e
        // P7: the failure class only, never record contents.
        Timber.tag(TAG).w(e, "best hours read failed")
        return BestHoursWeekdayUiState(loading = false, failed = true)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "BestHoursVm"
        const val KEY_DAY = "day"
        const val DAYS = 7
    }
}
