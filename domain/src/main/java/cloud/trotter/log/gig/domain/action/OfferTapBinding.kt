package cloud.trotter.log.gig.domain.action

import cloud.trotter.log.gig.domain.evaluation.version
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.PlatformRegion
import kotlinx.serialization.Serializable

/**
 * #1239: the offer a tap on an offer control ([RuleAction.actsOnOffer]) was armed for.
 *
 * `SideEffectEngine` refuses an automated offer tap unless [refusalIn] finds this offer still presented in the
 * platform region it reads at dispatch: a card refreshed, replaced or gone since the arm means the button on screen is
 * no longer this offer's. A dasher's own press carries a binding too but is not gated on it.
 *
 * [presentationKey] is null for a rule that declares no presentation identity (the economics default); null then
 * matches only null, and any hash change on such a card is already a new presentation. [instanceKey] is
 * `PendingOffer.instanceKey`, the identity the outcome event records as `offerInstanceId`. [evaluationVersion] is
 * provenance only ([cloud.trotter.log.gig.domain.evaluation.version]); null when no evaluation had landed.
 */
@Serializable
data class OfferTapBinding(
    val offerHash: String,
    val presentationKey: String?,
    val instanceKey: String,
    val evaluationVersion: String?,
) {
    /** Why this binding is not [region]'s live presented offer, or null when it is. */
    fun refusalIn(region: PlatformRegion?): OfferTapRefusal? {
        val live = region?.presentedOffer() ?: return OfferTapRefusal.NO_PRESENTED_OFFER
        return when {
            live.offerHash != offerHash -> OfferTapRefusal.OFFER_HASH
            live.offerFields.parsedOffer.presentationKey != presentationKey -> OfferTapRefusal.PRESENTATION_KEY
            live.instanceKey != instanceKey -> OfferTapRefusal.INSTANCE
            else -> null
        }
    }

    companion object {
        /** Why a tap bound to [binding] may not act in [region]; a missing binding is refused (fail closed). */
        fun refusal(binding: OfferTapBinding?, region: PlatformRegion?): OfferTapRefusal? =
            if (binding == null) OfferTapRefusal.NO_BOUND_OFFER else binding.refusalIn(region)

        fun of(offer: PendingOffer) = OfferTapBinding(
            offerHash = offer.offerHash,
            presentationKey = offer.offerFields.parsedOffer.presentationKey,
            instanceKey = offer.instanceKey,
            evaluationVersion = offer.evaluation?.version(),
        )
    }
}

/** The tap log line's offer part: hashes and the instance key only (principle 7). Empty without a binding. */
fun OfferTapBinding?.logSuffix(): String =
    this?.let { " for offer $offerHash (instance $instanceKey, evaluation $evaluationVersion)" }.orEmpty()

/** #1239: why an automated offer tap was refused. Logged by name; carries no offer content. */
enum class OfferTapRefusal {
    /** The tap carries no offer binding. */
    NO_BOUND_OFFER,

    /** The platform has no presented offer now. */
    NO_PRESENTED_OFFER,

    /** The presented offer's hash moved: a refreshed or replaced card. */
    OFFER_HASH,

    /** The presented offer's presentation key differs. */
    PRESENTATION_KEY,

    /** Same hash and key, but another presentation of it. */
    INSTANCE,
}
