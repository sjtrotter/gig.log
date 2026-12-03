package cloud.trotter.log.gig.domain.analytics.checks

import cloud.trotter.log.gig.domain.analytics.SessionDetail
import cloud.trotter.log.gig.domain.analytics.SessionRecord
import cloud.trotter.log.gig.domain.analytics.receipts.ShiftReceipts
import cloud.trotter.log.gig.domain.analytics.timeline.JobCard
import cloud.trotter.log.gig.domain.analytics.timeline.PassedRun
import cloud.trotter.log.gig.domain.analytics.timeline.TimelineItem

/** One reason an ended shift needs the dasher's look. */
sealed interface ShiftCheck {
    /** An accepted offer with no delivery, no recorded unassign and no resolution. */
    data class NoDelivery(val offerEventSequenceId: Long) : ShiftCheck

    /**
     * A job with more open accepted offers than deliveries, every offer joined to it. Shown as one group: the app
     * never picks which offer was lost.
     */
    data class MoreAcceptsThanDeliveries(val jobId: String, val accepted: Int, val delivered: Int) : ShiftCheck

    /**
     * #1119 S2: a job whose work tied two or more pooled offers at its store; nothing linked. One per job. The offers
     * include a demoted one (a decline inferred from the confirm sheet) the tie named. #1606: gone once the dasher
     * answers which offer it was ([cloud.trotter.log.gig.domain.analytics.timeline.OfferTie]).
     */
    data class OfferNotMatched(val jobId: String, val offerEventSequenceIds: List<Long>) : ShiftCheck

    /**
     * #1599: a saved receipt the app could not place and the dasher has not matched; one per receipt, also when the
     * shift's totals agree.
     */
    data class ReceiptNotMatched(
        val evidenceId: String,
        val totalCents: Long,
        val firstSeenAt: Long,
        /** #1601: the app had settled its job from this receipt, and the receipt changed after a row was edited. */
        val changedAfterSettle: Boolean = false,
    ) : ShiftCheck

    /** The shift's independent total and its delivery pay differ ([MoneyCheck]). */
    data class MoneyDiffers(val higher: MoneyCheck.Higher, val amount: Double) : ShiftCheck
}

/**
 * The one owner of "this shift needs a check". Pure, over the shift's folded timeline (which owns how offers join
 * jobs), its saved receipts ([ShiftReceipts], #1599: one check per OPEN receipt) and its [MoneyCheck]. A running
 * shift raises none: an accepted offer with no delivery yet is just accepted. Read by the shift page; Recap and Home
 * read it too.
 */
object ShiftChecks {

    fun of(detail: SessionDetail, timeline: List<TimelineItem>, receipts: ShiftReceipts): List<ShiftCheck> =
        of(detail.session, timeline, MoneyCheck.of(detail), receipts)

    fun of(session: SessionRecord, timeline: List<TimelineItem>, money: MoneyCheck?, receipts: ShiftReceipts): List<ShiftCheck> {
        if (session.endedAt == null) return emptyList()
        val checks = mutableListOf<ShiftCheck>()
        for (card in timeline.filterIsInstance<JobCard>()) {
            val open = card.openOffers.size
            val delivered = card.deliveries.size
            when {
                delivered == 0 -> card.openOffers.forEach { checks += ShiftCheck.NoDelivery(it.eventSequenceId) }
                card.jobId != null && open > delivered ->
                    checks += ShiftCheck.MoreAcceptsThanDeliveries(card.jobId, open, delivered)
            }
        }
        // Every offer a tie named: the passed ones and (a tie candidate that later linked elsewhere) the accepted ones.
        val tiedByJob = LinkedHashMap<String, MutableList<Long>>()
        val tied = timeline.flatMap { item ->
            when (item) {
                is PassedRun -> item.offers.map { it.eventSequenceId to it.ambiguousJobIds }
                is JobCard -> item.tiedOffers.toList()
            }
        }
        for ((seq, jobs) in tied) jobs.forEach { tiedByJob.getOrPut(it) { mutableListOf() } += seq }
        // #1606: a job the dasher answered (its card holds the chosen offer) asks no more.
        val answered = timeline.filterIsInstance<JobCard>().filter { it.tieAnswerOfferSeq != null }.mapNotNull { it.jobId }.toSet()
        tiedByJob.forEach { (jobId, seqs) ->
            if (jobId !in answered) checks += ShiftCheck.OfferNotMatched(jobId, seqs.distinct().sorted())
        }
        receipts.open.forEach {
            checks += ShiftCheck.ReceiptNotMatched(it.receipt.evidenceId, it.receipt.totalCents, it.receipt.firstSeenAt, it.changedAfterSettle)
        }
        money?.higher?.let { checks += ShiftCheck.MoneyDiffers(it, money.difference) }
        return checks
    }
}
