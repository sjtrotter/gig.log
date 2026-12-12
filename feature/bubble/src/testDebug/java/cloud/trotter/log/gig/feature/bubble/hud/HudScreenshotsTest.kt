package cloud.trotter.log.gig.feature.bubble.hud

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import cloud.trotter.log.gig.core.designsystem.text.EMPTY_VALUE
import cloud.trotter.log.gig.domain.analytics.DeliveryRecord
import cloud.trotter.log.gig.domain.model.vehicle.LastOdometerReading
import cloud.trotter.log.gig.domain.model.vehicle.OdometerCheck
import cloud.trotter.log.gig.domain.model.vehicle.ReconciledMileage
import cloud.trotter.log.gig.domain.model.vehicle.Vehicle
import cloud.trotter.log.gig.domain.offer.story.OfferFixtures
import cloud.trotter.log.gig.domain.offer.story.StoryFixtures
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.feature.bubble.R
import cloud.trotter.log.gig.feature.bubble.hud.cashtip.CashTipSheet
import cloud.trotter.log.gig.feature.bubble.hud.cashtip.CashTipSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePick
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSheet
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSubcard
import cloud.trotter.log.gig.feature.bubble.hud.goal.GoalSheet
import cloud.trotter.log.gig.feature.bubble.hud.goal.GoalSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.odometer.OdometerFooter
import cloud.trotter.log.gig.feature.bubble.hud.odometer.OdometerSheet
import cloud.trotter.log.gig.feature.bubble.hud.odometer.OdometerSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChip
import cloud.trotter.log.gig.feature.bubble.hud.vehicle.VehicleChipModel
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #1463 — the HUD's key screens, light and dark, rendered into `bubble/<name>-<theme>.png` for PR CI's
 * `screenshots-<pr>` artifact. Recorded only, never compared. Runs only with `-PscreenShots=true`;
 * the normal gate compiles it and excludes it.
 *
 * Every shot is the real [HudScreen] with the real slots, over one coherent fixture: the state card
 * gets the hero's earnings and the shift's start (as `BubbleScreen` does), and every offer is
 * presented around the fixture clock so its countdown is live. The window is the expanded bubble's
 * 600 dp height (`BubbleManager.BUBBLE_DESIRED_HEIGHT_DP`) at the Pixel 7's width and density.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h600dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HudScreenshotsTest(theme: String) : HudShotFixture(theme) {

    private val f = OfferFixtures
    private val car = Vehicle("civic", "Civic", 0)
    private val chip = VehicleChipModel(car, listOf(car), car.id, false)
    private val facts = JobFacts("Store", T0 + 240_000, 7.9, 5.4)

    // ── Live ────────────────────────────────────────────────────────────

    @Test fun liveWaiting() = live("live-waiting", Flow.Idle, RibbonKind.WAIT,
        StateCardModel.Waiting(T0 - 239_000, SESSION_START, 5, 5, 10, LastOffer(4.25, LastOfferOutcome.DECLINED))) {
        compose.onNodeWithText("Last offer").assertExists()
    }

    @Test fun livePickupNavigating() = live("live-pickup-navigating", Flow.TaskPickupNavigation, RibbonKind.PICKUP,
        StateCardModel.PickupNav(facts, T0 - 120_000)) { store() }

    @Test fun livePickupArrived() = live("live-pickup-arrived", Flow.TaskPickupArrived, RibbonKind.PICKUP,
        StateCardModel.PickupArrived(facts, T0 - 120_000)) { store() }

    @Test fun liveShopping() = live("live-shopping", Flow.TaskPickupArrived, RibbonKind.PICKUP,
        StateCardModel.Shopping(facts.copy(deadlineAt = T0 + 280_000), T0 - 620_000, 14, 22)) {
        value("state.figure", "of 22").assertExists()
    }

    @Test fun liveDropoffNavigating() = live("live-dropoff-navigating", Flow.TaskDropoffNavigation, RibbonKind.DROPOFF,
        StateCardModel.DropoffNav(facts, T0 - 120_000)) { store() }

    @Test fun liveDropoffArrived() = live("live-dropoff-arrived", Flow.TaskDropoffArrived, RibbonKind.DROPOFF,
        StateCardModel.DropoffArrived(facts, T0 - 120_000), cashTipCue = true) { store() }

    @Test fun liveReceipt() = live("live-receipt", Flow.PostTask, RibbonKind.DROPOFF,
        StateCardModel.Receipt("Store", T0 - 60_000,
            listOf(ReceiptLine("Base pay", 3.5), ReceiptLine("Peak pay", 1.0)), tip = 6.1, total = 10.6),
        cashTipCue = true, pendingCashTip = 500L) {
        compose.onNodeWithText("Cash tip $5.00 pending").assertExists()
    }

    /** #1443: the shift's cash tips beside, never inside, its earnings. */
    @Test fun liveCashTips() = live("live-cash-tips", Flow.Idle, RibbonKind.WAIT,
        StateCardModel.Waiting(T0 - 239_000, SESSION_START, 5, 5, 10, LastOffer(4.25, LastOfferOutcome.DECLINED)),
        cash = 12.0) {
        value("hud.hero", "+$12.00 cash").assertExists()
    }

    /** #1448: a paused shift says where to resume, in place of the task card. */
    @Test fun livePaused() = live("live-paused", Flow.Idle, RibbonKind.WAIT,
        StateCardModel.Paused(Platform.DoorDash.appName), paused = true) {
        compose.onNodeWithText("Resume in DoorDash to get offers").assertExists()
    }

    // ── Offers ──────────────────────────────────────────────────────────

    @Test fun offerStandard() = offer("offer-standard", mapOffer(presentedNow(f.pending()), null, f.config)) {
        compose.onNodeWithTag("offer.accept").assertExists()
    }

    /**
     * Net below the $7.00 minimum and distance past the 10-mile maximum. The evaluation is stated here
     * so its figures agree with each other ($9.00 pay, $3.60 car cost, 12 mi, 36 min); the shared
     * fixture's evaluation pins a net of $8.29, which no limit would flag.
     */
    @Test fun offerLimitNotes() {
        val o = f.offer().copy(payAmount = 9.0, distanceMiles = 12.0)
        val e = f.evaluation(o).copy(payAmount = 9.0, totalOperatingCost = 3.6, netPayAmount = 5.4,
            distanceMiles = 12.0, estimatedTimeMinutes = 36.0, dollarsPerHour = 9.0, dollarsPerMile = 0.45)
        offer("offer-limit-notes", mapOffer(presentedNow(f.pending(o, e)), null, StoryFixtures.limitConfig(net = 7f, miles = 10f))) {
            compose.onNodeWithText("Net under $7.00").assertExists()
            compose.onNodeWithText("Over 10.0 mi").assertExists()
        }
    }

    @Test fun offerAddOnJob() = offer("offer-addon-job", mapOffer(presentedNow(f.pending(f.addon())), f.job(), f.config)) {
        compose.onNodeWithText("+$7.00 added").assertExists()
    }

    /** The add-on with no known job: only the deltas the delivery app shows. */
    @Test fun offerAddOnRaw() = offer("offer-addon-raw", mapOffer(presentedNow(f.pending(f.addon())), null, f.config)) {
        compose.onNodeWithText("Added to your current job. The delivery app shows only what it adds.").assertExists()
    }

    // ── Log, rest, first run ────────────────────────────────────────────

    @Test fun log() {
        val s = state(vehicleChip = chip, flow = Flow.TaskDropoffArrived, logOpen = true)
        // A gas fill-up beside the expense, so the render shows its total and price per gallon.
        val items = logItems().flatMap { if (it is ExpenseRow) listOf(it, FuelRow(4, it.at + 60_000, 38.4, 3.19)) else listOf(it) }
        shot("log", {
            compose.onNodeWithTag("hud.log.now").assertExists()
            compose.onNodeWithText("Gas $38.40").assertIsDisplayed()
            compose.onNodeWithText("$3.19/gal").assertIsDisplayed()
        }) {
            HudScreen(s, ribbon(RibbonKind.DROPOFF), {}, onGoalClick = {},
                log = { LogView(items, {}, {}) })
        }
    }

    /** Merged mode with two live shifts: every job card and offer row carries its platform chip. */
    @Test fun logMerged() {
        val s = state(vehicleChip = chip, flow = Flow.TaskDropoffArrived, logOpen = true)
        val items = logItems().map {
            when (it) {
                is JobCardModel -> it.copy(platform = if (it.jobId == "job1") Platform.DoorDash.shortName else Platform.Uber.shortName)
                is OfferRow -> it.copy(platform = Platform.Uber.shortName)
                else -> it
            }
        }
        shot("log-merged", { compose.onAllNodesWithTag("hud.log.platform")[0].assertIsDisplayed() }) {
            HudScreen(s, ribbon(RibbonKind.DROPOFF), {}, onGoalClick = {},
                log = { LogView(items, {}, {}) })
        }
    }

    @Test fun resting() {
        val s = state(vehicleChip = chip, resting = true)
        shot("resting", { compose.onNodeWithText("Last shift").assertExists() }) {
            HudScreen(s, null, {}, onGoalClick = {}, restingFooter = { odometerFooter() })
        }
    }

    /** #1443: a shift whose row has not been projected yet rests with em dashes. */
    @Test fun restingPending() {
        val s = state(vehicleChip = chip, resting = true, pending = true)
        shot("resting-pending", { compose.onNodeWithContentDescription("Earned $EMPTY_VALUE").assertExists() }) {
            HudScreen(s, null, {}, onGoalClick = {}, restingFooter = { odometerFooter() })
        }
    }

    @Test fun firstRun() {
        val s = state(first = true, earnings = null)
        shot("first-run", { compose.onNodeWithText("No shift yet").assertExists() }) {
            HudScreen(s, null, {}, onGoalClick = {})
        }
    }

    // ── Sheets ──────────────────────────────────────────────────────────

    @Test fun sheetCashTip() {
        val rows = (1L..5L).map { id ->
            DeliveryRecord(id, "live", Platform.DoorDash, "job$id", "task$id", "Store $id",
                T0 - (6 - id) * 600_000, 8.0, "OFFER_PAY", 6.0, null, null, null, null, cashTip = 10.0)
        }
        sheet("sheet-cash-tip", { compose.onNodeWithTag("cashTip.title").assertIsDisplayed() }) {
            CashTipSheet(CashTipSheetModel(rows, 5), onSelectDelivery = {}, onExpand = {}, onBack = {}, onSign = {},
                onAmount = {}, onOther = {}, onDigit = {}, onPoint = {}, onBackspace = {}, onDoneOther = {}, onCommit = {})
        }
    }

    /** The six-tile subcard, compact over the live HUD as `ExpenseHud` hosts it. */
    @Test fun sheetExpensePick() {
        val gas = RuntimeEnvironment.getApplication().getString(R.string.hud_expense_gas)
        sheet("sheet-expense-pick", { compose.onAllNodesWithText(gas)[0].assertIsDisplayed() }, compact = true) {
            ExpenseSubcard {}
        }
    }

    @Test fun sheetExpenseFuel() = sheet("sheet-expense-fuel",
        { compose.onNodeWithTag("expense.title").assertIsDisplayed() }) {
        ExpenseSheet(ExpenseSheetModel(ExpensePick.Fuel, totalText = "42.00", gallonsText = "11.125"),
            onBack = {}, onField = {}, onLabel = {}, onSelectLabel = {}, onNewLabel = {}, onEditLabel = {},
            onKeyboardDone = {}, onDigit = {}, onPoint = {}, onBackspace = {}, onLog = {})
    }

    @Test fun sheetOdometer() {
        val model = OdometerSheetModel(car, listOf(car), 52_388, null, OdometerCheck.First("Civic"), gpsLoaded = true)
        sheet("sheet-odometer", { compose.onNodeWithText("Save 52,388 mi").assertIsDisplayed() }) {
            OdometerSheet(model, onDigit = {}, onBackspace = {}, onSave = {},
                vehicleChip = { VehicleChip(chip, false, {}, {}, {}, {}) }, onShowAddVehicle = {}, onBack = {})
        }
    }

    @Test fun sheetGoal() {
        val title = RuntimeEnvironment.getApplication().getString(R.string.hud_goal_title)
        val assertion = {
            compose.onNodeWithTag("goal.sheet").assertIsDisplayed()
            compose.onAllNodesWithText(title)[0].assertIsDisplayed()
            Unit
        }
        sheet("sheet-goal", assertion, hud = state(vehicleChip = chip, goal = 150.0, today = 71.2)) {
            GoalSheet(GoalSheetModel(150, 71.20), {}, {}, {})
        }
    }

    // ── Builders ────────────────────────────────────────────────────────

    private fun store() { compose.onAllNodesWithText("Store")[0].assertExists() }

    private fun live(
        name: String, flow: Flow, tail: RibbonKind, card: StateCardModel,
        cash: Double? = null, cashTipCue: Boolean = false, pendingCashTip: Long? = null, paused: Boolean = false,
        assertion: () -> Unit,
    ) {
        val s = state(vehicleChip = chip, flow = flow, cash = cash, cashTipCue = cashTipCue, paused = paused)
        shot(name, assertion) {
            HudScreen(s, ribbon(tail), {}, onGoalClick = {},
                stateCard = { StateCard(card, s.hero.earnings, pendingCashTip) })
        }
    }

    private fun offer(name: String, model: OfferCardModel, assertion: () -> Unit) {
        val s = state(vehicleChip = chip, flow = Flow.OfferPresented)
        shot(name, assertion) {
            HudScreen(s, ribbon(RibbonKind.WAIT), {}, onGoalClick = {}, offer = { OfferCard(model, {}, {}) })
        }
    }

    /** A full sheet (or the compact subcard) over the live waiting HUD, in the HUD's own sheet frame. */
    private fun sheet(
        name: String, assertion: () -> Unit, compact: Boolean = false,
        hud: HudUiState = state(vehicleChip = chip),
        content: @Composable ColumnScope.() -> Unit,
    ) {
        val waiting = StateCardModel.Waiting(T0 - 239_000, SESSION_START, 5, 5, 10, LastOffer(4.25, LastOfferOutcome.DECLINED))
        shot(name, assertion, settleTwice = true) {
            HudScreen(hud, ribbon(RibbonKind.WAIT), {}, onGoalClick = {}, sheetOpen = true, sheetCompact = compact,
                sheet = content, stateCard = { StateCard(waiting, hud.hero.earnings) })
        }
    }

    @Composable
    private fun odometerFooter() {
        val reading = LastOdometerReading(52_388, 157.3, T0 - 3_600_000)
        OdometerFooter(car, reading, ReconciledMileage(59, 57.0, reading.occurredAt - 86_400_000)) {}
    }

    private fun shot(name: String, assertion: () -> Unit, settleTwice: Boolean = false, content: @Composable () -> Unit) =
        render("bubble/$name", assertion, settleTwice, content)

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf<Any>("light"), arrayOf<Any>("dark"))
    }
}
