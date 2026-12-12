package cloud.trotter.log.gig.core.database.analytics

import androidx.room.Embedded

/**
 * #1606: an offer row with the type of its own source closing event (`app_events.eventType` at the row's
 * `eventSequenceId`). The two differ only after a dasher's tie answer rewrote the row's outcome, so the pair is the
 * answer's provenance; null when the source event is missing.
 */
data class OfferRecordWithSource(
    @Embedded val offer: OfferRecordEntity,
    val sourceType: String?,
)
