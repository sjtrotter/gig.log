package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.evaluation.ArrivalCorrection
import cloud.trotter.log.gig.domain.state.PickupActivity
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingDestructive
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.StoreNameMatch
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import cloud.trotter.log.gig.domain.state.UNKNOWN_STORE

/**
 * The per-task lifecycle arm ([updateTaskLifecycle]), extracted from [PlatformRegionStepper] (#761 —
 * the #237 file-ceiling residue; [OfferLifecycle] / [JobAcceptFlow] are the same-package #718
 * precedent). A pure move, no logic change: it stays an `internal` extension on
 * [PlatformRegionStepper] — called by `updateLifecycle` and sharing [PlatformRegionStepper.mintId],
 * `abandonActiveTask` ([TaskLineage]), and `maybeSwapMisboundPickup` ([JobAcceptFlow]) via the
 * implicit receiver, plus [PlatformRegionStepper.MAX_RECENT_TASKS] (explicitly qualified — an
 * extension cannot see companion scope).
 *
 * `mintId` and the step itself stay in `PlatformRegionStepper.kt`; the mode arms live in
 * `ModeTransitions.kt`, `completeActiveJob`, `retireActiveTask` and `endSession` in `JobTeardown.kt`,
 * and the lineage family in the sibling `TaskLineage.kt`.
 */
/**
 * #1698: an own phase-less task screen (`task:active`, Uber's on-job view) is work on screen, so it cancels a standing
 * `SESSION_END` as a phased task frame's update does (#431); without this an authoritative end outlived the work.
 * A pending `TASK_RETIRE` is untouched: an interposed `task:active` frame still neither cancels nor commits it (#762).
 */
private fun phaseLessWorkCancelsShiftEnd(region: PlatformRegion, obs: Observation.FlowObservation): PlatformRegion =
    if (obs is Observation.Screen && obs.flow?.isTaskFlow() == true &&
        region.pendingDestructive?.kind == DestructiveKind.SESSION_END
    ) region.copy(pendingDestructive = null) else region

internal fun PlatformRegionStepper.updateTaskLifecycle(
    sink: DecisionSink,
    region: PlatformRegion,
    prevFlowVal: Flow,
    nextFlowVal: Flow,
    obs: Observation.FlowObservation,
    policy: TransitionPolicy,
): PlatformRegion {
    val parsed = obs.parsed

    // #736: the platform's own authoritative statement that the dasher UNASSIGNED the order
    // (task:unassigned). Not a task flow — an inline (ungraced) abandon of the active task. A
    // grace is wrong here: the anchor is a single-purpose platform sentence (no misrecognition
    // flap to debounce), and a grace would let a legitimate "continue to your next stop" frame
    // inside the window cancel the pending and stamp completedAt — re-creating the fabrication.
    // Self-heal (the resume copy sites clear unassignedAt) covers a genuine misread — but ONLY
    // while the job stayed OPEN (the multi-dropoff / no-hash arms); after a single-order abandon
    // the job closes and a later same-order frame mints a NEW jobId the resume lookup can't reach.
    // Documented residual (#736 review), not widened here.
    if (nextFlowVal == Flow.TaskUnassigned) {
        return abandonActiveTask(sink, region, obs.timestamp, prevFlowVal)
    }

    // Task flow → create or update active task
    if (nextFlowVal.isTaskFlow()) {
        val taskPhase = nextFlowVal.toTaskPhase() ?: return phaseLessWorkCancelsShiftEnd(region, obs)
        val taskSubFlow = nextFlowVal.toTaskSubFlow() ?: return region
        val taskFields = parsed as? ParsedFields.TaskFields

        val currentTask = region.activeTask
        val jobId = region.activeJob?.jobId ?: return region
        // #1315: grace may already have retired the pickup before this dropoff frame.
        // Confirm its arrived lineage on every dropoff activation, even without a displacement.
        val recentTasks = if (taskPhase == TaskPhase.DROPOFF) {
            confirmJobPickups(region.recentTasks, jobId, obs.timestamp)
        } else region.recentTasks

        // Phase/subflow change → new task or update.
        //
        // Stacked-pickup transition: same PICKUP phase, but the platform has
        // routed us from a confirmed-arrived store back to navigation toward
        // a different store. Treat as a new task so the second pickup gets
        // its own taskId, its own odometer leg, and its own flow-card.
        //
        // Three signals combined for robustness: we must have already
        // arrived at the previous store (or be returning to an unconfirmed visit); the new screen must be a
        // navigation/pre-arrival (subflow=NAVIGATION); and the parsed
        // storeName must be a different, non-Unknown name. Any single
        // signal alone is vulnerable to parser flakiness (notably the
        // pickup_arrival storeName parser, which picks the wrong
        // instructions_title on multi-node screens — see the field-test
        // 2026-05-17 Chili's capture).
        val isStackedPickupTransition = currentTask != null &&
            currentTask.phase == TaskPhase.PICKUP &&
            taskPhase == TaskPhase.PICKUP &&
            (currentTask.arrivedAt != null || region.recentTasks.any {
                // #1315: A→B→A may return before arrival at B; preserve A's displaced identity.
                it.jobId == jobId && it.phase == TaskPhase.PICKUP && it.confirmedAt == null &&
                    it.storeName != null && it.storeName == taskFields?.storeName
            }) &&
            taskSubFlow == TaskSubFlow.NAVIGATION &&
            taskFields?.storeName != null &&
            !taskFields.storeName.equals(UNKNOWN_STORE, ignoreCase = true) &&
            taskFields.storeName != currentTask.storeName

        // #1331: the screen names, by exact store chain, the one other pickup of this job while the
        // active pickup holds its own visit. Moving between two correctly attributed pickups is a
        // stacked transition at any subflow, arrived or not: displace the active pickup with its data
        // and activate (or resume) that sibling. The D4a swap below is only for misattributed data.
        val chainSibling = chainSiblingPickup(region, currentTask, taskPhase, taskFields)

        // Stacked-dropoff transition: symmetric to the pickup case but keyed
        // on customerAddressHash — arrived or tapped completion at one customer, now navigating to
        // a different one. Lets back-to-back dropoffs mint distinctly even if
        // no post:task is observed between them.
        val isStackedDropoffTransition = currentTask != null &&
            currentTask.phase == TaskPhase.DROPOFF &&
            taskPhase == TaskPhase.DROPOFF &&
            (currentTask.arrivedAt != null || currentTask.completionStepsAt != null) &&
            taskSubFlow == TaskSubFlow.NAVIGATION &&
            // #565: a stacked transition means "arrived at customer A, now navigating to a
            // DIFFERENT customer B" — which is only possible if the active task ALREADY HAD a
            // customer. A null→present customer is the FIRST resolution of a customer-TBD
            // placeholder dropoff (#503 slice 3), not a transition to a new drop. Without this
            // guard, the customer-bearing frame that finally resolves an active, customer-less
            // placeholder (a genuine handoff screen activated it customer-less first) was treated
            // as a stacked transition and fell through to a FRESH mint — orphaning the placeholder
            // as a dead customer-less husk and re-minting the card (06-21 Walgreens noon: task-11
            // placeholder → spurious task-13). A present prior customer keeps real stacks distinct.
            currentTask.customerNameHash != null &&
            taskFields?.customerAddressHash != null &&
            taskFields.customerAddressHash != currentTask.customerAddressHash &&
            // #498 task-path: only a genuinely DIFFERENT customer starts a new stacked dropoff —
            // gate on the stable customer NAME hash, not just the address. An unstable dropoff
            // address parse split one physical drop into two tasks on 06-17 (task-39/-40 carried
            // the same name hash f5b3497a but different address hashes). A present, changed name
            // is required; a null/unchanged name is the same customer, so update, don't re-mint.
            taskFields.customerNameHash != null &&
            taskFields.customerNameHash != currentTask.customerNameHash

        if (currentTask == null ||
            currentTask.phase != taskPhase ||
            isStackedPickupTransition ||
            chainSibling != null ||
            isStackedDropoffTransition
        ) {
            // A pending retire's first signal remains the honest completion time (#431);
            // confirmation records this edge's observation timestamp independently.
            val retireSince = region.pendingDestructive
                ?.takeIf { it.kind == DestructiveKind.TASK_RETIRE }?.since
            val confirmsPickups = currentTask?.phase == TaskPhase.PICKUP && taskPhase == TaskPhase.DROPOFF
            val displaced = currentTask?.copy(
                completedAt = retireSince ?: obs.timestamp,
                confirmedAt = if (confirmsPickups) obs.timestamp else currentTask.confirmedAt,
            )
            // Pickup→pickup only stamps completedAt, not confirmation.
            val displacedRecent = recentTasks + listOfNotNull(displaced)
            // #1493: a dropoff the next task screen displaces is the shadow's second delivery edge (DEBUG only;
            // nothing reads it). A non-dropoff displacement logs nothing.
            displaced?.let {
                val at = it.completedAt ?: obs.timestamp
                OfferCreditShadow.logRetire(region.activeJob, recentTasks, it, at, OfferCreditShadow.Edge.DISPLACED)
            }

            // #503 slice 2/3b-2: returning to a prior subtask of this job (A→B→A, or back to a
            // store after an offer interlude that retired the task) RESUMES its identity instead
            // of re-minting. The single activeTask slot loses identity on every phase switch; the
            // Job's task lineage in recentTasks lets us restore it.
            //
            // Dropoff is re-matched on the STABLE customer-NAME hash, NOT the address (#498:
            // dropoff addresses drift between frames, so an address key split one physical drop
            // into two). This runs even under a stacked-dropoff transition, so returning to an
            // earlier stacked drop routes to it instead of minting a duplicate. Pickup re-matches
            // by store; a displaced but unconfirmed pickup can resume even across a stacked
            // pickup transition (A→B→A mid-shop). Confirmation, not displacement, closes that visit.
            // #1315: an open same-store placeholder means the earlier visit was confirmed or
            // abandoned; skip resume entirely and resolve onto that placeholder below. An
            // unconfirmed, un-abandoned visit folds the add-on without minting a placeholder,
            // so A→B→A mid-shop still resumes its original identity.
            val resumable = when {
                taskPhase == TaskPhase.DROPOFF && taskFields?.customerNameHash != null ->
                    region.recentTasks.lastOrNull {
                        it.jobId == jobId && it.phase == TaskPhase.DROPOFF &&
                            it.customerNameHash == taskFields.customerNameHash
                    }
                // #1331: a displaced chain sibling resumes by id (its store string may differ by a qualifier).
                taskPhase == TaskPhase.PICKUP && chainSibling != null ->
                    region.recentTasks.lastOrNull { it.taskId == chainSibling.taskId }
                taskPhase == TaskPhase.PICKUP -> {
                    val openPickupForStore = pickupMatchingStoreHint(
                        region.activeJob?.tasks.orEmpty().filter {
                            it.phase == TaskPhase.PICKUP && it.storeName == null &&
                                it.confirmedAt == null && it.unassignedAt == null
                        },
                        taskFields?.storeName,
                    )
                    if (openPickupForStore != null) null else region.recentTasks.lastOrNull {
                        it.jobId == jobId && it.phase == TaskPhase.PICKUP &&
                            it.storeName != null && it.storeName == taskFields?.storeName &&
                            (it.confirmedAt == null || !isStackedPickupTransition)
                    }
                }
                else -> null
            }

            if (resumable != null) {
                val justArrived = taskSubFlow == TaskSubFlow.ARRIVED && resumable.arrivedAt == null
                return region.copy(
                    activeTask = resumable.copy(
                        subPhase = taskSubFlow,
                        completedAt = null,
                        // #736 resume self-heal: a genuine same-order frame reactivating a task
                        // that a misread had marked abandoned clears the unassign marker.
                        unassignedAt = null,
                        storeName = taskFields?.storeName ?: resumable.storeName,
                        storeAddress = taskFields?.storeAddress ?: resumable.storeAddress,
                        customerNameHash = taskFields?.customerNameHash ?: resumable.customerNameHash,
                        customerAddressHash = taskFields?.customerAddressHash ?: resumable.customerAddressHash,
                        deadlineMillis = taskFields?.deadline?.time ?: resumable.deadlineMillis,
                        activity = taskFields?.activity ?: resumable.activity,
                        itemsRemaining = taskFields?.itemsRemaining ?: resumable.itemsRemaining,
                        itemsShopped = taskFields?.itemsShopped ?: resumable.itemsShopped,
                        redCardTotal = taskFields?.redCardTotal ?: resumable.redCardTotal,
                        arrivedAt = if (justArrived) obs.timestamp else resumable.arrivedAt,
                    ).clearWitnessIfNavigatedAway(obs, taskPhase, taskSubFlow),
                    recentTasks = displacedRecent.filterNot { it.taskId == resumable.taskId }.takeLast(PlatformRegionStepper.MAX_RECENT_TASKS),
                    pendingDestructive = null,
                )
            }

            // #526 D3: resolve a pickup screen onto a pre-created (offer-spawned) PICKUP
            // placeholder of this job instead of minting — the symmetric counterpart to the
            // dropoff resolution below. Store hints are unreliable, so the priority is:
            //   1. exact case-insensitive hint match,
            //   2. D3a: StoreNameMatch.bestMatch (>=1 shared leading token — the same SSOT
            //      reconcileDropoffStore uses), so a noisy/null store doesn't blind-bind in
            //      offset order,
            //   3. next open placeholder in offset order.
            // "Open" = storeName not yet resolved, not completed/unassigned, not the current/displaced task.
            // A wrong bind can be repaired later without re-minting via the swap guard (D4a below).
            val expectedPickup = if (taskPhase == TaskPhase.PICKUP) {
                val displacedIds = region.recentTasks.mapTo(HashSet()) { it.taskId }
                val openPickups = region.activeJob?.tasks.orEmpty().filter { p ->
                    p.phase == TaskPhase.PICKUP &&
                        p.storeName == null &&
                        p.completedAt == null &&
                        p.unassignedAt == null &&
                        p.taskId != currentTask?.taskId &&
                        p.taskId !in displacedIds
                }
                // #526 FIX3b: tier 3 (next-open) binds ONLY when there is exactly ONE open
                // placeholder. With ≥2 open and no parsed/matched store, a blind first-open bind
                // guesses the wrong order — fall through to a fresh mint (master behavior); a
                // later frame carrying a real store can hint-match the right placeholder.
                openPickups.firstOrNull { it.taskId == chainSibling?.taskId }
                    ?: pickupMatchingStoreHint(openPickups, taskFields?.storeName) ?: openPickups.singleOrNull()
            } else null

            if (expectedPickup != null) {
                val justArrived = taskSubFlow == TaskSubFlow.ARRIVED && expectedPickup.arrivedAt == null
                return region.copy(
                    activeTask = expectedPickup.copy(
                        subPhase = taskSubFlow,
                        storeName = taskFields?.storeName ?: expectedPickup.storeName,
                        storeAddress = taskFields?.storeAddress ?: expectedPickup.storeAddress,
                        customerNameHash = taskFields?.customerNameHash ?: expectedPickup.customerNameHash,
                        customerAddressHash = taskFields?.customerAddressHash ?: expectedPickup.customerAddressHash,
                        deadlineMillis = taskFields?.deadline?.time ?: expectedPickup.deadlineMillis,
                        activity = taskFields?.activity,
                        itemsRemaining = taskFields?.itemsRemaining,
                        itemsShopped = taskFields?.itemsShopped,
                        redCardTotal = taskFields?.redCardTotal,
                        startedAt = obs.timestamp,
                        arrivedAt = if (justArrived) obs.timestamp else expectedPickup.arrivedAt,
                    ),
                    recentTasks = displacedRecent.takeLast(PlatformRegionStepper.MAX_RECENT_TASKS),
                    pendingDestructive = null,
                )
            }

            // #503 slice 3: resolve onto a pre-created (offer-spawned, customer-TBD) dropoff
            // subtask of this job instead of minting a fresh dropoff — the dropoff screen
            // RESOLVES the customer onto the subtask the offer created at accept. Fixes the
            // premature "Customer" card / phantom drops (a dropoff that exists before its
            // customer is known).
            val expectedDropoff = if (taskPhase == TaskPhase.DROPOFF) {
                val displacedIds = region.recentTasks.mapTo(HashSet()) { it.taskId }
                region.activeJob?.tasks?.firstOrNull { pending ->
                    pending.phase == TaskPhase.DROPOFF &&
                        pending.customerNameHash == null &&
                        pending.completedAt == null &&
                        pending.taskId != currentTask?.taskId &&
                        pending.taskId !in displacedIds
                }
            } else null

            if (expectedDropoff != null) {
                val justArrived = taskSubFlow == TaskSubFlow.ARRIVED && expectedDropoff.arrivedAt == null
                return region.copy(
                    activeTask = expectedDropoff.copy(
                        subPhase = taskSubFlow,
                        storeName = taskFields?.storeName ?: expectedDropoff.storeName,
                        storeAddress = taskFields?.storeAddress ?: expectedDropoff.storeAddress,
                        customerNameHash = taskFields?.customerNameHash,
                        customerAddressHash = taskFields?.customerAddressHash,
                        deadlineMillis = taskFields?.deadline?.time ?: expectedDropoff.deadlineMillis,
                        activity = taskFields?.activity,
                        itemsRemaining = taskFields?.itemsRemaining,
                        itemsShopped = taskFields?.itemsShopped,
                        redCardTotal = taskFields?.redCardTotal,
                        startedAt = obs.timestamp,
                        arrivedAt = if (justArrived) obs.timestamp else expectedDropoff.arrivedAt,
                    ),
                    recentTasks = displacedRecent.takeLast(PlatformRegionStepper.MAX_RECENT_TASKS),
                    pendingDestructive = null,
                )
            }

            // #498 phantom-dropoff guard: a transition INTO a dropoff that carries no
            // customer identity at all (no name hash AND no address hash) is a transient
            // confirmation/geofence/arriving screen — dropoff_completed_confirm,
            // dropoff_geofence_warning, nav_arriving — whose flow is task:dropoff:* but
            // which parses no customer. It is NOT a distinct delivery. Minting a fresh
            // dropoff here produced the "the customer" phantom: an identity-less dropoff
            // that immediately completed (06-17 captures: task-9 on a single H-E-B order,
            // task-13, and task-38 on the Jim's stack — the only cn==null && ca==null
            // dropoffs in the whole session; every real dropoff carried a customer hash).
            // Keep the current task; the customer-bearing dropoff_navigation/pre_arrival
            // frame that follows transitions properly (it just resolves identity first).
            // Resume and resolve-onto-placeholder above are unaffected — both reuse an
            // existing task; this only suppresses the fall-through NEW mint.
            if (taskPhase == TaskPhase.DROPOFF &&
                taskFields?.customerNameHash == null &&
                taskFields?.customerAddressHash == null
            ) {
                return region.copy(recentTasks = recentTasks)
            }

            // Fresh mint shares the same displaced copy and confirmation sweep as resolution/resume.
            return region.copy(
                activeTask = Task(
                    taskId = mintId("task", region, obs),
                    jobId = jobId,
                    phase = taskPhase,
                    subPhase = taskSubFlow,
                    // #526: a newly-minted task takes its store from its OWN frame; only inherit
                    // the displaced task's store on a SAME-phase mint (e.g. a stacked-pickup
                    // parser flicker). A cross-phase mint (pickup→dropoff) must NOT inherit — the
                    // dropoff screen carries its own store (`Target (02426)`), and inheriting the
                    // pickup's store mislabelled a multi-store stack's drop (06-19 Target+Maple).
                    // A dropoff with no store frame yet stays null and fills in on its own later
                    // dropoff_pre_arrival frame via the same-phase update path below.
                    storeName = taskFields?.storeName
                        ?: currentTask?.storeName?.takeIf { currentTask.phase == taskPhase },
                    storeAddress = taskFields?.storeAddress
                        ?: currentTask?.storeAddress?.takeIf { currentTask.phase == taskPhase },
                    customerNameHash = taskFields?.customerNameHash,
                    customerAddressHash = taskFields?.customerAddressHash,
                    deadlineMillis = taskFields?.deadline?.time,
                    activity = taskFields?.activity,
                    itemsRemaining = taskFields?.itemsRemaining,
                    itemsShopped = taskFields?.itemsShopped,
                    redCardTotal = taskFields?.redCardTotal,
                    startedAt = obs.timestamp,
                    arrivedAt = if (taskSubFlow == TaskSubFlow.ARRIVED) obs.timestamp else null,
                ),
                recentTasks = displacedRecent.takeLast(PlatformRegionStepper.MAX_RECENT_TASKS),
                pendingDestructive = null,
                mintCounter = region.mintCounter + 1,
            )
        }

        // Same phase — update fields.
        //
        // #526 D4a: swap-on-divergence guard. Before accumulating this frame, check whether the
        // active PICKUP's parsed store demonstrably belongs to a DIFFERENT open pickup placeholder
        // — its store's normalized chain equals exactly ONE other open slot's hint chain and not its
        // own (#1331), or it bestMatches exactly one other hint (>=1 shared leading token) while
        // sharing 0 leading tokens with the active task's own hint. That means the
        // accumulation is sitting on the wrong order slot: move it onto the correctly-hinted slot
        // without re-minting (the swap primitive keeps both taskIds stable) and continue on the
        // now-correct slot. Conservative — a unique match with a clean divergence only;
        // ambiguous → no swap. Both tasks are OPEN (the active task by definition; the guard
        // requires the other slot open too — the D4 lifecycle contract).
        val (baseJob, baseTask) = maybeSwapMisboundPickup(region, currentTask, taskPhase, taskFields)
        val justArrived = taskSubFlow == TaskSubFlow.ARRIVED && baseTask.arrivedAt == null
        return region.copy(
            activeJob = baseJob,
            activeTask = baseTask.copy(
                subPhase = taskSubFlow,
                // #736 resume self-heal (defensive twin of the resume path): a live task frame
                // clears any stale unassign marker.
                unassignedAt = null,
                storeName = taskFields?.storeName ?: baseTask.storeName,
                storeAddress = taskFields?.storeAddress ?: baseTask.storeAddress,
                customerNameHash = taskFields?.customerNameHash ?: baseTask.customerNameHash,
                customerAddressHash = taskFields?.customerAddressHash ?: baseTask.customerAddressHash,
                deadlineMillis = taskFields?.deadline?.time ?: baseTask.deadlineMillis,
                activity = taskFields?.activity ?: baseTask.activity,
                itemsRemaining = taskFields?.itemsRemaining ?: baseTask.itemsRemaining,
                itemsShopped = taskFields?.itemsShopped ?: baseTask.itemsShopped,
                redCardTotal = taskFields?.redCardTotal ?: baseTask.redCardTotal,
                arrivedAt = if (justArrived) obs.timestamp else baseTask.arrivedAt,
            ).clearWitnessIfNavigatedAway(obs, taskPhase, taskSubFlow),
            recentTasks = recentTasks,
            pendingDestructive = null,
        )
    }

    // PostTask → the receipt is authoritative for "this task is done", but
    // it no longer completes the task on the spot (#431 pt 2): one
    // misrecognized receipt frame mid-dropoff used to retire the live task
    // irrecoverably. Arm (or tighten) a SHORT authoritative TASK_RETIRE
    // grace instead — a contradicting task-flow frame inside the window
    // cancels it (misrecognition flap), expiry commits via the GRACE_COMMIT
    // timer / lazy expiry, and a stacked next-task frame commits it inline
    // at mint (above). Replacing a pending SESSION_END here preserves the
    // pre-#431 contract that a receipt-with-active-task reads as "still
    // dashing" (single-slot pending — noted on the issue).
    val postTask = region.activeTask
    if (nextFlowVal == Flow.PostTask && postTask != null) {
        // #1033 layer 1: a COLLAPSED receipt (`parsedPay == null`) states a total and nothing else,
        // so a completion committed off one is priced by the #691 OFFER_PAY estimate rather than by
        // the receipt. Give that shape — and ONLY that shape — the longer
        // [TransitionPolicy.receiptExpandGraceMs] so the expansion (dasher tap or the app's own
        // EXPAND_EARNINGS tap) has time to land in `lastPostTaskFields` before the commit reads it.
        // An EXPANDED frame keeps the 2.5 s authoritative window and, via the `minOf` below, TIGHTENS
        // a collapsed frame's wider deadline the moment it arrives — so the itemized path is
        // unchanged and a receipt that never expands costs at most the extra window. A PostTask frame
        // whose parse is not a receipt at all (`ParsedFields.None`) is not evidence of a collapsed
        // receipt and keeps the authoritative window (fail toward the pre-#1033 timing).
        val armingReceipt = obs.parsed as? ParsedFields.PostTaskFields
        val graceMs = if (armingReceipt != null && armingReceipt.parsedPay == null) {
            policy.receiptExpandGraceMs(region.platform)
        } else {
            policy.authoritativeGraceMs(region.platform)
        }
        val newDeadline = obs.timestamp + graceMs
        val existing = region.pendingDestructive
        // A receipt may tighten a retire, but replaces any other destructive kind.
        val tightened = existing?.takeIf { it.kind == DestructiveKind.TASK_RETIRE }
        return region.withWakeIdIfDeadlineMoved(tightened, WindowStart.Live(obs.timestamp)) { wakeId ->
            if (existing?.kind == DestructiveKind.TASK_RETIRE) {
                // Already armed (idle-grace, or an earlier receipt frame) —
                // tighten to the short window; the earliest destructive signal
                // stays the honest completion time. The receipt is an authoritative
                // completion, so re-anchor the provenance to PostTask (#596): a drop
                // finished at a real receipt is closeable even if an earlier
                // offer-deliberation had armed the original retire.
                existing.copy(
                    wakeId = wakeId,
                    deadline = minOf(existing.deadline, newDeadline),
                    authoritative = true,
                    armedFromFlow = Flow.PostTask,
                )
            } else {
                PendingDestructive(
                    kind = DestructiveKind.TASK_RETIRE,
                    since = obs.timestamp,
                    wakeId = wakeId,
                    deadline = newDeadline,
                    authoritative = true,
                    armedFromFlow = Flow.PostTask,
                )
            }
        }
    }

    // #1777: the card this retire was armed for is still up, so the leave-grace restarts from this frame. `since`
    // keeps the honest leave time; the moved deadline mints a new WakeId, so the earlier timer's fire is inert.
    region.pendingDestructive?.takeIf { it.heldByOfferCard(obs) }?.let { held ->
        return region.withWakeIdIfDeadlineMoved(held, WindowStart.Live(obs.timestamp)) { wakeId ->
            held.copy(
                wakeId = wakeId,
                deadline = maxOf(held.deadline, obs.timestamp + policy.gracePeriodMs(region.platform)),
            )
        }
    }

    // Leaving a task flow to idle/offer while online → do NOT retire the task
    // immediately. A transient idle (an informational screen, or the idle map
    // flashing before the delivery summary) must not forget the active task.
    // Arm a grace deadline; returning to a task flow cancels it (above), and a
    // sustained idle past the window retires the task lazily in step().
    if (prevFlowVal.isTaskFlow() && !nextFlowVal.isTaskFlow() && nextFlowVal != Flow.PostTask) {
        if (region.activeTask != null && region.pendingDestructive == null) {
            // #1054 round 6: `existing` is null on this branch (guarded above), so this always
            // mints — routed through the same installer so there is ONE way a destructive pending
            // reaches a region.
            return region.withWakeIdIfDeadlineMoved(
                prev = null,
                start = WindowStart.Live(obs.timestamp),
            ) { wakeId ->
                PendingDestructive(
                    kind = DestructiveKind.TASK_RETIRE,
                    since = obs.timestamp,
                    // Through the injected policy (#406/#438 item 6): per-platform grace.
                    deadline = obs.timestamp + policy.gracePeriodMs(region.platform),
                    // #596: record where the task was left FOR. A retire armed by the dasher
                    // deliberating on a mid-route add-on offer (`OfferPresented`) must NOT let
                    // T1/T2 close-out fire on the still-undelivered final drop; an idle/waiting
                    // arm (`Idle`) is a genuine receipt-skip and IS closeable.
                    armedFromFlow = nextFlowVal,
                    wakeId = wakeId,
                )
            }
        }
    }

    return region
}

/**
 * #1777: [obs] is another frame of the offer card this `TASK_RETIRE` was armed for (#596 provenance), so the card
 * has not left yet. [updateTaskLifecycle] moves the deadline on such a frame, and the stepper's lazy expiry skips it,
 * so an add-on read for longer than the grace does not retire (or confirm) the task under it. A screen frame only:
 * a flow-less observation inherits the acted flow and shows nothing. Once the card leaves, the grace runs as before.
 */
internal fun PendingDestructive.heldByOfferCard(obs: Observation): Boolean =
    kind == DestructiveKind.TASK_RETIRE && armedFromFlow == Flow.OfferPresented &&
        obs is Observation.Screen && obs.flow == Flow.OfferPresented

/**
 * #823 Phase 2: called once after task reconciliation, so activation, resume and same-phase
 * updates all see the freshly absorbed shopping activity. Counts always come from THIS frame,
 * never the task's accumulated progress fields. Pure and latched for this job's arrival.
 */
internal fun requestArrivalEstimate(region: PlatformRegion, obs: Observation): PlatformRegion {
    if (obs !is Observation.FlowObservation || obs.flow != Flow.TaskPickupArrived) return region
    val fields = obs.parsed as? ParsedFields.TaskFields ?: return region
    val task = region.activeTask ?: return region
    // Astra review: the activity must come from THIS frame — a frame with the pair but no activity (a borrowed,
    // accumulated SHOPPING on the task) must not consume the one-shot latch.
    if (task.phase != TaskPhase.PICKUP || fields.activity != PickupActivity.SHOPPING) return region
    val job = region.activeJob ?: return region
    if (job.arrivalEstimateRequestedAt != null || !ArrivalCorrection.isEligible(job)) return region
    val observed = ArrivalCorrection.observedItems(fields) ?: return region
    return region.copy(activeJob = job.copy(
        arrivalEstimateRequestedAt = obs.timestamp,
        arrivalEstimateObservedItems = observed,
    ))
}

/** Shared store-hint tiers for pickup resume eligibility and placeholder resolution (#1315). */
private fun pickupMatchingStoreHint(pickups: List<Task>, storeName: String?): Task? {
    val screenStore = storeName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    pickups.firstOrNull { it.expectedStoreHint?.equals(screenStore, ignoreCase = true) == true }
        ?.let { return it }
    val best = StoreNameMatch.bestMatch(pickups.mapNotNull { it.expectedStoreHint }, screenStore)
        ?: return null
    return pickups.firstOrNull { it.expectedStoreHint == best }
}

/** #1315: state twin of the pickup-confirm sweep; preserve prior edges and exclude abandoned pickups. */
private fun confirmJobPickups(recentTasks: List<Task>, jobId: String, at: Long): List<Task> =
    recentTasks.map { task ->
        if (task.jobId == jobId && task.phase == TaskPhase.PICKUP && task.arrivedAt != null &&
            task.unassignedAt == null && task.confirmedAt == null
        ) task.copy(confirmedAt = at) else task
    }

/** #1315: the same tapped screen keeps its witness; navigation elsewhere clears it, even on resume. */
private fun Task.clearWitnessIfNavigatedAway(
    obs: Observation.FlowObservation,
    taskPhase: TaskPhase,
    taskSubFlow: TaskSubFlow,
): Task {
    // Flowless observations inherit the acted flow, so require an observed navigation flow.
    // Missing screen context (legacy snapshot / unprimed click) clears on any navigation frame.
    val navigatedAway = taskPhase == TaskPhase.DROPOFF && taskSubFlow == TaskSubFlow.NAVIGATION &&
        obs.flow == Flow.TaskDropoffNavigation && completionStepsAt != null &&
        obs.ruleId != completionStepsScreen
    return if (navigatedAway) copy(completionStepsAt = null, completionStepsScreen = null) else this
}
