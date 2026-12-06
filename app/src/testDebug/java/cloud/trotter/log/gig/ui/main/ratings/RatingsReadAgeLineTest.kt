package cloud.trotter.log.gig.ui.main.ratings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.TimeZone

/**
 * #1509: the Ratings screen states the reading's age under its title, from `capturedAt` and the ticking clock: today,
 * days ago, then the date in the warning colour with the refresh hint once the reading is a week old.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RatingsReadAgeLineTest {
    @get:Rule val compose = createComposeRule()

    private val clock = MutableClock(NOW)
    private var warn = Color.Unspecified
    private lateinit var locale: Locale
    private lateinit var timeZone: TimeZone

    @Before fun setup() {
        locale = Locale.getDefault()
        timeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        compose.mainClock.autoAdvance = false
    }

    @After fun cleanup() {
        Locale.setDefault(locale)
        TimeZone.setDefault(timeZone)
    }

    private fun show(capturedAt: Long?) {
        compose.setContent {
            GigLogTheme {
                warn = AppTheme.colors.warn
                CompositionLocalProvider(LocalNowProvider provides clock) {
                    RatingsContent(reading(capturedAt), onBack = {})
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    private fun colorOf(text: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single().layoutInput.style.color
    }

    @Test fun `a reading from today reads today`() {
        show(Instant.parse("2026-10-28T08:00:00Z").toEpochMilli())

        compose.onNodeWithText("Read today").assertExists()
        assertNotEquals(warn, colorOf("Read today"))
        compose.onNodeWithText(HINT).assertDoesNotExist()
    }

    @Test fun `a reading from three days ago counts the days`() {
        show(Instant.parse("2026-10-25T21:00:00Z").toEpochMilli())

        compose.onNodeWithText("Read 3 days ago").assertExists()
        assertNotEquals(warn, colorOf("Read 3 days ago"))
        compose.onNodeWithText(HINT).assertDoesNotExist()
    }

    @Test fun `a reading from three weeks ago shows its date in the warning colour with the refresh hint`() {
        show(Instant.parse("2026-10-07T12:00:00Z").toEpochMilli())

        compose.onNodeWithText("Read Oct 7").assertExists()
        assertEquals(warn, colorOf("Read Oct 7"))
        compose.onNodeWithText(HINT).assertExists()
        assertEquals(warn, colorOf(HINT))
    }

    @Test fun `no reading shows no age line`() {
        show(null)

        compose.onNodeWithText("Read", substring = true).assertDoesNotExist()
        compose.onNodeWithText(HINT).assertDoesNotExist()
    }

    @Test fun `the line turns a day older at midnight without a new reading`() {
        clock.millis = Instant.parse("2026-10-28T23:59:30Z").toEpochMilli()
        show(Instant.parse("2026-10-28T10:00:00Z").toEpochMilli())
        compose.onNodeWithText("Read today").assertExists()

        clock.millis = Instant.parse("2026-10-29T00:00:30Z").toEpochMilli()
        compose.mainClock.advanceTimeBy(62_000)

        compose.onNodeWithText("Read 1 day ago").assertExists()
        compose.onNodeWithText("Read today").assertDoesNotExist()
    }

    private fun reading(capturedAt: Long?) = if (capturedAt == null) {
        RatingsUiState.EMPTY.copy(platformName = "DoorDash")
    } else {
        RatingsUiState(
            hasData = true,
            platformName = "DoorDash",
            capturedAt = capturedAt,
            customerRating = 4.92,
            acceptanceRate = 64.0,
        )
    }

    /** A copy of `ComposeSmokeTest`'s private clock: the test moves it with the Compose main clock. */
    private class MutableClock(var millis: Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(millis)
        override fun millis(): Long = millis
    }

    private companion object {
        val NOW = Instant.parse("2026-10-28T18:00:00Z").toEpochMilli()
        const val HINT = "Open DoorDash's Ratings screen to refresh"
    }
}
