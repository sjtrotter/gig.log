package cloud.trotter.log.gig.domain.state

import kotlinx.serialization.Serializable

/**
 * A provisional transition toward a less-active state, pending confirmation.
 * See [PlatformRegion.pendingDestructive]. Plain data (Gson-serializable) so it
 * survives crash-recovery replay; resolution is driven by `obs.timestamp`, never
 * a wall clock, keeping the reducer pure.
 */
@Serializable
data class PendingDestructive(
    val kind: DestructiveKind,
    /** The obs.timestamp that armed it. */
    val since: Long,
    /** Once an observation's timestamp passes this, the transition is committed. */
    override val deadline: Long,
    val reason: String? = null,
    /**
     * Armed by an authoritative-looking signal (the dash-summary screen)
     * rather than inferred from an offline flash (#431). Authoritative
     * pendings use the short grace and are NOT cancelled by a mere
     * online-resume — a post-summary online flash must not resurrect a
     * really-ended session. Only a task-flow observation (unambiguously
     * still dashing) cancels them.
     *
     * #1698: a `SESSION_END` armed by an offline screen after a stale silence (`StaleShiftEnd`)
     * is authoritative too, with the ordinary grace and no summary fields: the resume that
     * follows starts a new shift instead of cancelling the end.
     */
    val authoritative: Boolean = false,
    /**
     * The [Flow] provenance of this pending. `JOB_ABANDON` records the preceding
     * `TaskUnassigned` signal (#1312). For `TASK_RETIRE`, this is the destination screen whose
     * appearance armed the transition (#596):
     * the idle/offer arm stamps the flow it left the task for (`Idle`,
     * `OfferPresented`), the receipt arm stamps `PostTask`. A physically-complete
     * job is allowed to close on a retire commit (#596 T1/T2) **only when this is
     * not [Flow.OfferPresented]** — a retire armed by the dasher deliberating on a
     * mid-route add-on offer must NOT false-complete the still-undelivered final
     * drop; that accept is an add-on, not an independent job.
     */
    val armedFromFlow: Flow? = null,
    /**
     * The summary screen's parsed fields, stashed at arm time (#431) so the
     * deferred commit's DASH_STOP payload keeps full fidelity (earnings,
     * duration, offer counts) even though the committing observation is a
     * grace timeout, not the summary itself.
     */
    val endFields: ParsedFields.SessionEndedFields? = null,
    /**
     * The [since] of a `TASK_RETIRE` this `SESSION_END` ABSORBED when it armed over it (#1078).
     *
     * A single-slot pending must not discard destructive evidence already standing: `endSession`
     * honors it as a real completion (the task is retired at this instant, exactly as the retire's
     * own expiry would have) instead of the unqualified force-stamp the T3 guard refuses.
     *
     * **Only a PROVENANCED retire over an ARRIVED dropoff is absorbable** — see
     * `absorbableRetire` (`:core:state` `SessionEndArm.kt`), the one predicate both arm sites read: an [armedFromFlow] of
     * `OfferPresented` retires an UNDELIVERED drop, a `PostTask` one's completion is already minted
     * on the receipt's exit frame, and a null provenance is not evidence at all. An authoritative
     * abandon (`task:unassigned`) landing on the commit frame CLEARS this, so the teardown falls
     * back to the force-stamp the T3 guard refuses.
     *
     * **The honored completion is stamped at EXACTLY this instant and MARKED** (`Task.honoredRetireAt`,
     * rounds 6–7). The mark — never the stamp's value — is how `mintQualified` recognizes it: a
     * summary sharing the idle frame's timestamp makes `since == absorbedRetireSince`, so an immature
     * teardown's force-stamp (`completedAt = since`) is numerically identical to an honored one. The
     * emitter therefore reads the stepper's ACTUAL decision off the task copy it is judging rather than
     * re-deriving it, and every refusal in the stepper — an immature deadline, a disown, a lazy-expiry
     * refusal — turns the mint off with no second predicate to keep in sync.
     *
     * Only meaningful on [DestructiveKind.SESSION_END]; null = nothing absorbed (the pre-#1078
     * teardown). A `TASK_RETIRE` never carries it.
     */
    val absorbedRetireSince: Long? = null,
    /**
     * The `deadline` of the `TASK_RETIRE` this `SESSION_END` absorbed (#1078 round 5) — a FLOOR on
     * this pending's own deadline, so absorbing a retire can never make its commit land EARLIER than
     * the retire's own would have.
     *
     * Without it a summary arriving inside the retire's 10 s window replaced a deadline 10 s out
     * with one 2.5 s out and committed the honored completion early — and a contradicting
     * `task:unassigned` frame that master's retire would still have seen (it was inside the original
     * window) arrived after the commit and could no longer disown it. The absorbed evidence has to
     * carry the window it was standing in, not just the instant it armed.
     *
     * Applied at ARM and TIGHTEN time: both sites take `maxOf(candidate, this)`. It also gates the
     * HONOR itself (round 6) — `endSession` honors the absorbed retire only once the observation
     * reaches this instant; an earlier end (the `startingSession` shortcut, say) is confirmation that
     * the DASH ended, not that the retire matured, so it force-stamps exactly as an un-absorbed end
     * does.
     *
     * `recoveryHygiene` SHIFTS it by the same delta it applies to `deadline` (round 6): it is a
     * boundary in the same clock, so a re-base that moved one has to move the other, or the restored
     * floor sits in the past and the next tighten walks straight through it.
     *
     * Only meaningful on [DestructiveKind.SESSION_END] and only beside a non-null
     * [absorbedRetireSince]; null = nothing absorbed, or a pre-round-5 snapshot (no floor, which is
     * the pre-#1078 timing).
     */
    val absorbedRetireDeadline: Long? = null,
    /**
     * The [since] of a `JOB_ABANDON` this `SESSION_END` absorbed when it armed over it (#1335), the
     * whole-job twin of [absorbedRetireSince]: `endSession` closes the job as abandoned at this
     * instant before the teardown. A task frame that cancels the end discards it with the end.
     * Only meaningful on [DestructiveKind.SESSION_END]; null = nothing absorbed.
     */
    val absorbedAbandonSince: Long? = null,
    /**
     * The absorbed `JOB_ABANDON`'s `deadline` (#1335): a floor on this pending's deadline at arm and
     * tighten time, as [absorbedRetireDeadline] is, and shifted with it by `recoveryHygiene`.
     */
    val absorbedAbandonDeadline: Long? = null,
    /**
     * #1668: a `SESSION_END` armed by the dasher's end-shift confirm tap rather than by an Offline
     * edge. Its cancel rule differs: only an offer or task-flow screen cancels it, so a hint-only
     * redraw never resumes the shift under it, a flow-less frame's inherited lifecycle never clears
     * it, and its commit leaves the region Offline (from Paused too). A summary tightening it keeps the
     * mark. False on every other pending and on any older snapshot.
     */
    val armedByTap: Boolean = false,
    /**
     * #1708: the shift's mileage cutoff, frozen when a stale silence armed this `SESSION_END` (`StaleShiftEnd`): the
     * last online evidence ([PlatformRegion.lastOnlineEvidence]) as it stood before the offline frame. The commit's
     * `DASH_STOP` carries it, so the shift's miles stop at that screen's odometer total rather than at the late
     * offline frame. Copied, never re-read: a summary tightening this pending and recovery keep it, and screens of the
     * next shift that stamp the region's evidence during the grace cannot move it. Null on every other pending and on
     * an older snapshot.
     */
    val mileageCutoff: OdometerWitness? = null,
    /**
     * Which arm of this pending's wake timer belongs to it (#1054 round 5) — see
     * [PlatformRegion.wakeSeq].
     *
     * A DEADLINE is not an identity. A replacement pending can carry the same deadline as the one
     * it replaced (a $30 read parked at wall 10 000 after a 3 s clock step-back gets deadline 13 000
     * again, exactly like the $20 park it superseded), and the superseded timer's fire would then
     * commit the replacement after essentially zero time in its own window. A generation cannot
     * collide: it is minted fresh wherever a pending is created, replaced, re-based, or has its
     * deadline moved.
     *
     * The id is minted at installation (#1427). Missing or zero ids fail snapshot decode
     * and use the existing undecodable-snapshot fallback.
     */
    override val wakeId: WakeId,
    /**
     * The wall instant at which this grace last began serving its REMAINING window live after a
     * crash recovery (#1054 round 5); null = never restored.
     *
     * It exists to make the serve-live re-base a FIXED POINT. `recoveryHygiene` re-bases the
     * deadline onto "now" and CHECKPOINTS the result, but `AppState.timestamp` — the anchor for
     * "how much of the window was already observed" — stays where the crash left it. Without a
     * second anchor, a restart before any new observation recomputes `observed` against that stale
     * timestamp and hands back the entire elapsed dead time as remaining window: a 2.5 s summary
     * grace restored at 100 000 and again at 101 000 stretched to 193 500 ms, and a crash loop
     * stretched it without bound. Anchoring on `servedFrom` when it is set makes the second restore
     * return the same 2.5 s the first one did.
     *
     * Distinct from [since], which is untouched by recovery because #732 stamps the eventual
     * commit's domain timestamp at it.
     */
    val servedFrom: Long? = null,
    /**
     * `AppState.timestamp` at the restore that set [servedFrom] (#1083): the newest observation that
     * restore already counted. Null whenever [servedFrom] is null, and on a snapshot written before
     * this field existed (which keeps the old arithmetic).
     *
     * The next restore counts only observation time past BOTH anchors. Without it a wall-clock
     * rollback broke the fixed point: a grace restored at 90 000 over a last observation at 102 000
     * served its remaining 8 000 ms, and a second restart with no observation in between measured
     * `102 000 − 90 000` as observed window and committed at once.
     */
    val servedLastSeen: Long? = null,
    /**
     * The `obs.timestamp` that last SET or MOVED this deadline (#1054 round 7) — the accounting
     * anchor for how much of the CURRENT window has been observed. Null on a pre-round-7 snapshot,
     * where [since] is the fallback — correct unless that snapshot already holds a rollback-tightened
     * deadline (`deadline < since`), which restores with no remaining window (#1083, accepted).
     *
     * [since] cannot serve as that anchor once a tighten has happened, because the two answer
     * different questions: `since` is the historical moment the destructive signal appeared, which
     * #732 stamps the eventual commit at, while this is the moment the window now being served
     * began. They agree at creation and diverge on a tighten — and a wall-clock rollback makes the
     * divergence load-bearing. A grace with `since = 100 000` tightened by a summary frame at 97 000
     * to deadline 99 500 has a real 2 500 ms window, but measured from `since` the next recovery
     * computes `remaining = max(99 500 − 100 000, 0) = 0` and commits a window that was never served
     * at all. Anchored at 97 000 it serves the 2 500 ms the tighten actually granted.
     *
     * Read as `servedFrom ?: windowFrom ?: since` — a restore anchor if one exists, else the last
     * live move, else the arm.
     */
    val windowFrom: Long? = null,
) : WakeBearing

enum class DestructiveKind {
    /** End the dash/session — online→offline without an authoritative end signal. */
    SESSION_END,

    /** Retire the active task — a task flow gave way to idle/offer mid-delivery. */
    TASK_RETIRE,

    /** Abandon the open job after an unassign → marked no-orders idle grace (#1312). */
    JOB_ABANDON,
}
