package cloud.trotter.log.gig.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.R as DesignR
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.ui.main.dashboard.DashboardBody
import cloud.trotter.log.gig.ui.main.dashboard.DashboardUiState
import cloud.trotter.log.gig.ui.main.dashboard.HomeWeek
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #1521: Home's week card. A shift to check shows only when there is one and opens that shift at its row; while the
 * records rebuild, the card fails, or the week has no shift, no figure shows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeWeekCardTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private fun string(id: Int, vararg args: Any): String = context.getString(id, *args)
    private val oneToCheck get() = context.resources.getQuantityString(R.plurals.recap_checks_title, 1, 1)
    private val earned get() = Formats.money(ScreenshotData.week.grossEarnings)

    private val opened = mutableListOf<Pair<String, String?>>()
    private var retries = 0

    private fun show(week: (HomeWeek) -> HomeWeek = { it }) {
        val base = ScreenshotData.dashboard()
        val state: DashboardUiState = base.copy(week = week(base.week))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    DashboardBody(
                        uiState = state, hasPermissions = true, screenReadingOff = false,
                        onContinueGate = {}, onOpenWizard = {}, onCompleteSetup = {}, onShowBubble = {},
                        onOpenRecap = {}, onOpenPlan = {}, onOpenRatings = {}, onOpenSettings = {},
                        onOpenShift = { id, row -> opened += id to row }, onRetryWeek = { retries++ },
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    private fun assertAbsent(text: String) =
        assertEquals(0, compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size)

    @Test fun `the week shows Earned, and its one shift to check opens that shift at the row concerned`() {
        show()
        compose.onNodeWithText(earned).assertExists()
        compose.onNodeWithText(oneToCheck).performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(listOf("s1" to "offer:77"), opened)
    }

    @Test fun `no shift to check, no row`() {
        show { it.copy(shiftsToCheck = emptyList()) }
        compose.onNodeWithText(earned).assertExists()
        assertAbsent(oneToCheck)
    }

    @Test fun `while the records rebuild, the figures and the check are held back`() {
        show { it.copy(records = RecordsStatus.REBUILDING) }
        compose.onNodeWithText(string(R.string.records_rebuilding_title)).assertExists()
        assertAbsent(earned)
        assertAbsent(oneToCheck)
    }

    @Test fun `a failed read shows Couldn't load, and Retry asks again`() {
        show { HomeWeek(failed = true) }
        compose.onNodeWithText(string(DesignR.string.app_could_not_load, string(R.string.home_week_could_not_load_what)))
            .assertExists()
        compose.onNodeWithText(string(DesignR.string.app_retry)).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, retries)
    }

    @Test fun `before the first read the card reads Loading, never a figure`() {
        show { HomeWeek() }
        compose.onNodeWithContentDescription(string(R.string.common_loading)).assertExists()
        assertAbsent(earned)
    }

    @Test fun `a week with no shift says so in words`() {
        show { it.copy(noShift = true, shiftsToCheck = emptyList()) }
        compose.onNodeWithText(string(R.string.home_week_no_shifts)).assertExists()
        assertAbsent(earned)
    }
}
