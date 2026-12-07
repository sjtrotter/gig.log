package cloud.trotter.log.gig.feature.bubble.hud

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.model.vehicle.OdometerCheck
import cloud.trotter.log.gig.domain.model.vehicle.Vehicle
import cloud.trotter.log.gig.feature.bubble.MutableClock
import cloud.trotter.log.gig.feature.bubble.WithoutTouchExpansion
import cloud.trotter.log.gig.feature.bubble.assertTouchAreaAtLeast
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpensePick
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSheet
import cloud.trotter.log.gig.feature.bubble.hud.expense.ExpenseSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.goal.GoalSheet
import cloud.trotter.log.gig.feature.bubble.hud.goal.GoalSheetModel
import cloud.trotter.log.gig.feature.bubble.hud.odometer.OdometerSheet
import cloud.trotter.log.gig.feature.bubble.hud.odometer.OdometerSheetModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DESIGN.md bubble rules: every control on the entry sheets has a touch area of at least 48 dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class HudTouchTargetsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val keys = (0..9).map { "keypad.$it" } + listOf("keypad.point", "keypad.backspace")

    private fun show(content: @Composable ColumnScope.() -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides MutableClock(T0)) {
                    WithoutTouchExpansion {
                        Column(Modifier.width(352.dp).height(600.dp), content = content)
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
    }

    private fun assertTags(tags: List<String>) = tags.forEach { compose.onNodeWithTag(it).assertTouchAreaAtLeast() }

    /** A chip in a scrolling row is clipped until it is in view; the scroll animates, so frames run for it only. */
    private fun assertScrolledIntoView(tags: List<String>) = tags.forEach { tag ->
        compose.mainClock.autoAdvance = true
        val node = compose.onNodeWithTag(tag).performScrollTo()
        compose.mainClock.autoAdvance = false
        node.assertTouchAreaAtLeast()
    }

    @Test fun `expense sheet back, label chips, amount field, keys and Log`() {
        show {
            ExpenseSheet(ExpenseSheetModel(ExpensePick.Expense(ExpenseCategory.CAR_CARE), totalText = "18.40",
                label = "tires", recentLabels = listOf("wipers", "wash")),
                onBack = {}, onField = {}, onLabel = {}, onSelectLabel = {}, onNewLabel = {}, onEditLabel = {},
                onKeyboardDone = {}, onDigit = {}, onPoint = {}, onBackspace = {}, onLog = {})
        }
        compose.onNodeWithContentDescription("Back").assertTouchAreaAtLeast()
        assertTags(listOf("expense.label.edit", "expense.total", "expense.log") + keys)
        assertScrolledIntoView(listOf("expense.label.0", "expense.label.1", "expense.label.new"))
    }

    @Test fun `odometer sheet back, keys and Save`() {
        val car = Vehicle("civic", "Civic", 0)
        show {
            OdometerSheet(OdometerSheetModel(car, listOf(car), 52_388, null, OdometerCheck.First("Civic"), gpsLoaded = true),
                onDigit = {}, onBackspace = {}, onSave = {}, vehicleChip = {}, onShowAddVehicle = {}, onBack = {})
        }
        compose.onNodeWithContentDescription("Back").assertTouchAreaAtLeast()
        assertTags(listOf("odometer.save") + keys)
    }

    @Test fun `goal sheet No goal, steppers and presets, and the log's goal pill and cash-tip Undo`() {
        val undo = UndoWindow(UndoTarget.CashTip(null, "drop"), 5.0, T0 + 10_000)
        show {
            Box(Modifier.height(330.dp)) {
                GoalSheet(GoalSheetModel(150, 71.20), onSet = {}, onClear = {}, onPreset = {})
            }
            GoalPill(GoalPillState.InProgress("$79", 0.47f), compact = true, onClick = {})
            LogJobCard(JobCardModel("job", "Store", 81, ScoreTone.GOOD, 10.6, 4.2,
                listOf(JobLine.CashTip(T0, 5.0, true, undo)), true, T0), onNow = {}, onUndo = {})
        }
        assertTags(listOf("goal.clear", "goal.minus", "goal.plus", "hud.goal", "hud.log.undo") +
            listOf(100, 125, 150, 175, 200).map { "goal.preset.$it" })
    }

    private companion object { const val T0 = 1_700_000_000_000L }
}
