package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.RegionDecisions
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayAttributedPayload
import cloud.trotter.log.gig.domain.model.event.payload.JobOfferPayLine
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TransitionTrigger
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.DropPayApportioner
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.OfferPayFallback
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.ReceiptCoverage
import cloud.trotter.log.gig.domain.state.ReceiptScope
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.isAccountableDropoff
import timber.log.Timber

/**
 * #240 (also folds the #438 B3/#518/#526/#528/#596/#653/#691 history) — the DELIVERY_COMPLETED
 * mint, extracted from [EffectMap] as its own file: it is the single densest concern in the old
 * ~1450-line [EffectMap.kt] (the PostTask-exit mint + the #596 receipt-skip close-out, plus the
 * #528 per-drop pay-apportionment and #691 offer-pay-estimate helpers only this mint uses), so it
 * gets its own file rather than folding into [TaskEffects.kt]'s pickup/dropoff nav lifecycle.
 * `internal`/`private` extensions on [EffectMap] (mirroring the [OfferEffects]/[JobAcceptFlow]
 * precedent) for direct access to [EffectMap.logEffect] and [EffectMap.triggerOverrideEffects]
 * (both widened `private` → `internal` on [EffectMap] for this split). Pure move: no behavior
 * change. Calls [EffectMap.pickupConfirmSweepEffects] (owned by TaskEffects.kt) from the #596
 * close-out to confirm a job that closed without ever reaching a dropoff.
 */
internal fun EffectMap.diffDeliveryCompletion(
    p: PlatformRegion,
    next: PlatformRegion,
    actedPrevFlow: Flow,
    actedNextFlow: Flow,
    obs: Observation,
    decisions: RegionDecisions,
): List<AppEffect> = buildList {
    // Delivery completed: THIS region's own acted flow leaving PostTask for a non-PostTask
    // flow (#438 item 5 — was the global `prevFlow.flow`/`nextFlow.flow`, which fired this
    // block for every platform whenever ANY platform's frame moved R0 off PostTask). The
    // per-region diff means a non-observing region (p === next → actedPrev == actedNext)
    // never sees the exit, and a foreign platform's frame can't drive this completion. The
    // downstream `completedTask` job-scoping (#518, below) still defends the same-platform
    // cross-JOB leak, which B1 does not obviate.
    // Task ids the PostTask-exit block emits a DELIVERY_COMPLETED for this step — the #596
    // close-out block below must NOT re-emit them (dual-mint exclusivity, amdt #2).
    val emittedThisStep = mutableSetOf<String>()
    if (actedPrevFlow == Flow.PostTask && actedNextFlow != Flow.PostTask) {
        val taskCompletedOverride = triggerOverrideEffects(obs, TransitionTrigger.TASK_COMPLETED)
        if (taskCompletedOverride != null) {
            addAll(taskCompletedOverride)
        } else {
            // This exit completes the predecessor's task, including an end-A + start-B step.
            val jobSession = closingSession(p, next)
            val sessionId = jobSession?.sessionId
            // #1078 round 4: WHICH task this exit mints is [exitMintCandidate]'s answer, and this
            // block has no eligibility logic of its own left — the stepper records the very same
            // decision into `JobReceiptAnchors.exitMintedTaskIds`, so the durable record can never
            // drift from what was actually emitted.
            val completedTask = exitMintCandidate(p, next, actedPrevFlow, actedNextFlow)
            // COMPLETION and RECEIPT are two questions (#1073 round 15). Round 14 coupled them —
            // this exit refused to complete a drop the cached receipt did not describe — and that
            // could delete a delivered drop's row forever: T1's receipt is cached with coverage
            // {T1}, T2 is delivered, T2's own PostTask frame parses to nothing, and the exit that
            // closes the job refuses T2 while T2 is STILL ACTIVE, so the close-out sweep (which
            // scans `recentTasks`) never sees it either; T2's retire commits afterwards with no job
            // left to sweep. A delivered, arrived drop therefore ALWAYS mints here, exactly as it
            // did before — only its `dropRealizedPay` and the receipt on its payload are
            // coverage-gated below, so an uncovered drop folds UNPRICED rather than unrecorded.
            // Coverage never decides WHICH drop completes — that is the subject's job, and its
            // un-arrived-drop residual is #1081.
            val coveredTaskIds = p.lastPostTaskCoverage?.taskIds
            val describedByReceipt =
                completedTask != null && coveredTaskIds?.contains(completedTask.taskId) == true
            if (completedTask != null) {
                val retireSince = p.pendingDestructive
                    ?.takeIf { it.kind == DestructiveKind.TASK_RETIRE }?.since
                // #630 R2: gate the receipt split on the job's FINAL shape (the SAME predicate
                // #691's requireFinalShape uses — [OfferPayFallback.isFinalShape], one definition).
                // At a mid-stack, non-final exit the job's `lastPostTaskFields` is only a PARTIAL
                // receipt (covers the delivered-so-far drops) over a PROVISIONAL denominator, so
                // splitting it would freeze a wrong share on this drop while later siblings mint
                // against the FINAL receipt → Σ drifts below the real total (findings 1/3). A
                // no-activeJob exit is trivially final (its jobId would be null anyway).
                val finalShape =
                    p.activeJob?.let { OfferPayFallback.isFinalShape(it, completedTask.taskId) } ?: true
                // #528/#630 R1: attribute this drop's share of the combined receipt over the
                // minting-qualified denominator (the exact rows that will ever mint), so the shares
                // sum to the receipt total. Withhold entirely on a non-final exit (R2/R4).
                val dropShare = if (finalShape) {
                    DropPayApportioner.apportion(
                        parsedPay = p.lastPostTaskFields?.parsedPay,
                        // #1073 round 13: a receipt prices only the drops it DESCRIBED when it was
                        // read — see [ReceiptCoverage]. Same intersection the re-price applies, so
                        // the mint and a later correction cannot disagree and Σ shares == the
                        // receipt total by construction. An UNCOVERED sibling takes no share (and,
                        // by the amdt-#3 rule below, no receipt on its payload either), so it folds
                        // unpriced and rides the review flag rather than taking money out of an
                        // older receipt — fail-null (#745). Null coverage (a pre-round-13 snapshot)
                        // covers nothing, same direction.
                        dropoffTasks = mintingDropoffTasks(
                            p, next, p.activeJob?.jobId,
                            retirePending = retireSince != null,
                            emittedThisStep = emittedThisStep + completedTask.taskId,
                        ).describedBy(p.lastPostTaskCoverage),
                    )[completedTask.taskId]
                } else {
                    null
                }
                // #630 R2 (load-bearing): a non-final exit must NOT attach the partial receipt to the
                // payload either — else the fold's RECEIPT_TOTAL arm stamps the WHOLE partial total on
                // this row, turning the under-attribution into an OVER-count once siblings mint. The
                // SAME reasoning is why the attach is coverage-gated (#1073 round 14): an uncovered
                // drop carrying the receipt folds at the whole total while the covered drop is priced
                // at it too. With both nulled the row folds PayBasis.NONE — delivered work priced at
                // nothing, which rides the unattributed bucket and the review flag; the close-out
                // sweep's #1073 WARN below is what makes that visible.
                // #1073 round 14 (R1): the ATTACH is coverage-gated too, not just the share. The
                // fold's `RECEIPT_TOTAL` arm prices a drop at the WHOLE `totalPay` whenever a receipt
                // rides its payload, so an UNCOVERED drop that carried the receipt folded at $20 while
                // the covered drop was re-priced at the same $20 — Σ $40 from one $20 receipt. Gated
                // on coverage rather than on `dropShare != null`, because a COLLAPSED receipt has no
                // itemization to split and must still attach its total to the sole drop it covers.
                val receiptForPayload = p.lastPostTaskFields?.takeIf { finalShape && describedByReceipt }
                // #630 R4: the mid-stack partial-receipt seam is observable in the field. PII-safe —
                // counts + jobId only, stable tag (Principle 7; the #691 FIX-6 / #699 D6 precedent).
                // Gate on the SAME pay-bearing predicate the fold/estimate use (parsedPay != null ||
                // totalPay > 0.0) so a pay-bearing COLLAPSED receipt (a $X total with no itemized
                // parsedPay) is not silently skipped by the WARN.
                val payBearingReceipt = p.lastPostTaskFields
                    ?.let { it.parsedPay != null || it.totalPay > 0.0 } == true
                // #1598: gated on coverage too — a proven receipt's subject is its job's only accountable drop,
                // so this is now an invariant tripwire, not a line on every unproven mid-stack exit.
                if (!finalShape && payBearingReceipt && describedByReceipt) {
                    Timber.tag("StateMachine").w(
                        "#630 mid-stack non-final receipt exit: job %s, %d owed dropoffs — " +
                            "dropRealizedPay withheld (partial receipt not split; rides unattributed)",
                        p.activeJob?.jobId,
                        // The union count (#752): job.tasks alone no longer includes unassigned drops.
                        p.activeJob?.let { OfferPayFallback.owedDropoffs(it, p.recentTasks).size } ?: 0,
                    )
                }
                // #1073 round 15: the exit twin of the close-out's R4 line. A delivered drop that
                // mints with NO share and NO receipt — because the cached receipt does not describe
                // it — folds `PayBasis.NONE` unless the #691 estimate rescues it, and nothing else
                // here says so. Ids + counts only (P7); silent on a receipt-less job, which has no
                // coverage at all and takes the estimate below.
                // #1598: an UNPROVEN receipt describing no drop is the designed answer (DEBUG); a PROVEN one
                // that misses the drop it exits on is a defended invariant (WARN), as is a pre-#1598 coverage.
                val coverage = p.lastPostTaskCoverage
                if (coverage != null && !describedByReceipt) {
                    if (coverage.scope == ReceiptScope.UNPROVEN) {
                        Timber.tag("StateMachine").d(
                            "#1598 receipt %s unproven (%s): drop %s takes no receipt money (job %s)",
                            coverage.evidenceId, coverage.gap?.name, completedTask.taskId, p.activeJob?.jobId,
                        )
                    } else {
                        Timber.tag("StateMachine").w(
                            "#1073 PostTask exit: job %s, drop %s not described by the cached receipt — " +
                                "no share, no receipt (rides the offer estimate or the review flag)",
                            p.activeJob?.jobId, completedTask.taskId,
                        )
                    }
                }
                // #691: when the whole job was receipt-less, stamp this drop's equal-split
                // share of the accepted-offer pay so it folds a real net row (not $0-unattr).
                // FIX 1: a PostTask-exit mint's job may still be OPEN — stamp only when this is
                // the LAST OPEN owed dropoff (requireFinalShape), so a mid-stack pay-less exit
                // can't over-count (estimate-then-late-receipt / add-on drift / cents drift).
                // #997 amendment B: this mint is INLINE — the job may still be OPEN, so nothing about
                // its final shape is known. It therefore keeps the pre-#996/#997 CONSERVATIVE pooled
                // split over the QUOTED owed orders: shrinking the denominator or attributing
                // per-offer here would let a full-quote stamp be followed by a later activation of a
                // drop that had been filtered out, i.e. Σ stamped > Σ quoted. The whole ladder runs
                // once at the terminal close instead (below).
                val offerResult = p.activeJob?.let { job ->
                    OfferPayFallback.shareFor(
                        job = job,
                        recentTasks = p.recentTasks,
                        mintingTaskId = completedTask.taskId,
                        suppressedByReceipt = receiptSuppressesEstimate(p, job),
                        requireFinalShape = true,
                    ).also { warnIfUnsplit(job, completedTask.taskId, it) }
                }
                val completedAtStamp = completedTask.completedAt ?: retireSince ?: obs.timestamp
                val payload = deliveryCompletedPayload(
                    task = completedTask,
                    jobId = p.activeJob?.jobId,
                    completedAt = completedAtStamp,
                    postTaskFields = receiptForPayload,
                    sessionEarnings = jobSession?.runningEarnings,
                    dropRealizedPay = dropShare,
                    offerPay = offerResult,
                    jobOfferHashes = p.activeJob?.parentOfferHashes ?: emptyList(),
                    coverage = p.lastPostTaskCoverage,
                )
                logReceiptPlacement(receiptForPayload, p.lastPostTaskCoverage, dropShare, completedTask.taskId, p.activeJob?.jobId)
                // #1493: what this row carries, for the per-offer crediting shadow (DEBUG only).
                OfferCreditShadow.logWrite(
                    "exit", p.activeJob, p.recentTasks, completedTask, offerResult,
                    receiptPay = dropShare ?: receiptForPayload?.totalPay, at = obs.timestamp,
                )
                // #518: scope idempotency to the completed task, not obs.timestamp, so a
                // re-entered PostTask receipt can't re-fire (and double-count) the same
                // delivery. taskId is replay-stable; the cross-job leak is handled above.
                add(
                    logEffect(
                        sessionId, AppEventType.DELIVERY_COMPLETED, obs.timestamp, payload,
                        effectKeyOverride = "log:${AppEventType.DELIVERY_COMPLETED}:${completedTask.taskId}",
                    )
                )
                emittedThisStep.add(completedTask.taskId)
            }
        }
    }

    // #596 close-out: a physically-complete job closed WITHOUT the post-delivery receipt
    // (the stepper's T1/T2 cleared activeJob) still owes a DELIVERY_COMPLETED for each
    // delivered dropoff — the pre-#596 machine minted that ONLY on a PostTask exit (above),
    // so a receipt-skip (routine on DoorDash: the next offer chains straight over the drop)
    // silently lost the completion AND left the job open to absorb later offers. This fires
    // when the job goes null or is swapped for a new jobId this step. The shared idempotency
    // key ("log:DELIVERY_COMPLETED:<taskId>") makes a double-mint impossible under the live
    // engine's effects_fired dedup — if the receipt already completed the task, this is
    // skipped; if it never rendered, this is the only emission.
    val closedJob = p.activeJob
    if (closedJob != null && next.activeJob?.jobId != closedJob.jobId) {
        // #1078 round 3: through the ONE close-step attribution rule ([closingSession]) — `next` while
        // the session survives (so an in-session close publishes the total THIS observation settled),
        // `prev` when it ends or changes (so a same-step end-A + mint-B books A's delivery to A).
        // Round 2's unconditional prev-first got the first half wrong.
        val jobSession = closingSession(p, next)
        val sessionId = jobSession?.sessionId
        // #526 D5 sweep: a job that closed WITHOUT ever reaching a dropoff (a pickup-only
        // close — no pickup→dropoff edge ever fired to confirm the pickups) still owes
        // PICKUP_CONFIRMED for each arrived pickup. A job that DID reach a dropoff already
        // confirmed its pickups at that edge (all pickups precede all dropoffs), so we skip
        // the sweep there to avoid a redundant per-close re-emission (harmless live under
        // the per-task effects_fired key, but it needn't pollute the stream).
        val jobHadDropoff = (next.recentTasks + listOfNotNull(next.activeTask))
            .any { it.jobId == closedJob.jobId && it.phase == TaskPhase.DROPOFF }
        if (!jobHadDropoff) {
            addAll(
                // #823 F3a: no `ratioJob` — the items:units ratio is DELIBERATELY not learned on this
                // pickup-only close-out (an abnormal completion that never reached a dropoff is not a
                // trustworthy items:units sample). The shop PACE still folds here via RecordShopRate.
                // (Structurally reinforced: `region` is `next`, whose activeJob != closedJob by the
                // guard above, so even the old region-internal lookup could never have learned here.)
                pickupConfirmSweepEffects(
                    sessionId, next, closedJob.jobId, obs,
                    jobOfferHashes = closedJob.parentOfferHashes,
                    // #1533 D6: a manual end's force-stamped active pickup was never confirmed.
                    excludeTaskId = ManualShiftEnd.forcedPickupId(p, next, obs),
                ),
            )
        }
        // Preserve the pre-step retire evidence used by the close-out apportionment denominator.
        // The completeness mask and emission gate below use this step's committed decision (#1423).
        val retirePending = p.retirePendingForMint()
        // #691/#996/#997: the whole offer-pay attribution for this close, computed ONCE (the drops
        // all share one job shape — running the ladder per completion would also let the two mint
        // instants disagree). Receipt suppression is evaluated FIRST so a receipted close never pays
        // for the completeness proof or the ladder.
        val estimateSuppressed = receiptSuppressesEstimate(p, closedJob)
        // #996 amendment B: the consolidation proof, over MINT-QUALIFIED evidence only. `endSession`
        // force-stamps `completedAt` on whatever task was active at a bail (T3), which — for a drop
        // that had already ARRIVED — otherwise satisfies the #749 coverage arm and FORGES a
        // completeness proof for an abandoned job. The amdt-#5 discriminator the mint loop already
        // uses (completed before this step, or named by this step's retire decision) is the SSOT for
        // "this completion is real", so the proof reads the same masked evidence: an unqualified
        // completion is reverted to unfinished, which fails the arm toward absorption. Invariant:
        // an unqualified endSession/abandon bail cannot yield provenComplete.
        val closedJobProvenComplete = !estimateSuppressed && isJobPhysicallyComplete(
            closedJob,
            recentTasks = next.recentTasks.map { t ->
                if (mintQualified(p, decisions.retiredTaskId, t)) t else t.copy(completedAt = null)
            },
            justRetired = null,
        )
        val payPlan = OfferPayFallback.closeAttribution(
            job = closedJob,
            recentTasks = p.recentTasks,
            suppressedByReceipt = estimateSuppressed,
            jobProvenComplete = closedJobProvenComplete,
        )
        // #997 amendment A: every degrade is stated once per close, PII-safe (arm + counts + jobId,
        // no store/customer text — P7) and at DEBUG (a degrade is the designed honest answer, not a
        // defended invariant firing).
        payPlan.degrades.forEach { note ->
            Timber.tag("StateMachine").d(
                "#997 offer-pay attribution degraded to %s: job %s, %d offer(s) over %d drop(s)",
                note.arm, closedJob.jobId, note.offers, note.drops,
            )
        }
        // #997: an accepted, PAY-BEARING offer the ladder could place on no drop at all — its dollars
        // ride the unattributed bucket. ONE WARN per job (a defended invariant: money we accepted has
        // no home). The per-drop eligible-but-unsplit signal below structurally CANNOT report this —
        // a collapsed offer has no minting task — so this is its own edge. Counts + jobId only (P7).
        if (payPlan.unattributedOffers > 0) {
            Timber.tag("StateMachine").w(
                "#997 offer pay unattributed at close: job %s, %d accepted offer(s) matched no drop " +
                    "— those dollars ride the unattributed bucket",
                closedJob.jobId, payPlan.unattributedOffers,
            )
        }
        // #528: split the combined receipt across the job's delivered drops once, so each
        // close-out completion carries its own share (the receipt-skip null rows and the
        // one over-full row become per-drop shares that sum to the receipt total).
        val dropShares = DropPayApportioner.apportion(
            parsedPay = p.lastPostTaskFields?.parsedPay,
            // #1073 round 13: intersected with what the CACHED receipt described when it was read
            // (see the PostTask-exit site above). This is the copy that made the round-12 rule
            // wrong — the teardown's re-price scoped its denominator while this one did not, so a
            // 3-drop job's T1 receipt was re-priced whole to T1 here AND split $10 to a
            // receipt-less T2 there: Σ $30 over a $20 receipt.
            dropoffTasks = mintingDropoffTasks(
                p, next, closedJob.jobId,
                retirePending = retirePending,
                emittedThisStep = emittedThisStep,
            ).describedBy(p.lastPostTaskCoverage),
        )
        // #1490: what the plan gave each drop this close mints, for the one correction after the loop.
        val attributed = ArrayList<JobOfferPayLine>()
        // #1119 r3: a pre-step copy is evidence only if it was already delivery-evidenced before this step;
        // a displacement stamp alone never resurrects an evicted mark.
        for (task in (next.recentTasks + p.recentTasks.filter { it.isDeliveredEvidenced() }).distinctBy { it.taskId }) {
            if (task.jobId != closedJob.jobId || task.phase != TaskPhase.DROPOFF) continue
            val completedAt = task.completedAt ?: continue
            // #736 belt: a dropoff the dasher UNASSIGNED must never mint a DELIVERY_COMPLETED. Once
            // redundant with the null-completedAt filter above (an INLINE abandon never stamps one),
            // this is now LOAD-BEARING for #752's cross-frame retro-mark, which stamps `unassignedAt`
            // on a grace-retired dropoff that DOES carry a `completedAt` — the marker is the only thing
            // suppressing the fabricated completion for that never-delivered order.
            if (task.unassignedAt != null) continue
            // #498 identity firewall (guardrail): never complete an identity-less phantom.
            if (task.customerNameHash == null && task.customerAddressHash == null) continue
            // amdt #2 exclusivity: the PostTask-exit block already minted this one.
            if (task.taskId in emittedThisStep) continue
            // amdt #5: qualify ONLY (a) a task already completed BEFORE this step, or (b) the
            // active task named by this step's committed retire decision. This excludes exactly
            // endSession's force-stamp of an active, UNDELIVERED task (T3 false-completion guard):
            // a refused retire records no decision, so neither arm matches. The
            // SAME discriminator masks the completeness proof's evidence above (#996 amendment B)
            // and the #1095 tripwire's.
            if (!mintQualified(p, decisions.retiredTaskId, task)) continue
            // #1078 round 5: there is deliberately NO "already minted at a PostTask exit" skip here.
            // Round 3 added one and round 5 withdrew it: `StateManagerV2` snapshots BEFORE the exit's
            // effect is durably written, so a restore can carry an `exitMintedTaskIds` entry for a
            // completion that never reached `app_events` — and the skip would then suppress the very
            // retry master permits, turning a crash into a permanently missing row. A duplicate RAW
            // emission is the lesser evil and is already master's behaviour on this path: the
            // engine's per-task `effects_fired` key (`log:DELIVERY_COMPLETED:<taskId>`) dedups it
            // live, so what actually reaches the log is one row either way. The record survives only
            // as EVIDENCE for the #1095 tripwire, where being wrong can at most silence a WARN.
            // amdt #3: attach the receipt's pay ONLY when the receipt was announced for THIS
            // task (mirror the PostTask path's per-task pinning). A receipt-less completion
            // naturally gets null pay (#528's job), never a normal receipted delivery's pay.
            // #1073 round 14 (R1): AND only when the receipt describes it. The announce id alone was
            // not enough — an uncovered drop that happened to be the announced one folded the whole
            // receipt as `RECEIPT_TOTAL` while a covered sibling was re-priced at the same total.
            val describedByReceipt = p.lastPostTaskCoverage?.taskIds?.contains(task.taskId) == true
            val postTaskFields = p.lastPostTaskFields
                ?.takeIf { p.lastAnnouncedPostTaskTaskId == task.taskId && describedByReceipt }
            // #691: eligibility is JOB-scoped on the whole job's receipt state
            // (p.lastPostTaskFields), not the per-task-pinned `postTaskFields` above — a
            // receipt-less close-out (no pay screen at all) stamps every owed drop's offer share; a
            // job that showed any PAY-BEARING receipt stamps none. Indexed out of the ONE plan
            // computed above; the close-out job is already CLOSED → its shape is final.
            val offerResult = payPlan.resultFor(task.taskId)
                .also { warnIfUnsplit(closedJob, task.taskId, it) }
            // #1073 round 14 (R4): a drop this close-out mints with NO share, NO receipt AND a
            // receipt-suppressed offer estimate folds `PayBasis.NONE` — real delivered work priced at
            // nothing. Every other signal is structurally silent here (`warnIfUnsplit` reports the
            // estimate's own arms, and the #630 R4 WARN is exit-only), so this is the one line that
            // says it happened. Ids + counts only (P7); one per drop, and only when all three are
            // true, so a receipt-less job (which folds the estimate) never trips it.
            if (!describedByReceipt && dropShares[task.taskId] == null && estimateSuppressed) {
                Timber.tag("StateMachine").w(
                    "#1073 close-out: job %s, drop %s not described by the cached receipt and the " +
                        "offer estimate is receipt-suppressed — folds unpriced (review flag)",
                    closedJob.jobId, task.taskId,
                )
            }
            val payload = deliveryCompletedPayload(
                task = task,
                jobId = closedJob.jobId,
                completedAt = completedAt,
                postTaskFields = postTaskFields,
                // #1078 round 3: read off the SAME decision that named the sessionId above, so an
                // event can never carry one dash's id and another's running total.
                sessionEarnings = jobSession?.runningEarnings,
                dropRealizedPay = dropShares[task.taskId],
                offerPay = offerResult,
                jobOfferHashes = closedJob.parentOfferHashes,
                coverage = p.lastPostTaskCoverage,
            )
            logReceiptPlacement(postTaskFields, p.lastPostTaskCoverage, dropShares[task.taskId], task.taskId, closedJob.jobId)
            // #1493: what this row carries, for the per-offer crediting shadow (DEBUG only).
            OfferCreditShadow.logWrite(
                "close", closedJob, next.recentTasks, task, offerResult,
                receiptPay = dropShares[task.taskId] ?: postTaskFields?.totalPay, at = obs.timestamp,
            )
            add(
                logEffect(
                    sessionId, AppEventType.DELIVERY_COMPLETED, obs.timestamp, payload,
                    effectKeyOverride = "log:${AppEventType.DELIVERY_COMPLETED}:${task.taskId}",
                )
            )
            emittedThisStep.add(task.taskId)
            offerResult.share?.let { attributed += JobOfferPayLine(task.taskId, Formats.cents(it)) }
        }
        jobOfferPayAttribution(closedJob, sessionId, attributed, obs.timestamp)?.let { add(it) }
    }
}

/**
 * #1490: the close's attribution as one correction, after the close's completions. A drop an earlier PostTask exit
 * minted with no price keeps its permanent completion key, so the close-out's copy of it above is deduped and its
 * share would be lost; the projector fills that row from this event instead. Emitted whenever the plan priced a drop
 * this close mints (the state machine cannot know which earlier rows persisted unpriced, #1033 round 8); nothing on a
 * receipt-suppressed plan or one that priced no drop. Ids and cents only (P7).
 */
private fun EffectMap.jobOfferPayAttribution(
    job: Job,
    sessionId: String?,
    lines: List<JobOfferPayLine>,
    at: Long,
): AppEffect? {
    if (lines.isEmpty() || sessionId == null) return null
    val quote = job.offerPayTotal ?: return null
    val payload = JobOfferPayAttributedPayload(
        sessionId = sessionId, jobId = job.jobId, quoteCents = Formats.cents(quote), lines = lines,
    )
    Timber.tag("StateMachine").d(
        "#1490 close attribution: job %s, %d drop(s), %d¢ of %d¢",
        job.jobId, lines.size, lines.sumOf { it.cents }, payload.quoteCents,
    )
    return logEffect(
        sessionId, AppEventType.JOB_OFFER_PAY_ATTRIBUTED, at, payload,
        effectKeyOverride = "log:${AppEventType.JOB_OFFER_PAY_ATTRIBUTED}:${job.jobId}",
    )
}

private fun EffectMap.deliveryCompletedPayload(
    task: Task?,
    jobId: String?,
    completedAt: Long,
    postTaskFields: ParsedFields.PostTaskFields?,
    sessionEarnings: Double?,
    dropRealizedPay: Double? = null,
    /** The whole offer-pay decision — its share AND its resolved provenance ride the payload. */
    offerPay: OfferPayFallback.Result? = null,
    jobOfferHashes: List<String> = emptyList(),
    /** The cached receipt's coverage, for the #1598 marker's evidence id. */
    coverage: ReceiptCoverage? = null,
): DeliveryPayload {
    // #1598: every new completion carries the marker. UNPROVEN means no receipt speaks for this drop
    // (receipt-less or unproven); the fold then reads no receipt money from it.
    val receiptScope =
        if (postTaskFields != null || dropRealizedPay != null) ReceiptScope.PROVEN_SINGLE else ReceiptScope.UNPROVEN
    return DeliveryPayload(
        jobId = jobId ?: task?.jobId ?: "unknown",
        taskId = task?.taskId ?: "unknown",
        storeName = task?.storeName,
        customerHash = task?.customerNameHash,
        addressHash = task?.customerAddressHash,
        phaseStartedAt = task?.startedAt ?: completedAt,
        arrivedAt = task?.arrivedAt,
        completedAt = completedAt,
        odometerAtEntry = task?.odometerAtEntry,
        odometerAtArrival = task?.odometerAtArrival,
        deadlineMillis = task?.deadlineMillis,
        totalPay = postTaskFields?.totalPay,
        parsedPay = postTaskFields?.parsedPay,
        dropRealizedPay = dropRealizedPay,
        offerPayShare = offerPay?.share,
        sessionEarningsAtCompletion = sessionEarnings,
        jobOfferHashes = jobOfferHashes,
        // #997: the RESOLVED attribution — the offer this share was actually paid from (null when the
        // ladder pooled) and which rung resolved it. NOT the mint-time slot stamp, which is only a hint
        // (placeholders activate blind first-open). Provenance only — no fold consumer today.
        offerPayAttributedHash = offerPay?.attributedOfferHash,
        offerPayAttribution = offerPay?.arm,
        receiptScope = receiptScope,
        receiptEvidenceId = coverage?.evidenceId?.takeIf { receiptScope == ReceiptScope.PROVEN_SINGLE },
    )
}

/** #1598: where a receipt was attached to a drop, say how much of it landed there. Ids and cents only (P7). */
private fun logReceiptPlacement(
    receipt: ParsedFields.PostTaskFields?,
    coverage: ReceiptCoverage?,
    dropShare: Double?,
    taskId: String,
    jobId: String?,
) {
    if (receipt == null) return
    Timber.tag("StateMachine").d(
        "#1598 receipt %s placed %d¢ of %d¢ on drop %s (job %s)",
        coverage?.evidenceId, Formats.cents(dropShare ?: receipt.totalPay), Formats.cents(receipt.totalPay),
        taskId, jobId,
    )
}

/**
 * The #691 FIX-6 observability edge: a drop that was estimate-ELIGIBLE (receipt-less, final shape)
 * yet got NO share — a pay-less quote (job-wide, or this drop's OWN component's) or a minting task
 * outside the eligible owed set (the quoted>delivered halving class). ONE WARN so the silent
 * denominator miss is observable.
 *
 * PII-safe: counts, booleans and jobId only — no store/customer text, stable tag (Principle 7; the
 * #699 D6 join-miss precedent). Every number comes from the SAME [OfferPayFallback.Result] the split
 * produced, so the WARN can never describe a different denominator than the one used, and the
 * denominator is NULLABLE — a mint that never measured (receipt-suppressed, non-final) reports
 * `unmeasured` rather than a fabricated `0 of 0`.
 */
private fun warnIfUnsplit(job: Job, taskId: String, result: OfferPayFallback.Result) {
    if (!result.eligibleButUnsplit) return
    Timber.tag("StateMachine").w(
        "#691 offer-pay estimate eligible but unsplit: job %s, task %s, denominator=%s, " +
            "ownOfferPay=%s, jobOfferTotal=%s — no share stamped; these dollars ride the unattributed bucket",
        job.jobId,
        taskId,
        result.denominator?.let { "${it.eligibleOwed} of ${it.quotedOwed} owed" } ?: "unmeasured",
        // The new pay-less-COMPONENT cause (#997) is otherwise indistinguishable from a pay-bearing
        // denominator miss: the job total can be present while this drop's own offer carried none.
        result.ownOfferPayPresent?.let { if (it) "present" else "null" } ?: "unmeasured",
        if (job.offerPayTotal == null) "null" else "present",
    )
}

/** Completion evidence from prior history, a stale close, or this step's committed retire. */
internal fun mintQualified(p: PlatformRegion, retiredTaskId: String?, task: Task): Boolean {
    if (task.staleCloseCompletedAt != null) return true
    if (p.recentTasks.any { it.taskId == task.taskId && it.completedAt != null }) return true
    return retiredTaskId == task.taskId
}

/**
 * The ONE owner of "does this region carry destructive RETIRE evidence for its active task?" — the
 * `retirePending` argument used by [mintingDropoffTasks] for the apportionment denominator (#1078).
 * Emission qualification instead reads the step's retired-task decision (#1423).
 *
 * Two shapes answer yes, and they are the same fact:
 * - a live `TASK_RETIRE` grace (the pre-#1078 spelling), and
 * - a `SESSION_END` that ABSORBED one. See [PendingDestructive.absorbedRetireSince]: the destructive
 *   slot holds one pending, so an end arming over a retire used to DISCARD the evidence, and the
 *   teardown's force-stamp was then refused by the amdt-#5 T3 guard — $21.00 of fielded delivery
 *   with no row and no warning (2026-09-08, build 8028691a). Only a PROVENANCED retire over an
 *   ARRIVED dropoff is absorbable (`absorbableRetire`, `SessionEndArm.kt`).
 *
 * The T3 guard itself is untouched: a `SESSION_END` with NO absorbed value still answers false, so a
 * bail on an undelivered task mints nothing, exactly as before.
 */
internal fun PlatformRegion.retirePendingForMint(): Boolean =
    pendingDestructive?.let {
        it.kind == DestructiveKind.TASK_RETIRE ||
            (it.kind == DestructiveKind.SESSION_END && it.absorbedRetireSince != null)
    } == true

/**
 * **The task a PostTask exit would mint a `DELIVERY_COMPLETED` for**, or null (#1078 round 4) — the
 * ONE definition of that eligibility, so the emitter and the stepper's durable record cannot drift.
 *
 * Everything the exit block used to decide inline lives here:
 *
 * - **The edge.** Only THIS region's own acted `PostTask` → non-`PostTask` transition (#438 item 5).
 * - **The subject.** WHICH task an exit completes is the same question as "which drop is this
 *   receipt about" (#1073 round 15), so it has the same owner: [receiptSubjectTaskId], read on the
 *   PRE-step region — the delivered task is still ACTIVE there while its retire grace runs (#431
 *   pt 2), and already in `recentTasks` when it retired on this very step. Job-scoped (#518: a PRIOR
 *   job's stale drop can never be the fallback — the cross-job leak, db seq 117/100), naming the
 *   ACTIVE dropoff first, arrival or not, because the field renders deliveries with no arrival frame.
 * - **#596 amdt 2.** When there is genuinely nothing to complete — job already closed by T1 on a
 *   prior step, no active task, no retire pending — the resolver's unscoped arm must NOT grab a
 *   stale `recentTask` and re-fire a completion the close-out block already minted.
 * - **#564 phase firewall.** A delivery completes a DROPOFF, never a PICKUP. A mid-stack add-on
 *   offer can grace-retire an in-flight PICKUP and a misrecognized summary frame then drives this
 *   exit — fabricating a \$0, customer-less "completion" of a store never delivered (06-21 seq98).
 * - **#653/#498 identity firewall.** An identity-less phantom drop must not mint a full-receipt
 *   completion here either, or it lands the whole receipt on a phantom while its siblings'
 *   apportioned shares already sum to it (the read-model double-count, #653/#630).
 * - **#736 unassigned belt.** The `recentTasks` fallback can select a drop the dasher UNASSIGNED; it
 *   must never be a mint target, or it fabricates a completion for a never-delivered order.
 *
 * [p] is the PRE-step region (every predicate above reads it); [next] only resolves the subject id
 * to the freshest copy of the task, which is why the stepper — which has one region — passes the
 * same region twice and still gets the same TASK ID.
 *
 * **Residual, unchanged and pre-existing (#1081):** a false `post:task` frame while an un-arrived
 * drop is active can still complete that drop, on any exit. Three discriminators were tried across
 * #1075 rounds 14–16 and each was refuted by a concrete sequence.
 *
 * **One caveat the stepper cannot see:** a rule-driven `TASK_COMPLETED` trigger override
 * (`triggerOverrideEffects`) replaces this mint at the emitter. The stepper has no observation-level
 * view of that, so an overridden exit is still recorded as minted — which fails toward NOT
 * double-emitting, the same direction as every other guard here. No checked-in ruleset declares one.
 */
internal fun exitMintCandidate(
    p: PlatformRegion,
    next: PlatformRegion,
    actedPrevFlow: Flow?,
    actedNextFlow: Flow?,
): Task? {
    if (actedPrevFlow != Flow.PostTask || actedNextFlow == Flow.PostTask) return null
    val allowUnscopedFallback =
        !(p.activeJob == null && p.activeTask == null &&
            p.pendingDestructive?.kind != DestructiveKind.TASK_RETIRE)
    val subjectTaskId = p.receiptSubjectTaskId()
        ?.takeIf { p.activeJob != null || allowUnscopedFallback }
        ?: return null
    val task = next.activeTask?.takeIf { it.taskId == subjectTaskId }
        ?: next.recentTasks.lastOrNull { it.taskId == subjectTaskId }
        ?: return null
    if (task.phase != TaskPhase.DROPOFF) return null
    if (task.customerNameHash == null && task.customerAddressHash == null) return null
    if (task.unassignedAt != null) return null
    return task
}

/**
 * Was THIS task's `DELIVERY_COMPLETED` already emitted by a PostTask exit? (#1078)
 *
 * **Evidence for the #1095 tripwire, and NOTHING else — never a mint gate.** Round 3 also used it to
 * skip the close-out sweep's arm (b); round 5 withdrew that, because the failure directions are not
 * symmetric:
 *
 * - As a MINT GATE it fails toward LOSS. `StateManagerV2` snapshots before the exit's effect is
 *   durably written, so a restored region can claim a completion that never reached `app_events`,
 *   and the skip suppresses the retry master would have made — a permanently missing row, which is
 *   the exact class #1078 exists to fix. Emitting twice costs nothing that matters: the engine's
 *   per-task `effects_fired` key dedups it live, and master already double-emits on this path.
 * - As TRIPWIRE EVIDENCE it fails toward QUIET. A wrong "already minted" can only stop a
 *   `JOB_ACCEPT_MISMATCH` WARN from firing; it can never delete a delivery or fabricate one.
 *
 * Why the record exists at all: the exit block mints the drop the receipt was about and leaves it
 * ACTIVE (its `completedAt` is stamped only when the retire commits), so on a later step neither
 * `recentTasks` nor the current pending's provenance can say the mint happened — and the tripwire's
 * masked evidence read a perfectly normal receipted delivery (dash ended before the receipt's retire
 * expired) as a LOST drop and raised a false 1-of-0 alarm.
 *
 * Round 3 DERIVED the answer from `jobReceiptAnchors.exitedPostTask` and `lastAnnouncedPostTaskTaskId`
 * and that was wrong three ways, each a real sequence: in a stacked job D1's exit latches the
 * job-wide flag while D2's receipt moves the announce id, so D2 read as already-minted before it
 * ever exited; an identity-less task whose exit the #498 firewall REFUSED read as minted; and a
 * `ParsedFields.None` PostTask that set no announce id read as not-minted. So the record is per-task
 * and written from the emitter's own eligibility ([exitMintCandidate]) by
 * `PlatformRegionStepper.stampPostTaskExit`, on the same acted-flow edge (`actedFlowEdge`) the
 * emitter diffs. `JobReceiptAnchors` is cleared with its job and by `endSession`/`completeActiveJob`
 * only AFTER the step that reads it; a pre-round-4 snapshot decodes to the empty set.
 *
 * **Two accepted over-reports, both fail-QUIET.** A rule-driven `TASK_COMPLETED` trigger override
 * replaces the mint at the emitter and the stepper cannot see it (no checked-in ruleset declares
 * one). And a PostTask exit straight into `task:unassigned` records the id while the emitter —
 * reading `unassignedAt` on the POST-step task — mints nothing. Both leave the record claiming a
 * mint that did not happen, which at most quiets a WARN.
 */
internal fun PlatformRegion.mintedAtPostTaskExit(taskId: String): Boolean =
    jobReceiptAnchors?.exitMintedTaskIds?.contains(taskId) == true

/**
 * #691 receipt-evidence verdict: does [job] show a PAY-BEARING post-task receipt attributable to
 * ITSELF — in which case the offer-pay estimate is withheld (a real receipt is truth)?
 *
 * Two guards, both learned from the adversarial review:
 * - **Pay-bearing (FIX 2a):** `ParsedFieldsFactory.buildPostTask` coerces a missing total to
 *   `0.0`, so a transient `delivery_summary_collapsed` frame that fails to parse produces a $0.00
 *   `PostTaskFields` — a pseudo-receipt. A real $0 delivery receipt isn't a thing, so a $0 total
 *   with no itemized `parsedPay` is NOT evidence and must NOT suppress the estimate. Same
 *   predicate the fold uses (`RecordFolds.payBearingReceipt`) — one definition, two sites.
 * - **Job-scoped (FIX 2b):** `lastPostTaskFields`/`lastAnnouncedPostTaskTaskId` are REGION-scoped
 *   and survive `completeActiveJob` clearing `lastPostTaskFields` (the announce id is NOT cleared),
 *   so a flickered PREVIOUS-job receipt can re-set them. Suppress only when the receipt is
 *   attributable to THIS job: the announce id is in this job's tasks, OR is null (conservative —
 *   fail-closed against over-count), OR is not PROVABLY another job's task. Do NOT suppress only
 *   when the announce id provably belongs to a DIFFERENT job's task (the stale cross-job flicker).
 *
 * Pure: derives only from region records; no wall clock.
 */
private fun EffectMap.receiptSuppressesEstimate(region: PlatformRegion, job: Job): Boolean {
    val fields = region.lastPostTaskFields ?: return false
    val payBearing = fields.parsedPay != null || fields.totalPay > 0.0
    if (!payBearing) return false
    // #1073 round 15: a cached receipt with NO coverage describes nobody, so it is not evidence
    // about this job's drops — and suppressing the estimate on it stranded a perfectly normal
    // delivery unpriced (share and attach are coverage-gated, the estimate was suppressed, the row
    // folded `PayBasis.NONE`). Reachable from a pre-round-13 snapshot, or from any receipt frame
    // whose subject could not be named. The receipt must name at least ONE drop of THIS job.
    // #1598: an UNPROVEN receipt covers nothing, so it lands here and suppresses no estimate.
    val covered = region.lastPostTaskCoverage?.taskIds.orEmpty()
    val jobDrops = (region.recentTasks + listOfNotNull(region.activeTask))
        .filter { it.jobId == job.jobId }
        .map { it.taskId }
        .toSet()
    if (covered.none { it in jobDrops }) return false
    val announceId = region.lastAnnouncedPostTaskTaskId ?: return true // null → conservative suppress
    if (job.tasks.any { it.taskId == announceId }) return true // this job's receipt → suppress
    val regionTasks = region.recentTasks + listOfNotNull(region.activeTask)
    val provablyAnotherJob = regionTasks.any { it.taskId == announceId && it.jobId != job.jobId }
    return !provablyAnotherJob // unknown id → conservative suppress; foreign id → do not suppress
}

/**
 * #630 R1: the job's *minting-qualified* delivered dropoffs — the EXACT set of completion rows the
 * [DropPayApportioner] splits the receipt across, so the denominator equals the minted-row set and
 * `Σ dropRealizedPay` sums to the receipt total. Replaces the former `jobDropoffTasks`, which
 * returned ALL identity-bearing dropoffs of the job (incl. an endSession-force-stamped or otherwise
 * undelivered drop that entered the denominator but never MINTED → its share evaporated → Σ < total,
 * findings 1/3).
 *
 * Sourced from the region records at the mint step (`recentTasks` + the active task, deduped by id),
 * scoped to [jobId] + the **accountable-dropoff** filter ([Task.isAccountableDropoff]: DROPOFF phase,
 * identity-bearing, non-unassigned — the #498 phantom + #736 unassign firewalls), then filtered to the
 * rows that will actually mint — the SAME amdt#5 qualification the close-out loop applies: already
 * completed before this step, OR the active task just retired under a TASK_RETIRE grace, OR minted by
 * the PostTask-exit block this step ([emittedThisStep]). Both mint blocks call this with identical
 * arguments so a co-firing step agrees on one denominator (and the [DropPayApportioner]'s canonical
 * `taskId` sort makes the remainder cent order-invariant across the two calls, #630 finding 4). The
 * accountable-dropoff filter is the SSOT shared with [OfferPayFallback.isFinalShape] (Principle 5).
 *
 * `internal` and receiver-less since #1073 round 14: `decideReceiptReprice` builds its denominator
 * from THIS function plus one explicit widening arm, so "the same denominator the mint uses" is
 * literally the same expression rather than a second copy that has to be kept in step.
 *
 * Deliberately separate from [mintQualified]'s committed-retire decision (#1423).
 * `decideReceiptReprice`, invoked inside `endSession`, passes the PRE-teardown region for both
 * `p` and `next`, before the retire decision is recorded. Keep the structural retire evidence here
 * and at the close-out caller: changing this denominator changes the apportioned payloads.
 */
internal fun mintingDropoffTasks(
    p: PlatformRegion,
    next: PlatformRegion,
    jobId: String?,
    retirePending: Boolean,
    emittedThisStep: Set<String>,
): List<Task> {
    if (jobId == null) return emptyList()
    // #1119 r3: a pre-step copy is evidence only if it was already delivery-evidenced before this step;
    // a displacement stamp alone never resurrects an evicted mark.
    return (next.recentTasks + listOfNotNull(next.activeTask) + p.recentTasks.filter { it.isDeliveredEvidenced() })
        .filter { it.jobId == jobId }
        .distinctBy { it.taskId }
        .filter { it.isAccountableDropoff }
        .filter { t ->
            val alreadyCompleted =
                p.recentTasks.any { it.taskId == t.taskId && it.completedAt != null }
            val justRetiredUnderGrace = retirePending && p.activeTask?.taskId == t.taskId
            t.staleCloseCompletedAt != null || alreadyCompleted || justRetiredUnderGrace || t.taskId in emittedThisStep
        }
}
