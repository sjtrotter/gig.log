package cloud.trotter.log.gig.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.PeriodSpending
import cloud.trotter.log.gig.domain.analytics.SpendingCategory
import cloud.trotter.log.gig.domain.analytics.SpendingRow
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.ui.main.analytics.spending.SpendingContent
import cloud.trotter.log.gig.ui.main.analytics.spending.SpendingUiState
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
 * Spending (#1520) for PR CI's screenshots (#1463's procedure, [renderShot]): the week's rows, Gas first with its
 * gallons, and Nothing logged, at 100 % and 200 % text, light and dark.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class SpendingScreenshotsTest(private val theme: String) {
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

    private val week = AnalyticsWindows.current(WindowGranularity.WEEK, ScreenshotData.today)

    /** The mockup's week: $86.40 over four rows. */
    private val logged = SpendingUiState(
        today = ScreenshotData.today,
        week = week,
        spending = PeriodSpending(
            listOf(
                SpendingRow(SpendingCategory.GAS, 52.10, 14.2),
                SpendingRow(SpendingCategory.CAR_CARE, 10.00),
                SpendingRow(SpendingCategory.PARKING, 6.00),
                SpendingRow(SpendingCategory.FOOD, 18.30),
            ),
        ),
    )
    private val nothing = SpendingUiState(today = ScreenshotData.today, week = week)

    private val total get() = Formats.money(86.40)
    private val none get() = context.getString(R.string.spending_none_this_week)

    @Test fun spending() = shot("spending/week", logged, expect = total)

    @Test @Config(fontScale = 2f)
    fun spendingFont200() = shot("spending/week-font-200", logged, expect = total)

    @Test fun nothingLogged() = shot("spending/nothing-logged", nothing, expect = none)

    @Test @Config(fontScale = 2f)
    fun nothingLoggedFont200() = shot("spending/nothing-logged-font-200", nothing, expect = none)

    private fun shot(path: String, state: SpendingUiState, expect: String) =
        compose.renderShot(theme, path, window = false, assertion = { assertShows(expect) }) {
            SpendingContent(state, onBack = {}, onRetry = {}, onLog = {})
        }

    private fun assertShows(text: String) {
        compose.onAllNodesWithText(text, substring = true)[0].assertExists()
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf<Any>("light"), arrayOf<Any>("dark"))
    }
}
