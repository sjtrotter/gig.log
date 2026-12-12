package cloud.trotter.log.gig.core.state

/**
 * #917: the odometer's level for one installed state ([OdometerArbiter.demand]).
 *
 * @param liveSessionIds every session currently held by a platform region, in region order.
 * @param tracking GPS should run: at least one live session and not all of them parked.
 */
data class OdometerDemand(val liveSessionIds: List<String>, val tracking: Boolean)

/**
 * #917: the odometer's control boundary. [StateManagerV2] hands it the demand of every state it installs live and
 * once for the final restored state, never during the historical replay, so GPS and the per-session anchors do not
 * depend on the effect queue draining. `:app` binds the implementation, which runs the work in its own ordered
 * worker; this call only hands the demand over and never suspends.
 */
fun interface OdometerControl {
    /**
     * @param restored true for the state a crash recovery installed: its sessions started in an earlier process, so
     *   their anchors are restored, never created.
     */
    fun onStateInstalled(demand: OdometerDemand, restored: Boolean)

    companion object {
        /** No odometer: for tests that build a manager without one. */
        val NONE = OdometerControl { _, _ -> }
    }
}
