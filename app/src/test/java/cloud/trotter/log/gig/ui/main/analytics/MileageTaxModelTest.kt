package cloud.trotter.log.gig.ui.main.analytics

import cloud.trotter.log.gig.core.data.analytics.CsvExporter
import cloud.trotter.log.gig.core.database.analytics.SessionRecordEntity
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.SessionMilesRule
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.export.IrsMileage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * #689 — the MILEAGE & TAX card's pure copy logic: the year-labelled deduction line, the
 * unknown-year honest-fallback disclaimer (copy owned by `IrsMileage.fallbackNote`), and the
 * spans-years note. Since #970 the note (and the labelled year) derive from the selected
 * **[AnalyticsWindows] window's own endpoints**, so the Jan-straddling Monday week is covered, and a
 * paged-back window is priced at ITS year rather than at the device clock's. Compose-free (test the
 * logic, not the rendering).
 */
class MileageTaxModelTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    /** Epoch millis for noon on the given date in [utc] — pins the "device clock" per test. */
    private fun noonUtc(year: Int, month: Int, day: Int): Long =
        ZonedDateTime.of(year, month, day, 12, 0, 0, 0, utc).toInstant().toEpochMilli()

    private fun window(granularity: WindowGranularity, today: LocalDate) =
        AnalyticsWindows.current(granularity, today)

    /** [miles] business miles dated on one day. */
    private fun on(year: Int, month: Int, day: Int, miles: Double = 100.0) =
        listOf(IrsMileage.DatedMiles(LocalDate.of(year, month, day), miles))

    // Formats.money* pins Locale.getDefault(); fix it (and restore — repo convention, see
    // FormatsTest) so the money assertions are deterministic without leaking Locale.US
    // into later test classes in the shared test JVM.
    private lateinit var originalLocale: Locale

    @Before fun pinLocale() {
        originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After fun restoreLocale() = Locale.setDefault(originalLocale)

    @Test fun knownYear_labelsThatYearsRate_noDisclaimer() {
        val labels = MileageTaxModel.from(
            on(2026, 7, 15), noonUtc(2026, 7, 15), utc,
            window(WindowGranularity.WEEK, LocalDate.of(2026, 7, 15)),
        )
        assertEquals("$76.00 est. IRS 2026 mileage deduction", labels.deductionLine) // 100 * 0.76 (from July 1)
        assertNull(labels.disclaimer)
        assertNull(labels.spansYearsNote)
    }

    @Test fun year2025_usesItsOwnRate() {
        val labels = MileageTaxModel.from(
            on(2025, 6, 15), noonUtc(2025, 6, 15), utc,
            window(WindowGranularity.DAY, LocalDate.of(2025, 6, 15)),
        )
        assertEquals("$70.00 est. IRS 2025 mileage deduction", labels.deductionLine)
    }

    @Test fun unknownYear_fallsBackToLatestRate_withDisclaimer() {
        val labels = MileageTaxModel.from(
            on(2027, 6, 15), noonUtc(2027, 6, 15), utc,
            window(WindowGranularity.MONTH, LocalDate.of(2027, 6, 15)),
        )
        // 2027 absent from the table → latest known rate (2026 from July 1 = $0.76/mi), labelled honestly.
        assertEquals("$76.00 est. IRS 2027 mileage deduction", labels.deductionLine)
        assertNull(labels.spansYearsNote)
        assertEquals(
            "gig.log doesn't have the 2027 IRS rate; this uses the latest rate of 76¢ a mile.",
            labels.disclaimer,
        )
    }

    @Test fun lifetime_addsMaySpanYearsNote() {
        val labels = MileageTaxModel.from(on(2026, 7, 15), noonUtc(2026, 7, 15), utc, AnalyticsWindows.LIFETIME)
        assertEquals(
            "may cover more than one tax year; see the export",
            labels.spansYearsNote,
        )
    }

    @Test fun weekStraddlingNewYear_addsSpansYearsNote() {
        // Thu 2026-01-01 → the Monday-anchored week starts Mon 2025-12-29: the window spans tax
        // years, so the note fires even though the window isn't Lifetime.
        val labels = MileageTaxModel.from(
            on(2026, 1, 1), noonUtc(2026, 1, 1), utc,
            window(WindowGranularity.WEEK, LocalDate.of(2026, 1, 1)),
        )
        assertEquals(
            "covers more than one tax year; see the export",
            labels.spansYearsNote,
        )
        // A year-straddling window falls back to the CURRENT year's rate and says so.
        assertTrue(labels.deductionLine.contains("IRS 2026"))
    }

    @Test fun singleYearWindows_haveNoSpansYearsNote() {
        val today = LocalDate.of(2026, 7, 15)
        val midYear = noonUtc(2026, 7, 15)
        val july = on(2026, 7, 15)
        assertNull(MileageTaxModel.from(july, midYear, utc, window(WindowGranularity.DAY, today)).spansYearsNote)
        assertNull(MileageTaxModel.from(july, midYear, utc, window(WindowGranularity.WEEK, today)).spansYearsNote)
        assertNull(MileageTaxModel.from(july, midYear, utc, window(WindowGranularity.MONTH, today)).spansYearsNote)
        // Jan 1 itself: Day and Month both start at Jan 1 — same year, no note.
        val newYear = LocalDate.of(2026, 1, 1)
        val newYearsDay = noonUtc(2026, 1, 1)
        val jan1 = on(2026, 1, 1)
        assertNull(MileageTaxModel.from(jan1, newYearsDay, utc, window(WindowGranularity.DAY, newYear)).spansYearsNote)
        assertNull(MileageTaxModel.from(jan1, newYearsDay, utc, window(WindowGranularity.MONTH, newYear)).spansYearsNote)
    }

    /**
     * #970 — the pager can select a window in a PAST year. The deduction must then be priced and
     * labelled at THAT year's rate, not at the device clock's: quoting 2026's $0.725 over a window
     * of 2025 miles would be a wrong number wearing a confident label.
     */
    @Test fun pagedBackWindowInAnEarlierYear_isPricedAtThatYearsRate() {
        val labels = MileageTaxModel.from(
            on(2025, 6, 15),
            nowMillis = noonUtc(2026, 7, 15), // device clock says 2026 …
            zone = utc,
            window = window(WindowGranularity.MONTH, LocalDate.of(2025, 6, 15)), // … window is June 2025
        )
        assertEquals("$70.00 est. IRS 2025 mileage deduction", labels.deductionLine)
        assertNull(labels.spansYearsNote)
    }

    /** #1506: 2026 changed rate on July 1; the line sums each period's miles at its own rate. */
    @Test fun twoRateYear_pricesEachMileAtItsDatesRate() {
        val miles = listOf(
            IrsMileage.DatedMiles(LocalDate.of(2026, 6, 30), 2000.0),
            IrsMileage.DatedMiles(LocalDate.of(2026, 7, 1), 2000.0),
        )
        val labels = MileageTaxModel.from(
            miles, noonUtc(2026, 7, 15), utc, window(WindowGranularity.MONTH, LocalDate.of(2026, 7, 15)),
        )
        // 2,000 × $0.725 + 2,000 × $0.76, not 4,000 × $0.725 = $2,900.00.
        assertEquals("$2,970.00 est. IRS 2026 mileage deduction", labels.deductionLine)
        assertNull(labels.disclaimer)
    }

    /** A Lifetime window over an unknown year still names the substitution. */
    @Test fun lifetimeOverAnUnknownYear_carriesThatYearsDisclaimer() {
        val miles = on(2024, 5, 1) + on(2026, 5, 1)
        val labels = MileageTaxModel.from(miles, noonUtc(2026, 7, 15), utc, AnalyticsWindows.LIFETIME)
        assertEquals("gig.log doesn't have the 2024 IRS rate; this uses the latest rate of 76¢ a mile.", labels.disclaimer)
    }

    /** A clock in an unknown year labels the line, but only priced years can disclose a fallback. */
    @Test fun lifetimeWithOnlyKnownYearMiles_hasNoDisclaimer_evenWhenTheClockYearIsUnknown() {
        val labels = MileageTaxModel.from(on(2025, 6, 15), noonUtc(2027, 3, 1), utc, AnalyticsWindows.LIFETIME)
        assertEquals("$70.00 est. IRS 2027 mileage deduction", labels.deductionLine)
        assertNull(labels.disclaimer)
    }

    /** #1506: the card and the CSV summary price the same shifts to the same cent. */
    @Test fun sameShifts_sameDeductionAsTheCsvSummary() {
        val zone = ZoneId.of("America/Chicago")
        fun at(month: Int, day: Int, hour: Int) =
            ZonedDateTime.of(2026, month, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()
        val sessions = listOf(
            shift("a", at(3, 2, 10), at(3, 2, 14), 0.0, 123.45),
            shift("b", at(6, 30, 23), at(7, 1, 2), 500.0, 587.3), // dated June 30
            shift("c", at(8, 9, 9), at(8, 9, 15), 1000.0, 1211.11),
        )
        val dated = sessions.map {
            val miles = SessionMilesRule.effective(it.startOdometer, it.lastOdometer, it.milesOverride) ?: 0.0
            IrsMileage.DatedMiles.ofShift(it.startedAt, zone, miles)
        }
        val august = window(WindowGranularity.MONTH, LocalDate.of(2026, 8, 10))
        val card = MileageTaxModel.from(dated, at(8, 10, 12), zone, august)
        val csv = CsvExporter.export(emptyList(), sessions, zone, at(8, 10, 12)).summaryCsv
        val csvDeduction = csv.lines().single { it.startsWith("estimated_mileage_deduction,") }.substringAfter(',')
        assertEquals("\$$csvDeduction est. IRS 2026 mileage deduction", card.deductionLine)
        assertEquals("%.2f".format(Locale.ROOT, (123.45 + 87.3) * 0.725 + 211.11 * 0.76), csvDeduction)
    }

    private fun shift(id: String, startedAt: Long, endedAt: Long, startOdo: Double, lastOdo: Double) =
        SessionRecordEntity(
            sessionId = id,
            platform = "doordash",
            startedAt = startedAt,
            endedAt = endedAt,
            lastEventAt = endedAt,
            endSource = "summary_screen",
            startOdometer = startOdo,
            lastOdometer = lastOdo,
            reportedEarnings = null,
            milesOverride = null,
            reportedDurationMillis = endedAt - startedAt,
            offersReceived = 0,
            offersAccepted = 0,
            offersDeclined = 0,
            offersTimeout = 0,
            deliveries = 0,
            jobsCompleted = 0,
        )
}
