package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.EventMetadata
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnswerUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnsweredPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieLine
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1606: the tie answer and undo folds judge an ended shift at their log position and carry no context. */
class OfferTieFoldsTest {
    private val ended = SessionFoldContext("S1", Platform.DoorDash, 100L, 200L, endedAt = 200L)

    private fun ev(type: AppEventType, payload: AppEventPayload?, envelopeSession: String? = "S1") = SequencedAppEvent(
        sequenceId = 42,
        event = AppEvent(type, 999_999L, envelopeSession, payload),
        metadata = EventMetadata(odometer = 999.0),
    )

    private fun line(seq: Long, cents: Long) = OfferTieLine(seq, null, PayBasis.NONE, cents)

    private fun answer(lines: List<OfferTieLine> = listOf(line(7, 400), line(8, 400)), job: String = "J1", offer: Long = 5) =
        OfferTieAnsweredPayload("S1", job, offer, lines)

    private fun fold(type: AppEventType, payload: AppEventPayload?, context: SessionFoldContext? = ended, envelope: String? = "S1") =
        RecordFolds.foldEvent(ev(type, payload, envelope), context, null)

    @Test fun `both events are bookkeeping`() {
        assertTrue(AppEventType.OFFER_TIE_ANSWERED in RecordFolds.BOOKKEEPING_EVENTS)
        assertTrue(AppEventType.OFFER_TIE_ANSWER_UNDONE in RecordFolds.BOOKKEEPING_EVENTS)
    }

    @Test fun `a good answer folds the decision with no context`() { // non-vacuous
        val outcome = fold(AppEventType.OFFER_TIE_ANSWERED, answer())
        assertNull(outcome.context)
        assertNull(outcome.skip)
        assertEquals(OfferTieAnswerFold("S1", "J1", 5, mapOf(7L to 400L, 8L to 400L), 42), outcome.offerTieAnswer)
    }

    @Test fun `an answer with no estimate lines still folds`() {
        assertEquals(OfferTieAnswerFold("S1", "J1", 5, emptyMap(), 42), fold(AppEventType.OFFER_TIE_ANSWERED, answer(emptyList())).offerTieAnswer)
    }

    @Test fun `an answer on a running, unknown or other shift is a counted skip`() {
        val skip = "OFFER_TIE_ANSWERED: target shift unknown or not ended at this log position"
        assertEquals(skip, fold(AppEventType.OFFER_TIE_ANSWERED, answer(), ended.copy(endedAt = null)).skip)
        assertEquals(skip, fold(AppEventType.OFFER_TIE_ANSWERED, answer(), null).skip)
        assertEquals(skip, fold(AppEventType.OFFER_TIE_ANSWERED, answer(), envelope = "S2").skip)
        assertEquals("OFFER_TIE_ANSWERED: missing/malformed payload", fold(AppEventType.OFFER_TIE_ANSWERED, null).skip)
    }

    @Test fun `a malformed answer is a counted skip`() {
        val malformed = "OFFER_TIE_ANSWERED: malformed answer"
        assertEquals(malformed, fold(AppEventType.OFFER_TIE_ANSWERED, answer(job = " ")).skip)
        assertEquals(malformed, fold(AppEventType.OFFER_TIE_ANSWERED, answer(offer = 0)).skip)
        assertEquals(malformed, fold(AppEventType.OFFER_TIE_ANSWERED, answer(listOf(line(7, 400), line(7, 400)))).skip)
        assertEquals(malformed, fold(AppEventType.OFFER_TIE_ANSWERED, answer(listOf(line(7, -1)))).skip)
    }

    @Test fun `an undo folds on an ended shift only`() {
        val undo = OfferTieAnswerUndonePayload("S1", "J1", 5)
        assertEquals(OfferTieUndoFold("S1", "J1", 5, 42), fold(AppEventType.OFFER_TIE_ANSWER_UNDONE, undo).offerTieUndo)
        assertEquals(
            "OFFER_TIE_ANSWER_UNDONE: target shift unknown or not ended at this log position",
            fold(AppEventType.OFFER_TIE_ANSWER_UNDONE, undo, ended.copy(endedAt = null)).skip,
        )
        assertEquals("OFFER_TIE_ANSWER_UNDONE: malformed undo", fold(AppEventType.OFFER_TIE_ANSWER_UNDONE, undo.copy(jobId = "")).skip)
    }
}
