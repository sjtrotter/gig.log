package cloud.trotter.log.gig.ui.main.ratings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.ui.ScreenshotData
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #1448: Ratings before any reading says what fills it, and a partial reading shows what was read and leaves the rest
 * out, never as a zero. The stale reading's hint is [RatingsReadAgeLineTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RatingsStatesTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    private fun show(state: RatingsUiState) {
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    RatingsContent(state, onBack = {})
                }
            }
        }
    }

    @Test fun `no reading yet names where the ratings come from`() {
        show(RatingsUiState.EMPTY.copy(platformName = "DoorDash"))
        compose.onNodeWithText(context.getString(R.string.ratings_screen_empty_title)).assertExists()
        compose.onNodeWithText(context.getString(R.string.ratings_screen_empty_desc_format, "DoorDash")).assertExists()
    }

    @Test fun `a partial reading shows what was read and leaves the rest out`() {
        show(
            RatingsUiState(
                hasData = true,
                platformName = "DoorDash",
                capturedAt = ScreenshotData.clock.millis(),
                customerRating = 4.92,
                lifetimeDeliveries = 2_431,
            ),
        )
        compose.onNodeWithText("4.92").assertExists()
        compose.onNodeWithText(context.getString(R.string.ratings_screen_tile_lifetime_deliveries), ignoreCase = true).assertExists()
        compose.onNodeWithText("2,431").assertExists()
        compose.onNodeWithText(context.getString(R.string.ratings_screen_tile_acceptance), ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.ratings_screen_gauge_on_time), ignoreCase = true).assertDoesNotExist()
        compose.onAllNodesWithText("0%").assertCountEquals(0)
    }
}
