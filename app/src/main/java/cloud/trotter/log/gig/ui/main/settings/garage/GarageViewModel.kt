package cloud.trotter.log.gig.ui.main.settings.garage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cloud.trotter.log.gig.core.data.vehicle.Garage
import cloud.trotter.log.gig.core.data.vehicle.GarageRepository
import cloud.trotter.log.gig.state.vehicle.VehicleSwapLock
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class GarageViewModel @Inject constructor(
    private val garageRepository: GarageRepository,
    private val lock: VehicleSwapLock,
) : ViewModel() {
    /** Bumped by [retry]; every bump reads the saved vehicles again. */
    private val attempts = MutableStateFlow(0)

    /** Null until the saved vehicles are read, and again while a retry reads them. */
    val garage: StateFlow<Garage?> = attempts.flatMapLatest { attempt ->
        garageRepository.garage.onStart<Garage?> { if (attempt > 0) emit(null) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    private val writer = GarageWriter(viewModelScope, "Garage")
    val busy = writer.busy
    val failure = writer.failure

    fun select(id: String) = writer.write { garageRepository.selectVehicle(id) }
    fun swapLocked(): Boolean = lock.locked()

    /** UDF intent: the unreadable state's Retry. Reads the vehicles again; nothing is written. */
    fun retry() {
        writer.clearUnreadable()
        attempts.value++
    }
}
