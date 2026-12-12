package cloud.trotter.log.gig.ui.main.dashboard

import androidx.annotation.StringRes
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.domain.analytics.EarningsHeatmap
import cloud.trotter.log.gig.domain.analytics.PeriodEconomics
import cloud.trotter.log.gig.domain.analytics.RecordsStatus
import cloud.trotter.log.gig.domain.analytics.SavedWeeklyPlan
import cloud.trotter.log.gig.domain.analytics.recap.RecapComparison
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncident
import cloud.trotter.log.gig.ui.main.analytics.ShiftToCheck
import java.time.LocalDate

/**
 * Immutable state for the home screen (Principle 1 — UDF), which #977 (redesign stage 4 of #969,
 * brief §2) turned into **"Today"**: a forward-looking glance — today's numbers and today's plan,
 * the week's Earned with its plan pointer and any shift to check, then the entry tiles.
 *
 * **#1024 section D changed only the containers, never this state.** Seven blocks became four (one
 * `Today` card, one `This week` card of hairline rows, one tile row, one disclosure footer) by
 * merging and subtracting UI — no field here was added, dropped or re-derived, and no read was added
 * to the ViewModel. Which is the point: a presentation merge that needed new state would have been a
 * re-derivation in disguise.
 *
 * The dashboard is still a **review / plan** surface, not a live-while-dashing mirror of the bubble
 * HUD (#657): the bubble owns the strictly-live glance on a task. But it is no longer *static* —
 * stage 4 makes two things genuinely time-derived, and both follow Reactive UI rule 2 by holding the
 * ANCHOR here and deriving the value in the composable:
 *  - the header clock, derived from `rememberNow()`;
 *  - the plan strip's spent hours + best-window pick, derived from [heatmap] + [today] + that same
 *    ticker (crossing an hour boundary re-dims and re-picks with no state emission).
 *
 * Everything else re-emits from the read-model itself: the economics flows are Room-invalidation
 * Flows re-anchored at local midnight, so a settled figure never needs a clock (a historical
 * window's $/hr is fixed).
 *
 * Permissions stay a composable-local OS re-check (re-read on every `ON_RESUME`), so they are
 * intentionally NOT modelled here.
 */
data class DashboardUiState(
    /** Null until the setup flag is read (#1524): Home shows its loading body, never the first-run card. */
    val isFirstRun: Boolean? = null,
    /**
     * The home status headline — a `@StringRes` id (#428 Half A), resolved with
     * `stringResource(...)` at the Compose layer so this Context-free `@HiltViewModel` never
     * carries resolved copy. Since #977 it is rendered as the header's status pill; the vocabulary
     * itself is unchanged.
     */
    @param:StringRes val statusText: Int = R.string.dashboard_status_offline,
    /**
     * True while a dash session is active (focused region present, mode != Offline),
     * registry-resolved (never a `== DoorDash` literal). Drives the status pill's tone and the
     * bubble pointer.
     */
    val isDashing: Boolean = false,
    /**
     * The device's current local date — re-emitted at local midnight, so the header date, the plan
     * strip's weekday row, and the week window all roll over without a restart.
     */
    val today: LocalDate = LocalDate.now(),
    /**
     * #1448: where the Today card's reads ([todayEconomics], [heatmap]) stand. Both hold their empty defaults until
     * [HomeRecordsRead.LOADED], so the card draws placeholders, never `$0.00`, before then, and the failure line with
     * Retry after a failed read. The week card has its own ([HomeWeek]).
     */
    val todayRead: HomeRecordsRead = HomeRecordsRead.LOADING,
    /** #1448: the records against the event log for the Today card; REBUILDING holds its figures back. */
    val todayRecords: RecordsStatus = RecordsStatus.UP_TO_DATE,
    /** Frozen-net economics for the rolling `TODAY` window — the Today card's kept figure + figures. */
    val todayEconomics: PeriodEconomics = PeriodEconomics.EMPTY,
    /**
     * The driver's own realized net $/hr by hour-of-week, **lifetime** — the plan strip's only
     * source (brief §2 marks it free: the Patterns tab already computes it). Empty grid until data
     * accrues, in which case the strip states the thin data rather than projecting.
     */
    val heatmap: EarningsHeatmap = EarningsHeatmap.EMPTY,
    /** The "This week" card: Recap's figures for this week. */
    val week: HomeWeek = HomeWeek(),
    /**
     * The plan the driver saved for the week they are currently in (#981), or null when there is
     * none — the pointer row renders only when this is non-null (and carries real windows), per
     * brief §2 row 3.
     */
    val weeklyPlan: SavedWeeklyPlan? = null,
    /**
     * When the **currently running** dash started, or null when no dash is active — the Today card's
     * online figure derives its live elapsed time from this (#1024 review item 12).
     *
     * An ANCHOR, not a duration (Reactive UI rule 2): the read model's own `onlineDuration` is a
     * settled sum that only moves when the projector folds, so on a live dash it would sit frozen
     * while the driver watched it. This is the session's own `startedAt` off the already-collected
     * `AppState` — no new read, and the composable owns the ticking.
     */
    val sessionStartedAt: Long? = null,
    /** #1533: every live shift the dasher can end by hand, on any platform, in any mode. Empty hides the button. */
    val endShiftCandidates: List<EndShiftCandidate> = emptyList(),
    /**
     * #1560: the open recognition incidents from their one owner, one per platform at most. Each carries its
     * `openedAt` anchor and the card derives the elapsed line from the ticker (Reactive UI rule 2). Shown
     * whether or not the notice was seen or allowed. Empty hides the card.
     */
    val recognitionIncidents: List<RecognitionIncident> = emptyList(),
)

/**
 * Home's "This week" card: this week as Recap shows it on its Earned switch. The comparison and the shifts to check come
 * from the reader Recap uses, so the two screens give the same figures for the same week.
 */
data class HomeWeek(
    /** False until the week's reads first emit, and while Retry re-reads: the card shows its placeholder. */
    val loaded: Boolean = false,
    /** A read failed: the card shows "Couldn't load" and Retry. */
    val failed: Boolean = false,
    /** REBUILDING holds the figures back. */
    val records: RecordsStatus = RecordsStatus.UP_TO_DATE,
    /** The week's Earned, Recap's total on its default switch. */
    val earned: Double = 0.0,
    /** Completed days against the same days of last week; null on a Monday and while a shift runs. */
    val comparison: RecapComparison? = null,
    /** No shift and no delivery on any day this week. */
    val noShift: Boolean = false,
    /** The week's ended shifts that need a check. */
    val shiftsToCheck: List<ShiftToCheck> = emptyList(),
)

/** The Today card's reads (#1448): before the first read, read, or failed (Retry re-subscribes). */
enum class HomeRecordsRead { LOADING, LOADED, FAILED }
