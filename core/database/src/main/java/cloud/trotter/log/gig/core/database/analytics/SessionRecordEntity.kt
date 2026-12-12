package cloud.trotter.log.gig.core.database.analytics

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable analytics read-model row — one per dash session, upserted incrementally
 * as the projector folds each session-attributed event (#314).
 *
 * The natural key is the `sessionId`, so upserts are idempotent. Counters
 * ([offersReceived]…[jobsCompleted]) are folded (not derived-only) because the
 * transactional watermark makes each source event exactly-once, and a
 * self-contained row is the "recent dashes" list item the future hub renders.
 *
 * Session **miles** and **delivered pay** are deliberately NOT columns (SSOT,
 * Principle 5): miles = the driver's [milesOverride], else `lastOdometer − startOdometer`
 * (`SessionMilesSql.EFFECTIVE_MILES_SQL`, #1535), pay =
 * SUM over `delivery_records`. Storing them would be a second owner for the same
 * number. [reportedEarnings]/[reportedDurationMillis] are the platform's own
 * summary-screen totals (incl. bonuses/adjustments) — kept so the "unattributed"
 * delta (reported − Σdeliveries) is a repository-level review flag later (PR3),
 * needing no extra column.
 *
 * Closes the named session-miles capture gap: `SessionStopPayload` omits miles,
 * so they are recovered from the odometer delta across the session's event rows.
 */
@Entity(
    tableName = "session_records",
    indices = [
        Index("startedAt"),                     // period predicates for sessions
        Index(value = ["platform", "startedAt"]), // per-platform periods
    ]
)
data class SessionRecordEntity(
    /** Natural key; upsert-idempotent. */
    @PrimaryKey val sessionId: String,
    /** Platform.wire, from SessionStartPayload.platform via Platform.fromName. */
    val platform: String,
    /** Period bucket key for sessions. */
    val startedAt: Long,
    /** Null while live / crash-orphaned. */
    val endedAt: Long?,
    /** Advanced on EVERY session event — open-session duration + inferred close. */
    val lastEventAt: Long,
    /** "summary_screen" | "early_offline" | "manual" | "inferred" | null. */
    val endSource: String?,
    /**
     * Provenance of the session's start: the DASH_START payload's `source` ("interaction"/"recovery")
     * once a real start has been folded; null for a placeholder synthesized before its DASH_START
     * landed (#659, retro finding 2). Hydration rehydrates `started` from THIS marker — not from the
     * old "has a real platform" heuristic, so a row synthesized by a real-platform DASH_STOP that
     * arrived before its DASH_START no longer rehydrates as started with a near-zero-duration start.
     */
    val startSource: String? = null,
    /** metadata.odometer of DASH_START (first non-null wins). */
    val startOdometer: Double?,
    /** The mileage endpoint (`SessionFoldContext.lastOdometer`); miles = lastOdometer − startOdometer, in SQL. */
    val lastOdometer: Double?,
    /** SessionStopPayload.totalEarnings (summary screen only) — all-pay, incl. bonuses. */
    val reportedEarnings: Double?,
    /** #1134 driver override; the machine reportedEarnings column is never rewritten by a correction. */
    val reportOverrideMode: String? = null,
    val reportOverride: Double? = null,
    val reportCorrectedAt: Long? = null,
    /**
     * #1535 driver miles override (v22); null means the tracked span. The odometer anchors are never rewritten by a
     * correction. Read through `SessionMilesSql.EFFECTIVE_MILES_SQL` / `SessionMilesRule.effective`, never directly.
     */
    val milesOverride: Double? = null,
    /** SessionStopPayload.sessionDurationMillis. */
    val reportedDurationMillis: Long?,
    // Folded outcome counts:
    val offersReceived: Int,
    val offersAccepted: Int,
    val offersDeclined: Int,
    val offersTimeout: Int,
    /** Folded count of DELIVERY_COMPLETED. */
    val deliveries: Int,
    /** Folded count of distinct jobIds delivered. */
    val jobsCompleted: Int,

    // ── Per-leg mileage accumulator (#688 phase B, v13) ─────────────────────
    /**
     * Serialized [cloud.trotter.log.gig.domain.analytics.LegState] (#688 phase B) — the leg anchor +
     * the pending to-store/to-dropoff legs of drops that have NOT yet completed. Persisted here because
     * pending legs cannot be re-derived from record rows on a batch-boundary rehydration (unlike
     * `prevDropOdometer`/`deliveredJobIds`), so incremental folding would otherwise diverge from a
     * from-zero refold across a page boundary. Decoded FAIL-CLOSED (garbage/null ⇒ empty leg state ⇒
     * the session's drops fall back to the legacy partition delta — never a crash, never wrong money).
     * Null on all pre-v13 rows (the `PROJECTOR_VERSION` refold repopulates it from the immutable log).
     */
    val legStateJson: String? = null,
)
