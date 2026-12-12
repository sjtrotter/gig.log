package cloud.trotter.log.gig.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.ui.main.plan.WeeklyPlanContent
import cloud.trotter.log.gig.ui.main.playbook.BestHoursWeekdayContent
import cloud.trotter.log.gig.ui.main.playbook.BestHoursWeekdayUiState
import cloud.trotter.log.gig.ui.main.playbook.PlaybookUiState
import cloud.trotter.log.gig.ui.main.playbook.StoresContent
import cloud.trotter.log.gig.ui.main.playbook.StoresUiState
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import java.util.TimeZone

/**
 * The Plan tab's best hours and the screens below it (#1513) for PR CI's screenshots (#1463's procedure,
 * [renderShot]): the tab and By weekday at 100 % and 200 % text, light and dark, plus Not enough yet, a weekday not
 * worked, Stores and the Weekly plan. The tab's loading, rebuilding, failed and empty shots stay in [ScreenshotsTest].
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class PlanScreenshotsTest(private val theme: String) {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var locale: Locale
    private lateinit var timeZone: TimeZone

    @Before fun fixLocaleAndTimeZone() {
        locale = Locale.getDefault()
        timeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After fun restoreLocaleAndTimeZone() {
        Locale.setDefault(locale)
        TimeZone.setDefault(timeZone)
    }

    /** Fridays: a best window in the accent, 2 and 3 PM not recorded, 10 PM on one day. */
    private val friday = BestHoursWeekdayUiState(
        loading = false,
        week = ScreenshotData.bestHoursByWeekday,
        chosenDay = FRIDAY,
        todayIndex = WEDNESDAY,
    )

    private val title get() = context.getString(R.string.best_hours_title)
    private val fridays get() = context.getString(R.string.best_hours_weekday_label_format, "Fridays", 12)

    @Test fun plan() = tab("plan/best-hours", ScreenshotData.playbook(), expect = title)

    @Test @Config(fontScale = 2f)
    fun planFont200() = tab("plan/best-hours-font-200", ScreenshotData.playbook(), expect = title)

    @Test fun notEnoughYet() = tab(
        "plan/best-hours-not-enough",
        ScreenshotData.playbook(ScreenshotData.bestHoursNotEnough),
        expect = context.getString(R.string.best_hours_not_enough_subtitle_format, 3),
    )

    @Test fun byWeekday() = weekday("plan/by-weekday", friday, expect = fridays, described = NOT_RECORDED_ROW)

    @Test @Config(fontScale = 2f)
    fun byWeekdayFont200() = weekday("plan/by-weekday-font-200", friday, expect = fridays, described = NOT_RECORDED_ROW)

    @Test fun dayNotWorked() = weekday(
        "plan/by-weekday-not-worked",
        friday.copy(chosenDay = TUESDAY),
        expect = context.getString(R.string.best_hours_day_off_title_format, "Tuesdays"),
    )

    @Test fun stores() = compose.renderShot(theme, "plan/stores", window = false, assertion = { assertShows("Sample Bakery") }) {
        StoresContent(StoresUiState(loading = false, cards = ScreenshotData.storeCards), onBack = {}, onRetry = {})
    }

    /** #1483: the Weekly plan in a tall window, Save between the windows and the plan source heatmap. */
    @Test @Config(qualifiers = ScreenshotsTest.FULL)
    fun weeklyPlanFull() = compose.renderShot(theme, "plan/weekly-plan-full", window = false, assertion = {
        assertShows(context.getString(R.string.weekly_plan_save_button))
        assertShows(context.getString(R.string.weekly_plan_provenance_title))
    }) {
        WeeklyPlanContent(
            uiState = ScreenshotData.weeklyPlan, onBack = {}, onSetTarget = {}, onMoveWindow = { _, _ -> },
            onDropWindow = {}, onUndo = {}, onSave = {},
        )
    }

    private fun tab(path: String, state: PlaybookUiState, expect: String) =
        compose.renderShot(theme, path, window = false, assertion = { assertShows(expect) }) { PlaybookBody(state) }

    /** [described]: an hour row, which reads as one content description ("2 PM, Not recorded"). */
    private fun weekday(path: String, state: BestHoursWeekdayUiState, expect: String, described: String? = null) =
        compose.renderShot(theme, path, window = false, assertion = {
            assertShows(expect)
            described?.let { compose.onAllNodesWithContentDescription(it, substring = true)[0].assertExists() }
        }) {
            BestHoursWeekdayContent(state, onBack = {}, onSelectDay = {}, onRetry = {})
        }

    private fun assertShows(text: String) {
        compose.onAllNodesWithText(text, substring = true)[0].assertExists()
    }

    companion object {
        private const val TUESDAY = 1
        private const val WEDNESDAY = 2
        private const val FRIDAY = 4
        private const val NOT_RECORDED_ROW = "2 PM, Not recorded"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf<Any>("light"), arrayOf<Any>("dark"))
    }
}
