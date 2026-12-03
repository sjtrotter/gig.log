package cloud.trotter.log.gig.ui.main.playbook

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.StoreReportCard
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import timber.log.Timber
import javax.inject.Inject

/** The Stores screen's state (#1513): every store on record. */
data class StoresUiState(
    /** True until the first read emits. */
    val loading: Boolean = true,
    val failed: Boolean = false,
    val records: RecordsStatus = RecordsStatus.UP_TO_DATE,
    val cards: List<StoreReportCard> = emptyList(),
)

/**
 * State holder for the Stores screen (#1513), opened from the Plan tab's "See all stores": the lifetime store report
 * cards the tab's top three come from ([AnalyticsRepository.storeReportCards], one read). Follows the shared states:
 * loading, updating, rebuilding, couldn't load. Privacy: merchant names and counts only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class StoresViewModel @Inject constructor(
    private val analyticsRepository: AnalyticsRepository,
    private val recordsStatusRepository: RecordsStatusRepository,
) : ViewModel() {

    private val attempts = MutableStateFlow(0)

    /** UDF intent: the failure pattern's Retry. */
    fun retry() {
        attempts.value++
    }

    val uiState: StateFlow<StoresUiState> = attempts.flatMapLatest { attempt ->
        analyticsRepository.storeReportCards()
            .map { StoresUiState(loading = false, cards = it) }
            .onStart { if (attempt > 0) emit(StoresUiState()) }
            .catch { e -> emit(failedRead(e)) }
            // The records status joins after the read's catch, so a failed read keeps the real status.
            .combine(recordsStatusRepository.status) { state, records -> state.copy(records = records) }
            .catch { e -> emit(failedRead(e)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StoresUiState())

    private fun failedRead(e: Throwable): StoresUiState {
        if (e is CancellationException) throw e
        // P7: the failure class only, never record contents.
        Timber.tag(TAG).w(e, "stores read failed")
        return StoresUiState(loading = false, failed = true)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "StoresVm"
    }
}
