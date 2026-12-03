package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PlatformRegion

/**
 * What a frame's parsed fields write into [PlatformRegionStepper]'s session reads: the idle zone,
 * shift type and pay pill, the receipt (its evidence, the cached copy, the late re-price) and the
 * shift summary's total.
 *
 * Moved out of the stepper unchanged (#1679).
 */
internal fun PlatformRegionStepper.updateSessionFields(
    sink: DecisionSink,
    region: PlatformRegion,
    obs: Observation,
    flow: Flow,
    policy: TransitionPolicy,
    parsed: ParsedFields,
): PlatformRegion {
    var r = region

    when (parsed) {
        is ParsedFields.IdleFields -> {
            if (parsed.zoneName != null) r = r.copy(zoneName = parsed.zoneName)
            if (parsed.sessionType != null) r = r.copy(sessionType = parsed.sessionType)
            r = SessionPaySettleGate.pillRead(r, parsed.sessionPay, flow, obs.timestamp, policy, obs.seenAt())
        }
        is ParsedFields.PostTaskFields -> {
            // Stamp the per-task announcement gate so EffectMap.diffPostTask
            // can detect "first time seeing PostTask for this taskId". The
            // completing task is the still-active one while its retire
            // grace is pending (#431 pt 2), falling back to the last
            // committed task. MUST be the same resolution diffPostTask
            // uses — the old recentTasks-only stamp lagged the commit by
            // one frame and double-fired the receipt bubble on the
            // expanded re-observation. Since #1073 round 14 BOTH read the
            // one [receiptSubjectTaskId] resolver (the active dropoff first,
            // arrival or not; else the job's last completed one; never a pickup).
            val postTaskTaskId = r.receiptSubjectTaskId()
            // #630 R3: never let a COLLAPSED re-render (parsedPay == null) clobber an already-
            // captured EXPANDED receipt for the SAME announced task. A PostTask re-entry (e.g.
            // after a chained-offer decline) can render collapsed first, and if the retire-grace
            // close-out apportions off `lastPostTaskFields` before auto-expand restores the
            // itemized receipt, `apportion(null)` nulls every not-yet-minted drop's share while an
            // exit-minted drop kept its share → Σ < total. A DIFFERENT task's collapsed receipt is
            // a genuinely new receipt and still overwrites. `sessionEarnings` still folds below.
            // Accepted trade: on the same-task skip the collapsed frame's possibly-updated
            // `totalPay` is DISCARDED (the itemized expanded receipt is authoritative); an EXPANDED
            // re-render (`parsedPay != null`) is not a downgrade and refreshes both fields normally.
            val sameTaskCollapsedDowngrade = parsed.parsedPay == null &&
                r.lastPostTaskFields?.parsedPay != null &&
                postTaskTaskId != null &&
                postTaskTaskId == r.lastAnnouncedPostTaskTaskId
            if (postTaskTaskId == null) {
                // #1073: no nameable SUBJECT — no dropoff active and none completed — so this
                // receipt describes nobody in this region and refreshes NOTHING. Fail-null
                // (#745); silent, because the absent announce is itself the observable (no
                // "Saved: \$X" bubble fires) — unlike #1103's refusal below, which leaves no
                // observable at all and therefore carries the one DEBUG line in this reducer.
            } else {
                // #1598: every read is evidence, the collapsed downgrade included; the guard below
                // protects only the cache. The read's proof is computed once and shared.
                val coverage = receiptCoverageAt(r, postTaskTaskId)
                r = observeReceiptEvidence(sink, r, parsed, postTaskTaskId, coverage, obs)
                if (!sameTaskCollapsedDowngrade) {
                    // #1033 round 13: ONE owner writes the receipt, the drops it describes, and the
                    // task it was announced for — see [cacheReceipt] / [ReceiptCoverage].
                    r = cacheReceipt(r, parsed, postTaskTaskId,
                        coverage.copy(evidenceId = r.openReceiptEvidence?.takeIf { it.subjectTaskId == postTaskTaskId }?.evidenceId))
                }
            }
            // #1033 round 4: decide the late-receipt re-price HERE, where state can be written —
            // the itemization has just landed in `lastPostTaskFields`, and the marker has to be
            // updated in the same breath (see [ReceiptRepriceDecision]). `EffectMap` only emits
            // what this decides. The flow gate lives at this call site (round 9), because the
            // OTHER caller is the job close, which has no frame.
            if (flow == Flow.PostTask) {
                r = decideReceiptReprice(
                    sink,
                    region = r,
                    parsed = parsed,
                    postTaskTaskId = postTaskTaskId,
                    coverage = r.lastPostTaskCoverage,
                    decidedAt = obs.timestamp,
                    captureId = obs.captureId,
                    lateFrame = true,
                )
            }
            r = SessionPaySettleGate.receiptRead(r, obs, parsed, flow, policy)
        }
        is ParsedFields.SessionEndedFields -> {
            // #1030: only a REAL parse moves `runningEarnings` — a missed total is null now,
            // and writing it through would zero a figure the summary never contradicted.
            val total = parsed.totalEarnings
            if (total != null) {
                r = SessionPaySettleGate.summaryTotal(r, total, obs.timestamp)
            }
        }
        is ParsedFields.PausedFields -> {
            // Pause fields are handled by mode inference, not session
        }
        else -> { /* no session updates */ }
    }

    return r
}
