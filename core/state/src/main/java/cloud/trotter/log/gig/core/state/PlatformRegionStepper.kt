package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.PlatformStep
import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.model.ratings.RatingsSnapshot
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.JobReceiptAnchors
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.IdleSurface
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingDestructive
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.TaskIntent
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Region 2+ stepper — per-platform durable state.
 *
 * Manages **screen-authoritative** mode transitions, session lifecycle with
 * grace periods, job lifecycle (offer → tasks → completion), and task lifecycle
 * (navigation → arrival → completion).
 *
 * Key principles:
 * - **Screens are authoritative.** A screen observation that implies a mode
 *   change applies it immediately — no threshold counting.
 * - **Clicks record user intent.** They participate in flow/lifecycle updates
 *   but do NOT drive mode transitions.
 * - **Session grace.** When transitioning to Offline (except via SessionEnded),
 *   the session is preserved with a grace deadline. If mode returns to Online
 *   within the grace window, the same session resumes.
 */
@Singleton
class PlatformRegionStepper @Inject constructor() {

    companion object {
        /** Max completed tasks retained per platform during a session. */
        const val MAX_RECENT_TASKS = 20

        // #762 D2: the accept-consumption grace moved to the per-platform SSOT
        // `GraceConfig.acceptGraceMs` (DoorDash 120s, Uber 600s) — read via
        // `TransitionPolicy.acceptGraceMs(platform)`, threaded to the offer lifecycle. The former
        // global `ACCEPT_GRACE_MS` const is deleted (Principle 8 — grace timing is per-platform).
    }

    /**
     * Deterministic entity-id mint (#344): derived only from replay-stable inputs
     * (platform, [timestamp], [PlatformRegion.mintCounter]) so crash-recovery
     * replay reproduces the live run's IDs. UUID.randomUUID broke effect
     * idempotency keys ("start_session:$sessionId") and diverged restored state
     * from already-persisted rows. Every mint MUST bump mintCounter in the same
     * copy() — use [offset] when minting more than one id per observation.
     */
    internal fun mintId(
        kind: String,
        region: PlatformRegion,
        obs: Observation,
        offset: Long = 0,
        timestamp: Long = obs.timestamp,
    ): String = "$kind-${region.platform.wire}-$timestamp-${region.mintCounter + offset}"


    fun step(
        prev: PlatformRegion,
        prevFlow: FlowRegion,
        nextFlow: FlowRegion,
        obs: Observation,
        policy: TransitionPolicy,
    ): PlatformRegion = stepWithDecisions(prev, prevFlow, nextFlow, obs, policy).region

    fun stepWithDecisions(
        prev: PlatformRegion,
        prevFlow: FlowRegion,
        nextFlow: FlowRegion,
        obs: Observation,
        policy: TransitionPolicy,
    ): PlatformStep {
        val sink = DecisionSink()
        // #1698: the online-evidence stamp runs after stepCore, so the offline edge reads the pre-frame anchor.
        // #1460: the receipt episode ends on any frame that is neither the receipt nor its offer
        // overlay. Run here, after stepCore (whose receipt entry reads and writes the key), so no
        // early return can skip it; the edge is this region's acted flow before the frame.
        val stepped = StaleShiftEnd.stampOnlineEvidence(stampLastActedFlow(
            // #438 B3: the offer lifecycle runs FIRST, on THIS platform's owned pendingOffers, so an
            // accept-latched offer is marked accepted-pending-consumption before stepCore's task edge
            // consumes it (the old armAcceptStash mirror, run AFTER stepCore, is retired).
            reconcileDropoffStore(
                reconcileJobTasks(
                    // #1033 review R1: the re-price window closes the moment the NEXT job is minted —
                    // run this where `activeJob` is final for the step (nothing after stepCore changes
                    // whether a job is active).
                    // #1601: the quiet-window reference, stamped where `activeTask` is final for the step.
                    stampDropoffActivation(obs = obs, region = closeReceiptRepriceWindow(
                        stepCore(
                            sink,
                            // #1073 round 13: the PostTask-exit latch is a pure flow-edge fact about the
                            // frame, so it is stamped before any of stepCore's early returns can skip it.
                            stampPostTaskExit(
                                landArrivalEstimate(stepOffers(sink, prev, obs, policy), obs),
                                prevFlow, obs,
                            ),
                            prevFlow, nextFlow, obs, policy,
                        ),
                    )),
                ).let { requestArrivalEstimate(it, obs) },
            ),
            obs,
        ), obs, policy)
        val actedPrev = actedFlowEdge(prev, prevFlow, obs).first
        // #1598: the receipt evidence episode ends on the same frames as the #1460 key; #1672: so does the expand mark.
        val region = receiptExpandEpisode(
            receiptEvidenceEpisode(SessionPaySettleGate.receiptEpisode(stepped, actedPrev, obs), actedPrev, obs),
            actedPrev, obs,
        )
        // #1097: last, so the latch reads the final presented offer, the one EffectMap diffs as `next`.
        return PlatformStep(latchConfirmDeclineArm(region, obs), sink.build())
    }

    /**
     * #438 item 5 (D3): record the last **non-null** own-platform flow this region stepped on
     * ([PlatformRegion.lastActedFlow]) so the per-region lifecycle edges diff against the flow THIS
     * platform acted on — not the shared global R0 flow. Stamped HERE in the [step] wrapper (not
     * inside [updateLifecycle]) so the SessionEnded / Offline early-returns can't skip it. A
     * non-FlowObservation (Timeout/UiInput/Loopback) or a flow-less FlowObservation (flow=null
     * clicks/notifications) leaves it unchanged — such a frame is not this platform acting on a
     * screen, and `nextFlow.flow` on it is whatever platform last owned R0.
     */
    private fun stampLastActedFlow(region: PlatformRegion, obs: Observation): PlatformRegion {
        val flow = (obs as? Observation.FlowObservation)?.flow ?: return region
        return if (region.lastActedFlow == flow) region else region.copy(lastActedFlow = flow)
    }

    /**
     * #1033 round 10 — latch that the completion mint has RUN for this job: this region's own acted
     * flow left `PostTask` at least once. A structural flow fact only (round 8's lesson: never a
     * claim about what a completion carried); the terminal teardown uses it to tell a drop that
     * already has a row from one the bail is force-completing right now.
     *
     * Stamped HERE in the [step] wrapper, for the same reason [stampLastActedFlow] is (#1073): no
     * early return in [stepCore] or `updateLifecycle` — the `SessionEnded` arm, the `Offline` arm,
     * the timeout branch — can skip it. `EffectMap.diffDeliveryCompletion` diffs exactly this edge
     * off `lastActedFlow`, which the wrapper also owns, so the emitter and the latch cannot
     * disagree about what a PostTask exit is. Applied BEFORE [stepCore] so a teardown committed by
     * this same frame's lazy expiry already sees it.
     */
    private fun stampPostTaskExit(
        region: PlatformRegion,
        prevFlow: FlowRegion,
        obs: Observation,
    ): PlatformRegion {
        val (prev, next) = actedFlowEdge(region, prevFlow, obs)
        if (prev != Flow.PostTask || next == Flow.PostTask) return region
        val anchors = region.jobReceiptAnchors ?: return region
        // #1078 round 4: record WHICH task this exit mints, not merely that an exit happened. The
        // job-wide `exitedPostTask` flag cannot answer a per-drop question — in a stacked job D1's
        // exit latches it and D2's receipt then moves the announce id — so the per-task set is
        // written from [exitMintCandidate], the emitter's OWN eligibility, on the SAME acted-flow
        // edge (`actedFlowEdge`) the emitter diffs. One decision, two readers.
        //
        // The pre-step region is passed for both sides: the emitter's `next` only resolves the
        // subject id to the freshest copy of the task, and the TASK ID is all this records.
        // Deliberately NOT short-circuited on `anchors.exitedPostTask` any more — a second drop's
        // exit must still add ITS id to the set.
        val mintedId = exitMintCandidate(region, region, prev, next)?.taskId
        val updated = anchors.copy(
            exitedPostTask = true,
            exitMintedTaskIds = if (mintedId != null) {
                anchors.exitMintedTaskIds + mintedId
            } else {
                anchors.exitMintedTaskIds
            },
        )
        return if (updated == anchors) region else region.copy(jobReceiptAnchors = updated)
    }

    private fun stepCore(
        sink: DecisionSink,
        prev: PlatformRegion,
        prevFlow: FlowRegion,
        nextFlow: FlowRegion,
        obs: Observation,
        policy: TransitionPolicy,
    ): PlatformRegion {
        var current = prev
        val flowObs = obs as? Observation.FlowObservation
        // Resolve once before lazy expiry so this frame's evidence also governs a pending resume.
        val impliedMode = flowObs?.let { policy.resolveMode(it.flow, it.modeHint) }

        // #1533: a manual end acts before lazy expiry, so an overdue grace cannot pre-empt its time.
        if (obs is Observation.UiInput && ManualShiftEnd.isCommand(obs)) {
            return ManualShiftEnd.apply(current, obs) { region, at -> endSession(sink, region, at, obs.timestamp) }
        }

        // Lazy expiry: a pending destructive transition (dash-end / task-retire / job-abandon)
        // whose deadline has passed is confirmed — committed now. Driven by
        // obs.timestamp (never a wall clock) so crash-recovery replay matches.
        // Runs BEFORE the timeout branch: a routed timeout (#342) is exactly the
        // kind of non-flow observation that must be able to commit an overdue
        // provisional transition.
        // Lapse is [graceLapsed] (#1054): strictly past for a frame, or this pending's OWN wake
        // (identified by its `GraceWake` payload) whenever it lands. See `GraceExpiry.kt`.
        // #1698: a start held for a stale end is released by the step that commits that end.
        val startHeldForEnd = StaleShiftEnd.startWaitsForEnd(current)
        current.pendingDestructive?.let { pend ->
            if (pend.kind == DestructiveKind.JOB_ABANDON) {
                // Any task frame restores absorption, even without parsed task identity. PostTask
                // hands ownership to #596. Check before expiry so neither can abandon a live job.
                if (flowObs?.flow?.isTaskFlow() == true || flowObs?.flow == Flow.PostTask) {
                    current = current.copy(pendingDestructive = null)
                    return@let
                }
                // An offer overlay supplies no abandonment evidence, even past the deadline.
                // Only this pending's wake or a later non-task frame may commit it.
                if (flowObs?.flow == Flow.OfferPresented ||
                    (flowObs == null && !obs.isWakeFor(TimeoutType.GRACE_COMMIT, pend.wakeId))
                ) return@let
            }
            // #1777: a frame of the card this retire was armed for never commits it, even past the deadline: the
            // frame goes on to `updateTaskLifecycle`, which moves the deadline (`heldByOfferCard`).
            if (pend.heldByOfferCard(obs)) return@let
            if (graceLapsed(pend.deadline, pend.wakeId, obs, TimeoutType.GRACE_COMMIT)) {
                // #736 same-frame supersession: an incoming `task:unassigned` frame is the
                // authoritative abandon of the active task. Committing an overdue TASK_RETIRE here
                // FIRST would stamp `completedAt` on the (arrived) pickup — the seq-71 fabrication
                // hole — before `abandonActiveTask` runs on this same frame. Drop the retire instead;
                // the abandon below supersedes it (marks `unassignedAt`, leaves `completedAt` null).
                //
                // #1078 round 2 extends the SAME rule to an ABSORBED retire. A `SESSION_END`
                // carrying `absorbedRetireSince` is the retire's evidence parked in another slot,
                // and it must not outlive the retire it stands for: an abandon landing on the commit
                // frame is the platform saying that order was never delivered. The dash really IS
                // over, so the end still commits — but DISOWNED, in two inseparable halves:
                //
                //  1. `absorbedRetireSince` is cleared, so `endSession` force-stamps instead of
                //     honoring (the shape the amdt-#5 T3 guard exists to refuse), and
                //  2. the task is marked `unassignedAt` at this frame.
                //
                // `unassignedAt` remains the durable record of the abandonment: completeness and
                // accounting readers exclude the drop, and `TaskEffects` emits `TASK_UNASSIGNED`
                // attributed through [closingSession] to the session that just ended. The missing
                // retired-task decision tells the same-step close-out sweep that no retire committed.
                //
                // The same disown runs on an IN-WINDOW unassign frame — see [disownAbsorbedRetire],
                // the one owner of both halves.
                //
                // Every other kind and provenance commits normally.
                val unassignFrame = (obs as? Observation.FlowObservation)?.flow == Flow.TaskUnassigned
                val supersededByUnassign = pend.kind == DestructiveKind.TASK_RETIRE && unassignFrame
                val disownedByUnassign = pend.kind == DestructiveKind.SESSION_END &&
                    pend.absorbedRetireSince != null && unassignFrame
                current = if (supersededByUnassign) {
                    current.copy(pendingDestructive = null)
                } else if (disownedByUnassign) {
                    commitDestructive(
                        sink,
                        disownAbsorbedRetire(current, obs.timestamp),
                        pend.kind, pend.since, obs.timestamp,
                    )
                } else {
                    // Commit stamped at pend.since — the obs.timestamp of the signal
                    // that armed the grace — not the deadline: the dash/task really
                    // ended when the destructive signal appeared, the grace only
                    // delayed our belief in it (#431).
                    //
                    // #732: this pend.since stamp is what makes Task.completedAt (set below,
                    // in endSession/retireActiveTask) carry the grace-ARM time rather than
                    // commit time — the TRUE source of the sequenceId/occurredAt ordering
                    // invariant: a later PICKUP_CONFIRMED close-out sweep reads that
                    // completedAt as its OWN occurredAt (TaskEffects.kt), so THAT event can
                    // append to the log well AFTER intervening non-graced events while
                    // carrying an EARLIER domain timestamp than they do. Other event types
                    // (DASH_STOP, DELIVERY_COMPLETED) stamp their own occurredAt at
                    // commit-observation time and do NOT inherit this lag. See
                    // AppEventEntity's class KDoc ("sequenceId vs occurredAt") for the full
                    // invariant; this is a documented, accepted tradeoff (Option B), not a
                    // bug to silently "fix" by re-stamping here.
                    commitDestructive(sink, current, pend.kind, pend.since, obs.timestamp)
                }
            }
        }

        // #605/#1311: lazy expiry of a screen-implied resume from Paused or post-end Offline.
        // Sustained online past the deadline (no confirming Paused/Offline frame cancelled
        // it) commits the resume once. Runs BEFORE the timeout
        // branch so the MODE_RESUME_COMMIT wake timer (a non-flow observation) can
        // commit an overdue resume, exactly like the destructive lazy expiry above. (The
        // #1029 SESSION_PAY_SETTLE timer below is handled the same way — by lazy expiry, so
        // `handleTimeout`'s `else -> prev` is the correct and complete handling for both.)
        // Driven by obs.timestamp (never a wall clock) so crash-recovery replay
        // matches. Independent of pendingDestructive: during the field flap that slot
        // is BUSY holding the just-completed delivery's TASK_RETIRE grace.
        // [graceLapsed] (#1054), as above.
        current.pendingModeResume?.let { pend ->
            if (graceLapsed(pend.deadline, pend.wakeId, obs, TimeoutType.MODE_RESUME_COMMIT) ||
                StaleShiftEnd.startReleasedByEnd(startHeldForEnd, current, pend.deadline, obs)
            ) {
                // #1311: end at 0 s, hint at 6 s, late wake, Offline at 14.001 s must CANCEL,
                // not mint a session before the same frame goes Offline. Paused also contradicts
                // either resume origin (#605); let the normal mode step apply that frame once.
                current = when {
                    impliedMode == Mode.Offline || impliedMode == Mode.Paused ->
                        current.copy(pendingModeResume = null)
                    StaleShiftEnd.startWaitsForEnd(current) -> current // #1698: never resume the ended shift
                    obs is Observation.Timeout || flowObs != null -> commitModeResume(sink, current, obs, policy)
                    else -> current
                }
            }
        }

        current = SessionPaySettleGate.lapse(current, prevFlow, nextFlow, obs)
        current = lapseHeldWork(sink, current, obs, policy) // #1119 S2: the hold's cap, before any early return

        // Handle timeout-driven transitions
        if (obs is Observation.Timeout) return handleTimeout(current, obs, policy)

        // Authoritative dash-start signal (#279-B): the set-end-time screen while a
        // dash-end is pending in its grace window means the old dash really ended
        // and a new one is starting — commit the end now so the next Online mints
        // a fresh session instead of resuming the old one.
        current.pendingDestructive?.let { pend ->
            if (pend.kind == DestructiveKind.SESSION_END) {
                val startParsed = (obs as? Observation.FlowObservation)?.parsed
                if ((startParsed as? ParsedFields.IdleFields)?.startingSession == true) {
                    // Honest end time = when the destructive signal appeared (#431).
                    current = endSession(sink, current, pend.since, obs.timestamp)
                }
            }
        }

        // #1668: a non-authoritative dash end yields to an offer or task screen (the tap-armed grace stands Online).
        current = EndShiftTap.yieldToWork(current, obs)

        if (flowObs == null) return current

        // #1668/#1697: an end-request tap (end-shift confirm, go offline) arms the graced dash end; the click
        // does not move mode.
        if (EndShiftTap.isEndRequest(obs, current)) current = EndShiftTap.arm(current, obs, policy)

        // #1315: explicit completion-steps intent is a second delivery witness. The step wrapper's
        // reconcileJobTasks mirrors this copy into Job.tasks; arrival/dwell and flow stay untouched.
        // Accepted residual: a delayed click stamps whichever drop is active. Its own screenIs gate
        // bounds it to a drop-off surface; the stacked-drop guard prevents migration to a sibling.
        // Navigation to a different screen on the same drop clears the witness (a refused or abandoned tap).
        val task = current.activeTask
        if (obs is Observation.Click && obs.platform == current.platform &&
            (obs.parsed as? ParsedFields.ClickFields)?.intent == TaskIntent.COMPLETE_DELIVERY &&
            task?.phase == TaskPhase.DROPOFF && task.completionStepsAt == null && task.completedAt == null
        ) {
            current = current.copy(activeTask = task.copy(
                completionStepsAt = obs.timestamp, completionStepsScreen = obs.screenRuleId,
            ))
        }

        val afterMode = when {
            // No mode signal
            impliedMode == null -> current.copy(lastObservedAt = obs.timestamp)

            // Same mode — confirmed. Paused/Offline cancels a pending resume (#605/#1311):
            // the Online hint was noise.
            impliedMode == current.mode -> current.copy(
                lastObservedAt = obs.timestamp,
                pendingModeResume = if (impliedMode == Mode.Paused || impliedMode == Mode.Offline) {
                    null
                } else current.pendingModeResume,
            )

            // Click — records user intent, does NOT drive mode
            flowObs is Observation.Click -> current.copy(lastObservedAt = obs.timestamp)

            // #1668: under a tap-armed end only an offer or task screen (which cancelled it above) moves
            // the region Online; the timeline's online redraw neither resumes a Paused shift nor cancels.
            EndShiftTap.holdsMode(current, impliedMode) -> current.copy(lastObservedAt = obs.timestamp)

            // #605: a screen-implied resume OUT of Paused is GRACED, not immediate.
            // DoorDash's pause sheet sits on the just-completed delivery summary, so
            // frames flap paused ↔ online; flipping on the first online frame re-mints
            // DASH_PAUSED and a spurious resume card on every edge. Arm a short pending
            // (keeping the original `since` so repeated online frames don't push the
            // deadline out) and STAY Paused: a paused frame cancels it (above), sustained
            // online past the deadline commits it (lazy expiry / MODE_RESUME_COMMIT timer),
            // and an OfferPresented screen — authoritative online evidence, structurally
            // absent from the flap — commits immediately (excluded here → falls to the
            // authoritative else). Screen-only: notifications carry no mode hints (verified),
            // and keeping the grace to the screen channel matches the observed defect.
            current.mode == Mode.Paused && impliedMode == Mode.Online &&
                obs is Observation.Screen && flowObs.flow != Flow.OfferPresented -> {
                armModeResume(current, obs, policy)
            }

            // #1311: the dash-controls sheet can reappear just after a summary ended the dash.
            // Only hints are provisional: a flow that itself implies Online still starts at once.
            // The window gates ARMING only: a standing pending keeps its original since/deadline
            // even when another hint arrives after the post-end window closes.
            current.mode == Mode.Offline && impliedMode == Mode.Online &&
                obs is Observation.Screen && isHintOnly(flowObs, policy) &&
                (current.pendingModeResume != null || withinPostEndWindow(current, obs, policy)) &&
                (current.session == null || current.pendingDestructive?.let {
                    it.kind == DestructiveKind.SESSION_END && it.authoritative
                } == true) -> armModeResume(current, obs, policy)

            // Screen or Notification — authoritative, apply immediately
            else -> {
                val transitioned = applyModeTransition(current, impliedMode, obs, policy)
                // Heal lifecycle when coming Online from Offline (app restart
                // mid-task) — the live path (#715 struck the former Unexpected-
                // transition gate: no ruleset ever declared `outcomes`, so that arm
                // never fired). healActiveLifecycle self-guards: only acts if the
                // flow is a task flow with no active job, so it's safe to call broadly.
                if (current.mode == Mode.Offline && impliedMode == Mode.Online) {
                    healActiveLifecycle(transitioned, obs)
                } else {
                    transitioned
                }
            }
        }

        // #967: stamp the opportunistic ratings snapshot BEFORE the lifecycle gates.
        // updateLifecycle early-returns on `mode == Offline` (idle-anchor/pending clear), and the
        // ratings stamp used to sit AFTER that return — so a ratings observation while the platform
        // was Offline (precisely when a dasher browses their ratings) was parsed and then discarded
        // (fielded 2026-07-30, minutes after #963 shipped: a fully-parsed hub frame left the prior
        // all-null snapshot in place; it had only ever stamped mid-dash). Ratings stamping is
        // observation-driven and mode-independent (#962: opportunistic, display-only — the
        // RatingsSnapshotIsDisplayOnlyTest allowlist covers this site), so it rides ahead of the
        // lifecycle, not inside it.
        val afterRatings = updateRatings(afterMode, flowObs)

        // Update session/job/task lifecycle based on flow changes. #1668: a flow-less frame's inherited
        // lifecycle never clears or replaces a tap-armed end.
        return EndShiftTap.keepThroughInheritedFlow(
            afterRatings, updateLifecycle(sink, afterRatings, prevFlow, nextFlow, flowObs, policy), flowObs,
        )
    }

    // =========================================================================
    // LIFECYCLE MANAGEMENT
    // =========================================================================

    // #1078: `absorbableRetire` and `honoredRetireInstant` live in `SessionEndArm.kt`.

    /**
     * Update session/job/task based on flow transitions.
     */
    private fun updateLifecycle(
        sink: DecisionSink,
        region: PlatformRegion,
        prevFlow: FlowRegion,
        nextFlow: FlowRegion,
        obs: Observation.FlowObservation,
        policy: TransitionPolicy,
    ): PlatformRegion {
        var r = region
        // #438 item 5 (D3): the lifecycle edges below diff THIS region's own acted flow, not the
        // shared global R0 flow — see [actedFlowEdge], the one owner of that derivation.
        val (prev, next) = actedFlowEdge(region, prevFlow, obs)
        r = releaseInterruptedHold(sink, r, next, policy) // #1119 S2: before the summary and Offline returns

        // Authoritative session end: the dash-summary screen. It no longer ends
        // the session on the spot (#431) — one misrecognized frame used to split
        // a live session irrecoverably. Instead it arms (or tightens) a SHORT
        // authoritative grace: a contradicting task-flow frame inside the window
        // cancels (misrecognition), anything else lets it commit at the deadline
        // (GRACE_COMMIT timer or lazy expiry). The summary's parsed fields ride
        // the pending so the deferred DASH_STOP payload keeps full fidelity.
        // Runs before the Offline early-return below because the summary commonly
        // shows AFTER the idle/offline screen, mid-grace.
        if (obs.flow == Flow.SessionEnded && r.session != null) {
            val endFields = obs.parsed as? ParsedFields.SessionEndedFields
            val newDeadline = obs.timestamp + policy.authoritativeGraceMs(r.platform)
            val existing = r.pendingDestructive
            // #1078: the destructive slot holds ONE pending, and this arm used to REPLACE whatever
            // stood in it — so a `TASK_RETIRE` armed seconds earlier (the dropoff screen giving way
            // to the idle map) was silently discarded, and the eventual `endSession` force-stamped a
            // completion the amdt-#5 T3 guard then refused to mint. Absorb instead of discarding —
            // through the ONE predicate both arm sites read ([absorbableRetire]). #1335: a standing
            // whole-job abandon is absorbed the same way ([installSessionEnd]).
            val absorbed = r.absorbableRetire()
            // A fresh end mints its own timer identity; only a tighten of this kind reuses the standing one.
            val standing = existing?.takeIf { it.kind == DestructiveKind.SESSION_END }
                ?: return r.installSessionEnd(
                    since = obs.timestamp, candidate = newDeadline, authoritative = true, endFields = endFields,
                )
            return r.withWakeIdIfDeadlineMoved(standing, WindowStart.Live(obs.timestamp)) { wakeId ->
                // Offline-grace already armed (idle/offline before summary) —
                // tighten to the short window, keep the original `since` (the
                // earliest destructive signal is the honest end time).
                //
                // An already-absorbed retire wins, and its two halves move TOGETHER (round 5) — a
                // `since` from one retire beside a `deadline` from another would be a floor that
                // belongs to neither.
                val keptAbsorbedSince = standing.absorbedRetireSince ?: absorbed?.since
                val keptAbsorbedDeadline = if (standing.absorbedRetireSince != null) {
                    standing.absorbedRetireDeadline
                } else {
                    absorbed?.deadline
                }
                // The tighten may shorten the window — but never below an absorbed pending's own.
                val tightened = minOf(standing.deadline, newDeadline)
                standing.copy(
                    wakeId = wakeId,
                    deadline = absorbedFloor(tightened, keptAbsorbedDeadline, standing.absorbedAbandonDeadline),
                    authoritative = true,
                    endFields = endFields ?: standing.endFields,
                    absorbedRetireSince = keptAbsorbedSince,
                    absorbedRetireDeadline = keptAbsorbedDeadline,
                )
            }
        }
        // #1078 round 3: an unassign INSIDE the window disowns too. The lazy-expiry branch only sees
        // an unassign frame that lands at or past the deadline; one arriving EARLIER falls straight
        // through to the `Mode.Offline` early return below — the summary implied Offline, so
        // `updateTaskLifecycle` (where `abandonActiveTask` lives) is never reached, the absorbed
        // value survives untouched, and the eventual wake fabricates the completion for an order the
        // platform said was abandoned. Same two halves, same owner.
        if (obs.flow == Flow.TaskUnassigned &&
            r.pendingDestructive?.kind == DestructiveKind.SESSION_END &&
            r.pendingDestructive?.absorbedRetireSince != null
        ) {
            r = disownAbsorbedRetire(r, obs.timestamp)
        }
        if (r.mode == Mode.Offline) {
            // Clear the idle anchor and any TASK_RETIRE pending, but PRESERVE a
            // SESSION_END pending — that IS the graced-offline state.
            val keptPending = r.pendingDestructive
                ?.takeIf { it.kind == DestructiveKind.SESSION_END }
            return r.copy(idleEnteredAt = null, pendingDestructive = keptPending)
        }

        // Update session fields from observations. `next` is the flow the read is being made
        // ON — the settle gate parks it with that flow (#1029, see [PendingSessionPay.flow]).
        r = updateSessionFields(sink, r, obs, next, policy, obs.parsed)

        // Accumulate delivery pay when entering PostTask
        if (prev != Flow.PostTask && next == Flow.PostTask) {
            // #1033 review rounds 6–7: the instant this delivery's receipt FIRST appeared. The ONE
            // ownership anchor a late-arriving itemization can be judged against — see
            // [ClosedJobReceipt.receiptSeenAt]. Stamped on the flow EDGE (the same edge that arms the
            // receipt's TASK_RETIRE grace), unconditionally (a frame that fails to parse a receipt
            // still put one on screen) — and ONLY when absent: a re-entry after an offer overlay
            // would otherwise move the cutoff forward and step over an accept that resolved during
            // it. Reset with the job, in [closeReceiptRepriceWindow].
            if (r.jobReceiptAnchors == null) {
                r = r.copy(
                    jobReceiptAnchors = JobReceiptAnchors(
                        jobId = r.activeJob?.jobId,
                        firstEnteredAt = obs.timestamp,
                    ),
                )
            }
            val postFields = obs.parsed as? ParsedFields.PostTaskFields
            r = SessionPaySettleGate.receiptEntry(r, postFields, prev, obs.timestamp)
        }

        // (Ratings stamping moved to stepCore, ahead of this function's early returns — #967.)

        // Job lifecycle
        val held = r.heldWorkFrame // #1119 S2: a store-less hold this frame may release into a link
        r = updateJobLifecycle(sink, r, prev, next, obs, policy)

        // Task lifecycle
        r = updateTaskLifecycle(sink, r, prev, next, obs, policy)
        r = startLinkedWorkAtHeldFrame(held, r)

        // Idle anchor: track when we started waiting for offers
        r = when {
            next == Flow.Idle && r.mode == Mode.Online && r.idleEnteredAt == null ->
                r.copy(idleEnteredAt = obs.timestamp)
            (next != Flow.Idle || r.mode != Mode.Online) && r.idleEnteredAt != null ->
                r.copy(idleEnteredAt = null)
            else -> r
        }

        return r
    }

    private fun updateRatings(region: PlatformRegion, obs: Observation.FlowObservation): PlatformRegion {
        val parsed = obs.parsed as? ParsedFields.RatingsFields ?: return region
        return region.copy(
            ratings = RatingsSnapshot(
                capturedAt = obs.timestamp,
                acceptanceRate = parsed.acceptanceRate,
                completionRate = parsed.completionRate,
                onTimeRate = parsed.onTimeRate,
                customerRating = parsed.customerRating,
                deliveriesLast30Days = parsed.deliveriesLast30Days,
                lifetimeDeliveries = parsed.lifetimeDeliveries,
                originalItemsFoundRate = parsed.originalItemsFoundRate,
                totalItemsFoundRate = parsed.totalItemsFoundRate,
                substitutionIssuesRate = parsed.substitutionIssuesRate,
                itemsWithQualityIssuesRate = parsed.itemsWithQualityIssuesRate,
                itemsWrongOrMissingRate = parsed.itemsWrongOrMissingRate,
                lifetimeShoppingOrders = parsed.lifetimeShoppingOrders,
                overallRatingPoints = parsed.overallRatingPoints,
                tierLabel = parsed.tierLabel,
                qualityRate = parsed.qualityRate,
            ),
        )
    }

    /**
     * #1312's marked-idle abandon may arm only into an empty destructive slot. Preserve an existing
     * pending: replacing it would discard that decision's evidence, deadline and wake identity.
     */
    private fun updateJobLifecycle(
        sink: DecisionSink,
        region: PlatformRegion,
        prevFlowVal: Flow,
        nextFlowVal: Flow,
        obs: Observation.FlowObservation,
        policy: TransitionPolicy,
    ): PlatformRegion {
        // #438 B3: consume THIS region's own accepted-pending-consumption offer on a task flow — the
        // SINGLE mint source (richer than the old accept stash: the owned offer carries full fields +
        // evaluation). The offer was marked accepted-pending-consumption by [stepOffers] when the own
        // flow left offer-presentation with the accept latch set. This one path covers:
        //   - the happy path (offer→task in one step: the survivor is marked AND consumed same-frame);
        //   - the F3 teardown race (the survivor was marked on a prior leave-edge — a
        //     `waiting_for_offer` frame that popped presentation — and is consumed when the task flow
        //     finally arrives).
        // consumeAcceptIntoJob mints fresh / appends an add-on / #596-T2 closes+mints. The trigger is
        // structurally per-region now (the offer lives on this region), so the interim
        // offerBelongsToRegion cross-region guard is gone.
        var current = region
        val accepted = current.pendingOffers.lastOrNull { it.acceptedAt != null }
        if (nextFlowVal.isTaskFlow() && accepted != null) {
            if (!isOfferAcceptExpired(accepted, obs, policy.acceptGraceMs(current.platform))) {
                val consumed = current.copy(pendingOffers = current.pendingOffers.filterNot { it === accepted })
                return consumeAcceptIntoJob(sink, consumed, obs, acceptInputsFromPending(accepted, accepted.acceptedAt))
            }
            // A lapsed survivor is a corpse — clear it INLINE but do NOT early-return; the frame must
            // still process normally (a lost arrivedAt stamp would trip the #615 arrival gate and the
            // job would never close). Fall through with the corpse cleared.
            current = current.copy(pendingOffers = current.pendingOffers.filterNot { it === accepted })
        }

        // #1119 S2: the offer pool's work edge (a link by store, a tie, the store-less hold) — OfferPool.kt.
        poolWorkEdge(sink, current, prevFlowVal, nextFlowVal, obs, policy)?.let { return it }

        // Job start: task flow without active job (recovery, mid-session restart, an accept never
        // seen, or no pooled offer at this store — genuine bare fallback with no economics).
        if (nextFlowVal.isTaskFlow() && current.activeJob == null) return mintBareJob(current, obs)

        // #1312: the marked NEXT flow-bearing frame arms a cancellable whole-job abandon.
        // Bare Idle can be navigation; recognize-only frames leave R0 unchanged. #1335: the mode is the
        // policy-resolved one, the seam every other edge reads, never the raw hint.
        if (prevFlowVal == Flow.TaskUnassigned && nextFlowVal == Flow.Idle &&
            (obs as? Observation.Screen)?.idleSurface == IdleSurface.NO_ORDERS &&
            policy.resolveMode(obs.flow, obs.modeHint) == Mode.Online &&
            current.activeTask == null && current.activeJob != null && current.pendingDestructive == null
        ) {
            return current.withWakeIdIfDeadlineMoved(null, WindowStart.Live(obs.timestamp)) { wakeId ->
                PendingDestructive(
                    kind = DestructiveKind.JOB_ABANDON,
                    since = obs.timestamp,
                    deadline = obs.timestamp + policy.jobAbandonGraceMs(current.platform),
                    armedFromFlow = Flow.TaskUnassigned,
                    wakeId = wakeId,
                )
            }
        }

        // Post-task: keep job alive through PostTask for payout capture
        // Job ends when we leave PostTask for non-task flow
        //
        // #762 D2 accepted residual (adversarial finding 2): on a coarse-only trip a marker-less
        // `task:active` frame BETWEEN post-trip and idle walks the acted flow PostTask → TaskActive
        // → Idle, so this edge never fires (the intermediate next IS a task flow; by the idle frame
        // prev is TaskActive) — and a coarse trip has no activeTask, so no TASK_RETIRE close-out
        // either: the job stays open until session end or the next accept's #596 T2 close+mint.
        // Deliberately NOT closed with a grace here: zero Uber corpus to validate the shape, a
        // wrong close on a stacked job is fabrication, and an open job fails toward absorption —
        // the preferred failure direction. See ADR-0002 amendment 2026-07-15 (residual).
        if (prevFlowVal == Flow.PostTask && !nextFlowVal.isTaskFlow() && nextFlowVal != Flow.PostTask && nextFlowVal != Flow.OfferPresented) {
            return completeActiveJob(sink, current, obs.timestamp)
        }

        return current
    }
}

// #596/#749: `isJobPhysicallyComplete` (the strict arm + the per-customer coverage arm) lives in
// `JobCompleteness.kt` — moved out of this file because it grew past the #237 size ceiling. Both
// call sites (T1 `retireActiveTask`, T2 `consumeAcceptIntoJob`) call the same `internal` predicate.

// =========================================================================
// FLOW EXTENSION HELPERS
// =========================================================================

// #762 D2: [Flow.TaskActive] IS a task flow (so an accept consumes into a job) but is DELIBERATELY
// phase-less — [toTaskPhase]/[toTaskSubFlow] return null for it. Every phase/subflow consumer
// already guards `toTaskPhase() ?: return`/`toTaskSubFlow() ?: return`, so a `task:active`
// observation never mints, displaces, or resumes a task (verified: TaskLifecycle.kt:52-53 and
// healActiveLifecycle both early-return on the null phase). Retire semantics, precisely: a
// `task:active` frame BETWEEN phased task flows is not a "left the task family" edge (arms
// nothing), and an interposed `task:active` frame neither cancels nor early-commits a pending
// TASK_RETIRE (the null-phase early-return happens before the same-phase update's grace clear) —
// but leaving `task:active` TO a non-task flow (e.g. idle) still arms the normal retire grace,
// exactly as leaving any task flow does. See the enum KDoc + ADR-0002 amendment 2026-07-15.
internal fun Flow.isTaskFlow(): Boolean = this in setOf(
    Flow.TaskPickupNavigation,
    Flow.TaskPickupArrived,
    Flow.TaskDropoffNavigation,
    Flow.TaskDropoffArrived,
    Flow.TaskActive,
)

internal fun Flow.toTaskPhase(): TaskPhase? = when (this) {
    Flow.TaskPickupNavigation, Flow.TaskPickupArrived -> TaskPhase.PICKUP
    Flow.TaskDropoffNavigation, Flow.TaskDropoffArrived -> TaskPhase.DROPOFF
    // TaskActive is phase-less by design → null (structurally inert to task lineage).
    else -> null
}

internal fun Flow.toTaskSubFlow(): TaskSubFlow? = when (this) {
    Flow.TaskPickupNavigation, Flow.TaskDropoffNavigation -> TaskSubFlow.NAVIGATION
    Flow.TaskPickupArrived, Flow.TaskDropoffArrived -> TaskSubFlow.ARRIVED
    else -> null
}
