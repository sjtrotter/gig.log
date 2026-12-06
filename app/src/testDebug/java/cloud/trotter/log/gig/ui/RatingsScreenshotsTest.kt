package cloud.trotter.log.gig.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import cloud.trotter.log.gig.ui.main.ratings.RatingsContent
import cloud.trotter.log.gig.ui.main.ratings.RatingsUiState
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.util.Locale
import java.util.TimeZone

/**
 * The Ratings screen for PR CI's screenshots (#1463's procedure, [renderShot]): a reading three days old, and one
 * three weeks old with its date in the warning colour and the refresh hint (#1509), at 100 % and 200 % text.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class RatingsScreenshotsTest(private val theme: String) {
    @get:Rule val compose = createComposeRule()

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

    @Test fun recent() = ratings("ratings/recent", "2026-10-25T21:00:00Z", expect = "Read 3 days ago")

    @Test fun stale() = ratings("ratings/stale", "2026-10-07T12:00:00Z", expect = HINT)

    @Test @Config(fontScale = 2f)
    fun staleFont200() = ratings("ratings/stale-font-200", "2026-10-07T12:00:00Z", expect = HINT)

    private fun ratings(path: String, readAt: String, expect: String) =
        compose.renderShot(theme, path, window = false, assertion = { compose.onNodeWithText(expect).assertExists() }) {
            RatingsContent(reading(Instant.parse(readAt).toEpochMilli()), onBack = {})
        }

    /** The clock is [ScreenshotData.clock], 2026-10-28T18:00Z. */
    private fun reading(capturedAt: Long) = RatingsUiState(
        hasData = true,
        platformName = "DoorDash",
        capturedAt = capturedAt,
        customerRating = 4.92,
        onTimeRate = 96.0,
        completionRate = 99.0,
        acceptanceRate = 64.0,
        deliveriesLast30Days = 112,
        lifetimeDeliveries = 2_431,
        overallRatingPoints = 74,
        tierLabel = "Silver",
    )

    companion object {
        private const val HINT = "Open DoorDash's Ratings screen to refresh"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf<Any>("light"), arrayOf<Any>("dark"))
    }
}
