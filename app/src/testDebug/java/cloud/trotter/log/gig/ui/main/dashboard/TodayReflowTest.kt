package cloud.trotter.log.gig.ui.main.dashboard

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.format.formatDuration
import cloud.trotter.log.gig.domain.format.formatLongWeekdayMonthDay
import cloud.trotter.log.gig.feature.dashboard.components.TodayCard
import cloud.trotter.log.gig.feature.dashboard.components.TodayHeader
import cloud.trotter.log.gig.ui.ScreenshotData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import cloud.trotter.log.gig.feature.dashboard.R as DashboardR

/**
 * #1498: Home's Today tiles and status pill on a phone width. At 100 % text the four figures sit in
 * one row and the pill beside the date; at 200 % the figures reflow to at most two per row with every
 * value on one line and every label broken only between words, and the pill drops under the date.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TodayReflowTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val economics = ScreenshotData.todayEconomics
    private lateinit var locale: Locale

    private val values by lazy {
        listOf(
            Formats.money(economics.netPerHour!!),
            Formats.commaInt(economics.totals.deliveries),
            Formats.decimal(economics.totals.miles),
            formatDuration(economics.totals.onlineDuration),
        )
    }
    private val labels by lazy {
        listOf(
            DashboardR.string.dashboard_today_stat_net_per_hour,
            DashboardR.string.dashboard_today_stat_drops,
            DashboardR.string.dashboard_today_stat_miles,
            DashboardR.string.dashboard_today_stat_online,
        ).map { context.getString(it) }
    }
    private val status by lazy { context.getString(R.string.dashboard_status_ready).uppercase() }

    @Before fun setUp() {
        locale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After fun tearDown() = Locale.setDefault(locale)

    @Test fun `at 100 percent the four figures share one row and the pill sits beside the date`() {
        show()

        val tops = values.map { bounds(it).top }
        assertTrue("one row: $tops", tops.all { it == tops.first() })
        val lefts = values.map { bounds(it).left }
        assertEquals("left to right in order", lefts.sorted(), lefts)
        values.forEach { assertEquals("'$it' on one line", 1, layout(it).lineCount) }

        val date = bounds(formatLongWeekdayMonthDay(ScreenshotData.today))
        assertTrue("pill beside the date", bounds(status).top < date.bottom)
        assertEquals(1, layout(status).lineCount)
    }

    @Test @Config(fontScale = 2f)
    fun `at 200 percent the figures reflow, values stay whole and the pill drops under the date`() {
        show()

        val rows = values.groupBy { bounds(it).top }
        assertTrue("not four across: ${rows.values}", rows.size > 1)
        assertTrue("at most two per row: ${rows.values}", rows.values.all { it.size <= 2 })
        values.forEach { assertEquals("'$it' on one line", 1, layout(it).lineCount) }
        labels.forEach { assertBreaksBetweenWords(it, layout(it)) }

        val date = bounds(formatLongWeekdayMonthDay(ScreenshotData.today))
        assertTrue("pill under the date", bounds(status).top >= date.bottom)
        assertEquals("'$status' on one line", 1, layout(status).lineCount)
    }

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        TodayHeader(today = ScreenshotData.today, statusText = status, dashing = false)
                        Spacer(Modifier.height(16.dp))
                        TodayCard(
                            economics = economics,
                            today = ScreenshotData.today,
                            heatmap = ScreenshotData.heatmap,
                            sessionStartedAt = null,
                        )
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    private fun node(text: String): SemanticsNodeInteraction = compose.onNodeWithText(text, useUnmergedTree = true)

    private fun bounds(text: String): Rect = node(text).getBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node(text).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    /** Every line but the last ends on a space or a slash: no word is split across lines. */
    private fun assertBreaksBetweenWords(text: String, layout: TextLayoutResult) {
        for (line in 0 until layout.lineCount - 1) {
            val end = layout.getLineEnd(line)
            assertTrue("'$text' breaks mid-word after '${text.take(end)}'", text[end - 1] == ' ' || text[end - 1] == '/')
        }
    }
}
