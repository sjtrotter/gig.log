package cloud.trotter.log.gig.domain.analytics.receipts

import cloud.trotter.log.gig.domain.analytics.DeliveryRecord
import cloud.trotter.log.gig.domain.analytics.PayBasis
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.model.event.payload.ReceiptMatchRole
import cloud.trotter.log.gig.domain.state.DropPayApportioner

/** A saved receipt (#1598's `receipt_records` row) as the matching rules read it. */
data class SavedReceipt(
    val evidenceId: String,
    val jobId: String,
    val subjectTaskId: String,
    val firstSeenAt: Long,
    val totalCents: Long,
    val basePayCents: Long?,
    val tipCents: Long?,
    val proven: Boolean,
)

/** Who wrote a match row: the dasher's Confirm (#1599) or the app's whole-job settlement (#1601). */
enum class MatchOrigin { DASHER, APP }

/** One delivery row an active (not undone) match wrote. */
data class ActiveMatchRow(
    val commandId: String,
    val evidenceId: String,
    val deliveryEventSequenceId: Long,
    val role: ReceiptMatchRole,
    val newPayCents: Long?,
    val matchedAt: Long,
    /** #1601: APP rows are a settlement's: basis `DROP_SHARE`, no `driverAdjustedAt`. */
    val origin: MatchOrigin = MatchOrigin.DASHER,
)

/** #1601: why the projector refuses a whole-job settlement, or the rows and cents it writes. */
sealed interface SettlementPlan {
    data class Write(val rows: List<Pair<DeliveryRecord, Long>>) : SettlementPlan
    data class Refuse(val reason: String) : SettlementPlan
}

/** Why a delivery cannot take a receipt. */
sealed interface MatchLock {
    /** Its pay came from a receipt the app placed (`PayBasis.RECEIPT_EVIDENCE`). */
    data object PaidByReceipt : MatchLock

    /** An active match covers it. */
    data class MatchedTo(val evidenceId: String) : MatchLock

    /** #1601: the app's whole-job settlement placed the receipt [evidenceId] on it. */
    data class SettledFrom(val evidenceId: String) : MatchLock

    /** MANUAL, USER_CORRECTED, a dasher's money edit (`driverAdjustedAt`) or moved into the shift by the dasher. */
    data object ChangedByYou : MatchLock
}

/** One row of the preview. */
data class PlannedRow(
    val deliveryEventSequenceId: Long,
    val priorPayCents: Long?,
    val priorPayBasis: String,
    val newPayCents: Long?,
)

/** What Confirm saves, exactly as the sheet shows it. */
data class ReceiptMatchPlan(
    val evidenceId: String,
    val receiptCents: Long,
    val covered: List<PlannedRow>,
    val cleared: List<PlannedRow>,
    /** Σ the shift's delivery pay in cents now and after the match (null pay counts 0, as `SessionDetail.deliveredPay`). */
    val shiftPayBeforeCents: Long,
    val shiftPayAfterCents: Long,
)

/**
 * The one owner (#1599) of which rows a receipt match may touch, the suggestion, the split, the estimates it clears,
 * the preview, and whether a match is still intact. The sheet, the checks and the projector's apply all call these;
 * nothing re-implements them. Pure.
 */
object ReceiptMatch {

    fun payCents(d: DeliveryRecord): Long? = d.realizedPay?.let(Formats::cents)

    /**
     * Open to a receipt: an estimate or no pay, never changed by the dasher, not moved into the shift by the dasher,
     * and not COVERED by an active match. A row an active match CLEARED stays open.
     */
    fun selectable(d: DeliveryRecord, active: List<ActiveMatchRow>): Boolean =
        (d.payBasis == PayBasis.OFFER_PAY || d.payBasis == PayBasis.NONE) && d.driverAdjustedAt == null &&
            !d.sessionAssigned && coveringRow(d, active) == null

    /**
     * Whether [d] may take the receipt [evidenceId]: [selectable], and its job is not a one-offer job another receipt's
     * match already pays ([fundedBy]). The sheet and the projector's apply read this; [lockFor] says why not.
     */
    fun openTo(
        evidenceId: String,
        d: DeliveryRecord,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        receipts: List<SavedReceipt>,
    ): Boolean = lockFor(evidenceId, d, deliveries, active, receipts) == null

    /** Why [d] cannot take the receipt [evidenceId]: its [lock], else MatchedTo the receipt that pays its job. */
    fun lockFor(
        evidenceId: String,
        d: DeliveryRecord,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        receipts: List<SavedReceipt>,
    ): MatchLock? = lock(d, active) ?: fundingRow(d.jobId, evidenceId, deliveries, active, receipts)?.let(::lockOf)

    /**
     * Null when [selectable]; else, first match wins: MatchedTo / SettledFrom (an active COVERED row, by its origin),
     * PaidByReceipt, ChangedByYou.
     */
    fun lock(d: DeliveryRecord, active: List<ActiveMatchRow>): MatchLock? {
        if (selectable(d, active)) return null
        coveringRow(d, active)?.let { return lockOf(it) }
        if (d.payBasis in PayBasis.RECEIPT_EVIDENCE) return MatchLock.PaidByReceipt
        return MatchLock.ChangedByYou
    }

    /** Distinct offer hashes over every row of [jobId]. */
    fun offerCount(jobId: String, deliveries: List<DeliveryRecord>): Int =
        deliveries.filter { it.jobId == jobId }.flatMap { it.jobOfferHashes }.distinct().size

    /** The receipt's own delivery: the row with the receipt's subject task id and job id, or null. */
    fun subjectOf(r: SavedReceipt, deliveries: List<DeliveryRecord>): DeliveryRecord? =
        deliveries.firstOrNull { it.taskId == r.subjectTaskId && it.jobId == r.jobId }

    /**
     * The subject when selectable; plus, when its job has at most one offer, every other selectable row of that job.
     * Empty when the subject is missing or not selectable. On a job with two or more offers it never chooses among
     * the other deliveries: no row carries its own offer, so a per-drop quote cannot be computed.
     */
    fun suggestion(r: SavedReceipt, deliveries: List<DeliveryRecord>, active: List<ActiveMatchRow>): Set<Long> {
        val subject = subjectOf(r, deliveries)?.takeIf { selectable(it, active) } ?: return emptySet()
        if (offerCount(subject.jobId, deliveries) > 1) return setOf(subject.eventSequenceId)
        return deliveries.filter { it.jobId == subject.jobId && selectable(it, active) }
            .map { it.eventSequenceId }.toSet() + subject.eventSequenceId
    }

    /**
     * The selectable `OFFER_PAY` rows of a covered row's job, not covered, when that job has at most one offer: there
     * every estimate is a share of that one offer's quote, which the receipt pays. On a job with two or more offers
     * the estimates pool every offer's quote, so they stay.
     */
    fun cleared(deliveries: List<DeliveryRecord>, covered: Set<Long>, active: List<ActiveMatchRow>): List<DeliveryRecord> {
        val jobs = deliveries.filter { it.eventSequenceId in covered }.map { it.jobId }.distinct()
            .filter { offerCount(it, deliveries) <= 1 }.toSet()
        return deliveries.filter {
            it.jobId in jobs && it.eventSequenceId !in covered && it.payBasis == PayBasis.OFFER_PAY && selectable(it, active)
        }.sortedBy { it.eventSequenceId }
    }

    /**
     * The preview for [selected] (intersected with the rows [openTo] the receipt), or null when nothing selectable is selected or
     * the receipt cannot be split. Covered rows in display order (completion time, then sequence id, as the sheet lists
     * them) take `DropPayApportioner.evenSplitCents(r.totalCents, n)` in that order, so the first rows take the
     * remainder cents.
     */
    fun plan(
        r: SavedReceipt,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        selected: Set<Long>,
        receipts: List<SavedReceipt>,
    ): ReceiptMatchPlan? {
        val coveredRows = deliveries.filter { it.eventSequenceId in selected && openTo(r.evidenceId, it, deliveries, active, receipts) }
            .sortedWith(DISPLAY_ORDER)
        if (coveredRows.isEmpty()) return null
        val shares = DropPayApportioner.evenSplitCents(r.totalCents, coveredRows.size)
        if (shares.size != coveredRows.size || shares.any { it < 0 }) return null
        val covered = coveredRows.mapIndexed { i, d -> PlannedRow(d.eventSequenceId, payCents(d), d.payBasis, shares[i]) }
        val cleared = cleared(deliveries, coveredRows.map { it.eventSequenceId }.toSet(), active)
            .map { PlannedRow(it.eventSequenceId, payCents(it), it.payBasis, null) }
        val before = PayPreview.shiftPayCents(deliveries)
        return ReceiptMatchPlan(
            evidenceId = r.evidenceId,
            receiptCents = r.totalCents,
            covered = covered,
            cleared = cleared,
            shiftPayBeforeCents = before,
            // The covered shares sum to the receipt (evenSplitCents is exact) and the cleared rows carry none.
            shiftPayAfterCents = PayPreview.afterCents(before, covered + cleared),
        )
    }

    /**
     * A job with at most one offer is FUNDED by an active match of another receipt than [evidenceId]: one that wrote a
     * row of the job, or whose receipt is of the job. The job's one offer is then paid, so no other receipt may pay it
     * again: no other receipt record of the job asks (whether or not its subject was ticked), and no delivery of the
     * job takes another receipt ([openTo]). The sheet settles and locks; the projector refuses; undoing the paying
     * match re-opens them. With this rule no two active matches ever write one row.
     */
    fun funded(
        jobId: String,
        evidenceId: String,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        receipts: List<SavedReceipt>,
    ): Boolean = fundedBy(jobId, evidenceId, deliveries, active, receipts) != null

    /** The evidence id of the receipt whose active match funds [jobId] ([funded]), or null. */
    fun fundedBy(
        jobId: String,
        evidenceId: String,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        receipts: List<SavedReceipt>,
    ): String? = fundingRow(jobId, evidenceId, deliveries, active, receipts)?.evidenceId

    /** The active row (of either origin) whose match funds [jobId] ([funded]), or null. */
    private fun fundingRow(
        jobId: String,
        evidenceId: String,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        receipts: List<SavedReceipt>,
    ): ActiveMatchRow? {
        if (offerCount(jobId, deliveries) > 1) return null
        val jobRows = deliveries.filter { it.jobId == jobId }.map { it.eventSequenceId }.toSet()
        val receiptJobs = receipts.associate { it.evidenceId to it.jobId }
        return active.firstOrNull {
            it.evidenceId != evidenceId && (it.deliveryEventSequenceId in jobRows || receiptJobs[it.evidenceId] == jobId)
        }
    }

    /**
     * True while [d] still holds what the match wrote: COVERED -> cents == newPayCents, and, for the dasher's match,
     * basis RECEIPT_MATCHED with driverAdjustedAt == matchedAt, for the app's settlement (#1601) basis DROP_SHARE with
     * no driverAdjustedAt; CLEARED -> no pay, basis NONE, driverAdjustedAt null. False for a missing row.
     */
    fun holdsWritten(row: ActiveMatchRow, d: DeliveryRecord?): Boolean {
        if (d == null) return false
        return when (row.role) {
            ReceiptMatchRole.COVERED -> payCents(d) == row.newPayCents && when (row.origin) {
                MatchOrigin.DASHER -> d.payBasis == PayBasis.RECEIPT_MATCHED && d.driverAdjustedAt == row.matchedAt
                MatchOrigin.APP -> d.payBasis == PayBasis.DROP_SHARE && d.driverAdjustedAt == null
            }
            ReceiptMatchRole.CLEARED -> d.realizedPay == null && d.payBasis == PayBasis.NONE && d.driverAdjustedAt == null
        }
    }

    /**
     * #1601, the strict whole-group entry point for a whole-job settlement's FIRST revision: every check before any
     * write, never through [plan] (which filters selections and could redistribute). Refused whole unless each
     * (jobId, taskId) of [shares] names exactly one row of [deliveries] (the shift's rows sequenced before the event),
     * the job has no row outside them, and every row is open to the machine: an estimate or no pay, no dasher money
     * edit, not hand-added or corrected, not moved into the shift, and named by no active match row of any role; and
     * the job is not funded by another receipt ([funded]), and no active match spends the receipt itself. Returns the
     * rows with their cents in [shares] order.
     */
    fun settlement(
        jobId: String,
        evidenceId: String,
        shares: List<Pair<String, Long>>,
        deliveries: List<DeliveryRecord>,
        active: List<ActiveMatchRow>,
        receipts: List<SavedReceipt>,
    ): SettlementPlan {
        // A receipt an active match already spends (on any job) is not the settlement's to spend again.
        if (active.any { it.evidenceId == evidenceId }) return SettlementPlan.Refuse("receipt already matched")
        val jobRows = deliveries.filter { it.jobId == jobId }
        val taskIds = shares.map { it.first }.toSet()
        if (jobRows.any { it.taskId !in taskIds }) return SettlementPlan.Refuse("the job has a delivery the settlement does not name")
        val named = active.map { it.deliveryEventSequenceId }.toSet()
        val rows = ArrayList<Pair<DeliveryRecord, Long>>(shares.size)
        for ((taskId, cents) in shares) {
            val row = jobRows.filter { it.taskId == taskId }.singleOrNull()
                ?: return SettlementPlan.Refuse("drop $taskId has no single delivery row")
            val open = (row.payBasis == PayBasis.OFFER_PAY || row.payBasis == PayBasis.NONE) &&
                row.driverAdjustedAt == null && !row.sessionAssigned && row.eventSequenceId !in named
            if (!open) return SettlementPlan.Refuse("delivery ${row.eventSequenceId} is not open")
            rows += row to cents
        }
        if (funded(jobId, evidenceId, deliveries, active, receipts)) return SettlementPlan.Refuse("job already paid by another receipt")
        return SettlementPlan.Write(rows)
    }

    /** The sheet's row order: completion time, then sequence id. */
    val DISPLAY_ORDER: Comparator<DeliveryRecord> = compareBy({ it.completedAt }, { it.eventSequenceId })

    private fun lockOf(row: ActiveMatchRow): MatchLock = when (row.origin) {
        MatchOrigin.DASHER -> MatchLock.MatchedTo(row.evidenceId)
        MatchOrigin.APP -> MatchLock.SettledFrom(row.evidenceId)
    }

    private fun coveringRow(d: DeliveryRecord, active: List<ActiveMatchRow>): ActiveMatchRow? =
        active.firstOrNull { it.role == ReceiptMatchRole.COVERED && it.deliveryEventSequenceId == d.eventSequenceId }
}
