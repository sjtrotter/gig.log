package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OdometerWitness
import cloud.trotter.log.gig.domain.state.PlatformRegion
import timber.log.Timber

/**
 * #1698 — a shift left open through a long silence ends at the next offline screen.
 *
 * The Online→Offline edge normally arms a non-authoritative `SESSION_END` that the next Online frame cancels, because
 * a quick offline flash inside a live shift is common. After hours with no online screen from the platform, the
 * offline screen is not a flash: the shift is over, and the dasher going online again starts a new one. Without this
 * rule that resume cancelled the end and the new shift merged into the stale one.
 *
 * The evidence is [PlatformRegion.lastOnlineEvidence], stamped by [stampOnlineEvidence]. The threshold is
 * per-platform policy data ([TransitionPolicy.staleShiftSilenceMs], null = disabled). When the offline screen lands at
 * or past the threshold, the end is armed authoritative at that frame ([armAtOfflineEdge]): a resume cannot cancel it,
 * a task-flow screen still can (as for the summary's end, #431), and a hint-only online screen arms the #1311 graced
 * start of the next shift. The end is stamped at the offline frame, never backdated to the last evidence: the time in
 * between is unobserved, not proven idle.
 *
 * The miles are another matter (#1708): the odometer kept counting through the silence, so the stale end freezes the
 * last evidence, with the odometer total its screen carried, as the shift's mileage cutoff
 * (`PendingDestructive.mileageCutoff`). The `DASH_STOP` carries it and the fold measures the shift to that total. No
 * driving gig.log did not observe is attributed to the shift; the dasher's mileage correction stays the repair path.
 *
 * A Paused shift keeps its countdown and pause-safety path; the rule reads only an Online region. Nothing here reads a
 * wall clock or a platform literal.
 */
internal object StaleShiftEnd {

    /**
     * Stamp [obs] as online evidence for [region]'s live shift: an own screen with a flow that implies Online. Clicks,
     * notifications, timeouts and flow-less (inherited-flow) frames never stamp, and the stamp never moves backwards.
     * A foreign platform's observation never reaches this region (`StateMachine.stepPlatforms`). Runs after the step,
     * so the offline edge reads the anchor as it stood before the frame.
     */
    fun stampOnlineEvidence(region: PlatformRegion, obs: Observation, policy: TransitionPolicy): PlatformRegion {
        if (region.session == null) return region
        val last = region.lastOnlineEvidence
        if (last != null && last.at >= obs.timestamp) return region
        val witness = onlineEvidence(obs, policy) ?: return region
        return region.copy(lastOnlineEvidence = witness)
    }

    /**
     * [obs] as online evidence (an own screen whose non-null flow implies Online): its timestamp and the odometer
     * total it carried, else null.
     */
    fun onlineEvidence(obs: Observation, policy: TransitionPolicy): OdometerWitness? {
        val screen = obs as? Observation.Screen ?: return null
        val flow = screen.flow ?: return null
        if (policy.resolveMode(flow, screen.modeHint) != Mode.Online) return null
        return OdometerWitness(at = obs.timestamp, totalMiles = screen.odometerMiles)
    }

    /**
     * True while an Offline-origin pending start (#1311) must wait for the authoritative end standing over the live
     * shift: its 8 s grace can lapse before the end's 10 s one, and committing it then would resume the OLD shift.
     * Kept, it commits on the frame or wake that commits the end, as the first step of the new shift (`since` kept).
     */
    fun startWaitsForEnd(region: PlatformRegion): Boolean =
        region.mode == Mode.Offline && region.session != null && region.pendingDestructive?.let {
            it.kind == DestructiveKind.SESSION_END && it.authoritative
        } == true

    /**
     * True when this step committed the stale end a lapsed start was held for ([heldBefore], read before the
     * destructive expiry) and the start is due. A start wake deferred by [startWaitsForEnd] is spent, and an end wake
     * landing exactly on the start's deadline is not "strictly past" it, so without this the start would be stranded.
     */
    fun startReleasedByEnd(heldBefore: Boolean, region: PlatformRegion, startDeadline: Long, obs: Observation): Boolean =
        heldBefore && !startWaitsForEnd(region) && obs.timestamp >= startDeadline

    /**
     * Arm the shift end at the Online/Paused→Offline mode edge. [prev] is the region before the edge, [region] the one
     * with the new mode. Authoritative when [prev] was Online on a live shift and its last online evidence is at
     * least the platform's threshold old at this offline screen, with that evidence frozen as the mileage cutoff;
     * otherwise the ordinary end a resume cancels.
     */
    fun armAtOfflineEdge(
        prev: PlatformRegion,
        region: PlatformRegion,
        obs: Observation,
        policy: TransitionPolicy,
    ): PlatformRegion {
        val silenceMs = staleSilenceMs(prev, obs, policy)
        val armed = region.armSessionEndGrace(
            obs.timestamp, policy, authoritative = silenceMs != null,
            mileageCutoff = prev.lastOnlineEvidence.takeIf { silenceMs != null },
        )
        if (silenceMs != null && armed !== region) {
            Timber.tag("StateMachine").d(
                "Stale shift ends at offline screen: platform=${prev.platform.wire} " +
                    "session=${prev.session?.sessionId} silenceS=${silenceMs / 1_000} " +
                    "thresholdMs=${policy.staleShiftSilenceMs(prev.platform)}",
            )
        }
        return armed
    }

    /** The silence that makes this offline screen a stale shift's end, or null when the rule does not apply. */
    private fun staleSilenceMs(prev: PlatformRegion, obs: Observation, policy: TransitionPolicy): Long? {
        if (obs !is Observation.Screen || prev.session == null || prev.mode != Mode.Online) return null
        val threshold = policy.staleShiftSilenceMs(prev.platform) ?: return null
        val anchor = prev.lastOnlineEvidence ?: return null
        return (obs.timestamp - anchor.at).takeIf { it >= threshold }
    }
}
