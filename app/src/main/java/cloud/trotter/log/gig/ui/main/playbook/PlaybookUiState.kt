package cloud.trotter.log.gig.ui.main.playbook

import cloud.trotter.log.gig.domain.analytics.BestHoursList
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.StoreReportCard
import cloud.trotter.log.gig.domain.analytics.WeeklyPlanGrade

/**
 * Immutable state for the **Plan** tab (#1024 section C, reshaped by #1513): the driver's best hours over the last 12
 * weeks, this week's plan, and the stores. The tab answers *what should I do next*, as opposed to Home (*today*) and
 * Recap (*what happened*).
 *
 * **No clock of any kind is in this state** (Reactive-UI rule 2). [planGrade] is the anchor; the plan card reads the
 * device clock ONCE per tick and derives BOTH the local date and the hour from that one instant, folding them in
 * through [cloud.trotter.log.gig.domain.analytics.PlanProgress]. The best hours' 12 weeks are anchored on the local
 * date the ViewModel's day flow emits, which moves once a day.
 */
data class PlaybookUiState(
    /** True until the first read-model emission: the screen shows placeholders rather than empty blocks. */
    val loading: Boolean = true,
    /** A read failed: the screen shows the failure pattern and Retry instead of the cards. */
    val failed: Boolean = false,
    /** Where the records stand against the event log; REBUILDING holds every card back. */
    val records: RecordsStatus = RecordsStatus.UP_TO_DATE,
    /** "My best hours so far": the top windows of the last 12 weeks, or the state that stands in for them. */
    val bestHours: BestHoursList = BestHoursList.NoShifts,
    /**
     * This week's saved plan measured against the driver's own record; null when no plan with windows is saved for
     * the week being worked (see [PlaybookViewModel]). The carrier of the week the card labels itself with.
     *
     * Grading a week that is still running is not a mistake here: the record cannot contain the future, so the
     * grader's numbers ARE the elapsed-so-far numbers, which is what lets the progress card be a view of the same
     * grade Sunday's notification reports rather than a second formula (see `PlanProgress`).
     */
    val planGrade: WeeklyPlanGrade? = null,
    /** The lifetime per-store report cards: the top three show here, the rest one tap deeper. */
    val storeCards: List<StoreReportCard> = emptyList(),
)
