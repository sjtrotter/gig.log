package cloud.trotter.log.gig.ui.main.analytics

import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.motion.LocalReducedMotion
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.analytics.receipts.PlannedRow
import cloud.trotter.log.gig.domain.analytics.timeline.OfferTiePlan
import cloud.trotter.log.gig.ui.ScreenshotData
import cloud.trotter.log.gig.ui.main.analytics.ShiftPageFixtures.TIE_A
import cloud.trotter.log.gig.ui.main.analytics.ShiftPageFixtures.TIE_B
import cloud.trotter.log.gig.ui.main.analytics.ShiftPageFixtures.TIE_D1
import cloud.trotter.log.gig.ui.main.analytics.ShiftPageFixtures.TIE_D2
import cloud.trotter.log.gig.ui.main.analytics.ShiftPageFixtures.TIE_JOB
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.Locale
import java.util.TimeZone

/**
 * #1606: the tie check on the shift page and "Which offer was this delivery from?": the candidates (most recent first,
 * a demoted decline among them, none selected), the preview, the plan Confirm sends, the exits that save nothing, the
 * preview over receipt pay, the landing link, Undo offer choice on the job sheet, and the sheet's semantics.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2000dp-420dpi")
class OfferTieSheetTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private fun string(id: Int, vararg args: Any): String = context.getString(id, *args)
    private lateinit var locale: Locale
    private lateinit var zone: TimeZone
    private val confirmed = mutableListOf<OfferTiePlan>()
    private val undone = mutableListOf<Pair<String, Long>>()

    @Before fun fix() {
        locale = Locale.getDefault()
        zone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After fun restore() {
        Locale.setDefault(locale)
        TimeZone.setDefault(zone)
    }

    private fun show(state: SessionDetailUiState, row: String? = null) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock, LocalReducedMotion provides true) {
                    ShiftPageContent(
                        state, row,
                        ShiftPageActions(
                            onBack = {},
                            onConfirmOfferTie = { confirmed += it },
                            onUndoOfferTie = { job, seq -> undone += job to seq },
                        ),
                    )
                }
            }
        }
        settle()
    }

    private fun settle() {
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    private fun SemanticsNodeInteraction.click() = performSemanticsAction(SemanticsActions.OnClick).also { settle() }

    private fun count(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private val title get() = string(R.string.offer_tie_title)
    private val checkLine get() = context.resources.getQuantityString(R.plurals.shift_check_offer_unmatched, 2, 2)
    private fun row(seq: Long) = compose.onNodeWithTag("tie_row_$seq")
    private val confirm get() = compose.onNodeWithTag(TIE_SHEET_CONFIRM_TAG)
    private val choose get() = compose.onNodeWithTag("tie_check_choose_$TIE_JOB")

    private fun openSheet(receipt: Boolean = false) {
        show(ShiftPageFixtures.tieShift(receipt = receipt))
        choose.click()
    }

    @Test fun `the page shows the tie check and Choose opens the sheet`() { // non-vacuous
        show(ShiftPageFixtures.tieShift())
        assertEquals(1, count(checkLine))
        assertEquals(0, count(title))
        choose.click()
        assertEquals(1, count(title))
    }

    @Test fun `the candidates are most recent first, the demoted decline included, and none is selected`() {
        openSheet()
        val tops = listOf(TIE_B, TIE_A).map { row(it).fetchSemanticsNode().boundsInRoot.top }
        assertTrue("B (more recent) is listed above A", tops[0] < tops[1])
        row(TIE_A).assertIsNotSelected()
        row(TIE_B).assertIsNotSelected()
        assertEquals(1, count(string(R.string.shift_page_outcome_declined)))
        confirm.assertIsNotEnabled()
    }

    @Test fun `picking an offer shows the preview and Confirm sends the plan as shown`() { // non-vacuous
        openSheet()
        row(TIE_A).click()
        row(TIE_A).assertIsSelected()
        confirm.assertIsEnabled()
        assertEquals(1, count(string(R.string.receipt_match_delivery_pay_format, "$0.00", "$8.00")))
        confirm.click()
        assertEquals(
            OfferTiePlan(TIE_JOB, TIE_A, listOf(PlannedRow(TIE_D1, null, "NONE", 400), PlannedRow(TIE_D2, null, "NONE", 400)), 0, 800),
            confirmed.single(),
        )
        assertEquals(0, count(title))
    }

    @Test fun `a demoted entry can be chosen`() { // non-vacuous
        openSheet()
        row(TIE_B).click()
        assertEquals(1, count(string(R.string.receipt_match_delivery_pay_format, "$0.00", "$9.50")))
        confirm.click()
        assertEquals(TIE_B, confirmed.single().offerEventSequenceId)
    }

    @Test fun `the preview over receipt pay says the pay does not change`() { // non-vacuous
        openSheet(receipt = true)
        row(TIE_A).click()
        assertEquals(1, count(string(R.string.offer_tie_pay_unchanged_format, "$12.00")))
        confirm.click()
        val plan = confirmed.single()
        assertTrue(plan.estimated.isEmpty())
        assertEquals(1200L, plan.shiftPayAfterCents)
    }

    @Test fun `Not sure and Back close the sheet, save nothing and keep the check line`() {
        openSheet()
        row(TIE_A).click()
        compose.onNodeWithTag(TIE_SHEET_NOT_SURE_TAG).click()
        assertEquals(0, count(title))
        assertEquals(1, count(checkLine))
        choose.click()
        assertEquals(1, count(title))
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        settle()
        assertEquals(0, count(title))
        assertEquals(1, count(checkLine))
        assertTrue(confirmed.isEmpty())
    }

    @Test fun `a tie landing link opens its sheet`() { // non-vacuous
        show(ShiftPageFixtures.tieShift(), row = tieRowKey(TIE_JOB))
        assertEquals(1, count(title))
    }

    @Test fun `an answered tie has no check line, and the job sheet offers Undo offer choice`() { // non-vacuous
        show(ShiftPageFixtures.tieShift(answered = true), row = "offer:$TIE_A")
        assertEquals(0, count(checkLine))
        compose.onNodeWithText(string(R.string.shift_page_undo_offer_choice)).click()
        assertEquals(listOf(TIE_JOB to TIE_A), undone)
    }

    @Test fun `the title is a heading and a row is a radio button`() {
        openSheet()
        compose.onNodeWithText(title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        row(TIE_A).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
    }
}
