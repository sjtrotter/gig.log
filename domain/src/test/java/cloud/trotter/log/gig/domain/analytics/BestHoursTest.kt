package cloud.trotter.log.gig.domain.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * #1513: the Plan tab's best hours and the By weekday screen. Records are per-date buckets, as in
 * [WeeklyPlannerTest]; every worked hour is a full hour, so a date's rate for an hour is its listed net.
 */
class BestHoursTest {

    /** A Wednesday. Its look-back is the Monday weeks from Aug 10 to Nov 1, 2026. */
    private val today: LocalDate = LocalDate.of(2026, 10, 28)
    private val thisMonday: LocalDate = LocalDate.of(2026, 10, 26)

    /**
     * [dayIndex] worked on one date per entry of [perDate], [weeksBack] weeks before this week first: each date covers
     * [hours] in full at that date's own flat rate.
     */
    private fun worked(dayIndex: Int, hours: IntRange, perDate: List<Double>, weeksBack: Int = 1): List<SampledDay> =
        perDate.mapIndexed { i, rate ->
            val coverage = MutableList(EarningsHeatmap.HOURS) { 0.0 }
            val net = MutableList(EarningsHeatmap.HOURS) { 0.0 }
            for (h in hours) {
                coverage[h] = 1.0
                net[h] = rate
            }
            SampledDay(
                date = thisMonday.minusWeeks((weeksBack + i).toLong()).plusDays(dayIndex.toLong()),
                dayIndex = dayIndex,
                coverageHours = coverage,
                netDollars = net,
            )
        }

    /**
     * [dayIndex] worked on one date per entry of [perDate], [weeksBack] weeks before this week first: each entry maps an
     * hour, covered in full, to that date's net for it.
     */
    private fun workedByHour(dayIndex: Int, perDate: List<Map<Int, Double>>, weeksBack: Int = 1): List<SampledDay> =
        perDate.mapIndexed { i, hours ->
            SampledDay(
                date = thisMonday.minusWeeks((weeksBack + i).toLong()).plusDays(dayIndex.toLong()),
                dayIndex = dayIndex,
                coverageHours = List(EarningsHeatmap.HOURS) { h -> if (h in hours) 1.0 else 0.0 },
                netDollars = List(EarningsHeatmap.HOURS) { h -> hours[h] ?: 0.0 },
            )
        }

    /** 5 to 7 PM on three dates paying (10, 100), (10, 10) and (100, 10): $55 by the planner, $10 on each bar. */
    private fun uneven(dayIndex: Int) =
        workedByHour(dayIndex, listOf(mapOf(17 to 10.0, 18 to 100.0), mapOf(17 to 10.0, 18 to 10.0), mapOf(17 to 100.0, 18 to 10.0)))

    private fun record(vararg days: List<SampledDay>) = HourOfWeekSamples(days.toList().flatten().sortedBy { it.date })

    private fun ranked(samples: HourOfWeekSamples): List<BestWindow> =
        (BestHours.list(samples, today) as BestHoursList.Ranked).windows

    private fun overlaps(a: BestWindow, b: BestWindow) =
        a.dayIndex == b.dayIndex && a.startHour < b.endHourExclusive && b.startHour < a.endHourExclusive

    /** The median of the bars [window] covers on its weekday's screen. */
    private fun barsMedian(samples: HourOfWeekSamples, window: BestWindow): Double? =
        HourOfWeekSamples.median(
            BestHours.byWeekday(samples, today).days[window.dayIndex].rows
                .filter { it.hour >= window.startHour && it.hour < window.endHourExclusive }
                .map { (it.reading as HourReading.Ranked).dollarsPerHour },
        )

    @Test
    fun `the look-back is twelve Monday weeks ending with this one`() {
        val window = BestHours.window(today)
        assertEquals(LocalDate.of(2026, 8, 10), window.startDate)
        assertEquals(LocalDate.of(2026, 11, 2), window.endDateExclusive)
    }

    @Test
    fun `the top three windows are the planner's best, apart, best first, within twelve weeks`() {
        val samples = record(
            worked(dayIndex = 4, hours = 17..20, perDate = List(6) { 24.0 }), // Fri 5-9 PM
            worked(dayIndex = 6, hours = 11..13, perDate = List(5) { 22.0 }), // Sun 11 AM-2 PM
            worked(dayIndex = 5, hours = 17..20, perDate = List(4) { 21.0 }), // Sat 5-9 PM
            worked(dayIndex = 1, hours = 17..18, perDate = List(4) { 15.0 }), // Tue: fourth, left out
            // Monday paid best, but every date is older than twelve weeks.
            worked(dayIndex = 0, hours = 17..20, perDate = List(6) { 50.0 }, weeksBack = 12),
        )

        val windows = ranked(samples)

        assertEquals(listOf(4, 6, 5), windows.map { it.dayIndex })
        assertEquals(listOf(17 to 21, 11 to 14, 17 to 21), windows.map { it.startHour to it.endHourExclusive })
        assertEquals(listOf(24.0, 22.0, 21.0), windows.map { it.dollarsPerHour })
        assertEquals(listOf(6, 5, 4), windows.map { it.days })
        for (a in windows) for (b in windows) if (a !== b) assertFalse("$a overlaps $b", overlaps(a, b))
    }

    @Test
    fun `two windows never overlap, even on the same weekday`() {
        // Every Friday candidate (5-7, 5-8, 6-9 PM and the rest) pays $30 and outranks Wednesday, but all overlap the first.
        val samples = record(
            worked(dayIndex = 4, hours = 17..20, perDate = List(4) { 30.0 }),
            worked(dayIndex = 2, hours = 12..13, perDate = List(3) { 12.0 }),
        )

        val windows = ranked(samples)

        assertEquals(2, windows.size)
        assertEquals(BestWindow(4, 17, 21, 30.0, 4), windows[0])
        assertEquals(2, windows[1].dayIndex)
    }

    @Test
    fun `a window's rate on the list is the median of its bars one tap deeper, however the dates vary`() {
        val samples = record(uneven(dayIndex = 4))

        val top = ranked(samples).single()
        val friday = BestHours.byWeekday(samples, today).days[4]

        // The planner ranks 5 to 7 PM at $55 (the median of per-date rates 55, 10, 55); each bar is $10.
        val recent = BestHours.recent(samples, today)
        assertEquals(55.0, requireNotNull(HourOfWeekSamples.median(recent.occurrenceRates(4, 17, 19))), 1e-9)
        assertEquals(listOf(17, 18), friday.rows.filter { it.inBestWindow }.map { it.hour })
        assertEquals(10.0, top.dollarsPerHour, 1e-9)
        assertEquals(top.dollarsPerHour, requireNotNull(barsMedian(samples, top)), 1e-9)
        assertEquals(top, friday.bestWindow)
        assertEquals(3, top.days)
    }

    @Test
    fun `the planner picks the three windows and the list orders them by the rate it shows`() {
        val samples = record(
            uneven(dayIndex = 4), // Fri 5-7 PM: the planner's first at $55, shown at $10
            worked(dayIndex = 5, hours = 17..18, perDate = List(3) { 30.0 }), // Sat 5-7 PM, $30
            worked(dayIndex = 0, hours = 17..18, perDate = List(3) { 25.0 }), // Mon 5-7 PM, $25
            // Sun 5-7 PM shows $20, above Friday's $10, but the planner ranks it fourth: it stays out.
            worked(dayIndex = 6, hours = 17..18, perDate = List(3) { 20.0 }),
        )

        val windows = ranked(samples)

        assertEquals(listOf(5, 0, 4), windows.map { it.dayIndex })
        assertEquals(listOf(30.0, 25.0, 10.0), windows.map { it.dollarsPerHour })
        for (window in windows) assertEquals(window.dollarsPerHour, requireNotNull(barsMedian(samples, window)), 1e-9)
        assertEquals(5, BestHours.byWeekday(samples, today).bestDayIndex)
    }

    @Test
    fun `a flat rate on every date shows the planner's own rate`() {
        val samples = record(worked(dayIndex = 4, hours = 17..19, perDate = listOf(20.0, 24.0, 30.0, 18.0, 26.0)))

        val top = ranked(samples).single()

        assertEquals(BestWindow(4, 17, 20, 24.0, 5), top)
        assertEquals(top, BestHours.byWeekday(samples, today).days[4].bestWindow)
    }

    @Test
    fun `an hour on two days needs more days, on three it ranks, and an hour never worked is not recorded`() {
        val twoDays = record(
            worked(dayIndex = 0, hours = 9..9, perDate = listOf(14.0, 16.0)),
            worked(dayIndex = 0, hours = 10..10, perDate = listOf(18.0, 20.0, 22.0), weeksBack = 3),
            worked(dayIndex = 0, hours = 12..12, perDate = listOf(12.0, 12.0, 12.0), weeksBack = 6),
        )

        val monday = BestHours.byWeekday(twoDays, today).days[0]

        assertEquals(listOf(9, 10, 11, 12), monday.rows.map { it.hour })
        assertEquals(HourReading.MoreDaysNeeded(2), monday.rows[0].reading)
        assertEquals(HourReading.Ranked(20.0, 3), monday.rows[1].reading)
        assertEquals(HourReading.NotRecorded, monday.rows[2].reading)
        assertEquals(HourReading.Ranked(12.0, 3), monday.rows[3].reading)

        val threeDays = record(
            worked(dayIndex = 0, hours = 9..9, perDate = listOf(14.0, 16.0, 15.0)),
            worked(dayIndex = 0, hours = 10..10, perDate = listOf(18.0, 20.0, 22.0), weeksBack = 3),
        )
        assertEquals(HourReading.Ranked(15.0, 3), BestHours.byWeekday(threeDays, today).days[0].rows[0].reading)
    }

    @Test
    fun `a weekday not worked in twelve weeks has no rows`() {
        val samples = record(
            worked(dayIndex = 4, hours = 17..19, perDate = List(3) { 20.0 }),
            worked(dayIndex = 0, hours = 17..19, perDate = List(3) { 20.0 }, weeksBack = 12),
        )

        val monday = BestHours.byWeekday(samples, today).days[0]

        assertEquals(0, monday.daysWorked)
        assertTrue(monday.rows.isEmpty())
        assertNull(monday.bestWindow)
    }

    @Test
    fun `the weekday screen opens on the top window's day and scales every bar to the week's best hour`() {
        val samples = record(
            worked(dayIndex = 4, hours = 17..19, perDate = List(4) { 24.0 }),
            worked(dayIndex = 6, hours = 11..12, perDate = List(3) { 28.0 }),
        )

        val week = BestHours.byWeekday(samples, today)

        assertEquals(6, week.bestDayIndex)
        assertEquals(28.0, week.barMax, 1e-9)
    }

    @Test
    fun `while no window has three days the list shows each candidate's progress`() {
        val samples = record(
            worked(dayIndex = 4, hours = 17..19, perDate = listOf(24.0, 26.0)), // Fri 5-8 PM, 2 of 3
            worked(dayIndex = 6, hours = 11..13, perDate = listOf(22.0)), // Sun 11 AM-2 PM, 1 of 3
        )

        val list = BestHours.list(samples, today)

        assertEquals(
            BestHoursList.NotEnoughYet(listOf(WindowProgress(4, 17, 20, 2), WindowProgress(6, 11, 14, 1))),
            list,
        )
        assertEquals(3, (list as BestHoursList.NotEnoughYet).candidates.first().daysNeeded)
    }

    @Test
    fun `no recorded time in twelve weeks is no shifts yet`() {
        assertEquals(BestHoursList.NoShifts, BestHours.list(HourOfWeekSamples.EMPTY, today))
        val stale = record(worked(dayIndex = 4, hours = 17..19, perDate = List(6) { 24.0 }, weeksBack = 12))
        assertEquals(BestHoursList.NoShifts, BestHours.list(stale, today))
    }
}
