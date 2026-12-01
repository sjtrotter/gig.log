package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.DeliveryRecordEntity
import cloud.trotter.log.gig.domain.analytics.ExpenseRecord
import cloud.trotter.log.gig.domain.analytics.FuelRecord
import cloud.trotter.log.gig.core.database.analytics.SessionRecordEntity
import cloud.trotter.log.gig.domain.analytics.ReportSource
import cloud.trotter.log.gig.domain.analytics.SessionMilesRule
import cloud.trotter.log.gig.domain.analytics.SessionReportRule
import cloud.trotter.log.gig.domain.export.Csv
import cloud.trotter.log.gig.domain.export.IrsMileage
import cloud.trotter.log.gig.domain.model.vehicle.DashVehicle
import cloud.trotter.log.gig.domain.model.vehicle.Vehicle
import cloud.trotter.log.gig.domain.model.vehicle.VehicleType
import cloud.trotter.log.gig.domain.model.vehicle.vehicleType
import cloud.trotter.log.gig.domain.state.Platform
import java.time.Instant
import java.time.ZoneId

/**
 * Formats the durable analytics read-model into the free-tier CSV export (#319) — five files a
 * driver can hand to a spreadsheet or a tax preparer. Pure: entity lists in, CSV strings out. No
 * Android, no IO, no network — the SAF write edge lives in `:feature:settings`. Unit-tested directly.
 *
 * **Row-level RAW export, bucketing-free.** Unlike the period read-model (session-anchored buckets,
 * #655), this ships the underlying rows as-is: a delivery row keys off its own `completedAt`, a
 * session row off its own `startedAt`. There is no period math to disagree with — it's the driver's
 * own records, dumped. Callers filter by a `completedAt` / `startedAt` range (v1 exports all-time).
 *
 * **Privacy posture (Pledges / Principle 6).** Store names are *merchant* names — driver-owned,
 * exportable. `customerHash`/`addressHash` are deliberately **excluded**: they are edge-hashed
 * customer PII with no purpose in a tax/earnings spreadsheet, so the privacy-lean default is to not
 * ship them at all. No customer name/address ever existed in these rows (hashed at the edge), and
 * even the hashes stay home. No network path; SAF needs no permission.
 *
 * **Untrusted-text posture:** store names (and the `?: wire` platform fallback) originate in
 * third-party UI; labels are user text. Every text-typed cell routes through [Csv.textField], which neutralizes
 * spreadsheet formula injection (a leading `=`/`+`/`-`/`@`/TAB/CR gets a `'` force-text prefix)
 * on top of RFC-4180 quoting. Numeric/timestamp cells come from the [Csv] numeric emitters —
 * program-generated `[-0-9.T:]` strings, safe by construction, left bare so `-2.50` stays
 * machine-parseable.
 *
 * Platform is registry-resolved to its display name via [Platform.fromWire] — never a raw wire
 * literal compared in logic (Principle 8).
 */
object CsvExporter {

    /** The five CSV documents written side-by-side into the chosen directory. */
    data class Bundle(
        val deliveriesCsv: String,
        val sessionsCsv: String,
        val summaryCsv: String,
        val expensesCsv: String,
        val fuelCsv: String,
    )

    const val DELIVERIES_FILENAME = "deliveries.csv"
    const val SESSIONS_FILENAME = "sessions.csv"
    const val SUMMARY_FILENAME = "summary.csv"
    const val EXPENSES_FILENAME = "expenses.csv"
    const val FUEL_FILENAME = "fuel.csv"
    const val UNKNOWN_VEHICLE = "Unknown vehicle"

    /** #1535 `sessions.csv` miles_source values: the tracked odometer span or the driver's correction. */
    const val MILES_TRACKED = "tracked"
    const val MILES_CORRECTED = "corrected"

    private val DELIVERY_HEADER = listOf(
        "date", "time", "platform", "store", "gross_pay", "tip", "base_pay", "cash_tip",
        "miles", "miles_to_store", "miles_to_dropoff", "minutes", "frozen_cost_per_mile",
        "net_profit", "pay_basis", "cost_basis",
    )

    private val EXPENSE_HEADER = listOf(
        "date", "time", "category", "label", "amount", "dash_id", "voided", "vehicle_id", "vehicle_label",
    )

    private val FUEL_HEADER = listOf(
        "date", "time", "total", "gallons", "price_per_gallon", "tracked_miles", "dash_id", "voided",
        "vehicle_id", "vehicle_label",
    )

    private val SESSION_HEADER = listOf(
        "start", "end", "platform", "duration_minutes", "reported_earnings", "report_source", "deliveries",
        "offers_received", "offers_accepted", "offers_declined", "offers_timeout",
        "odometer_start", "odometer_end", "miles", "vehicle_id", "vehicle_label", "miles_source",
    )

    /**
     * Build all five CSVs. [deliveries]/[sessions]/[expenses]/[fuel] are the raw rows (any order; sorted here for a
     * stable, chronological export). [zone] is the device's local zone (passed in so this stays
     * pure/testable); [generatedAtMillis] stamps the summary's export time.
     * [dashVehicles] supplies each dash's stamped vehicle; [vehicles] includes retired entries.
     * [recordedPay] is each session's recorded pay over ALL its deliveries (#1459), the input of its effective report
     * and source; the default derives it from [deliveries], which is complete for an all-time export. A bounded
     * export passes the full map, since a shift's deliveries can fall outside the window.
     */
    fun export(
        deliveries: List<DeliveryRecordEntity>,
        sessions: List<SessionRecordEntity>,
        zone: ZoneId,
        generatedAtMillis: Long,
        expenses: List<ExpenseRecord> = emptyList(),
        fuel: List<FuelRecord> = emptyList(),
        dashVehicles: List<DashVehicle> = emptyList(),
        vehicles: List<Vehicle> = emptyList(),
        recordedPay: Map<String, Double?> = recordedPayBySession(deliveries),
    ): Bundle = Bundle(
        deliveriesCsv = deliveriesCsv(deliveries.sortedBy { it.completedAt }, zone),
        sessionsCsv = sessionsCsv(sessions.sortedBy { it.startedAt }, zone, dashVehicles, vehicles, recordedPay),
        summaryCsv = summaryCsv(deliveries, sessions, zone, generatedAtMillis, expenses, fuel, dashVehicles, vehicles, recordedPay),
        expensesCsv = expensesCsv(expenses.sortedBy { it.occurredAt }, zone, vehicles),
        fuelCsv = fuelCsv(fuel.sortedBy { it.occurredAt }, zone, vehicles),
    )

    /**
     * Largest-remainder rounding to hundredths: the returned shares (in hundredths) sum to [total] rounded to
     * hundredths, so per-vehicle miles reconcile with `total_deductible_miles`. Non-positive parts get 0.
     */
    internal fun apportionHundredths(parts: List<Double>, total: Double): List<Long> {
        // The target is read back from the very string `total_deductible_miles` prints, so the two can never
        // disagree (review r2: 1.005 * 100.0 is 100.4999… in binary, while "%.2f" prints 1.01).
        val target = java.math.BigDecimal(Csv.decimal(total)).movePointRight(2).longValueExact()
        // Exact decimal arithmetic on each part's shortest decimal form, never binary multiplication.
        val raw = parts.map { java.math.BigDecimal.valueOf(it.coerceAtLeast(0.0)).movePointRight(2) }
        val floors = raw.map { it.setScale(0, java.math.RoundingMode.FLOOR).longValueExact() }.toMutableList()
        var left = target - floors.sum()
        val byRemainder = raw.indices.filter { raw[it].signum() > 0 }
            .sortedByDescending { raw[it].subtract(java.math.BigDecimal.valueOf(floors[it])) }
        var i = 0
        while (left > 0 && byRemainder.isNotEmpty()) {
            floors[byRemainder[i % byRemainder.size]]++
            left--; i++
        }
        return floors
    }

    /**
     * #1459: each session's recorded pay ([SessionReportRule.recordedPayOf]) over [deliveries], keyed by session id;
     * null for a session whose rows are all unpriced. Session-less rows are skipped.
     */
    fun recordedPayBySession(deliveries: List<DeliveryRecordEntity>): Map<String, Double?> = deliveries
        .mapNotNull { row -> row.sessionId?.let { it to row.realizedPay } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, pays) -> SessionReportRule.recordedPayOf(pays) }

    private fun platformName(wire: String): String = Platform.fromWire(wire)?.displayName ?: wire

    internal fun vehicleLabel(vehicle: Vehicle): String = vehicle.identityName ?: when (vehicle.profile.vehicleType) {
        VehicleType.CAR -> "Car"
        VehicleType.HYBRID -> "Hybrid"
        VehicleType.EV -> "Electric car"
        VehicleType.MOTORCYCLE -> "Motorcycle"
        VehicleType.SCOOTER -> "Scooter or moped"
        VehicleType.E_BIKE -> "E-bike"
        VehicleType.BICYCLE -> "Bicycle"
    }

    private data class SessionVehicle(val id: String, val label: String)

    private fun sessionVehicle(
        session: SessionRecordEntity,
        dashVehicles: List<DashVehicle>,
        vehicles: List<Vehicle>,
    ): SessionVehicle {
        val id = dashVehicles.firstOrNull { it.sessionId == session.sessionId }?.vehicleId
        val vehicle = vehicles.firstOrNull { it.id == id }
        return SessionVehicle(id.orEmpty(), vehicle?.let(::vehicleLabel) ?: UNKNOWN_VEHICLE)
    }

    /** #1535: the effective shift miles, one owner ([SessionMilesRule]); feeds sessions.csv and the tax-year totals. */
    private fun sessionMiles(s: SessionRecordEntity): Double? =
        SessionMilesRule.effective(s.startOdometer, s.lastOdometer, s.milesOverride)

    private fun deliveriesCsv(rows: List<DeliveryRecordEntity>, zone: ZoneId): String {
        val sb = StringBuilder()
        sb.append(Csv.row(DELIVERY_HEADER.map { Csv.textField(it) })).append('\n')
        for (r in rows) {
            sb.append(
                Csv.row(
                    listOf(
                        Csv.isoDate(r.completedAt, zone),
                        Csv.isoTime(r.completedAt, zone),
                        Csv.textField(platformName(r.platform)),
                        Csv.textField(r.storeName),
                        Csv.money(r.realizedPay),
                        Csv.money(r.tip),
                        Csv.money(r.basePay),
                        Csv.money(r.cashTip),
                        Csv.decimal(r.realizedMiles),
                        Csv.decimal(r.milesToStore),
                        Csv.decimal(r.milesToDropoff),
                        Csv.decimal(r.realizedMinutes),
                        Csv.money(r.frozenCostPerMile, digits = 3),
                        Csv.money(r.netProfit),
                        Csv.textField(r.payBasis),
                        Csv.textField(r.costBasis),
                    )
                )
            ).append('\n')
        }
        return sb.toString()
    }

    private fun sessionsCsv(
        rows: List<SessionRecordEntity>,
        zone: ZoneId,
        dashVehicles: List<DashVehicle>,
        vehicles: List<Vehicle>,
        recordedPay: Map<String, Double?>,
    ): String {
        val sb = StringBuilder()
        sb.append(Csv.row(SESSION_HEADER.map { Csv.textField(it) })).append('\n')
        for (s in rows) {
            val vehicle = sessionVehicle(s, dashVehicles, vehicles)
            val delivered = recordedPay[s.sessionId]
            // Online duration: to the close if known, else the last event seen (still-live / orphaned).
            val durationMillis = (s.endedAt ?: s.lastEventAt) - s.startedAt
            sb.append(
                Csv.row(
                    listOf(
                        Csv.isoDateTime(s.startedAt, zone),
                        Csv.isoDateTime(s.endedAt, zone),
                        Csv.textField(platformName(s.platform)),
                        Csv.millisToMinutes(durationMillis),
                        Csv.money(
                            SessionReportRule.effectiveReported(
                                s.reportedEarnings, s.endSource, s.reportOverrideMode, s.reportOverride, delivered,
                            ),
                        ),
                        Csv.textField(
                            ReportSource.of(s.reportedEarnings, s.endSource, s.reportOverrideMode, s.reportOverride, delivered).wire,
                        ),
                        Csv.int(s.deliveries),
                        Csv.int(s.offersReceived),
                        Csv.int(s.offersAccepted),
                        Csv.int(s.offersDeclined),
                        Csv.int(s.offersTimeout),
                        Csv.decimal(s.startOdometer),
                        Csv.decimal(s.lastOdometer),
                        Csv.decimal(sessionMiles(s)),
                        Csv.textField(vehicle.id),
                        Csv.textField(vehicle.label),
                        Csv.textField(if (s.milesOverride != null) MILES_CORRECTED else MILES_TRACKED),
                    )
                )
            ).append('\n')
        }
        return sb.toString()
    }

    private fun expensesCsv(rows: List<ExpenseRecord>, zone: ZoneId, vehicles: List<Vehicle>): String = buildString {
        append(Csv.row(EXPENSE_HEADER.map { Csv.textField(it) })).append('\n')
        for (r in rows) {
            append(Csv.row(listOf(
                Csv.isoDate(r.occurredAt, zone),
                Csv.isoTime(r.occurredAt, zone),
                Csv.textField(r.category.name),
                Csv.textField(r.note),
                Csv.money(r.amount),
                Csv.textField(r.sessionId),
                Csv.textField((r.voidedAt != null).toString()),
                Csv.textField(r.vehicleId),
                Csv.textField(r.vehicleId?.let { id -> vehicles.firstOrNull { it.id == id }?.let(::vehicleLabel) ?: UNKNOWN_VEHICLE }),
            ))).append('\n')
        }
    }

    private fun fuelCsv(rows: List<FuelRecord>, zone: ZoneId, vehicles: List<Vehicle>): String = buildString {
        append(Csv.row(FUEL_HEADER.map { Csv.textField(it) })).append('\n')
        for (r in rows) {
            append(Csv.row(listOf(
                Csv.isoDate(r.occurredAt, zone),
                Csv.isoTime(r.occurredAt, zone),
                Csv.money(r.totalAmount),
                Csv.decimal(r.gallons, digits = 3),
                Csv.money(r.pricePerGallon, digits = 3),
                Csv.decimal(r.odometerMiles),
                Csv.textField(r.sessionId),
                Csv.textField((r.voidedAt != null).toString()),
                Csv.textField(r.vehicleId),
                Csv.textField(r.vehicleId?.let { id -> vehicles.firstOrNull { it.id == id }?.let(::vehicleLabel) ?: UNKNOWN_VEHICLE }),
            ))).append('\n')
        }
    }

    /** The local tax year a record falls in, derived from its epoch millis in the export [zone]. */
    private fun taxYearOf(epochMillis: Long, zone: ZoneId): Int =
        Instant.ofEpochMilli(epochMillis).atZone(zone).year

    /**
     * A `metric,value` summary — the tax-preparer lines the issue calls for: odometer-derived
     * business miles × the IRS standard business rate. The rate is **year-specific** (#689), so the
     * deduction is computed per row's own tax year — a session's `startedAt` resolved in the export
     * [zone] (one owner: the same zone the row timestamps use). Sessions are grouped by tax year and
     * **one `tax_year`/`irs_business_rate_per_mile`/`total_deductible_miles`/`estimated_mileage_deduction`
     * group is emitted per year present**, ascending, so a year-boundary-spanning export applies the
     * right rate to each year's miles instead of one (wrong) global label. A year with no rate in
     * the table applies [IrsMileage.periodsIn]'s fallback and appends [IrsMileage.fallbackNote]
     * as a `rate_note` line (routed through [Csv.textField] — formula-injection rules still apply)
     * so the substitution is never silent.
     *
     * **A year with two IRS rates (#1506)** prints one `rate_period_start`/`rate_period_end`/
     * `irs_business_rate_per_mile`/`rate_period_miles` group per period, then the year's totals. A
     * preparer enters miles per rate period, so the export hands over the IRS's own rates and the
     * miles at each; a blended rate is not an IRS figure. A one-rate year prints exactly as before.
     */
    private fun summaryCsv(
        deliveries: List<DeliveryRecordEntity>,
        sessions: List<SessionRecordEntity>,
        zone: ZoneId,
        generatedAtMillis: Long,
        expenses: List<ExpenseRecord>,
        fuel: List<FuelRecord>,
        dashVehicles: List<DashVehicle>,
        vehicles: List<Vehicle>,
        recordedPay: Map<String, Double?>,
    ): String {
        // Deductible miles, dated by each session's local start, grouped by that tax year (ascending).
        val datedByYear: Map<Int, List<IrsMileage.DatedMiles>> = sessions
            .map { IrsMileage.DatedMiles.ofShift(it.startedAt, zone, sessionMiles(it) ?: 0.0) }
            .groupBy { it.date.year }
            .toSortedMap()
        val sessionsBySource = sessions.groupBy {
            ReportSource.of(it.reportedEarnings, it.endSource, it.reportOverrideMode, it.reportOverride, recordedPay[it.sessionId])
        }
        fun reported(source: ReportSource): Double = sessionsBySource[source].orEmpty().sumOf {
            SessionReportRule.effectiveReported(
                it.reportedEarnings, it.endSource, it.reportOverrideMode, it.reportOverride, recordedPay[it.sessionId],
            ) ?: 0.0
        }
        val payBySession = deliveries.groupBy { it.sessionId }
            .mapValues { (_, rows) -> rows.sumOf { it.realizedPay ?: 0.0 } }
        val recordedWithoutReport = sessionsBySource[ReportSource.NONE].orEmpty()
            .sumOf { payBySession[it.sessionId] ?: 0.0 }
        val totalRealized = deliveries.mapNotNull { it.realizedPay }.sum()
        val totalCashTips = deliveries.mapNotNull { it.cashTip }.sum()

        val sb = StringBuilder()
        sb.append(Csv.row(listOf(Csv.textField("metric"), Csv.textField("value")))).append('\n')
        // Metric names are program constants; values below are pre-encoded numeric/timestamp
        // cells except the text literals (date_range, rate_note), which go through textField.
        fun line(metric: String, encodedValue: String) {
            sb.append(Csv.row(listOf(Csv.textField(metric), encodedValue))).append('\n')
        }
        line("export_generated_at", Csv.isoDateTime(generatedAtMillis, zone))
        line("date_range", Csv.textField("all_time"))
        for ((year, dated) in datedByYear) {
            val miles = dated.sumOf { it.miles }
            val rateShares = IrsMileage.shares(dated)
            line("tax_year", year.toString())
            if (rateShares.size == 1) {
                line("irs_business_rate_per_mile", Csv.money(rateShares.single().period.rate, digits = 3))
            } else {
                val periodMiles = apportionHundredths(rateShares.map { it.miles }, miles)
                rateShares.forEachIndexed { index, share ->
                    line("rate_period_start", share.period.start.toString())
                    line("rate_period_end", share.period.endInclusive.toString())
                    line("irs_business_rate_per_mile", Csv.money(share.period.rate, digits = 3))
                    line("rate_period_miles", Csv.decimal(periodMiles[index] / 100.0))
                }
            }
            line("total_deductible_miles", Csv.decimal(miles))
            line("estimated_mileage_deduction", Csv.money(IrsMileage.deduction(dated)))
            IrsMileage.fallbackNote(year)?.let { line("rate_note", Csv.textField(it)) }
            val milesByVehicle = sessions.filter { taxYearOf(it.startedAt, zone) == year }
                .groupBy { sessionVehicle(it, dashVehicles, vehicles) }
                .mapValues { (_, group) -> group.sumOf { sessionMiles(it) ?: 0.0 } }
            val orderedVehicles = milesByVehicle.keys.sortedWith(
                compareBy<SessionVehicle> { it.label == UNKNOWN_VEHICLE }
                    .thenBy { it.label }.thenBy { it.id },
            )
            // Rounded shares that always add up to the year's rounded total (review r1): each vehicle's miles in
            // hundredths, rounded down, then the leftover hundredths go to the largest remainders.
            val shares = apportionHundredths(orderedVehicles.map { milesByVehicle.getValue(it) }, miles)
            orderedVehicles.forEachIndexed { index, vehicle ->
                if (milesByVehicle.getValue(vehicle) <= 0.0) return@forEachIndexed
                line("vehicle_id", Csv.textField(vehicle.id))
                line("vehicle_label", Csv.textField(vehicle.label))
                line("vehicle_deductible_miles", Csv.decimal(shares[index] / 100.0))
            }
        }
        line("total_sessions", Csv.int(sessions.size))
        line("total_deliveries", Csv.int(deliveries.size))
        line("total_dash_summary_earnings", Csv.money(reported(ReportSource.DASH_SUMMARY)))
        line("total_in_dash_counter_earnings", Csv.money(reported(ReportSource.IN_DASH_COUNTER)))
        line("total_recorded_pay_earnings", Csv.money(reported(ReportSource.RECORDED_PAY)))
        line("total_driver_set_earnings", Csv.money(reported(ReportSource.DRIVER_SET)))
        line("total_recorded_without_report", Csv.money(recordedWithoutReport))
        line("total_realized_delivery_pay", Csv.money(totalRealized))
        line("total_cash_tips", Csv.money(totalCashTips))
        line("expenses_total", Csv.money(expenses.filter { it.voidedAt == null }.sumOf { it.amount }))
        line("fuel_total", Csv.money(fuel.filter { it.voidedAt == null }.sumOf { it.totalAmount }))
        return sb.toString()
    }
}
