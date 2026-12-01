package cloud.trotter.log.gig.domain.export

import cloud.trotter.log.gig.domain.export.IrsMileage.DatedMiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** The IRS rate periods, the unknown-year fallback and the dated deduction (#319, #689, #1506). */
class IrsMileageTest {

    private fun miles(year: Int, month: Int, day: Int, miles: Double) = DatedMiles(LocalDate.of(year, month, day), miles)

    @Test fun `known periods tile each year from Jan 1 to Dec 31`() {
        IrsMileage.PERIODS.groupBy { it.start.year }.forEach { (year, periods) ->
            assertEquals("$year starts Jan 1", LocalDate.of(year, 1, 1), periods.first().start)
            assertEquals("$year ends Dec 31", LocalDate.of(year, 12, 31), periods.last().endInclusive)
            periods.zipWithNext().forEach { (a, b) ->
                assertEquals("$year has no gap or overlap", a.endInclusive.plusDays(1), b.start)
            }
        }
        assertEquals("ascending", IrsMileage.PERIODS.sortedBy { it.start }, IrsMileage.PERIODS)
    }

    @Test fun `published rates and fallback disclosure`() {
        data class Case(val year: Int, val rates: List<Double>, val known: Boolean, val note: String?)
        listOf(
            Case(2025, listOf(0.70), true, null),
            Case(2026, listOf(0.725, 0.76), true, null),
            Case(2027, listOf(0.76), false, "gig.log doesn't have the 2027 IRS rate; this uses the latest rate of 76¢ a mile."),
            Case(2024, listOf(0.76), false, "gig.log doesn't have the 2024 IRS rate; this uses the latest rate of 76¢ a mile."),
        ).forEach { (year, rates, known, note) ->
            assertEquals("year=$year", rates, IrsMileage.periodsIn(year).map { it.rate })
            assertEquals("year=$year known", known, IrsMileage.isKnown(year))
            assertEquals("year=$year note", note, IrsMileage.fallbackNote(year))
        }
        assertEquals("latest published rate", 0.76, IrsMileage.latestKnown().rate, 0.0)
        assertEquals("latest published start", LocalDate.of(2026, 7, 1), IrsMileage.latestKnown().start)
    }

    @Test fun `a one-rate year is unchanged to the cent`() {
        assertEquals(70.0, IrsMileage.deduction(listOf(miles(2025, 6, 15, 100.0))), 1e-9)
        assertEquals(0.0, IrsMileage.deduction(listOf(miles(2025, 6, 15, 0.0))), 0.0)
        assertEquals(0.0, IrsMileage.deduction(emptyList()), 0.0)
        assertEquals(
            Csv.money(1234.56 * 0.70),
            Csv.money(IrsMileage.deduction(listOf(miles(2025, 1, 1, 1000.0), miles(2025, 12, 31, 234.56)))),
        )
    }

    @Test fun `2026 miles split across July 1 use both rates`() {
        val dated = listOf(miles(2026, 6, 30, 2000.0), miles(2026, 7, 1, 2000.0))
        // 2,000 × $0.725 + 2,000 × $0.76 = $2,970.00, not the one-rate $2,900.00.
        assertEquals("2970.00", Csv.money(IrsMileage.deduction(dated)))
        val shares = IrsMileage.shares(dated)
        assertEquals(listOf(0.725, 0.76), shares.map { it.period.rate })
        assertEquals(listOf(2000.0, 2000.0), shares.map { it.miles })
        assertEquals(listOf(1450.0, 1520.0), shares.map { it.deduction })
    }

    @Test fun `a two-rate year lists both periods even when one has no miles`() {
        val shares = IrsMileage.shares(listOf(miles(2026, 3, 1, 100.0)))
        assertEquals(listOf(100.0, 0.0), shares.map { it.miles })
        assertEquals(72.5, IrsMileage.deduction(listOf(miles(2026, 3, 1, 100.0))), 1e-9)
    }

    @Test fun `a shift that starts June 30 and ends July 1 is dated June 30`() {
        val zone = ZoneId.of("America/Chicago")
        val startedAt = ZonedDateTime.of(2026, 6, 30, 23, 30, 0, 0, zone).toInstant().toEpochMilli()
        val dated = DatedMiles.ofShift(startedAt, zone, 100.0)
        assertEquals(LocalDate.of(2026, 6, 30), dated.date) // UTC already reads July 1 here
        assertEquals(72.5, IrsMileage.deduction(listOf(dated)), 1e-9)
    }

    @Test fun `an unknown year falls back to the latest rate with the note`() {
        assertEquals(76.0, IrsMileage.deduction(listOf(miles(2027, 6, 15, 100.0))), 1e-9)
        assertTrue(IrsMileage.fallbackNote(2027)!!.endsWith("76¢ a mile."))
        assertNull(IrsMileage.fallbackNote(2026))
        assertFalse(IrsMileage.isKnown(2027))
    }

    @Test fun `miles across years are priced each at its own year`() {
        val dated = listOf(miles(2025, 12, 31, 100.0), miles(2026, 1, 1, 100.0), miles(2026, 12, 31, 100.0))
        assertEquals(70.0 + 72.5 + 76.0, IrsMileage.deduction(dated), 1e-9)
        assertEquals(listOf(0.70, 0.725, 0.76), IrsMileage.shares(dated).map { it.period.rate })
    }
}
