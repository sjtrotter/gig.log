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
import org.junit.Assert.assertFalse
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
 * #1498: Home's Today tiles and status pill. On a phone at 100 % text the four figures sit in one row
 * and the pill beside the date; at 200 % they go two by two and the pill (and End shift) drop under
 * the date. The column count is measured, so a narrow width goes one column and a wide one keeps four
 * across at 200 %. Every value stays on one line, unclipped and unellipsized; labels break between words.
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

        assertRows(listOf(4))
        val lefts = values.map { bounds(it).left }
        assertEquals("left to right in order", lefts.sorted(), lefts)
        values.forEach(::assertWhole)

        assertTrue("pill beside the date", bounds(status).top < bounds(date).bottom)
        assertWhole(status)
    }

    @Test @Config(fontScale = 2f)
    fun `at 200 percent on a phone the figures go two by two and the pill drops under the date`() {
        show()

        assertRows(listOf(2, 2))
        values.forEach(::assertWhole)
        labels.forEach { assertBreaksBetweenWords(it, layout(it)) }

        assertTrue("pill under the date", bounds(status).top >= bounds(date).bottom)
        assertWhole(status)
    }

    @Test @Config(qualifiers = "w240dp-h915dp-xxhdpi", fontScale = 2f)
    fun `at 200 percent on a narrow width the figures go one column`() {
        show()

        assertRows(listOf(1, 1, 1, 1))
        values.forEach(::assertWhole)
        labels.forEach { assertBreaksBetweenWords(it, layout(it)) }
    }

    @Test @Config(qualifiers = "w960dp-h915dp-xxhdpi", fontScale = 2f)
    fun `at 200 percent on a wide width the figures stay four across beside the date`() {
        show()

        assertRows(listOf(4))
        values.forEach(::assertWhole)
        assertTrue("pill beside the date", bounds(status).top < bounds(date).bottom)
    }

    @Test fun `at 100 percent the end-shift button sits under the pill, beside the date`() {
        show(withEndShift = true)

        val pill = bounds(status)
        val button = bounds(endShift)
        assertTrue("pill beside the date", pill.top < bounds(date).bottom)
        assertTrue("button under the pill", button.top >= pill.bottom)
        assertTrue("button at the end edge with the pill", button.left > bounds(date).right)
        assertWhole(status)
        assertWhole(endShift)
    }

    @Test @Config(fontScale = 2f)
    fun `at 200 percent the pill and the end-shift button both drop under the date`() {
        show(withEndShift = true)

        val dateBox = bounds(date)
        val pill = bounds(status)
        val button = bounds(endShift)
        assertTrue("pill under the date", pill.top >= dateBox.bottom)
        assertTrue("button under the pill", button.top >= pill.bottom)
        assertEquals("pill starts under the date", dateBox.left, pill.left, 0.5f)
        assertWhole(status)
        assertWhole(endShift)
    }

    private val date by lazy { formatLongWeekdayMonthDay(ScreenshotData.today) }
    private val endShift by lazy { context.getString(DashboardR.string.dashboard_end_shift_action) }

    private fun show(withEndShift: Boolean = false) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        TodayHeader(
                            today = ScreenshotData.today,
                            statusText = status,
                            dashing = false,
                            onEndShift = if (withEndShift) ({}) else null,
                        )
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

    /** The figures' row sizes, top to bottom: `[2, 2]` is two by two. */
    private fun assertRows(expected: List<Int>) {
        val rows = values.groupBy { bounds(it).top }.toSortedMap().values.map { it.size }
        assertEquals("figures per row", expected, rows)
    }

    /** One line, nothing clipped, nothing ellipsized: a figure read whole or not at all. */
    private fun assertWhole(text: String) {
        val layout = layout(text)
        assertEquals("'$text' on one line", 1, layout.lineCount)
        assertFalse("'$text' overflows its box", layout.hasVisualOverflow)
        assertFalse("'$text' ellipsized", layout.isLineEllipsized(0))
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
