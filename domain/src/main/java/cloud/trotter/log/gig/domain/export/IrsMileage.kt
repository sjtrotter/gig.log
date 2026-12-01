package cloud.trotter.log.gig.domain.export

import cloud.trotter.log.gig.domain.format.Formats
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * IRS standard business mileage rates, as dated rate periods, for the analytics tax lines (#319, #689, #1506).
 *
 * The free-tier pledge is "the driver can hand this to a tax preparer": the export ships the
 * driver's own odometer-derived business miles times the IRS standard business mileage rate as an
 * *estimated* deduction. This is intentionally the standard-mileage method, not actual-expense
 * (which the app's operating-cost model separately estimates for net-profit) — a tax preparer
 * expects the IRS rate.
 *
 * **The rate is date-specific — recognition is DATA, not a hardcoded constant (Principle 5/8).**
 * The IRS publishes each year's rate in mid-December as a newsroom page + notice PDF, and can change
 * it mid-year (2026: 72.5¢ to June 30, 76¢ from July 1). There is no open API, so the rates ship as
 * data in an app release. [PERIODS] holds one entry per rate, each from a start date to an end date
 * inclusive; a year with one rate is one period. The periods of a known year tile it, Jan 1 to Dec 31.
 *
 * **Miles are dated by their shift's start** (local date, [DatedMiles.ofShift]), the same rule the CSV
 * uses to put a shift in a tax year: a shift that starts June 30 and ends July 1 is June 30 miles.
 * [deduction] is the sum over periods of (miles dated in that period × its rate), and [shares] is the
 * per-period breakdown behind it. Every consumer reads these two, so their figures agree.
 *
 * **Unknown year → the latest known rate, always disclaimed** (dev decision, #689): a year with no
 * period in [PERIODS] is priced at [latestKnown]'s rate rather than silently applying a stale year's
 * number, and every consumer surfaces the disclaimer. [periodsIn] owns the fallback policy and
 * [fallbackNote] owns the disclaimer copy — consumers derive both from here (Principle 5), never
 * re-implement them. Both missing-year branches use the same neutral explanation:
 * absence from the shipped table does not establish whether the IRS has published a rate.
 *
 * **RELEASE CHECKLIST (each December, and on any IRS mid-year notice):** when the IRS publishes the
 * next year's notice, add that year's period (Jan 1 to Dec 31) to [PERIODS]. A mid-year change
 * splits the year: end the current period the day before the new rate starts and add a period from
 * that day to Dec 31. Bump the tests that pin the latest rate. That edit is the whole maintenance hook.
 * A future OTA delivery path (so the rate could ride the signed matchers/CDN config channel instead
 * of an app update) is tracked separately as #695 — it is gated on the #416 signature-verification
 * infra and is NOT this object's job.
 */
object IrsMileage {

    /** One IRS rate (dollars per mile) in force from [start] to [endInclusive]. */
    data class RatePeriod(val start: LocalDate, val endInclusive: LocalDate, val rate: Double) {
        operator fun contains(date: LocalDate): Boolean = !date.isBefore(start) && !date.isAfter(endInclusive)
    }

    /** Business [miles] dated by the local [date] of the shift they belong to. */
    data class DatedMiles(val date: LocalDate, val miles: Double) {
        companion object {
            /** A shift's miles, dated by its start ([startedAtMillis]) in [zone] — the tax-year rule. */
            fun ofShift(startedAtMillis: Long, zone: ZoneId, miles: Double): DatedMiles =
                DatedMiles(Instant.ofEpochMilli(startedAtMillis).atZone(zone).toLocalDate(), miles)
        }
    }

    /** The [miles] dated inside [period], and the deduction they earn at its rate. */
    data class RateShare(val period: RatePeriod, val miles: Double) {
        val deduction: Double get() = miles * period.rate
    }

    /**
     * IRS standard business mileage rate periods, ascending.
     *  - 2025 = $0.70/mi.
     *  - 2026 = $0.725/mi Jan 1 to Jun 30 (IRS Notice 2026-10), $0.76/mi Jul 1 to Dec 31. See
     *    https://www.irs.gov/tax-professionals/standard-mileage-rates (checked 2026-12-01).
     */
    val PERIODS: List<RatePeriod> = listOf(
        RatePeriod(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31), 0.70),
        RatePeriod(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30), 0.725),
        RatePeriod(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31), 0.76),
    )

    /** Whether [year] has a period in this table — the unknown-year disclaimer trigger. */
    fun isKnown(year: Int): Boolean = PERIODS.any { it.start.year == year }

    /**
     * The latest shipped period — the honest fallback for an unknown year (applied by [periodsIn]
     * and disclaimed by [fallbackNote]).
     */
    fun latestKnown(): RatePeriod = PERIODS.maxBy { it.start }

    /**
     * The periods that price [year], ascending: the shipped ones, or for an unknown year one period
     * covering the whole year at [latestKnown]'s rate. The single owner of the fallback policy.
     */
    fun periodsIn(year: Int): List<RatePeriod> = PERIODS.filter { it.start.year == year }
        .ifEmpty { listOf(RatePeriod(LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31), latestKnown().rate)) }

    /**
     * The one disclaimer copy for a fallback-rate substitution — the CSV `rate_note` and the
     * Time-tab card render exactly this string (SSOT) — or `null` when [year] is present
     * in [PERIODS]. It names the rate it used, since the latest year can have two.
     */
    fun fallbackNote(year: Int): String? {
        if (isKnown(year)) return null
        val rate = Formats.rateCents(latestKnown().rate)
        // No comma: the note is a CSV cell, and a comma would make the writer quote it.
        return "gig.log doesn't have the $year IRS rate; this uses the latest rate of $rate a mile."
    }

    /**
     * Every period of every year [miles] touches, ascending, with the miles dated inside it (zero
     * for a period with none), so a two-rate year always shows both rates.
     */
    fun shares(miles: Iterable<DatedMiles>): List<RateShare> {
        val years = miles.map { it.date.year }.distinct().sorted()
        return years.flatMap(::periodsIn).map { period ->
            RateShare(period, miles.filter { it.date in period }.sumOf { it.miles })
        }
    }

    /**
     * Estimated standard-mileage deduction for [miles]: each period's miles times its rate, summed.
     * Callers must surface [fallbackNote] so a substitution is never silent.
     */
    fun deduction(miles: Iterable<DatedMiles>): Double = shares(miles).sumOf { it.deduction }
}
