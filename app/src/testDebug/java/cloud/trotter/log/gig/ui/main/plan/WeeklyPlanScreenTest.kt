package cloud.trotter.log.gig.ui.main.plan

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.ui.ScreenshotData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** #1483: Save sits above the plan's source heatmap, so the dasher reaches it without scrolling past the evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WeeklyPlanScreenTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private var saves = 0

    private fun show(state: WeeklyPlanUiState) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    WeeklyPlanContent(
                        uiState = state, onBack = {}, onSetTarget = {}, onMoveWindow = { _, _ -> },
                        onDropWindow = {}, onUndo = {}, onSave = { saves++ },
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    @Test fun `Save comes before the plan source heatmap and saves once`() {
        show(ScreenshotData.weeklyPlan)
        val save = compose.onNodeWithText(context.getString(R.string.weekly_plan_save_button))
        val source = compose.onNodeWithText(context.getString(R.string.weekly_plan_provenance_title))
        assertTrue(save.getUnclippedBoundsInRoot().bottom < source.getUnclippedBoundsInRoot().top)

        save.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(1, saves)
    }

    @Test fun `A plan saved for this week offers Update`() {
        show(ScreenshotData.weeklyPlan.copy(savedPlan = ScreenshotData.plan))
        compose.onNodeWithText(context.getString(R.string.weekly_plan_save_update)).assertIsEnabled()
    }

    @Test fun `A plan with no windows can't be saved`() {
        val state = ScreenshotData.weeklyPlan
        show(state.copy(plan = state.plan.copy(windows = emptyList())))
        compose.onNodeWithText(context.getString(R.string.weekly_plan_save_button)).assertIsNotEnabled()
    }
}
