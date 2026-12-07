package cloud.trotter.log.gig.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import cloud.trotter.log.gig.domain.evaluation.MetricType
import cloud.trotter.log.gig.domain.evaluation.ScoringRule
import cloud.trotter.log.gig.feature.settings.components.DraggableRuleRow
import cloud.trotter.log.gig.ui.components.HowNumbersWorkFooter
import cloud.trotter.log.gig.ui.main.analytics.MeasureSwitch
import cloud.trotter.log.gig.ui.main.analytics.ReviewAction
import cloud.trotter.log.gig.ui.main.analytics.ReviewItem
import cloud.trotter.log.gig.ui.main.analytics.ReviewList
import cloud.trotter.log.gig.ui.main.playbook.PlanProgressCard
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DESIGN.md: the main app's small controls each have a touch area of at least 48 dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h900dp")
class MainTouchTargetsTest {
    @get:Rule val compose = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    WithoutTouchExpansion { Column(Modifier.fillMaxWidth()) { content() } }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    @Test fun `recap switch segments and the needs-a-look row`() {
        show {
            MeasureSwitch(RecapMeasure.EARNED) {}
            ReviewList(listOf(ReviewItem("Pay to sort", ReviewAction("Assign to a shift") {})))
        }
        compose.onNodeWithText("Earned").assertTouchAreaAtLeast()
        compose.onNodeWithText("Est. Profit").assertTouchAreaAtLeast()
        compose.onNodeWithText("Assign to a shift").assertTouchAreaAtLeast()
    }

    @Test fun `plan links and the screen disclosure`() {
        show {
            PlanProgressCard(grade = ScreenshotData.planGrade, onOpenPlan = {})
            PlanProgressCard(grade = null, onOpenPlan = {})
            HowNumbersWorkFooter()
        }
        compose.onNodeWithText("Open plan").assertTouchAreaAtLeast()
        compose.onNodeWithText("Build a plan").assertTouchAreaAtLeast()
        compose.onNodeWithText("How these numbers work").assertTouchAreaAtLeast()
    }

    @Test fun `offer rule drag handle`() {
        show {
            DraggableRuleRow(ScoringRule.MetricRule("pay", metricType = MetricType.PAYOUT, targetValue = 7f), onUpdate = {})
        }
        compose.onNodeWithContentDescription("Drag to reorder").assertTouchAreaAtLeast()
    }
}
