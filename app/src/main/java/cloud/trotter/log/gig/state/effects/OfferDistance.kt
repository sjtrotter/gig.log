package cloud.trotter.log.gig.state.effects

import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import kotlinx.coroutines.CoroutineScope
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #1729: the trip an offer is evaluated on, the one input [OfferDistance] resolves before the one evaluation.
 *
 * [offer] is the parsed offer with its trip distance. [instanceKey] pins the result to the presentation that asked; it
 * is set only on a result that waited (a delayed result can outlive its presentation), and null on one resolved in the
 * same queue turn, which lands exactly as every offer always has.
 */
data class ResolvedTrip(val offer: ParsedOffer, val instanceKey: String?)

/**
 * #1729: the first step of the side-effect engine's ONE offer pipeline (resolve the trip distance, evaluate with the
 * unchanged evaluator, emit one loopback). Which distance an offer gets is decided by the basis its rule declares,
 * carried as data on the effect, never by its platform:
 *
 * - `whole_trip` (the default, every rule that declares nothing): no store leg on the effect, so the parsed miles
 *   resolve now, in the engine's queue turn: the same timing and result as before.
 * - `delivery_leg`: the effect carries the store leg, and [StoreLegEvaluations] resolves the trip after its bounded
 *   wait for the address and the lookup (parsed miles plus the drive to the store, or the parsed miles when anything
 *   is missing).
 *
 * Both end in the same [evaluate] call; the only difference is when the distance resolves. Flipping a platform's rule
 * to `delivery_leg` is the whole change that would give it a store leg.
 */
@Singleton
class OfferDistance @Inject constructor(
    private val deliveryLeg: StoreLegEvaluations,
) {
    /**
     * Resolves [effect]'s trip and calls [evaluate] once with it, or not at all for an address hand-over or while
     * [recovering]: a journal replay runs no evaluation (#1773). A replayed result still lands from the journal; an offer
     * left with none is marked unrequested by the recovery hygiene and asks again on its first live card frame, so a
     * replayed computation never races that retry.
     */
    suspend fun resolve(
        scope: CoroutineScope,
        effect: AppEffect.EvaluateOffer,
        recovering: Boolean = false,
        evaluate: suspend (ResolvedTrip) -> Unit,
    ) {
        if (recovering) {
            Timber.tag("Effects").d("Offer evaluation %s not run during the recovery replay", effect.offerHash.take(8))
            return
        }
        val leg = effect.pickupLeg
        if (leg == null) {
            evaluate(ResolvedTrip(effect.parsedOffer, instanceKey = null))
            return
        }
        deliveryLeg.resolve(scope, effect, leg, evaluate)
    }

    companion object {
        /** Every offer on its parsed miles: the engine's default where no lookup is wired (tests). */
        val PARSED_MILES_ONLY = OfferDistance(StoreLegEvaluations.OFF)
    }
}
