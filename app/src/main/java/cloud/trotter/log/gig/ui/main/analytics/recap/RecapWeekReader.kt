package cloud.trotter.log.gig.ui.main.analytics.recap

import cloud.trotter.log.gig.core.data.analytics.RecapRepository
import cloud.trotter.log.gig.core.data.analytics.ShiftChecksRepository
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindow
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.recap.RecapComparison
import cloud.trotter.log.gig.domain.analytics.recap.RecapComparisons
import cloud.trotter.log.gig.domain.analytics.recap.RecapDay
import cloud.trotter.log.gig.domain.analytics.recap.RecapDays
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import cloud.trotter.log.gig.ui.main.analytics.ShiftToCheck
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import javax.inject.Inject

/**
 * One Monday week as Recap judges it: its days and the week before's, marked by [RecapDays], and its ended shifts that
 * `ShiftChecks` flags. Recap and Home's week card both read the week through [RecapWeekReader], so the two give the
 * same comparison and the same shifts to check for the same week (Principle 5).
 */
data class RecapWeek(
    /** Monday to Sunday, one mark each. */
    val days: List<RecapDay>,
    /** The same seven days of the week before. */
    val lastWeekDays: List<RecapDay>,
    /** The week's ended shifts that need a check, in day order. */
    val shiftsToCheck: List<ShiftToCheck>,
) {
    /** Completed days against the same days of the week before; null on a Monday of this week and while a shift runs. */
    fun comparison(measure: RecapMeasure, shiftRunning: Boolean): RecapComparison? =
        RecapComparisons.of(days, lastWeekDays, measure, shiftRunning)

    /** No shift and no delivery on any day of the week. */
    val noShift: Boolean get() = RecapDays.noShift(days)
}

/** Reads a [RecapWeek] from the read model; re-emits on every projector commit. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecapWeekReader @Inject constructor(
    private val recapRepository: RecapRepository,
    private val shiftChecksRepository: ShiftChecksRepository,
) {
    /** [week] and the week before, judged against [today]. */
    fun read(week: AnalyticsWindow, today: LocalDate): Flow<RecapWeek> {
        val lastWeek = AnalyticsWindows.step(week, -1)
        val withChecks = recapRepository.days(week).flatMapLatest { facts ->
            val ended = facts.flatMap { it.shifts }.filter { it.endedAt != null }.map { it.sessionId }
            shiftChecksRepository.checks(ended).map { checks -> facts to checks }
        }
        return combine(withChecks, recapRepository.days(lastWeek)) { (facts, checks), lastFacts ->
            val days = RecapDays.of(requireNotNull(week.startDate), today, facts)
            RecapWeek(
                days = days,
                lastWeekDays = RecapDays.of(requireNotNull(lastWeek.startDate), today, lastFacts),
                shiftsToCheck = days.flatMap { day ->
                    day.shifts.mapNotNull { shift ->
                        checks[shift.sessionId]?.takeIf { it.isNotEmpty() }?.let { ShiftToCheck(day.date, shift, it) }
                    }
                },
            )
        }
    }
}
