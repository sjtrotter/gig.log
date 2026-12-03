package cloud.trotter.log.gig.ui.main.analytics

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.component.AppCard
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.checks.MoneyCheck
import cloud.trotter.log.gig.domain.analytics.checks.ShiftCheck
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatClockTime

/**
 * The shift's checks under the money check, one line each: "1 accepted offer has no delivery recorded" for the
 * offers with no delivery together, one line per job with more accepted offers than deliveries, (#1119 S2) one
 * row per job whose work tied two or more offers at its store ("1 job could be from 2 offers"), with (#1606) a Choose
 * button that calls [onChoose] with the job id while [canChoose] says an offer is left to choose, then (#1599) one
 * row per saved receipt the dasher has not matched, "Receipt $20.50 · 2:14 PM · not matched" with a Match button
 * that calls [onMatch] with the receipt's evidence id. The money check's own line stays in its block. Nothing when
 * there is no such check.
 */
@Composable
internal fun ShiftChecksBlock(
    checks: List<ShiftCheck>,
    onMatch: (evidenceId: String) -> Unit = {},
    canChoose: (jobId: String) -> Boolean = { false },
    onChoose: (jobId: String) -> Unit = {},
) {
    val receiptChecks = checks.filterIsInstance<ShiftCheck.ReceiptNotMatched>()
    val tieChecks = checks.filterIsInstance<ShiftCheck.OfferNotMatched>()
    val lines = shiftCheckLines(checks.filterNot { it is ShiftCheck.ReceiptNotMatched || it is ShiftCheck.OfferNotMatched })
    if (lines.isEmpty() && receiptChecks.isEmpty() && tieChecks.isEmpty()) return
    AppCard(Modifier.fillMaxWidth()) {
        lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.text) }
        tieChecks.forEach { check ->
            val chooseCd = stringResource(R.string.shift_check_offer_choose_cd)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tieCheckText(check),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = AppTheme.colors.text,
                )
                if (canChoose(check.jobId)) {
                    TextButton(
                        onClick = { onChoose(check.jobId) },
                        modifier = Modifier.semantics { contentDescription = chooseCd }.testTag("tie_check_choose_${check.jobId}"),
                    ) {
                        Text(stringResource(R.string.shift_check_offer_choose))
                    }
                }
            }
        }
        receiptChecks.forEach { check ->
            val matchCd = stringResource(
                R.string.shift_check_receipt_match_cd, Formats.money(check.totalCents / 100.0), formatClockTime(check.firstSeenAt),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    receiptCheckText(check),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = AppTheme.colors.text,
                )
                TextButton(
                    onClick = { onMatch(check.evidenceId) },
                    modifier = Modifier.semantics { contentDescription = matchCd }.testTag("receipt_check_match_${check.evidenceId}"),
                ) {
                    Text(stringResource(R.string.shift_check_receipt_match))
                }
            }
        }
    }
}

/** "1 job could be from 2 offers": one job a tie at its store left unmatched (#1119 S2). */
@Composable
internal fun tieCheckText(check: ShiftCheck.OfferNotMatched): String {
    val n = check.offerEventSequenceIds.size
    return pluralStringResource(R.plurals.shift_check_offer_unmatched, n, n)
}

/** "Receipt $20.50 · 2:14 PM · not matched": one saved receipt the dasher has not matched (#1599). */
@Composable
internal fun receiptCheckText(check: ShiftCheck.ReceiptNotMatched): String = stringResource(
    // #1601: a receipt the app had settled reads "changed after settling" instead of "not matched".
    if (check.changedAfterSettle) R.string.shift_check_receipt_changed_format else R.string.shift_check_receipt_format,
    Formats.money(check.totalCents / 100.0),
    formatClockTime(check.firstSeenAt),
)

/** The lines [ShiftChecksBlock] shows: every check but the money check, whose block shows it. */
@Composable
internal fun shiftCheckLines(checks: List<ShiftCheck>): List<String> = buildList {
    val noDelivery = checks.count { it is ShiftCheck.NoDelivery }
    if (noDelivery > 0) add(pluralStringResource(R.plurals.shift_check_no_delivery, noDelivery, noDelivery))
    checks.filterIsInstance<ShiftCheck.MoreAcceptsThanDeliveries>().forEach {
        add(pluralStringResource(R.plurals.shift_check_more_accepts, it.delivered, it.accepted, it.delivered))
    }
    checks.filterIsInstance<ShiftCheck.OfferNotMatched>().forEach { add(tieCheckText(it)) }
    checks.filterIsInstance<ShiftCheck.ReceiptNotMatched>().forEach { add(receiptCheckText(it)) }
}

/** True when [checks] has a line for [ShiftChecksBlock]. */
internal fun hasCheckLines(checks: List<ShiftCheck>): Boolean = checks.any { it !is ShiftCheck.MoneyDiffers }

/** "DoorDash total $23.50 higher" or "Delivery pay $23.50 higher": the money check's one line. */
@Composable
internal fun higherLine(higher: MoneyCheck.Higher, amount: Double, appName: String): String {
    val label = when (higher) {
        MoneyCheck.Higher.APP_TOTAL -> stringResource(R.string.shift_page_app_total_format, appName)
        MoneyCheck.Higher.DELIVERY_PAY -> stringResource(R.string.shift_page_delivery_pay)
    }
    return stringResource(R.string.shift_page_higher_format, label, Formats.money(amount))
}

/** Every line for [checks]: the money line first, then [shiftCheckLines]. Recap's Shifts to check. */
@Composable
internal fun allCheckLines(checks: List<ShiftCheck>, appName: String): List<String> =
    checks.filterIsInstance<ShiftCheck.MoneyDiffers>().map { higherLine(it.higher, it.amount, appName) } +
        shiftCheckLines(checks)

/**
 * Where a link to a shift with [checks] lands: the first offer with no delivery, else the first job with more accepts
 * than deliveries, else the first job a tie left unmatched (#1119 S2; #1606: its answer sheet opens), else the first
 * receipt not matched (#1599, its sheet opens), else the page's top (null), where the money check shows.
 */
internal fun landingRowOf(checks: List<ShiftCheck>): String? =
    checks.firstNotNullOfOrNull { (it as? ShiftCheck.NoDelivery)?.let { check -> offerRowKey(check.offerEventSequenceId) } }
        ?: checks.firstNotNullOfOrNull { (it as? ShiftCheck.MoreAcceptsThanDeliveries)?.let { check -> jobRowKey(check.jobId) } }
        ?: checks.firstNotNullOfOrNull { (it as? ShiftCheck.OfferNotMatched)?.let { check -> tieRowKey(check.jobId) } }
        ?: checks.firstNotNullOfOrNull { (it as? ShiftCheck.ReceiptNotMatched)?.let { c -> receiptRowKey(c.evidenceId) } }
