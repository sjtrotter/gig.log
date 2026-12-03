package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.PlatformRegion

/**
 * #1097 — one automatic confirm-decline tap per sheet opening.
 *
 * DoorDash's confirm-decline sheet is admitted more than once per decline, and each admitted frame used to arm its
 * own tap. The fielded pair sat more than one settle wait apart, so the second arm did not replace the first in the
 * engine's (SETTLE_UI, platform) timer slot: two taps, two denial WARNs.
 *
 * The latch is [cloud.trotter.log.gig.domain.state.PendingOffer.confirmDeclineArmedAt] on the observing platform's
 * presented offer. [latchConfirmDeclineArm] sets it on the first frame that qualifies ([confirmDeclineArmTarget]).
 * `EffectMap.diffConfirmDeclineAction` arms on a qualifying frame when the previous state had no latch for that
 * presentation (`PendingOffer.instanceKey`), or when the frame lands inside the first arm's settle wait. An arm in
 * that window replaces the pending timer, so it is still one tap, aimed by the fresher frame (the sheet animates in);
 * the latch is not re-stamped, so the window cannot slide. Outside it, nothing arms. One predicate feeds the stepper
 * and the emitter, so the latch and the arm cannot disagree.
 *
 * The frame must carry the button binding. The sheet can be admitted first without it (the `ddb1d4` render): that
 * frame arms nothing and latches nothing, and the populated re-render that follows arms. Recognizing the sheet is
 * never taken as proof that a tap was armed.
 *
 * A card frame of the same presentation after the latch ([cloud.trotter.log.gig.domain.state.PendingOffer.lastCardFrameAt]
 * past it, the #1610 sign that the dasher cancelled the sheet) clears the latch, so a reopened sheet arms again.
 */
internal fun confirmDeclineArmTarget(obs: Observation, region: PlatformRegion?): NodeRef? {
    val screen = obs as? Observation.Screen ?: return null
    val target = screen.targets[RuleAction.CONFIRM_DECLINE.targetBindName] ?: return null
    // #438 B3 (vet M3): a live offer is the OBSERVING platform's own presented offer.
    return target.takeIf { region?.presentedOffer() != null }
}

/**
 * Keep the presented offer's confirm-decline latch: clear it once a card frame follows it (the sheet was cancelled),
 * then stamp it on the first qualifying frame. Called last in the step wrapper, on the region `EffectMap` diffs as
 * `next`, so no early return skips it and the presented offer is the final one.
 */
internal fun latchConfirmDeclineArm(region: PlatformRegion, obs: Observation): PlatformRegion {
    val presented = region.presentedOffer() ?: return region
    val armedAt = presented.confirmDeclineArmedAt
    val cardBack = armedAt != null && (presented.lastCardFrameAt ?: Long.MIN_VALUE) > armedAt
    val latch = when {
        cardBack -> null
        armedAt != null -> armedAt
        confirmDeclineArmTarget(obs, region) != null -> obs.timestamp
        else -> null
    }
    if (latch == armedAt) return region
    return region.copy(
        pendingOffers = region.pendingOffers.map {
            if (it === presented) presented.copy(confirmDeclineArmedAt = latch) else it
        },
    )
}
