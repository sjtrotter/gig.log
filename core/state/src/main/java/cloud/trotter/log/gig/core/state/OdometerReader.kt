package cloud.trotter.log.gig.core.state

/**
 * #1708: the live odometer total [StateManagerV2] reads once per admitted screen (`Observation.Screen.odometerMiles`).
 * `:app` binds it to `OdometerRepository.totalMiles`: a scalar total in miles, null until the persisted total has
 * loaded. Read only on the live path; a crash-recovery replay uses the journaled value and never calls it.
 */
fun interface OdometerReader {
    fun totalMiles(): Double?

    companion object {
        /** No odometer: for tests that build a manager without one. Every frame carries a missing reading. */
        val NONE = OdometerReader { null }
    }
}
