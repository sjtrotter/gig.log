package cloud.trotter.log.gig.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.text.EMPTY_VALUE
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.ui.main.dashboard.DashboardBody
import cloud.trotter.log.gig.ui.main.dashboard.DashboardUiState
import cloud.trotter.log.gig.ui.main.dashboard.HomeRecordsRead
import cloud.trotter.log.gig.ui.main.dashboard.HomeWeek
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import cloud.trotter.log.gig.core.designsystem.R as DesignR
import cloud.trotter.log.gig.feature.dashboard.R as DashboardR

/**
 * #1448: Home's Today card in each state, from a fake [DashboardUiState]. Loading and rebuilding hold its figures
 * back, a failed read offers Retry, an empty day says so, a missing rate stays unknown, and the controls that need no
 * records stay on the screen throughout. The week card's own states are `HomeWeekCardTest`'s.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DashboardStatesTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private var retries = 0

    private fun string(@StringRes id: Int, vararg args: Any) = context.getString(id, *args)

    private fun show(uiState: DashboardUiState) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    DashboardBody(
                        uiState = uiState, hasPermissions = true, screenReadingOff = false,
                        onContinueGate = {}, onOpenWizard = {}, onCompleteSetup = {}, onShowBubble = {},
                        onOpenRecap = {}, onOpenPlan = {}, onOpenRatings = {}, onOpenSettings = {},
                        onRetryToday = { retries++ },
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(100)
    }

    /** Neither today's figure nor its Profit label. */
    private fun assertNoTodayFigure() {
        compose.onAllNodesWithText(Formats.money(ScreenshotData.todayEconomics.netProfit)).assertCountEquals(0)
        compose.onAllNodesWithText(string(DashboardR.string.dashboard_today_stat_kept)).assertCountEquals(0)
    }

    private fun assertControlsShown() {
        compose.onNodeWithText(string(R.string.dashboard_ratings_action)).assertExists()
        compose.onNodeWithText(string(R.string.dashboard_screen_show_bubble_button)).assertExists()
    }

    @Test fun `before today's reads answer the card draws placeholders and no figure`() {
        show(ScreenshotData.dashboard().copy(todayRead = HomeRecordsRead.LOADING))
        compose.onNodeWithContentDescription(string(R.string.common_loading)).assertExists()
        assertNoTodayFigure()
        assertControlsShown()
    }

    @Test fun `rebuilding records hold today's figures back`() {
        show(ScreenshotData.dashboard().copy(todayRecords = RecordsStatus.REBUILDING))
        compose.onNodeWithText(string(R.string.records_rebuilding_title)).assertExists()
        assertNoTodayFigure()
        assertControlsShown()
    }

    @Test fun `a failed read replaces today's figures with Retry`() {
        show(ScreenshotData.dashboard().copy(todayRead = HomeRecordsRead.FAILED))
        compose.onNodeWithText(
            string(DesignR.string.app_could_not_load, string(R.string.home_today_could_not_load_what)),
        ).assertExists()
        assertNoTodayFigure()
        assertControlsShown()

        compose.onNodeWithText(string(DesignR.string.app_retry)).performClick()
        assertEquals(1, retries)
    }

    /** #1448: a records status that cannot be read fails both cards; neither shows a figure. */
    @Test fun `an unreadable records status fails both cards with Retry and shows no money`() {
        val home = ScreenshotData.dashboard()
        show(home.copy(todayRead = HomeRecordsRead.FAILED, week = HomeWeek(failed = true), weeklyPlan = null))
        compose.onNodeWithText(
            string(DesignR.string.app_could_not_load, string(R.string.home_today_could_not_load_what)),
        ).assertExists()
        compose.onNodeWithText(
            string(DesignR.string.app_could_not_load, string(R.string.home_week_could_not_load_what)),
        ).assertExists()
        compose.onAllNodesWithText(string(DesignR.string.app_retry)).assertCountEquals(2)
        compose.onAllNodesWithText("$", substring = true).assertCountEquals(0)
    }

    @Test fun `a day with nothing recorded says so instead of zeros`() {
        show(ScreenshotData.dashboard().copy(todayEconomics = PeriodEconomics.EMPTY, sessionStartedAt = null))
        compose.onNodeWithText(string(DashboardR.string.dashboard_today_empty)).assertExists()
        assertNoTodayFigure()
    }

    @Test fun `a live shift with nothing recorded yet keeps today's figures`() {
        show(
            ScreenshotData.dashboard().copy(
                todayEconomics = PeriodEconomics.EMPTY,
                sessionStartedAt = ScreenshotData.clock.millis() - 60_000,
            ),
        )
        compose.onNodeWithText(string(DashboardR.string.dashboard_today_empty)).assertDoesNotExist()
        compose.onNodeWithText(string(DashboardR.string.dashboard_today_stat_on_dash)).assertExists()
    }

    @Test fun `a rate the records cannot measure stays unknown`() {
        val today = ScreenshotData.todayEconomics
        show(ScreenshotData.dashboard().copy(todayEconomics = today.copy(netPerHour = null)))
        compose.onNodeWithText(Formats.money(requireNotNull(today.netPerHour))).assertDoesNotExist()
        compose.onAllNodesWithText(EMPTY_VALUE).onFirst().assertExists()
    }

    @Test fun `records behind the log keep their figures under the Updating line`() {
        show(ScreenshotData.dashboard().copy(todayRecords = RecordsStatus.UPDATING))
        val updating = string(R.string.records_updating)
        compose.onNodeWithText(updating).assertDoesNotExist()

        compose.mainClock.advanceTimeBy(2_500)
        compose.onNodeWithText(updating).assertExists()
        compose.onAllNodesWithText(Formats.money(ScreenshotData.todayEconomics.netProfit)).onFirst().assertExists()
    }
}
