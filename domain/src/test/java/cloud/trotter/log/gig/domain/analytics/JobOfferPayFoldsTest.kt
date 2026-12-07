package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayAttributedPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayLine
import cloud.trotter.log.gig.domain.state.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #1490: the `JOB_OFFER_PAY_ATTRIBUTED` fold needs its shift at its log position; every malformed shape skips. */
class JobOfferPayFoldsTest {
    private val live = SessionFoldContext("S1", Platform.DoorDash, 100L, 200L, endedAt = null)
    private val malformed = "JOB_OFFER_PAY_ATTRIBUTED: malformed attribution"

    private fun attributed(
        lines: List<JobOfferPayLine> = listOf(JobOfferPayLine("t1", 600), JobOfferPayLine("t2", 600)),
        quoteCents: Long = 1200,
        jobId: String = "J1",
    ) = JobOfferPayAttributedPayload(sessionId = "S1", jobId = jobId, quoteCents = quoteCents, lines = lines)

    private fun fold(payload: AppEventPayload?, context: SessionFoldContext? = live, envelope: String? = "S1") =
        RecordFolds.foldEvent(
            SequencedAppEvent(42, AppEvent(AppEventType.JOB_OFFER_PAY_ATTRIBUTED, 999_999L, envelope, payload)),
            context,
            null,
        )

    @Test fun `a valid attribution folds with no context`() {
        val outcome = fold(attributed())
        assertNull(outcome.skip)
        assertNull(outcome.context)
        assertEquals(JobOfferPayFold("S1", "J1", 1200, listOf("t1" to 600L, "t2" to 600L), 42), outcome.jobOfferPay)
        val p = attributed()
        assertEquals(p, AppEventCodec.decodePayload(AppEventType.JOB_OFFER_PAY_ATTRIBUTED, AppEventCodec.encodePayload(p)))
    }

    @Test fun `an unknown shift, or one that does not match the envelope, is a counted skip`() {
        val unknown = "JOB_OFFER_PAY_ATTRIBUTED: target shift unknown at this log position"
        assertEquals(unknown, fold(attributed(), context = null).skip)
        assertEquals(unknown, fold(attributed(), envelope = "other").skip)
        assertEquals("JOB_OFFER_PAY_ATTRIBUTED: missing/malformed payload", fold(null).skip)
    }

    @Test fun `every malformed shape is a counted skip`() {
        listOf(
            attributed(jobId = " "),
            attributed(quoteCents = 0),
            attributed(lines = emptyList()),
            attributed(lines = listOf(JobOfferPayLine("", 600))),
            attributed(lines = listOf(JobOfferPayLine("t1", -1))),
            attributed(lines = listOf(JobOfferPayLine("t1", 300), JobOfferPayLine("t1", 300))),
            attributed(lines = listOf(JobOfferPayLine("t1", 601), JobOfferPayLine("t2", 600))),
        ).forEach { assertEquals(it.toString(), malformed, fold(it).skip) }
    }
}
