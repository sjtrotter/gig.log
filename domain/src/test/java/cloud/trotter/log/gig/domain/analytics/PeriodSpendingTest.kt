package cloud.trotter.log.gig.domain.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1520: the Spending screen's rows, in their fixed order, summing to the total, voided entries left out. */
class PeriodSpendingTest {

    private fun expense(seq: Long, category: ExpenseCategory, amount: Double, voidedAt: Long? = null) =
        ExpenseRecord(seq, null, 100, category, amount, null, voidedAt)

    private fun fuel(seq: Long, amount: Double, gallons: Double?, voidedAt: Long? = null) =
        FuelRecord(seq, null, 100, amount, gallons, null, voidedAt)

    @Test
    fun `rows come in the fixed order, Gas first, and sum to the total`() {
        val spending = PeriodSpending.of(
            expenses = listOf(
                expense(1, ExpenseCategory.FOOD, 12.30),
                expense(2, ExpenseCategory.PARKING, 6.00),
                expense(3, ExpenseCategory.CAR_CARE, 10.00),
                expense(4, ExpenseCategory.FOOD, 6.00),
            ),
            fuel = listOf(fuel(5, 30.00, 8.0), fuel(6, 22.10, 6.2)),
        )

        assertEquals(
            listOf(SpendingCategory.GAS, SpendingCategory.CAR_CARE, SpendingCategory.PARKING, SpendingCategory.FOOD),
            spending.rows.map { it.category },
        )
        assertEquals(52.10, spending.rows[0].amount, 1e-9)
        assertEquals(14.2, spending.rows[0].gallons!!, 1e-9)
        assertEquals(18.30, spending.rows[3].amount, 1e-9)
        assertEquals(spending.rows.sumOf { it.amount }, spending.total, 0.0)
        assertEquals(86.40, spending.total, 1e-9)
    }

    @Test
    fun `voided entries count nowhere and an empty category is left out`() {
        val spending = PeriodSpending.of(
            expenses = listOf(
                expense(1, ExpenseCategory.PARKING, 4.00),
                expense(2, ExpenseCategory.PARKING, 100.00, voidedAt = 200),
                expense(3, ExpenseCategory.SUPPLIES, 9.00, voidedAt = 200),
            ),
            fuel = listOf(fuel(4, 40.00, 10.0, voidedAt = 200)),
        )

        assertEquals(listOf(SpendingRow(SpendingCategory.PARKING, 4.00)), spending.rows)
        assertEquals(4.00, spending.total, 1e-9)
    }

    @Test
    fun `gas shows gallons only when every fill-up has them`() {
        val spending = PeriodSpending.of(emptyList(), listOf(fuel(1, 30.0, 8.0), fuel(2, 20.0, null)))
        assertEquals(50.0, spending.rows.single().amount, 1e-9)
        assertNull(spending.rows.single().gallons)
    }

    @Test
    fun `nothing logged is no rows and a zero total`() {
        val spending = PeriodSpending.of(emptyList(), listOf(fuel(1, 30.0, 8.0, voidedAt = 1)))
        assertTrue(spending.rows.isEmpty())
        assertEquals(0.0, spending.total, 0.0)
        assertEquals(PeriodSpending.EMPTY, spending)
    }

    @Test
    fun `every expense category has a row category`() {
        assertEquals(
            ExpenseCategory.entries.size,
            ExpenseCategory.entries.map { SpendingCategory.of(it) }.distinct().size,
        )
    }
}
