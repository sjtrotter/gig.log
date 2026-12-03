package cloud.trotter.log.gig.domain.model.event

import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.model.event.payload.ExpenseLoggedPayload
import cloud.trotter.log.gig.domain.model.event.payload.FuelFillupPayload
import cloud.trotter.log.gig.domain.model.event.payload.LedgerEntryVoidedPayload
import cloud.trotter.log.gig.domain.evaluation.OfferAction
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryReceiptRepricePayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesOperation
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportOperation
import cloud.trotter.log.gig.domain.model.pay.ParsedPay
import cloud.trotter.log.gig.domain.model.pay.ParsedPayItem
import cloud.trotter.log.gig.domain.model.event.payload.JobAcceptMismatchPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferOutcomeCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferOutcomeResolution
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.TaskUnassignedPayload
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptObservedPayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchLine
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchRole
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchedPayload
import cloud.trotter.log.gig.domain.state.ReceiptProofGap
import cloud.trotter.log.gig.domain.state.ReceiptScope
import cloud.trotter.log.gig.domain.model.event.payload.OfferReceivedPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionPausedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.OfferPayAttribution
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnswerUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnsweredPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import cloud.trotter.log.gig.domain.evaluation.OfferQuality

/**
 * The event-payload wire codec (#354): every payload type round-trips through
 * its event type, the wire shape stays discriminator-free (rows written before
 * the codec existed decode identically), and malformed JSON THROWS — degrading
 * is the repo edge's decision, not the codec's (#353).
 *
 * Supersedes CrossCodecWireTest: with EffectMap emitting domain payloads and
 * the repo owning both encode and decode, there is no cross-codec seam left.
 */
class AppEventCodecTest {

    private fun roundTrip(type: AppEventType, payload: AppEventPayload): AppEventPayload? =
        AppEventCodec.decodePayload(type, AppEventCodec.encodePayload(payload))

    @Test
    fun `every payload class round-trips through its event types`() {
        val offer = ParsedOffer(offerHash = "h1", payAmount = 7.5, distanceMiles = 3.2)
        val evaluation = OfferEvaluation(
            action = OfferAction.ACCEPT,
            score = 80.0,
            qualityLevel = OfferQuality.GOOD,
            payAmount = 7.5,
            fuelCostEstimate = 0.5,
            nonFuelCostEstimate = 0.5,
            totalOperatingCost = 1.0,
            operatingCostPerMile = 0.24,
            netPayAmount = 6.5,
            distanceMiles = 3.2,
            dollarsPerMile = 2.34,
            dollarsPerHour = 22.0,
            estimatedTimeMinutes = 18.0,
            itemCount = 1.0,
            merchantName = "Wendy's",
        )

        val cases: List<Pair<AppEventType, AppEventPayload>> = listOf(
            AppEventType.OFFER_RECEIVED to OfferReceivedPayload(
                offerHash = "h1", parsedOffer = offer, presentedAt = 1_000L,
                platform = "DoorDash", returnFlow = Flow.Idle,
            ),
            AppEventType.OFFER_ACCEPTED to OfferPayload(
                offerHash = "h1", parsedOffer = offer, evaluation = evaluation,
                outcome = AppEventType.OFFER_ACCEPTED, presentedAt = 1_000L,
                decidedAt = 2_000L, returnFlow = Flow.Idle,
            ),
            AppEventType.PICKUP_ARRIVED to PickupPayload(
                jobId = "j1", taskId = "t1", storeName = "Wendy's",
                phaseStartedAt = 3_000L, arrivedAt = 4_000L, itemsRemaining = 2,
            ),
            AppEventType.DELIVERY_COMPLETED to DeliveryPayload(
                jobId = "j1", taskId = "t2", storeName = "Wendy's",
                customerHash = "c1", phaseStartedAt = 5_000L, completedAt = 6_000L,
                totalPay = 9.25, sessionEarningsAtCompletion = 41.0,
            ),
            AppEventType.DASH_START to SessionStartPayload(
                sessionId = "s1", platform = "DoorDash", startedAt = 500L,
                source = "interaction", startScreen = "WaitingForOffer",
            ),
            AppEventType.DASH_PAUSED to SessionPausedPayload(
                sessionId = "s1", pausedAt = 7_000L,
                remainingText = "34 min", remainingMillis = 2_040_000L,
            ),
            AppEventType.DASH_STOP to SessionStopPayload(
                sessionId = "s1", endedAt = 8_000L,
                source = SessionEndSource.SUMMARY_SCREEN, totalEarnings = 41.25,
                sessionDurationMillis = 3_600_000L, offersAccepted = 7, offersTotal = 9,
            ),
            AppEventType.TASK_UNASSIGNED to TaskUnassignedPayload(
                jobId = "j1", taskId = "t1", phase = TaskPhase.PICKUP, storeName = "Wendy's",
                arrivedAt = 4_000L, startedAt = 3_000L, unassignedAt = 5_000L,
                jobOfferHashes = listOf("h1"),
            ),
            AppEventType.JOB_ACCEPT_MISMATCH to JobAcceptMismatchPayload(
                jobId = "j1", acceptedCount = 2, accountedCount = 1,
                acceptedOfferHashes = listOf("hA", "hB"), deliveredCustomerHashes = listOf("c1"),
                leftoverTbdPlaceholders = 1, unassignedCount = 0,
            ),
            AppEventType.OFFER_OUTCOME_CORRECTION to OfferOutcomeCorrectionPayload(
                targetOfferEventSequenceId = 42L,
                resolvedOutcome = OfferOutcomeResolution.UNASSIGNED_ATTESTED, note = "chat unassign",
            ),
            // #1033 layer 2 — the itemization is the whole point of the event, so the nested
            // ParsedPay has to survive the wire (a lossy round-trip would re-price off nothing).
            AppEventType.DELIVERY_RECEIPT_REPRICE to DeliveryReceiptRepricePayload(
                jobId = "j1", taskId = "t2", totalPay = 16.70,
                parsedPay = ParsedPay(
                    appPayComponents = listOf(ParsedPayItem("Base Pay", 9.70)),
                    customerTips = listOf(ParsedPayItem("Wendy's", 7.00)),
                ),
                dropRealizedPay = 16.70, sourceCaptureId = "cap-1",
            ),
            // #1598: receipt evidence, the itemization and both enums on the wire.
            AppEventType.RECEIPT_OBSERVED to ReceiptObservedPayload(
                evidenceId = "receipt:t2:5000", revision = 2, platform = "doordash", jobId = "j1",
                subjectTaskId = "t2", firstSeenAt = 5_000L, observedAt = 6_000L, totalPay = 16.70,
                parsedPay = ParsedPay(
                    appPayComponents = listOf(ParsedPayItem("Base Pay", 9.70)),
                    customerTips = listOf(ParsedPayItem("Store A", 7.00)),
                ),
                isExpanded = true, scope = ReceiptScope.UNPROVEN, proofGap = ReceiptProofGap.OFFER_COUNT,
                sourceCaptureId = "cap-2",
            ),
        )

        for ((type, payload) in cases) {
            assertEquals("round-trip for $type", payload, roundTrip(type, payload))
        }
    }

    @Test
    fun `wire shape is a plain field object with no polymorphic discriminator`() {
        val wire = AppEventCodec.encodePayload(
            SessionStartPayload(
                sessionId = "s1", platform = "DoorDash", startedAt = 500L,
                source = "interaction", startScreen = "WaitingForOffer",
            )
        )
        // Pre-#354 rows were written from the concrete class — new rows must
        // look identical so old and new decode through the same path.
        assertFalse(wire.contains("\"type\""))
        assertEquals(true, wire.startsWith("{\"sessionId\""))
    }

    @Test
    fun `#997 — a pre-#997 DELIVERY_COMPLETED row decodes with null offer-pay provenance`() {
        // The additive per-drop-to-offer attribution must not disturb history: an event written before
        // the fields existed carries no such keys, and nullable-with-default is what makes its decode
        // identical (so a refold reproduces the row byte-for-byte — no PROJECTOR_VERSION bump).
        val legacy = """{"jobId":"j1","taskId":"t2","phaseStartedAt":5000,"completedAt":6000,"totalPay":9.25}"""
        val decoded = AppEventCodec.decodePayload(AppEventType.DELIVERY_COMPLETED, legacy) as DeliveryPayload
        assertNull(decoded.offerPayAttributedHash)
        assertNull(decoded.offerPayAttribution)
        assertEquals("t2", decoded.taskId)

        // …and a resolved row round-trips both, enum included.
        val stamped = decoded.copy(
            offerPayAttributedHash = "offer-h1",
            offerPayAttribution = OfferPayAttribution.PER_OFFER_STORE,
        )
        assertEquals(stamped, roundTrip(AppEventType.DELIVERY_COMPLETED, stamped))
    }

    @Test
    fun `#1598 — a DELIVERY_COMPLETED without the receipt marker decodes with nulls, and a marked one round-trips`() {
        val legacy = """{"jobId":"j1","taskId":"t2","phaseStartedAt":5000,"completedAt":6000,"totalPay":9.25}"""
        val decoded = AppEventCodec.decodePayload(AppEventType.DELIVERY_COMPLETED, legacy) as DeliveryPayload
        assertNull(decoded.receiptScope)
        assertNull(decoded.receiptEvidenceId)
        val marked = decoded.copy(receiptScope = ReceiptScope.PROVEN_SINGLE, receiptEvidenceId = "receipt:t2:5000")
        assertEquals(marked, roundTrip(AppEventType.DELIVERY_COMPLETED, marked))
        val repriceLegacy = """{"jobId":"j1","taskId":"t2","totalPay":1.0,""" +
            """"parsedPay":{"appPayComponents":[],"customerTips":[]},"dropRealizedPay":1.0}"""
        val reprice = AppEventCodec.decodePayload(AppEventType.DELIVERY_RECEIPT_REPRICE, repriceLegacy)
            as DeliveryReceiptRepricePayload
        assertNull(reprice.receiptScope)
        assertNull(reprice.receiptEvidenceId)
    }

    @Test
    fun `#1599 — the receipt match and its undo round-trip, a CLEARED line and a null prior included`() {
        val matched = ReceiptMatchedPayload(
            commandId = "cmd-1", sessionId = "s1", evidenceId = "receipt:t2:5000", receiptCents = 2050,
            lines = listOf(
                ReceiptMatchLine(7L, ReceiptMatchRole.COVERED, priorPayCents = null, priorPayBasis = "NONE", newPayCents = 2050),
                ReceiptMatchLine(6L, ReceiptMatchRole.CLEARED, priorPayCents = 900, priorPayBasis = "OFFER_PAY", newPayCents = null),
            ),
        )
        assertEquals(matched, roundTrip(AppEventType.RECEIPT_MATCHED, matched))
        val undone = ReceiptMatchUndonePayload(sessionId = "s1", matchCommandId = "cmd-1")
        assertEquals(undone, roundTrip(AppEventType.RECEIPT_MATCH_UNDONE, undone))
    }

    @Test
    fun `#1606 — the tie answer and its undo round-trip, an answer with no estimate included`() {
        val answered = OfferTieAnsweredPayload(
            sessionId = "s1", jobId = "J1", offerEventSequenceId = 5L,
            lines = listOf(OfferTieLine(7L, priorPayCents = null, priorPayBasis = "NONE", newPayCents = 401)),
        )
        assertEquals(answered, roundTrip(AppEventType.OFFER_TIE_ANSWERED, answered))
        val bare = OfferTieAnsweredPayload(sessionId = "s1", jobId = "J1", offerEventSequenceId = 5L)
        assertEquals(bare, roundTrip(AppEventType.OFFER_TIE_ANSWERED, bare))
        val undone = OfferTieAnswerUndonePayload(sessionId = "s1", jobId = "J1", offerEventSequenceId = 5L)
        assertEquals(undone, roundTrip(AppEventType.OFFER_TIE_ANSWER_UNDONE, undone))
    }

    @Test
    fun `#1601 — a match carries the sheet's open-time suggestion, and a match stored without one decodes it as null`() {
        val line = ReceiptMatchLine(7L, ReceiptMatchRole.COVERED, priorPayCents = 900, priorPayBasis = "OFFER_PAY", newPayCents = 2050)
        val withSuggestion = ReceiptMatchedPayload("cmd-1", "s1", "receipt:t2:5000", 2050, listOf(line), suggested = listOf(6L, 7L))
        assertEquals(withSuggestion, roundTrip(AppEventType.RECEIPT_MATCHED, withSuggestion))
        val suggestedNothing = withSuggestion.copy(suggested = emptyList())
        assertEquals(suggestedNothing, roundTrip(AppEventType.RECEIPT_MATCHED, suggestedNothing))

        val stored = """{"commandId":"cmd-1","sessionId":"s1","evidenceId":"receipt:t2:5000","receiptCents":2050,""" +
            """"lines":[{"deliveryEventSequenceId":7,"role":"COVERED","priorPayCents":900,"priorPayBasis":"OFFER_PAY","newPayCents":2050}]}"""
        val decoded = AppEventCodec.decodePayload(AppEventType.RECEIPT_MATCHED, stored) as ReceiptMatchedPayload
        assertNull(decoded.suggested)
        assertEquals(listOf(line), decoded.lines)
    }

    @Test
    fun `empty and blank payloads decode to null for every type`() {
        for (type in AppEventType.entries) {
            assertNull(AppEventCodec.decodePayload(type, "{}"))
            assertNull(AppEventCodec.decodePayload(type, ""))
            assertNull(AppEventCodec.decodePayload(type, "  "))
        }
    }

    @Test
    fun `payload-less event types decode to null even when JSON is present`() {
        for (
        type in listOf(
            AppEventType.ZONE_SWITCH,
            AppEventType.NOTIFICATION_RECEIVED,
            AppEventType.SCREEN_VIEWED,
            AppEventType.ERROR_OCCURRED,
        )
        ) {
            assertNull(AppEventCodec.decodePayload(type, """{"anything":1}"""))
        }
    }

    @Test
    fun `malformed JSON throws instead of silently returning null`() {
        try {
            AppEventCodec.decodePayload(AppEventType.DASH_START, "{not json!!")
            fail("expected a serialization failure")
        } catch (_: Exception) {
            // expected — the repo edge logs and degrades, the codec never lies
        }
    }
    @Test
    fun `session report corrections round trip all operations and unknown wire strings`() {
        for ((op, value) in listOf(
            SessionReportOperation.CLEAR to null,
            SessionReportOperation.SET to 12.5,
            SessionReportOperation.SET to 0.0,
            SessionReportOperation.RESTORE_MACHINE to null,
            "FUTURE" to null,
        )) {
            val payload = SessionReportCorrectionPayload("483", op, value, "driver note")
            assertEquals(payload, roundTrip(AppEventType.SESSION_REPORT_CORRECTION, payload))
        }
    }

    @Test
    fun `session miles corrections round trip both operations and unknown wire strings`() {
        for ((op, value) in listOf(
            SessionMilesOperation.SET to 12.5,
            SessionMilesOperation.SET to 0.0,
            SessionMilesOperation.RESTORE_MACHINE to null,
            "FUTURE" to null,
        )) {
            val payload = SessionMilesCorrectionPayload("1152", op, value, "driver note")
            assertEquals(payload, roundTrip(AppEventType.SESSION_MILES_CORRECTION, payload))
        }
    }

    @Test
    fun `ledger payloads round trip with populated and null optional fields`() {
        val cases = listOf(
            AppEventType.EXPENSE_LOGGED to ExpenseLoggedPayload("S", ExpenseCategory.FOOD, 12.0, "lunch"),
            AppEventType.EXPENSE_LOGGED to ExpenseLoggedPayload(null, ExpenseCategory.OTHER, 1.0),
            AppEventType.FUEL_FILLUP to FuelFillupPayload("S", 30.0, 10.0, 500.0),
            AppEventType.FUEL_FILLUP to FuelFillupPayload(null, 30.0),
            AppEventType.LEDGER_ENTRY_VOIDED to LedgerEntryVoidedPayload(42),
        )
        for ((type, payload) in cases) assertEquals(payload, roundTrip(type, payload))
    }

    @Test
    fun `unknown expense category falls back to OTHER without losing amount or note`() {
        val json = """{"sessionId":"S","category":"GEAR","amount":12.5,"note":"rain gear"}"""
        val decoded = AppEventCodec.decodePayload(AppEventType.EXPENSE_LOGGED, json)
        assertEquals(ExpenseLoggedPayload("S", ExpenseCategory.OTHER, 12.5, "rain gear"), decoded)
    }

}
