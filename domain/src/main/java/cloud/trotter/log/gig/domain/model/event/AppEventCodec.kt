package cloud.trotter.log.gig.domain.model.event

import cloud.trotter.log.gig.domain.model.event.payload.AppEventPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryReceiptRepricePayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliverySessionAssignPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayAttributedPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobReceiptSettledPayload
import cloud.trotter.log.gig.domain.model.event.payload.ExpenseLoggedPayload
import cloud.trotter.log.gig.domain.model.event.payload.FuelFillupPayload
import cloud.trotter.log.gig.domain.model.event.payload.LedgerEntryVoidedPayload
import cloud.trotter.log.gig.domain.model.event.payload.ManualDeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.ManualDeliveryRemovedPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferOutcomeCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnswerUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferTieAnsweredPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.PayAdjustmentPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferReceivedPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchUndonePayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchedPayload
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptObservedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionPausedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionMilesCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionReportCorrectionPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.event.payload.TaskUnassignedPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobAcceptMismatchPayload
import cloud.trotter.log.gig.domain.model.event.payload.OdometerReadingPayload
import cloud.trotter.log.gig.domain.model.event.payload.DashVehiclePayload
import kotlinx.serialization.json.Json

/**
 * The event-payload wire codec (#354). The domain owns the eventType→payload-class
 * mapping, so both sides of the storage boundary (the repo writing entities, the
 * repo reading them back) agree on one encoding with no per-consumer JSON code.
 *
 * Encoding dispatches on the CONCRETE payload class so the wire shape is a plain
 * field object — byte-compatible with rows written before this codec existed
 * (no polymorphic discriminator).
 */
object AppEventCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodePayload(payload: AppEventPayload): String = when (payload) {
        is OfferReceivedPayload -> json.encodeToString(payload)
        is OfferPayload -> json.encodeToString(payload)
        is PickupPayload -> json.encodeToString(payload)
        is DeliveryPayload -> json.encodeToString(payload)
        is SessionStartPayload -> json.encodeToString(payload)
        is SessionPausedPayload -> json.encodeToString(payload)
        is SessionStopPayload -> json.encodeToString(payload)
        is ManualDeliveryPayload -> json.encodeToString(payload)
        is PayAdjustmentPayload -> json.encodeToString(payload)
        is ExpenseLoggedPayload -> json.encodeToString(payload)
        is DashVehiclePayload -> json.encodeToString(payload)
        is OdometerReadingPayload -> json.encodeToString(payload)
        is FuelFillupPayload -> json.encodeToString(payload)
        is LedgerEntryVoidedPayload -> json.encodeToString(payload)
        is ManualDeliveryRemovedPayload -> json.encodeToString(payload)
        is DeliveryAdjustmentPayload -> json.encodeToString(payload)
        is DeliveryReceiptRepricePayload -> json.encodeToString(payload)
        is ReceiptObservedPayload -> json.encodeToString(payload)
        is ReceiptMatchedPayload -> json.encodeToString(payload)
        is ReceiptMatchUndonePayload -> json.encodeToString(payload)
        is JobReceiptSettledPayload -> json.encodeToString(payload)
        is JobOfferPayAttributedPayload -> json.encodeToString(payload)
        is OfferTieAnsweredPayload -> json.encodeToString(payload)
        is OfferTieAnswerUndonePayload -> json.encodeToString(payload)
        is SessionReportCorrectionPayload -> json.encodeToString(payload)
        is SessionMilesCorrectionPayload -> json.encodeToString(payload)
        is DeliverySessionAssignPayload -> json.encodeToString(payload)
        is OfferOutcomeCorrectionPayload -> json.encodeToString(payload)
        is TaskUnassignedPayload -> json.encodeToString(payload)
        is JobAcceptMismatchPayload -> json.encodeToString(payload)
    }

    /**
     * Decode a persisted payload for [type]. Returns null for event types that
     * carry no typed payload and for empty payloads; THROWS on malformed JSON —
     * the caller (repo edge) decides how loudly to degrade (#353: no silent
     * corruption-eating in the codec itself).
     */
    fun decodePayload(type: AppEventType, payloadJson: String): AppEventPayload? {
        if (payloadJson.isBlank() || payloadJson == "{}") return null
        return when (type) {
            AppEventType.OFFER_RECEIVED ->
                json.decodeFromString<OfferReceivedPayload>(payloadJson)

            AppEventType.OFFER_ACCEPTED,
            AppEventType.OFFER_DECLINED,
            AppEventType.OFFER_TIMEOUT,
            AppEventType.OFFER_NOT_TAKEN ->
                json.decodeFromString<OfferPayload>(payloadJson)

            AppEventType.PICKUP_NAV_STARTED,
            AppEventType.PICKUP_ARRIVED,
            AppEventType.PICKUP_CONFIRMED ->
                json.decodeFromString<PickupPayload>(payloadJson)

            AppEventType.DELIVERY_NAV_STARTED,
            AppEventType.DELIVERY_ARRIVED,
            AppEventType.DELIVERY_CONFIRMED,
            AppEventType.DELIVERY_COMPLETED ->
                json.decodeFromString<DeliveryPayload>(payloadJson)

            AppEventType.DASH_START ->
                json.decodeFromString<SessionStartPayload>(payloadJson)

            AppEventType.DASH_PAUSED ->
                json.decodeFromString<SessionPausedPayload>(payloadJson)

            AppEventType.DASH_STOP ->
                json.decodeFromString<SessionStopPayload>(payloadJson)

            AppEventType.MANUAL_DELIVERY ->
                json.decodeFromString<ManualDeliveryPayload>(payloadJson)

            AppEventType.PAY_ADJUSTMENT ->
                json.decodeFromString<PayAdjustmentPayload>(payloadJson)

            AppEventType.EXPENSE_LOGGED -> json.decodeFromString<ExpenseLoggedPayload>(payloadJson)

            AppEventType.DASH_VEHICLE -> json.decodeFromString<DashVehiclePayload>(payloadJson)

            AppEventType.ODOMETER_READING -> json.decodeFromString<OdometerReadingPayload>(payloadJson)

            AppEventType.FUEL_FILLUP -> json.decodeFromString<FuelFillupPayload>(payloadJson)

            AppEventType.LEDGER_ENTRY_VOIDED -> json.decodeFromString<LedgerEntryVoidedPayload>(payloadJson)

            AppEventType.MANUAL_DELIVERY_REMOVED -> json.decodeFromString<ManualDeliveryRemovedPayload>(payloadJson)

            AppEventType.DELIVERY_ADJUSTMENT ->
                json.decodeFromString<DeliveryAdjustmentPayload>(payloadJson)

            AppEventType.DELIVERY_RECEIPT_REPRICE ->
                json.decodeFromString<DeliveryReceiptRepricePayload>(payloadJson)

            AppEventType.RECEIPT_OBSERVED ->
                json.decodeFromString<ReceiptObservedPayload>(payloadJson)

            AppEventType.SESSION_REPORT_CORRECTION ->
                json.decodeFromString<SessionReportCorrectionPayload>(payloadJson)

            AppEventType.SESSION_MILES_CORRECTION ->
                json.decodeFromString<SessionMilesCorrectionPayload>(payloadJson)

            AppEventType.DELIVERY_SESSION_ASSIGN ->
                json.decodeFromString<DeliverySessionAssignPayload>(payloadJson)

            AppEventType.OFFER_OUTCOME_CORRECTION ->
                json.decodeFromString<OfferOutcomeCorrectionPayload>(payloadJson)

            AppEventType.RECEIPT_MATCHED -> json.decodeFromString<ReceiptMatchedPayload>(payloadJson)

            AppEventType.RECEIPT_MATCH_UNDONE -> json.decodeFromString<ReceiptMatchUndonePayload>(payloadJson)

            AppEventType.JOB_RECEIPT_SETTLED -> json.decodeFromString<JobReceiptSettledPayload>(payloadJson)

            AppEventType.JOB_OFFER_PAY_ATTRIBUTED -> json.decodeFromString<JobOfferPayAttributedPayload>(payloadJson)

            AppEventType.OFFER_TIE_ANSWERED -> json.decodeFromString<OfferTieAnsweredPayload>(payloadJson)

            AppEventType.OFFER_TIE_ANSWER_UNDONE -> json.decodeFromString<OfferTieAnswerUndonePayload>(payloadJson)

            AppEventType.TASK_UNASSIGNED ->
                json.decodeFromString<TaskUnassignedPayload>(payloadJson)

            AppEventType.JOB_ACCEPT_MISMATCH ->
                json.decodeFromString<JobAcceptMismatchPayload>(payloadJson)

            AppEventType.ZONE_SWITCH,
            AppEventType.NOTIFICATION_RECEIVED,
            AppEventType.SCREEN_VIEWED,
            AppEventType.ERROR_OCCURRED -> null
        }
    }
}
