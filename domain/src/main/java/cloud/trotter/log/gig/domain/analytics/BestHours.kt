package cloud.trotter.log.gig.domain.analytics

import java.time.LocalDate

/**
 * The Plan tab's **"My best hours so far"** and its **By weekday** screen (#1513), over the last [WEEKS] Monday weeks.
 *
 * **Candidates by the planner's rules, ranked by the shown rate.** A window is one of [WeeklyPlanner]'s candidates
 * (2 to 4 hours, every hour and the whole window on at least [WeeklyPlanner.MIN_SAMPLE_DAYS] separate days). An hour's
 * bar on the weekday screen is the median of that hour's per-date rates ([hourMedian]); a window's shown rate
 * ([shown]) is the median of its hours' bars. The list takes the candidates by shown rate, best first, greedy and
 * apart, up to [MAX_WINDOWS]; a tie keeps [WeeklyPlanner.RANK_ORDER]. So the list, its order and the weekday screen's
 * key all read one number, the one the bars one tap deeper show. The planner's own window rate (the median of per-date
 * rates over the whole window) can sit far from the bars when an hour pays well on some dates and badly on others; the
 * weekly plan keeps it, this list never shows it. The evidence ("6 Fridays") is the planner's count of dates that
 * covered the window.
 *
 * Pure: the caller passes the lifetime record and the local date; no clock, no zone.
 */
object BestHours {

    /** The look-back, in whole Monday weeks, ending with the week that holds today. */
    const val WEEKS = 12

    /** The list shows up to this many windows. */
    const val MAX_WINDOWS = 3

    /**
     * The [WEEKS] Monday weeks ending with the one that holds [today]: this week so far and the eleven before it. One
     * window spanning twelve weeks, never paged.
     */
    fun window(today: LocalDate): AnalyticsWindow {
        val end = requireNotNull(AnalyticsWindows.current(WindowGranularity.WEEK, today).endDateExclusive)
        return AnalyticsWindow(WindowGranularity.WEEK, end.minusWeeks(WEEKS.toLong()), end)
    }

    /** [samples] cut to [window]: the one record both screens read. */
    fun recent(samples: HourOfWeekSamples, today: LocalDate): HourOfWeekSamples = samples.within(window(today))

    /**
     * The list: no shifts in the look-back, the candidates' progress while no window has enough days, or up to
     * [MAX_WINDOWS] windows that do not overlap, best first.
     */
    fun list(samples: HourOfWeekSamples, today: LocalDate): BestHoursList {
        val recent = recent(samples, today)
        if (recent.days.none { day -> day.coverageHours.any { it > 0.0 } }) return BestHoursList.NoShifts
        val top = topWindows(byShownRate(recent))
        return if (top.isNotEmpty()) BestHoursList.Ranked(top) else BestHoursList.NotEnoughYet(progress(recent))
    }

    /** Every weekday's hours, one row per hour from the first hour worked to the last. */
    fun byWeekday(samples: HourOfWeekSamples, today: LocalDate): BestHoursByWeekday {
        val recent = recent(samples, today)
        val ranked = byShownRate(recent)
        val days = (0 until EarningsHeatmap.DAYS).map { day ->
            val best = ranked.firstOrNull { it.second.dayIndex == day }?.second
            WeekdayHours(
                dayIndex = day,
                daysWorked = recent.daysOnRecord(day),
                rows = hourRows(recent, day, best),
                bestWindow = best,
            )
        }
        return BestHoursByWeekday(days = days, bestDayIndex = topWindows(ranked).firstOrNull()?.dayIndex)
    }

    /**
     * Every candidate with its shown window, by shown rate, best first; a tie keeps [WeeklyPlanner.RANK_ORDER] (the sort
     * is stable over the planner's order).
     */
    private fun byShownRate(recent: HourOfWeekSamples): List<Pair<PlannedWindow, BestWindow>> =
        WeeklyPlanner.candidates(recent).sortedWith(WeeklyPlanner.RANK_ORDER)
            .mapNotNull { candidate -> shown(recent, candidate)?.let { candidate to it } }
            .sortedByDescending { it.second.dollarsPerHour }

    /** The list's windows: the first [MAX_WINDOWS] of [ranked] that do not overlap, in that order. */
    private fun topWindows(ranked: List<Pair<PlannedWindow, BestWindow>>): List<BestWindow> {
        val shownBy = ranked.toMap()
        return takeApart(ranked.map { it.first }, MAX_WINDOWS).mapNotNull { shownBy[it] }
    }

    /**
     * [window] as both screens show it: the median of its hours' bars ([hourMedian]) and the planner's day count. The
     * ONE owner of a shown window rate; null only for an hour with no sample, which no candidate has.
     */
    private fun shown(recent: HourOfWeekSamples, window: PlannedWindow): BestWindow? {
        val bars = (window.startHour until window.endHourExclusive).map { hourMedian(recent, window.dayIndex, it) ?: return null }
        val rate = HourOfWeekSamples.median(bars) ?: return null
        return BestWindow(window.dayIndex, window.startHour, window.endHourExclusive, rate, window.sampleCount)
    }

    /** One hour's bar: the median of its per-date rates, the value the planner qualifies the hour with. */
    private fun hourMedian(recent: HourOfWeekSamples, day: Int, hour: Int): Double? =
        HourOfWeekSamples.median(recent.occurrenceRates(day, hour, hour + 1))

    /** One row per hour between the weekday's first and last hour with any recorded time. */
    private fun hourRows(recent: HourOfWeekSamples, day: Int, best: BestWindow?): List<HourRow> {
        val worked = BooleanArray(EarningsHeatmap.HOURS) { hour ->
            recent.days.any { it.dayIndex == day && it.coverageHours[hour] > 0.0 }
        }
        val first = worked.indexOfFirst { it }
        if (first < 0) return emptyList()
        val last = worked.indexOfLast { it }
        return (first..last).map { hour ->
            val rates = recent.occurrenceRates(day, hour, hour + 1)
            val median = hourMedian(recent, day, hour)
            val reading = when {
                !worked[hour] -> HourReading.NotRecorded
                rates.size < WeeklyPlanner.MIN_SAMPLE_DAYS || median == null -> HourReading.MoreDaysNeeded(rates.size)
                else -> HourReading.Ranked(median, rates.size)
            }
            HourRow(
                hour = hour,
                reading = reading,
                inBestWindow = best != null && hour >= best.startHour && hour < best.endHourExclusive,
            )
        }
    }

    /**
     * While no window has enough days: each 2-to-4-hour run of hours worked on fewer than
     * [WeeklyPlanner.MIN_SAMPLE_DAYS] separate days, most days first, then the longest, the best rate, the earliest
     * weekday and start. Windows that do not overlap, up to [MAX_WINDOWS]. A window whose median is not above $0 is
     * left out, as the planner leaves it out.
     */
    private fun progress(recent: HourOfWeekSamples): List<WindowProgress> {
        val found = ArrayList<PlannedWindow>()
        for (day in 0 until EarningsHeatmap.DAYS) {
            val sampled = BooleanArray(EarningsHeatmap.HOURS) { hour -> recent.occurrenceRates(day, hour, hour + 1).isNotEmpty() }
            for (run in WeeklyPlanner.runsOf(sampled)) {
                for (start in run.first..run.last) {
                    for (length in WeeklyPlanner.MIN_WINDOW_HOURS..WeeklyPlanner.MAX_WINDOW_HOURS) {
                        val end = start + length
                        if (end - 1 > run.last) break
                        val rates = recent.occurrenceRates(day, start, end)
                        val median = HourOfWeekSamples.median(rates) ?: continue
                        if (rates.size >= WeeklyPlanner.MIN_SAMPLE_DAYS || median <= 0.0) continue
                        found += PlannedWindow(day, start, end, median, rates.size)
                    }
                }
            }
        }
        val order = compareByDescending<PlannedWindow> { it.sampleCount }
            .thenByDescending { it.lengthHours }
            .thenByDescending { it.dollarsPerHour ?: 0.0 }
            .thenBy { it.dayIndex }
            .thenBy { it.startHour }
        return takeApart(found.sortedWith(order), MAX_WINDOWS).map { w -> WindowProgress(w.dayIndex, w.startHour, w.endHourExclusive, w.sampleCount) }
    }

    /** The first [limit] of [ordered] that overlap none taken before them. */
    private fun takeApart(ordered: List<PlannedWindow>, limit: Int): List<PlannedWindow> {
        val taken = ArrayList<PlannedWindow>(limit)
        for (window in ordered) {
            if (taken.size == limit) break
            if (taken.none { it.overlaps(window) }) taken += window
        }
        return taken
    }
}

/** What the best-hours list shows. */
sealed interface BestHoursList {
    /** No recorded time in the look-back. */
    data object NoShifts : BestHoursList

    /** No window has enough days yet; [candidates] says how close the nearest ones are (possibly none). */
    data class NotEnoughYet(val candidates: List<WindowProgress>) : BestHoursList

    /** Up to [BestHours.MAX_WINDOWS] windows that do not overlap, best first: "Fri 5-8 PM, $24/hr, 6 Fridays". */
    data class Ranked(val windows: List<BestWindow>) : BestHoursList
}

/** A window as the Plan tab shows it. */
data class BestWindow(
    /** 0=Monday..6=Sunday. */
    val dayIndex: Int,
    val startHour: Int,
    val endHourExclusive: Int,
    /** The median of the window's hour bars on the weekday screen. */
    val dollarsPerHour: Double,
    /** Separate dates that covered the window: the evidence line, "6 Fridays". */
    val days: Int,
)

/** A window not ranked yet: worked on [days] of the [daysNeeded] separate days it needs ("2 of 3 Fridays"). */
data class WindowProgress(
    /** 0=Monday..6=Sunday. */
    val dayIndex: Int,
    val startHour: Int,
    val endHourExclusive: Int,
    val days: Int,
) {
    val daysNeeded: Int get() = WeeklyPlanner.MIN_SAMPLE_DAYS
}

/** The By weekday screen's record: seven [WeekdayHours], Monday first. */
data class BestHoursByWeekday(
    val days: List<WeekdayHours>,
    /** The weekday of the list's top window, or null when nothing ranks: the screen opens on it. */
    val bestDayIndex: Int?,
) {
    /** The highest ranked hour rate across the week: every weekday's bars share this $0-based scale. */
    val barMax: Double
        get() = days.flatMap { it.rows }.mapNotNull { (it.reading as? HourReading.Ranked)?.dollarsPerHour }
            .filter { it > 0.0 }.maxOrNull() ?: 0.0
}

/** One weekday's hours in the look-back. */
data class WeekdayHours(
    /** 0=Monday..6=Sunday. */
    val dayIndex: Int,
    /** Dates of this weekday with any recorded time; zero says "No Mondays worked". */
    val daysWorked: Int,
    /** The first hour worked to the last, in order; empty when [daysWorked] is zero. */
    val rows: List<HourRow>,
    /**
     * This weekday's best candidate by shown rate: the window and rate the list shows first for this weekday when it
     * lists one. Null when none ranks.
     */
    val bestWindow: BestWindow?,
)

/** One hour of a weekday: its reading, and whether the weekday's best window covers it (the accent bar). */
data class HourRow(val hour: Int, val reading: HourReading, val inBestWindow: Boolean)

/** What one hour's row says. */
sealed interface HourReading {
    /** No recorded time in this hour on this weekday: never drawn as a low hour. */
    data object NotRecorded : HourReading

    /** Worked, but on fewer than [WeeklyPlanner.MIN_SAMPLE_DAYS] separate days that count. */
    data class MoreDaysNeeded(val days: Int) : HourReading

    /** The median of the per-date rates over [days] separate days. */
    data class Ranked(val dollarsPerHour: Double, val days: Int) : HourReading
}
