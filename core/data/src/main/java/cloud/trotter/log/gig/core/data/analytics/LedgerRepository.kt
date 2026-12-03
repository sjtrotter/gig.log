package cloud.trotter.log.gig.core.data.analytics

import cloud.trotter.log.gig.core.database.analytics.LedgerDao
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.domain.analytics.ExpenseCategory
import cloud.trotter.log.gig.domain.analytics.ExpenseRecord
import cloud.trotter.log.gig.domain.analytics.FuelRecord
import cloud.trotter.log.gig.domain.analytics.PeriodSpending
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.ExpenseLoggedPayload
import cloud.trotter.log.gig.domain.model.event.payload.FuelFillupPayload
import cloud.trotter.log.gig.domain.model.event.payload.LedgerEntryVoidedPayload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindow
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** #1333: append-only writes and projected reads for the dasher's ledger. */
@Singleton
class LedgerRepository @Inject constructor(
    private val appEventRepo: AppEventRepo,
    private val ledgerDao: LedgerDao,
) {
    /** @return the appended event's sequence id; the target of a later `void` */
    suspend fun logExpense(
        sessionId: String?,
        category: ExpenseCategory,
        amount: Double,
        note: String?,
        occurredAt: Long,
        vehicleId: String? = null,
    ): Long {
        require(amount.isFinite() && amount > 0) { "amount must be finite and positive" }
        require(vehicleId == null || category == ExpenseCategory.CAR_CARE) { "only car care expenses can name a vehicle" }
        return appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.EXPENSE_LOGGED,
                occurredAt = occurredAt,
                sessionId = sessionId,
                payload = ExpenseLoggedPayload(sessionId, category, amount, note, vehicleId),
            ),
            metadataJson = null,
        )
    }

    /** @return the appended event's sequence id; the target of a later `void` */
    suspend fun logFuel(
        sessionId: String?,
        totalAmount: Double,
        gallons: Double?,
        odometerMiles: Double?,
        occurredAt: Long,
        vehicleId: String? = null,
    ): Long {
        require(totalAmount.isFinite() && totalAmount > 0) { "totalAmount must be finite and positive" }
        require(gallons == null || (gallons.isFinite() && gallons > 0)) { "gallons must be finite and positive" }
        require(odometerMiles == null || (odometerMiles.isFinite() && odometerMiles >= 0)) {
            "odometerMiles must be finite and non-negative"
        }
        return appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.FUEL_FILLUP,
                occurredAt = occurredAt,
                sessionId = sessionId,
                payload = FuelFillupPayload(sessionId, totalAmount, gallons, odometerMiles, vehicleId),
            ),
            metadataJson = null,
        )
    }

    suspend fun void(targetEventSequenceId: Long, occurredAt: Long) {
        appEventRepo.appendUserEvent(
            AppEvent(
                type = AppEventType.LEDGER_ENTRY_VOIDED,
                occurredAt = occurredAt,
                sessionId = null,
                payload = LedgerEntryVoidedPayload(targetEventSequenceId),
            ),
            metadataJson = null,
        )
    }

    /**
     * Every projected expense row, oldest first, including voids and stored attribution, for CSV
     * export. Domain records: a feature module never sees an entity.
     */
    suspend fun allExpenses(): List<ExpenseRecord> = ledgerDao.allExpenses().map { it.toDomain() }

    /**
     * Every projected fuel row, oldest first, including voids and stored attribution, for CSV
     * export. Domain records: a feature module never sees an entity.
     */
    suspend fun allFuel(): List<FuelRecord> = ledgerDao.allFuel().map { it.toDomain() }

    fun recentLabels(category: ExpenseCategory, limit: Int = 6): Flow<List<String>> =
        ledgerDao.recentNotes(category.name, limit)

    fun expensesForSession(sessionId: String): Flow<List<ExpenseRecord>> =
        ledgerDao.expensesForSession(sessionId).map { rows -> rows.map { it.toDomain() } }

    fun fuelForSession(sessionId: String): Flow<List<FuelRecord>> =
        ledgerDao.fuelForSession(sessionId).map { rows -> rows.map { it.toDomain() } }

    /**
     * #1520: the window's logged spending by category (the Spending screen), entries by their own `occurredAt`, voids
     * left out by the pure [PeriodSpending.of].
     */
    fun spendingSummary(window: AnalyticsWindow, zone: ZoneId = ZoneId.systemDefault()): Flow<PeriodSpending> {
        val bounds = PeriodBounds.of(window, zone)
        return combine(
            ledgerDao.expensesBetween(bounds.start, bounds.end),
            ledgerDao.fuelBetween(bounds.start, bounds.end),
        ) { expenses, fuel -> PeriodSpending.of(expenses.map { it.toDomain() }, fuel.map { it.toDomain() }) }
    }

    /** #1515: the window's spending, expenses plus fuel (Recap's Spending row): [spendingSummary]'s total. */
    fun spending(window: AnalyticsWindow, zone: ZoneId = ZoneId.systemDefault()): Flow<Double> =
        spendingSummary(window, zone).map { it.total }

    /** Unassigned ledger rows beside a dash of this local day, including voids. */
    fun expensesUnassignedOn(date: LocalDate, zone: ZoneId): Flow<List<ExpenseRecord>> {
        val bounds = dayBounds(date, zone)
        return ledgerDao.expensesUnassignedBetween(bounds.start, bounds.end)
            .map { rows -> rows.map { it.toDomain() } }
    }

    fun fuelUnassignedOn(date: LocalDate, zone: ZoneId): Flow<List<FuelRecord>> {
        val bounds = dayBounds(date, zone)
        return ledgerDao.fuelUnassignedBetween(bounds.start, bounds.end)
            .map { rows -> rows.map { it.toDomain() } }
    }

    private fun dayBounds(date: LocalDate, zone: ZoneId) = PeriodBounds.Bounds(
        date.atStartOfDay(zone).toInstant().toEpochMilli(),
        date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
    )
}
