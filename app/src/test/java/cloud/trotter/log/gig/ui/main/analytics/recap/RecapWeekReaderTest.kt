package cloud.trotter.log.gig.ui.main.analytics.recap

import cloud.trotter.log.gig.core.data.analytics.RecapRepository
import cloud.trotter.log.gig.core.data.analytics.ShiftChecksRepository
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindow
import cloud.trotter.log.gig.domain.analytics.AnalyticsWindows
import cloud.trotter.log.gig.domain.analytics.WindowGranularity
import cloud.trotter.log.gig.domain.analytics.checks.MoneyCheck
import cloud.trotter.log.gig.domain.analytics.checks.ShiftCheck
import cloud.trotter.log.gig.domain.analytics.recap.DayFacts
import cloud.trotter.log.gig.domain.analytics.recap.DayMark
import cloud.trotter.log.gig.domain.analytics.recap.DayShift
import cloud.trotter.log.gig.domain.analytics.recap.RecapMeasure
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * #1521: the one reader of a Recap week, shared by Recap and Home's week card. Over a fixed Wednesday: the days are
 * judged against today, the week before is read for the comparison, and only ended shifts are asked for checks.
 */
class RecapWeekReaderTest {
    private val monday = LocalDate.of(2026, 10, 26)
    private val wednesday = monday.plusDays(2)
    private val week = AnalyticsWindows.current(WindowGranularity.WEEK, wednesday)
    private val lastWeek = AnalyticsWindows.step(week, -1)

    private val factsByWindow = mutableMapOf<AnalyticsWindow, List<DayFacts>>()
    private val askedForChecks = mutableListOf<List<String>>()
    private var checks: Map<String, List<ShiftCheck>> = emptyMap()

    private val recapRepository: RecapRepository = mock()
    private val shiftChecksRepository: ShiftChecksRepository = mock()

    private fun shift(id: String, earned: Double, ended: Boolean = true) =
        DayShift(id, Platform.DoorDash, startedAt = 0L, endedAt = if (ended) 1L else null, earned = earned, profit = earned / 2, paySeen = true)

    private suspend fun read(): RecapWeek {
        whenever(recapRepository.days(any<AnalyticsWindow>(), any<ZoneId>())).thenAnswer { invocation ->
            flowOf(factsByWindow[invocation.getArgument<AnalyticsWindow>(0)].orEmpty())
        }
        whenever(shiftChecksRepository.checks(any<List<String>>())).thenAnswer { invocation ->
            val ids = invocation.getArgument<List<String>>(0)
            askedForChecks += ids
            flowOf(checks.filterKeys { it in ids })
        }
        return RecapWeekReader(recapRepository, shiftChecksRepository).read(week, wednesday).first()
    }

    @Test fun `a week reads its days against today, the week before, and the checks of its ended shifts`() = runTest {
        val reasons = listOf(ShiftCheck.MoneyDiffers(MoneyCheck.Higher.APP_TOTAL, 23.5))
        factsByWindow[week] = listOf(
            DayFacts(monday, listOf(shift("checked", 40.0), shift("clean", 10.0))),
            DayFacts(monday.plusDays(1), listOf(shift("tue", 30.0))),
            DayFacts(wednesday, listOf(shift("live", 5.0, ended = false))),
        )
        factsByWindow[lastWeek] = listOf(DayFacts(monday.minusWeeks(1), listOf(shift("last", 60.0))))
        checks = mapOf("checked" to reasons, "clean" to emptyList(), "live" to listOf(ShiftCheck.NoDelivery(9)))

        val read = read()

        assertEquals(listOf(listOf("checked", "clean", "tue")), askedForChecks)
        assertEquals(listOf("checked"), read.shiftsToCheck.map { it.shift.sessionId })
        assertEquals(monday, read.shiftsToCheck.single().date)
        assertEquals(reasons, read.shiftsToCheck.single().checks)

        assertEquals(DayMark.AHEAD, read.days[3].mark)
        assertEquals(monday.minusWeeks(1), read.lastWeekDays.first().date)
        assertFalse(read.noShift)

        val comparison = requireNotNull(read.comparison(RecapMeasure.EARNED, shiftRunning = false))
        assertEquals(DayOfWeek.MONDAY, comparison.firstDay)
        assertEquals(DayOfWeek.TUESDAY, comparison.lastDay)
        assertEquals(80.0, comparison.thisWeek, 1e-9)
        assertEquals(60.0, requireNotNull(comparison.lastWeek), 1e-9)
        assertNull(read.comparison(RecapMeasure.EARNED, shiftRunning = true))
    }
}
