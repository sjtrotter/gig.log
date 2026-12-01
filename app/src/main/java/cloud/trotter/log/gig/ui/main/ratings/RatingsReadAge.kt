package cloud.trotter.log.gig.ui.main.ratings

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * How old the ratings reading is, in the dasher's calendar days (#1509). The screen derives it from the reading's
 * `capturedAt` and the ticking clock, so a reading turns a day older at local midnight without a new state.
 */
internal sealed interface ReadAge {
    /** Read on today's date. */
    data object Today : ReadAge

    /** Read 1 to [STALE_AFTER_DAYS] - 1 calendar days ago. */
    data class DaysAgo(val days: Int) : ReadAge

    /** Read [STALE_AFTER_DAYS] or more calendar days ago: shown as the date, in the warning colour. */
    data class Stale(val date: LocalDate, val otherYear: Boolean) : ReadAge
}

/** A reading this many calendar days old or older shows its date and the refresh hint. */
internal const val STALE_AFTER_DAYS = 7

/** A reading stamped after [now] (a clock change) reads as today, never as a negative age. */
internal fun readAge(capturedAt: Long, now: Long, zone: ZoneId): ReadAge {
    val read = Instant.ofEpochMilli(capturedAt).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(read, today)
    return when {
        days <= 0 -> ReadAge.Today
        days < STALE_AFTER_DAYS -> ReadAge.DaysAgo(days.toInt())
        else -> ReadAge.Stale(read, otherYear = read.year != today.year)
    }
}
