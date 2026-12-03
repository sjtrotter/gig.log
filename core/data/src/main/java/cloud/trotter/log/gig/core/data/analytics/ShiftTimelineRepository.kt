package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.AnalyticsDao
import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.core.database.analytics.OfferRecordEntity
import cloud.trotter.log.gig.core.database.analytics.OfferRecordWithSource
import cloud.trotter.log.gig.core.database.analytics.PickupRecordEntity
import cloud.trotter.log.gig.domain.analytics.OfferOutcome
import cloud.trotter.log.gig.domain.analytics.timeline.ShiftTimeline
import cloud.trotter.log.gig.domain.analytics.timeline.TimelineDelivery
import cloud.trotter.log.gig.domain.analytics.timeline.TimelineItem
import cloud.trotter.log.gig.domain.analytics.timeline.TimelineOffer
import cloud.trotter.log.gig.domain.analytics.timeline.TimelinePickup
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.OfferScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** One shift's timeline rows (#1516): read-model only, mapped at the boundary, folded by [ShiftTimeline]. */
@Singleton
class ShiftTimelineRepository @Inject constructor(private val analyticsDao: AnalyticsDao) {

    /** Every offer of the shift, every outcome, by decision time, with its source event's outcome (#1606). */
    fun offersForSession(sessionId: String): Flow<List<TimelineOffer>> =
        analyticsDao.offersWithSourceForSession(sessionId).map { rows -> rows.map { it.toTimeline() } }

    fun pickupsForSession(sessionId: String): Flow<List<TimelinePickup>> =
        analyticsDao.pickupsForSession(sessionId).map { rows -> rows.map { it.toTimeline() } }

    fun deliveriesForSession(sessionId: String): Flow<List<TimelineDelivery>> =
        analyticsDao.deliveriesForSession(sessionId).map { rows -> rows.map { it.toTimeline() } }

    /** The folded timeline; re-emits on every projector commit to any of the three tables. */
    fun timeline(sessionId: String, running: Boolean): Flow<List<TimelineItem>> = read(sessionId, running).map { it.items }

    /** The folded timeline with the offers and deliveries it came from: the shift page's store search reads the names. */
    fun read(sessionId: String, running: Boolean): Flow<ShiftTimelineRead> =
        combine(offersForSession(sessionId), pickupsForSession(sessionId), deliveriesForSession(sessionId)) { o, p, d ->
            ShiftTimelineRead(ShiftTimeline.fold(o, p, d, running), o, d)
        }
}

/** One shift's folded [items] and the [offers] and [deliveries] rows they were folded from. */
data class ShiftTimelineRead(
    val items: List<TimelineItem>,
    val offers: List<TimelineOffer>,
    val deliveries: List<TimelineDelivery>,
)

/** #1606: the row with its source event's outcome, the provenance [cloud.trotter.log.gig.domain.analytics.timeline.OfferTie.answers] reads. */
internal fun OfferRecordWithSource.toTimeline() = offer.toTimeline(sourceType)

/** [sourceType] is the row's source event type; null when not read, which no tie answer matches. */
internal fun OfferRecordEntity.toTimeline(sourceType: String? = null) = TimelineOffer(
    eventSequenceId = eventSequenceId,
    offerHash = offerHash,
    outcome = OfferOutcome.fromEventTypeName(outcome),
    decidedAt = decidedAt,
    payAmount = payAmount,
    distanceMiles = distanceMiles,
    merchantName = merchantName,
    offerScope = OfferScope.entries.find { it.name == offerScope },
    quoteBasis = OfferQuoteBasis.entries.find { it.name == quoteBasis },
    linkedJobId = linkedJobId,
    outcomeResolved = outcomeResolved,
    unassignedAt = unassignedAt,
    ambiguousJobIds = StringListColumn.decode(ambiguousJobIds).orEmpty(),
    sourceOutcome = sourceType?.let { OfferOutcome.fromEventTypeName(it) },
)

internal fun PickupRecordEntity.toTimeline() = TimelinePickup(
    eventSequenceId = eventSequenceId,
    jobId = jobId,
    storeName = storeName,
    arrivedAt = arrivedAt,
    confirmedAt = confirmedAt,
    jobOfferHashes = StringListColumn.decode(jobOfferHashes),
)

internal fun DeliveryRecordEntity.toTimeline() = TimelineDelivery(
    eventSequenceId = eventSequenceId,
    jobId = jobId,
    storeName = storeName,
    arrivedAt = arrivedAt,
    completedAt = completedAt,
    realizedPay = realizedPay,
    payBasis = payBasis,
    cashTip = cashTip,
    jobOfferHashes = StringListColumn.decode(jobOfferHashes),
    soleOfferHash = soleOfferHash,
    sourceOfferSeq = sourceOfferSeq,
)
