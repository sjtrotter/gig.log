package cloud.trotter.log.gig.domain.analytics

/**
 * A row of the Spending screen (#1520), in its fixed order: the declaration order is the screen's order, Gas first.
 * Gas is the fuel fill-ups; the rest are the [ExpenseCategory]s.
 */
enum class SpendingCategory {
    GAS,
    CAR_CARE,
    PARKING,
    FOOD,
    SUPPLIES,
    OTHER,
    ;

    companion object {
        fun of(category: ExpenseCategory): SpendingCategory = when (category) {
            ExpenseCategory.CAR_CARE -> CAR_CARE
            ExpenseCategory.PARKING -> PARKING
            ExpenseCategory.FOOD -> FOOD
            ExpenseCategory.SUPPLIES -> SUPPLIES
            ExpenseCategory.OTHER -> OTHER
        }
    }
}

/** One category's logged spending; [gallons] only on Gas, and null unless every fill-up in it has gallons. */
data class SpendingRow(val category: SpendingCategory, val amount: Double, val gallons: Double? = null)

/**
 * A window's logged spending (#1520): one row per category with anything logged, in [SpendingCategory] order, voided
 * entries left out. [total] is the sum of the rows, so the Spending screen's total and Recap's Spending row read the
 * same figure (Principle 5). A separate ledger: it never enters earnings or Profit.
 */
data class PeriodSpending(val rows: List<SpendingRow>) {
    val total: Double get() = rows.sumOf { it.amount }

    companion object {
        val EMPTY = PeriodSpending(emptyList())

        /** [expenses] and [fuel] are the window's rows, voids included; a voided entry counts nowhere. */
        fun of(expenses: List<ExpenseRecord>, fuel: List<FuelRecord>): PeriodSpending {
            val fillUps = fuel.filter { it.voidedAt == null }
            val gas = if (fillUps.isEmpty()) {
                null
            } else {
                val gallons = fillUps.mapNotNull { it.gallons }
                SpendingRow(
                    SpendingCategory.GAS,
                    fillUps.sumOf { it.totalAmount },
                    gallons.takeIf { it.size == fillUps.size }?.sum(),
                )
            }
            val others = expenses.filter { it.voidedAt == null }
                .groupBy { SpendingCategory.of(it.category) }
                .map { (category, rows) -> SpendingRow(category, rows.sumOf { it.amount }) }
            return PeriodSpending((listOfNotNull(gas) + others).sortedBy { it.category.ordinal })
        }
    }
}
