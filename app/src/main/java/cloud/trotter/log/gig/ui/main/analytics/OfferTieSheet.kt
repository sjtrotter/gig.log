package cloud.trotter.log.gig.ui.main.analytics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.domain.analytics.OfferOutcome
import cloud.trotter.log.gig.domain.analytics.receipts.ShiftReceipts
import cloud.trotter.log.gig.domain.analytics.timeline.OfferLine
import cloud.trotter.log.gig.domain.analytics.timeline.OfferTie
import cloud.trotter.log.gig.domain.analytics.timeline.OfferTiePlan
import cloud.trotter.log.gig.domain.analytics.timeline.TimelineOffer
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatClockTime

private const val SEPARATOR = " · "

internal const val TIE_SHEET_CONFIRM_TAG = "tie_sheet_confirm"
internal const val TIE_SHEET_NOT_SURE_TAG = "tie_sheet_not_sure"

private fun cents(amount: Long): String = Formats.money(amount / 100.0)

/**
 * "Which offer was this delivery from?" (#1606): the offers that tied on job [jobId] ([OfferTie.candidates], most
 * recent first, a demoted entry among them), each with its time, store, outcome, pay and distance; none starts
 * selected. Picking one shows the preview ([OfferTie.plan]): the shift's delivery pay before and after, or that it does
 * not change. Confirm (enabled once an offer is picked) sends the plan exactly as shown; Not sure, Back, a swipe or a
 * scrim tap save nothing and the check stays. The pick is UI state; every figure derives from [offers] and [receipts]
 * (Principle 1).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OfferTieSheet(
    jobId: String,
    offers: List<TimelineOffer>,
    receipts: ShiftReceipts,
    onConfirm: (OfferTiePlan) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = AppTheme.colors
    var picked by rememberSaveable(jobId) { mutableStateOf<Long?>(null) }
    val candidates = remember(jobId, offers) { OfferTie.candidates(jobId, offers) }
    val choice = candidates.firstOrNull { it.eventSequenceId == picked }
    val plan = remember(choice, receipts) { choice?.let { OfferTie.plan(jobId, it, receipts.deliveries, receipts.active) } }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding()) {
            Text(
                stringResource(R.string.offer_tie_title),
                Modifier.semantics { heading() }.padding(bottom = 8.dp),
                style = MaterialTheme.typography.titleMedium,
                color = c.text,
            )
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).selectableGroup()) {
                candidates.forEach { offer ->
                    TieOfferRow(offer, selected = offer.eventSequenceId == picked, onSelect = { picked = offer.eventSequenceId })
                }
            }
            plan?.let { p ->
                Text(
                    if (p.estimated.isEmpty()) {
                        stringResource(R.string.offer_tie_pay_unchanged_format, cents(p.shiftPayBeforeCents))
                    } else {
                        stringResource(R.string.receipt_match_delivery_pay_format, cents(p.shiftPayBeforeCents), cents(p.shiftPayAfterCents))
                    },
                    Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.text,
                )
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss, modifier = Modifier.testTag(TIE_SHEET_NOT_SURE_TAG)) {
                    Text(stringResource(R.string.receipt_match_not_sure))
                }
                Button(
                    onClick = { plan?.let(onConfirm) },
                    enabled = plan != null,
                    modifier = Modifier.padding(start = 8.dp).testTag(TIE_SHEET_CONFIRM_TAG),
                ) {
                    Text(stringResource(R.string.offer_tie_confirm))
                }
            }
        }
    }
}

/** One candidate: a radio row TalkBack reads as one control, "4:58 PM · Store A" over "Not taken · Offered $8.00 · 3 mi". */
@Composable
private fun TieOfferRow(offer: TimelineOffer, selected: Boolean, onSelect: () -> Unit) {
    val c = AppTheme.colors
    val outcome = stringResource(
        if (offer.outcome == OfferOutcome.DECLINED) R.string.shift_page_outcome_declined else R.string.shift_page_outcome_not_taken,
    )
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 8.dp)
            .testTag("tie_row_${offer.eventSequenceId}"),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                listOf(formatClockTime(offer.decidedAt), storesText(offer.merchantName)).joinToString(SEPARATOR),
                style = MaterialTheme.typography.bodyMedium,
                color = c.text,
            )
            Text(
                listOf(outcome, offerText(OfferLine(offer.payAmount, offer.distanceMiles))).joinToString(SEPARATOR),
                style = MaterialTheme.typography.bodyMedium,
                color = c.text2,
            )
        }
    }
}
