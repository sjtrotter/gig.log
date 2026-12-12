package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.state.ClosedJobReceipt
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.TaskPhase

/**
 * The commits of [PlatformRegionStepper]'s destructive slot: retire the active task, close the
 * active job, end the shift, and the disown that turns an absorbed retire back into a refused one
 * when the platform reports the order unassigned.
 *
 * Moved out of the stepper unchanged (#1679).
 */
/** Commit a pending destructive transition — its deadline lapsed, or an
 *  authoritative signal confirmed it. */
internal fun PlatformRegionStepper.commitDestructive(
    sink: DecisionSink,
    region: PlatformRegion,
    kind: DestructiveKind,
    timestamp: Long,
    observedAt: Long,
): PlatformRegion = when (kind) {
    // #1668: a tap-armed end commits to Offline even from Paused.
    DestructiveKind.SESSION_END ->
        EndShiftTap.afterCommit(region.pendingDestructive, endSession(sink, region, timestamp, observedAt))
    // [timestamp] is the honest completion instant (the grace's `since`, #732); [observedAt] is
    // the frame that commits it, which is what a re-price decided here must be stamped with.
    DestructiveKind.TASK_RETIRE -> retireActiveTask(sink, region, timestamp, observedAt)
    // #1335: the same two stamps as the retire — tasks at the arming instant, the close's re-price at the frame.
    DestructiveKind.JOB_ABANDON -> abandonActiveJob(
        sink,
        region.copy(pendingDestructive = null), timestamp, reason = JOB_ABANDON_REASON,
        arrivedDropsComplete = false, observedAt = observedAt,
    )
}

private const val JOB_ABANDON_REASON = "unassign then no-orders idle (#1312)"

/**
 * #1335: a `SESSION_END` that absorbed a whole-job abandon ([PendingDestructive.absorbedAbandonSince])
 * closes the job as the abandon's own commit would have, before the teardown: open tasks unassigned at
 * the abandon's instant, the close's re-price stamped at [observedAt]. Unlike an absorbed retire there is
 * no maturity gate: the only evidence that contradicts an abandon is a task frame, and that cancels the
 * end itself, so an early end (a new shift starting) is no reason to drop the abandonment.
 */
private fun PlatformRegionStepper.honorAbsorbedAbandon(
    sink: DecisionSink,
    region: PlatformRegion,
    observedAt: Long,
): PlatformRegion {
    val pend = region.pendingDestructive?.takeIf { it.kind == DestructiveKind.SESSION_END } ?: return region
    val since = pend.absorbedAbandonSince ?: return region
    return abandonActiveJob(
        sink, region, since, reason = "$JOB_ABANDON_REASON, absorbed by the shift end (#1335)",
        arrivedDropsComplete = false, observedAt = observedAt,
    )
}

/**
 * Retire the active task when its retire-grace deadline lazily expires
 * (a sustained idle/offer mid-task). Completes it into recentTasks. Unlike
 * [endSession], the session and job live on — only the task is closed.
 *
 * #596 T1: a retire that leaves the job *physically complete* (every dropoff
 * delivered, nothing outstanding) also closes the job — DoorDash routinely
 * skips the post-delivery receipt (the pre-#596 machine's only job-exit), so
 * without this the job never closes and later independent offers get absorbed
 * into it. Gated on provenance: a retire armed by deliberating on a mid-route
 * add-on offer ([Flow.OfferPresented]) does NOT close (that drop isn't
 * delivered — the accept is an add-on).
 */
internal fun PlatformRegionStepper.retireActiveTask(
    sink: DecisionSink,
    region: PlatformRegion,
    timestamp: Long,
    observedAt: Long = timestamp,
): PlatformRegion {
    val armedFromFlow = region.pendingDestructive
        ?.takeIf { it.kind == DestructiveKind.TASK_RETIRE }?.armedFromFlow
    // ONE spelling of the inline-committed retire copy (#997 amendment) — see [completedInline].
    val completed = region.activeTask?.completedInline(timestamp)
        ?: return region.copy(pendingDestructive = null)
    sink.retired(completed.taskId)
    // #1493: the per-offer crediting shadow (DEBUG only; nothing reads it).
    OfferCreditShadow.logRetire(region.activeJob, region.recentTasks, completed, timestamp)
    val recentTasks = (region.recentTasks + completed).takeLast(PlatformRegionStepper.MAX_RECENT_TASKS)
    val retired = region.copy(
        activeTask = null,
        recentTasks = recentTasks,
        pendingDestructive = null,
    )
    val job = retired.activeJob
    return if (job != null && armedFromFlow != Flow.OfferPresented &&
        isJobPhysicallyComplete(job, recentTasks, justRetired = completed)
    ) {
        completeActiveJob(sink, retired, observedAt)
    } else {
        // #1458: a dropoff retire that leaves its job open says why (DEBUG only; nothing reads it).
        if (job != null && completed.phase == TaskPhase.DROPOFF) {
            logJobLeftOpen(job, recentTasks, completed, armedFromOffer = armedFromFlow == Flow.OfferPresented)
        }
        retired
    }
}

/**
 * End the old session, preserving an Offline-origin pending start; an Online region must fall
 * back Offline because an authoritative end can survive an ungraced Online frame (#1311).
 */
internal fun PlatformRegionStepper.endSession(
    sink: DecisionSink,
    ending: PlatformRegion,
    timestamp: Long,
    observedAt: Long = timestamp,
): PlatformRegion {
    // #1335: an absorbed whole-job abandon closes its job first, so the teardown below finds none.
    val live = honorAbsorbedAbandon(sink, ending, observedAt)
    // #1078 round 6 maturity gate, read off the pre-flush region (the flush touches only the pool and the hold);
    // see the HONORED/FORCE-STAMPED note below.
    val pend = live.pendingDestructive?.takeIf { it.kind == DestructiveKind.SESSION_END }
    val matured = observedAt >= (pend?.absorbedRetireDeadline ?: Long.MIN_VALUE)
    // The same delivery evidence gate as T1 and absorption, including restored absorbed state.
    val honoredAt = live.activeTask?.let { task ->
        pend?.absorbedRetireSince?.let { task.honoredRetireInstant(it) }?.takeIf { at ->
            matured && task.phase == TaskPhase.DROPOFF && task.completedInline(at).isDeliveredEvidenced()
        }
    }
    // #1601: a teardown's settlement is decided on the pool BEFORE the flush below empties it.
    live.activeJob?.let { job ->
        val honored = honoredAt?.let { at -> live.activeTask?.completedInline(at)?.copy(honoredRetireAt = at) }
        decideJobSettlement(sink, closedJobMarker(live, job, honored), live, observedAt, atClose = true)
    }
    // #1119 S2: every offer still without an outcome gets one; the pool and any hold go with the shift.
    val region = flushAtShiftEnd(sink, live, observedAt)
    // #1033 round 10: a terminal session end tears down the job WITHOUT going through
    // [completeActiveJob], so it bypassed the close-time re-price decision entirely — and then
    // cleared the cached receipt. The fielded shape: an offer overlay pops a collapsed receipt
    // (the completion mints at the estimate and burns its durable key), the receipt returns
    // EXPANDED, and the dash ends before any further frame. Ask here too, from the receipt this
    // teardown is about to drop, under exactly the same guards.
    //
    // The denominator is the load-bearing part. `pendingDestructive` is the SESSION_END that
    // brought us here, so an unabsorbed end's denominator excludes the active task — right for a
    // drop this bail is force-completing (the amdt-#5 T3 guard: it has no row), and wrong for one
    // whose completion was already minted on an earlier PostTask exit. `exitedPostTask` is what
    // separates them; a mistake either way is caught by the projector finding no row.
    // KEY SAFETY (round 11): the synthesized marker starts at revision 0, so its decision emits
    // `…:<taskId>:<jobId>:r1` — the same key a job's FIRST post-close decision would use. The two
    // can never both exist for one jobId: a post-close decision requires `completeActiveJob` to
    // have run for that job, which leaves `activeJob` null, and this branch is guarded on
    // `activeJob != null`. A job is therefore either closed-then-re-priced (real marker, revisions
    // from the close) or active-at-teardown (synthesized marker, revision 1) — never both. A
    // DIFFERENT job that closed earlier is a different `jobId`, which is in the key.
    //
    // #1073 round 13: the receipt here is the CACHED one, so the drops it DESCRIBED when it was
    // read scope the denominator ([ReceiptCoverage]); a null coverage (a pre-round-13 snapshot)
    // decides nothing — fail-null (#745). Shared with the job close through
    // [decideFromCachedReceipt]: one question, one implementation.
    val endingJob = region.activeJob
    endingJob?.let { job ->
        decideFromCachedReceipt(
            sink,
            source = region,
            closed = region.copy(
                activeJob = null,
                lastClosedJobReceipt = ClosedJobReceipt(
                    jobId = job.jobId,
                    receiptSeenAt = region.jobReceiptAnchors?.firstEnteredAt,
                ),
            ),
            decidedAt = observedAt,
            mintRanForJob = region.jobReceiptAnchors?.exitedPostTask == true,
        )
    }
    // #1078: two shapes of teardown completion, and the destructive pending says which.
    //  - HONORED: this `SESSION_END` absorbed a PROVENANCED live `TASK_RETIRE` **and the retire
    //    has MATURED** — the task is retired at THAT instant, exactly as the retire's own expiry
    //    would have done, through the one spelling of the retire copy ([completedInline]).
    //  - FORCE-STAMPED (the pre-#1078 shape, unchanged): no absorbed evidence, or evidence that
    //    has not matured. `completedAt` is stamped at the teardown clock so the job's shape stays
    //    readable, and the amdt-#5 T3 guard deliberately refuses to mint a row for it.
    //
    // Round 6 — the MATURITY gate. The absorbed retire's deadline floors the pending's own
    // deadline, but not every teardown arrives through that deadline: the mode arm's
    // `IdleFields(startingSession = true)` shortcut calls `endSession` on the spot, bypassing the
    // floor entirely, and the honored completion committed for a retire that still had seconds to
    // run — seconds in which a `task:unassigned` frame could still have disowned it. A dash
    // ending early is confirmation that the DASH ended; it says nothing about whether the retire
    // matured. So honor only from the absorbed deadline onward, and force-stamp before it.
    //
    // Only the honored branch records the retired-task decision consumed by `mintQualified`.
    // The durable [Task.honoredRetireAt] history remains unchanged. (`pend`, `matured` and `honoredAt` are read
    // at the top of this function, before the flush.)
    val completedTask = region.activeTask?.let {
        if (honoredAt != null) {
            sink.retired(it.taskId)
            // Preserve the durable honor history too. Equal completedAt values alone cannot
            // distinguish an honored retire from a force-stamp.
            it.completedInline(honoredAt).copy(honoredRetireAt = honoredAt).also { done ->
                // #1493: the per-offer crediting shadow (DEBUG only; nothing reads it).
                OfferCreditShadow.logRetire(region.activeJob, region.recentTasks, done, honoredAt)
            }
        } else {
            it.copy(completedAt = timestamp)
        }
    }
    val recentTasks = if (completedTask != null) {
        (region.recentTasks + completedTask).takeLast(PlatformRegionStepper.MAX_RECENT_TASKS)
    } else region.recentTasks

    // #1073 round 13: `clearCachedReceipt` drops the receipt AND its coverage — one clearer,
    // shared with [completeActiveJob], so the two can never fall out of step.
    // #1029: an un-settled running-total read describes the dash that just ended.
    return SessionPaySettleGate.sessionBoundary(region.clearCachedReceipt().copy(
        session = null,
        mode = if (region.mode == Mode.Online) Mode.Offline else region.mode,
        lastSessionEndedAt = if (region.session != null) timestamp else region.lastSessionEndedAt,
        activeJob = null,
        activeTask = null,
        recentTasks = recentTasks,
        pendingDestructive = null,
        // A Paused resume belongs to the ended session; an Offline pending is a NEW start.
        pendingModeResume = region.pendingModeResume.takeIf { region.mode == Mode.Offline },
        idleEnteredAt = null,
        lastResumedAt = null, // #1347
        pausedSince = null,
        // #438 B3: the session's over — pending/accepted offers must not leak into the next dash.
        pendingOffers = emptyList(),
        // #1033: the receipt marker belongs to the dash that just ended — a stale one must not
        // let a next-dash receipt frame re-price the previous dash's drops. Its two anchors go
        // with it (round 6): an accept and a receipt both belong to the dash they happened in.
        lastClosedJobReceipt = null,
        jobReceiptAnchors = null,
        lastAcceptResolvedAt = null,
        openReceiptEvidence = null,
        // #1601: the closed-job settlement marker belongs to the shift that just ended.
        closedJobSettlement = null,
        lastOnlineEvidence = null, // #1698
    ))
}

internal fun PlatformRegionStepper.completeActiveJob(sink: DecisionSink, region: PlatformRegion, at: Long): PlatformRegion {
    val job = region.activeJob ?: return region
    val closed = region.clearCachedReceipt().copy(
        // #1601: whole-job settlement's close-time decision, and its marker for the rest of the receipt episode.
        closedJobSettlement = settleAtClose(sink, region, job, at),
        activeJob = null,
        // #1033 layer 2: record what the receipt looked like BEFORE this line drops it. Closing
        // the job is the step on which the `DELIVERY_COMPLETED`s for its delivered drops are
        // minted (the #596 close-out sweep, or the PostTask-exit block on this same step), and
        // both read `lastPostTaskFields` from the PRE-step region — so this marker is exactly
        // what those payloads carried. Without it a receipt EXPANDED after the close cannot be
        // told apart from a re-render of one the completions already priced off.
        // #1033 rounds 6–8: the marker carries the OWNERSHIP anchor and nothing about what the
        // rows hold — modelling that was two rounds of fail-null, and the projector can just look.
        // The anchor is deliberately NOT cleared here: the receipt is still on screen after the
        // close, and a later expansion is judged against it.
        lastClosedJobReceipt = ClosedJobReceipt(
            jobId = job.jobId,
            receiptSeenAt = region.jobReceiptAnchors?.firstEnteredAt,
        ),
    )
    // #1033 round 9: ask ONCE MORE, from the receipt this close is about to drop.
    //
    // A job whose ITEMIZED receipt was already on screen when it closed may never render another
    // frame — and its row can still be un-itemized, because its first completion was minted on an
    // earlier PostTask exit (an offer overlay popping the receipt, say) and the close's
    // re-emission is dropped by the per-taskId `effects_fired` key. `lastPostTaskFields` is the
    // last place that evidence exists; one line later it is gone.
    //
    // Same guards, same denominator, same handoff — `closed` already has `activeJob = null` and
    // the fresh marker, so the ownership rules read exactly as they do on a frame. The projector's
    // no-op makes this free whenever the mint DID carry the itemization. If a receipt frame on
    // this same step then decides something newer, it overwrites this handoff: that is correct
    // (the frame is fresher evidence for the same job) and costs only a skipped revision number.
    //
    // #1073 round 13: shared with the teardown — same question, same [ReceiptCoverage] scoping.
    return decideFromCachedReceipt(sink, source = region, closed = closed, decidedAt = at)
}

/**
 * #1078 round 3 — **disown an absorbed retire**: the two inseparable halves that turn an honored
 * teardown back into a refused one when the platform says the order was abandoned.
 *
 *  1. `absorbedRetireSince` is cleared on the `SESSION_END`, so `endSession` force-stamps
 *     instead of honoring — the shape the amdt-#5 T3 guard exists to refuse; and
 *  2. the active task is marked `unassignedAt` at [at].
 *
 * The task's `unassignedAt` records the abandonment for later completeness/accounting reads
 * and `TaskEffects`' `TASK_UNASSIGNED` emission. This step records no retired-task decision.
 * Called both at lazy expiry and before the Offline early return (where `abandonActiveTask`
 * is unreachable).
 */
internal fun disownAbsorbedRetire(region: PlatformRegion, at: Long): PlatformRegion {
    val pend = region.pendingDestructive ?: return region
    return region.copy(
        pendingDestructive = pend.copy(absorbedRetireSince = null),
        activeTask = region.activeTask?.copy(unassignedAt = at),
    )
}
