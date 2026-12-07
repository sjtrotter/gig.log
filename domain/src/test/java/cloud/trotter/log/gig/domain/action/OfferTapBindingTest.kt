package cloud.trotter.log.gig.domain.action

import cloud.trotter.log.gig.domain.evaluation.version
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.offer.story.OfferFixtures
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #1239: an offer tap's binding matches only the offer it was armed for, and the outcome event can name it. */
class OfferTapBindingTest {

    private val armed = OfferFixtures.pending()

    private fun region(vararg offers: PendingOffer) =
        PlatformRegion(platform = Platform.DoorDash, pendingOffers = offers.toList())

    @Test
    fun `the armed offer still presented is live`() {
        assertNull(OfferTapBinding.refusal(OfferTapBinding.of(armed), region(armed)))
    }

    @Test
    fun `a later presentation with the same hash and key is another offer`() {
        val again = armed.copy(presentedAt = armed.presentedAt + 60_000)
        assertEquals(OfferTapRefusal.INSTANCE, OfferTapBinding.refusal(OfferTapBinding.of(armed), region(again)))
    }

    @Test
    fun `an accepted survivor is not a presented offer`() {
        val accepted = armed.copy(acceptedAt = 2_000)
        assertEquals(
            OfferTapRefusal.NO_PRESENTED_OFFER,
            OfferTapBinding.refusal(OfferTapBinding.of(armed), region(accepted)),
        )
    }

    @Test
    fun `the outcome event's evaluation yields the tap's evaluation version`() {
        val binding = OfferTapBinding.of(armed)
        val payload = OfferPayload(
            offerHash = armed.offerHash,
            parsedOffer = armed.offerFields.parsedOffer,
            evaluation = armed.evaluation,
            outcome = AppEventType.OFFER_DECLINED,
            presentedAt = armed.presentedAt,
            decidedAt = 2_000,
            returnFlow = armed.returnFlow,
            offerInstanceId = armed.instanceKey,
        )
        val logged = AppEventCodec.decodePayload(AppEventType.OFFER_DECLINED, AppEventCodec.encodePayload(payload)) as OfferPayload

        assertEquals(binding.evaluationVersion, logged.evaluation?.version())
        assertEquals(binding.instanceKey, logged.offerInstanceId)
        assertEquals(binding.presentationKey, logged.parsedOffer.presentationKey)
    }

    @Test
    fun `a different evaluation has a different version`() {
        val evaluation = checkNotNull(armed.evaluation)
        assertNotEquals(evaluation.version(), evaluation.copy(score = evaluation.score + 1).version())
    }
}
