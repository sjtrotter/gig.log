package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion

/**
 * #438 B5 (item 9) — the pure odometer arbitration predicate. Since #917 it is read as a LEVEL:
 * [demand] says, for any installed state, which sessions are live and whether GPS should run, and
 * [OdometerControl] acts on it outside the effect queue. A function of region state only — no
 * Android, no wall clock, no DB read.
 *
 * **Why it exists.** The odometer was a global GPS singleton + one session anchor commanded by
 * EACH platform's own session/task diff. Under concurrency that breaks three ways: a second
 * session's Start zeroed the first's accrued miles, the first session ending killed GPS under
 * the second, and one platform's store arrival paused GPS mid-drive on the other's leg. B5 lifts
 * the decision to the cross-platform tier:
 *  - GPS runs while ANY session is live (the live-session count, [Platform]-agnostic);
 *  - GPS pauses only when EVERY live region is stationary (parked at an arrived task) and resumes
 *    the moment ANY live region starts moving again.
 *
 * The attribution decision the layer above enforces (locked, dev 2026-07-06): task-execution
 * miles belong to that task's platform; dual-online idle miles are full-to-each with an overlap
 * flag; every aggregate/IRS/CSV read anchors to the real odometer total (never Σ per-session).
 */
object OdometerArbiter {

    /**
     * The arrived task sub-flows — a region is "stationary" (parked) in exactly these
     * ([Flow.TaskPickupArrived]/[Flow.TaskDropoffArrived]). Every nav/idle/offer flow — and
     * `PostTask` — is moving.
     */
    private val STATIONARY_FLOWS = setOf(Flow.TaskPickupArrived, Flow.TaskDropoffArrived)

    /**
     * A region's own stationary signal (vet M6): **stationary ⇔ its last acted flow is an arrived
     * task sub-flow and not PostTask.** Keyed off [PlatformRegion.lastActedFlow] (the flow THIS
     * region drove, #438 item 5) rather than `activeTask.subPhase == ARRIVED`, because the two
     * diverge at PostTask-under-retire-grace — the task is still ARRIVED but the flow is `PostTask`,
     * where today's per-edge logic already Resumed. Reading the flow makes `PostTask` moving (it is
     * not in [STATIONARY_FLOWS]), so the predicate matches today's Resume-on-PostTask-entry edge.
     * A null `lastActedFlow` (legacy pre-B1 snapshot, or a region that never acted on a screen)
     * reads moving.
     */
    fun isStationary(region: PlatformRegion): Boolean = region.lastActedFlow in STATIONARY_FLOWS

    /**
     * ALL live regions are stationary (and there is at least one). A live region is one holding a
     * session — the same definition [CrossPlatformRegionStepper] counts into `activeSessionCount`
     * (paused and grace-window sessions included), so "no live session" is vacuously **false** here.
     */
    fun allLiveStationary(platforms: Map<Platform, PlatformRegion>): Boolean {
        val live = platforms.values.filter { it.session != null }
        return live.isNotEmpty() && live.all { isStationary(it) }
    }

    /**
     * #917: what the odometer should be doing for [state]. No session → GPS off; any live session
     * moving → GPS on; every live session parked at an arrived task → GPS paused (off, sessions
     * still live).
     */
    fun demand(state: AppState): OdometerDemand {
        val platforms = state.regions.platforms
        val sessions = platforms.values.mapNotNull { it.session?.sessionId }
        return OdometerDemand(
            liveSessionIds = sessions,
            tracking = sessions.isNotEmpty() && !allLiveStationary(platforms),
        )
    }
}
