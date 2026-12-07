package cloud.trotter.log.gig.domain.state

import kotlinx.serialization.Serializable

/**
 * #1708: gig.log's GPS odometer total at one observation, taken once when the screen was admitted
 * (`Observation.Screen.odometerMiles`) and journaled with it, so a crash-recovery replay reads the same number and
 * never samples the live odometer. A total and a time, never a location.
 *
 * @param at the observation's `obs.timestamp`.
 * @param totalMiles the cumulative total in miles (`OdometerRepository.totalMiles`), null when the odometer had not
 *   loaded or the frame was never sampled: a missing reading, never zero.
 */
@Serializable
data class OdometerWitness(
    val at: Long,
    val totalMiles: Double? = null,
)
