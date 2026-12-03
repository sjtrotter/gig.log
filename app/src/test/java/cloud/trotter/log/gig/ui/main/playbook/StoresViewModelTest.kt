package cloud.trotter.log.gig.ui.main.playbook

import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.analytics.AnalyticsRepository
import cloud.trotter.log.gig.core.data.analytics.RecordsStatusRepository
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.StoreReportCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** #1513: the Stores ViewModel carries every store and follows the shared states. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoresViewModelTest {

    private val analyticsRepository: AnalyticsRepository = mock()
    private val recordsStatus = MutableStateFlow(RecordsStatus.UP_TO_DATE)
    private val recordsStatusRepository: RecordsStatusRepository = mock { on { status } doReturn recordsStatus }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.runWithViewModel(body: (StoresViewModel) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = StoresViewModel(analyticsRepository, recordsStatusRepository)
        val collector = launch { viewModel.uiState.collect { } }
        testScheduler.runCurrent()
        try {
            body(viewModel)
        } finally {
            collector.cancel()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `every store rides through, with the records status`() = runTest {
        whenever(analyticsRepository.storeReportCards()).thenAnswer { flowOf(List(5) { card("Store $it") }) }
        runWithViewModel { viewModel ->
            assertFalse(viewModel.uiState.value.loading)
            assertEquals(5, viewModel.uiState.value.cards.size)
            recordsStatus.value = RecordsStatus.REBUILDING
            testScheduler.runCurrent()
            assertEquals(RecordsStatus.REBUILDING, viewModel.uiState.value.records)
        }
    }

    @Test
    fun `a failed read becomes the failed state and retry reads again`() = runTest {
        var reads = 0
        whenever(analyticsRepository.storeReportCards()).thenAnswer {
            reads++
            if (reads == 1) flow<List<StoreReportCard>> { error("read failed") } else flowOf(emptyList())
        }
        runWithViewModel { viewModel ->
            assertTrue(viewModel.uiState.value.failed)
            viewModel.retry()
            testScheduler.runCurrent()
            assertFalse(viewModel.uiState.value.failed)
            assertFalse(viewModel.uiState.value.loading)
            assertEquals(2, reads)
        }
    }

    private fun card(name: String) = StoreReportCard(
        storeKey = "doordash|${name.lowercase()}|1",
        platform = "doordash",
        normalizedChain = name.lowercase(),
        chainDisplay = name,
        runningKey = "1",
        address = null,
        locationKnown = true,
        pickups = 1,
        deliveries = 1,
        gross = 10.0,
        net = 8.0,
        avgDwellMillis = null,
        p50DwellMillis = null,
        p95DwellMillis = null,
        firstSeenAt = 0L,
        lastSeenAt = 0L,
    )
}
