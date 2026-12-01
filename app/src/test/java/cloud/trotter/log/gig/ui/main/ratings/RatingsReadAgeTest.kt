package cloud.trotter.log.gig.ui.main.ratings

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** #1509: the reading's age counts the dasher's calendar days, and turns stale at [STALE_AFTER_DAYS]. */
class RatingsReadAgeTest {
    private val zone = ZoneId.of("America/Chicago")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private val now = at("2026-10-28T18:00")

    @Test fun `an earlier time on the same local date is today`() {
        assertEquals(ReadAge.Today, readAge(at("2026-10-28T00:01"), now, zone))
    }

    @Test fun `a reading stamped after now is today, never negative`() {
        assertEquals(ReadAge.Today, readAge(now + 3_600_000, now, zone))
    }

    @Test fun `the previous local date is one day, even under 24 hours ago`() {
        assertEquals(ReadAge.DaysAgo(1), readAge(at("2026-10-27T23:30"), now, zone))
    }

    @Test fun `six days is still a count, seven is stale`() {
        assertEquals(ReadAge.DaysAgo(6), readAge(at("2026-10-22T09:00"), now, zone))
        assertEquals(
            ReadAge.Stale(LocalDate.of(2026, 10, 21), otherYear = false),
            readAge(at("2026-10-21T21:00"), now, zone),
        )
    }

    @Test fun `a stale reading from last year says so`() {
        assertEquals(
            ReadAge.Stale(LocalDate.of(2025, 12, 30), otherYear = true),
            readAge(at("2025-12-30T12:00"), at("2026-01-08T12:00"), zone),
        )
    }
}
