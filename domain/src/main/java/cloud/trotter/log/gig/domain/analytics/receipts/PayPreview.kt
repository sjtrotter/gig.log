package cloud.trotter.log.gig.domain.analytics.receipts

import cloud.trotter.log.gig.domain.analytics.DeliveryRecord

/**
 * The pay preview's one arithmetic (#1599, shared with the tie answer #1606): the shift's delivery pay in cents now and
 * after a set of [PlannedRow]s replaces its rows' pay. A null pay counts 0, as `SessionDetail.deliveredPay`. Pure.
 */
object PayPreview {

    fun shiftPayCents(deliveries: List<DeliveryRecord>): Long = deliveries.sumOf { ReceiptMatch.payCents(it) ?: 0L }

    fun afterCents(beforeCents: Long, rows: List<PlannedRow>): Long =
        beforeCents - rows.sumOf { it.priorPayCents ?: 0L } + rows.sumOf { it.newPayCents ?: 0L }
}
