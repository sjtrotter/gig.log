package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.PlatformRegion

/**
 * #1097 — one automatic confirm-decline tap per offer presentation.
 *
 * DoorDash's confirm-decline sheet is admitted more than once per decline (before and after the dasher's own tap),
 * and each admitted frame used to arm its own tap. The fielded pair sat more than one settle wait apart, so the
 * second arm did not replace the first in the engine's (type, platform) timer slot: two taps, two denial WARNs.
 *
 * The latch is [cloud.trotter.log.gig.domain.state.PendingOffer.confirmDeclineArmedAt] on the observing platform's
 * presented offer. [latchConfirmDeclineArm] sets it on the first frame that qualifies ([confirmDeclineArmTarget]);
 * `EffectMap.diffConfirmDeclineAction` arms only when the same frame qualifies and the previous state had no latch
 * for that presentation (`PendingOffer.instanceKey`). One predicate feeds both, so the stepper's latch and the
 * emitter's arm cannot disagree.
 *
 * The frame must carry the button binding. The sheet can be admitted first without it (the `ddb1d4` render): that
 * frame arms nothing and latches nothing, and the populated re-render that follows arms once. Recognizing the sheet
 * is never taken as proof that a tap was armed.
 */
internal fun confirmDeclineArmTarget(obs: Observation, region: PlatformRegion?): NodeRef? {
    val screen = obs as? Observation.Screen ?: return null
    val target = screen.targets[RuleAction.CONFIRM_DECLINE.targetBindName] ?: return null
    // #438 B3 (vet M3): a live offer is the OBSERVING platform's own presented offer.
    return target.takeIf { region?.presentedOffer() != null }
}

/**
 * Stamp the presented offer's confirm-decline latch on the first qualifying frame. Called last in the step wrapper,
 * on the region `EffectMap` diffs as `next`, so no early return skips it and the presented offer is the final one.
 */
internal fun latchConfirmDeclineArm(region: PlatformRegion, obs: Observation): PlatformRegion {
    if (confirmDeclineArmTarget(obs, region) == null) return region
    val presented = region.presentedOffer() ?: return region
    if (presented.confirmDeclineArmedAt != null) return region
    return region.copy(
        pendingOffers = region.pendingOffers.map {
            if (it === presented) presented.copy(confirmDeclineArmedAt = obs.timestamp) else it
        },
    )
}
