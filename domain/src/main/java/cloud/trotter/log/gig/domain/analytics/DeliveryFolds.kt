package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.evaluation.NetProfit
import cloud.trotter.log.gig.domain.model.event.SequencedAppEvent
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.ReceiptScope
import cloud.trotter.log.gig.domain.state.StoreKeys

/**
 * The `DELIVERY_COMPLETED` + `PICKUP_CONFIRMED` record-mint folds, split out of [RecordFolds] (#761,
 * the #237 file-ceiling residue; [LegFolds] is the same-package precedent). Pure — no Android / DB /
 * wall clock — driven only by the event's own timestamps, metadata, and the threaded
 * [SessionFoldContext]. These are the two folds that MINT read-model rows ([DeliveryFold] /
 * [PickupFold]) plus the store-resolution trigger + leg consumption; the offer/session/correction
 * folds stay behind ([RecordFolds] keeps the dispatcher and the session-lifecycle folds, [CorrectionFolds]
 * owns the driver-correction folds). Shared session helpers ([resolveContext] / [advance], and the leg
 * helpers in [LegFolds]) remain the ONE top-level definition in `SessionContextFolds.kt` / `LegFolds.kt`.
 */
internal object DeliveryFolds {

    /**
     * Shortfall below the leg sum, in miles, that still labels a row [MilesBasis.LEG_SUM]: the two
     * budgets sum the same travel in different steps, so an uncapped row can land an ulp short.
     * It only picks the label; the allocated miles stay exactly capped.
     */
    private const val MILES_BASIS_TOLERANCE = 1e-6

    fun foldDeliveryCompleted(
        event: SequencedAppEvent,
        context: SessionFoldContext?,
        currentCostPerMile: Double?,
    ): FoldOutcome {
        val e = event.event
        val raw = e.payload as? DeliveryPayload
            ?: return FoldOutcome(context = context, skip = "DELIVERY_COMPLETED: missing/malformed payload")
        // #1598: the emitter never writes receipt money on an UNPROVEN payload; the fold enforces it, so a stray
        // total cannot reach RECEIPT_TOTAL. A null marker (every pre-#1598 event) takes today's path byte for byte.
        val p = if (raw.receiptScope == ReceiptScope.UNPROVEN) {
            raw.copy(totalPay = null, parsedPay = null, dropRealizedPay = null)
        } else raw
        val sid = e.sessionId
        val ctx = sid?.let { resolveContext(context, it, e.occurredAt) }
        val platformWire = ctx?.platform?.wire ?: Platform.Unknown.wire
        val odo = event.metadata?.odometer
        val completedAt = p.completedAt ?: e.occurredAt

        // #653: a full-receipt stamp on an IDENTITY-LESS drop of an ALREADY-delivered
        // (multi-delivery) job is SUSPECT. The signal the fold can see: this jobId already
        // delivered ≥1 drop this session (it is in the accumulated/hydrated `deliveredJobIds`),
        // this completion carries the whole `parsedPay` receipt with NO apportioned
        // `dropRealizedPay` share, AND it has no customer identity (both hashes null — the
        // #498/#517/#518 phantom class by construction; the payload copies the task's null hashes,
        // and identity-less drops are excluded from the apportion denominator upstream). Its
        // sibling drops' shares already sum to that receipt, so stamping the full receipt here
        // would double-count the period SUM. Drop the pay/tip/base rather than inflating.
        // The identity discriminator is LOAD-BEARING for history: the pre-#528 mint shape for a
        // legitimate receipted multi-drop stack was N−1 null-pay rows + ONE identity-BEARING row
        // carrying the whole receipt (the job's only money, usually folding LAST) — that row must
        // keep RECEIPT_TOTAL on the v3 refold, not be nulled. A single-delivery job (this jobId's
        // first/only drop) is likewise NOT flagged — a bare totalPay on the sole drop is correct.
        // Defense-in-depth behind the EffectMap identity firewall (which blocks new phantoms).
        val priorDeliveryForThisJob = ctx != null && p.jobId in ctx.deliveredJobIds
        val suspectFullReceipt =
            priorDeliveryForThisJob && p.parsedPay != null && p.dropRealizedPay == null &&
                p.customerHash == null && p.addressHash == null

        // #691 receipt-evidence predicate: a completion carries PAY-BEARING receipt evidence iff it
        // has an itemized receipt OR a POSITIVE bare total. `totalPay` is coerced from the pay screen
        // by `ParsedFieldsFactory.buildPostTask` as `f.double("totalPay") ?: 0.0`, so a transient
        // `delivery_summary_collapsed` frame that fails to parse its final value produces a $0.00
        // `PostTaskFields` — a pseudo-receipt. A real $0 delivery receipt isn't a thing, so a 0.0
        // total is NOT receipt evidence and must not suppress the offer-pay estimate. The same
        // predicate gates stamp-suppression at the EffectMap edge (one definition, two sites).
        val payBearingReceipt = p.parsedPay != null || (p.totalPay ?: 0.0) > 0.0

        // #691 mixed-receipt guard: an offer-pay ESTIMATE (an equal split of the offer total)
        // assumes the WHOLE job is receipt-less. If a sibling drop of this job already folded a REAL
        // receipt this session, mixing the two over-counts invisibly (the reported-total
        // reconciliation floors at 0), so a receipt-less drop of such a job keeps NONE. Defense-in-
        // depth behind the EffectMap job-scoped stamp condition (which is the primary control).
        // FIX 4: a null session context fails CLOSED — with no `receiptedJobIds` to consult we cannot
        // rule out a sibling receipt, so an OFFER_PAY estimate is withheld (matching the suspect
        // check's degraded-context under-count direction — never over-count on missing context).
        val jobAlreadyReceipted = ctx != null && p.jobId in ctx.receiptedJobIds
        val useOfferShare = ctx != null && !suspectFullReceipt &&
            p.dropRealizedPay == null && !payBearingReceipt &&
            p.offerPayShare != null && !jobAlreadyReceipted

        // Pay + basis. dropRealizedPay is a per-drop share (possibly of a multi-drop receipt); its
        // absence with a bare totalPay means the whole receipt landed on this one drop. With neither,
        // the #691 offer-pay estimate is the fallback before NONE. OFFER_PAY is evaluated ABOVE
        // RECEIPT_TOTAL so a STAMPED estimate on a $0-coerced pseudo-receipt folds as the estimate,
        // not as $0.00 — but ONLY when `offerPayShare` is present (null on ALL pre-#691 events), so a
        // historical $0-total row with no stamp still folds RECEIPT_TOTAL $0.00 byte-for-byte (no
        // PROJECTOR_VERSION bump; the un-stamped $0-pseudo-receipt residual rides to #703).
        val realizedPay = when {
            suspectFullReceipt -> null
            p.dropRealizedPay != null -> p.dropRealizedPay
            useOfferShare -> p.offerPayShare
            p.totalPay != null -> p.totalPay
            else -> null
        }
        val payBasis = when {
            suspectFullReceipt -> PayBasis.SUSPECT_FULL_RECEIPT
            p.dropRealizedPay != null -> PayBasis.DROP_SHARE
            useOfferShare -> PayBasis.OFFER_PAY
            p.totalPay != null -> PayBasis.RECEIPT_TOTAL
            else -> PayBasis.NONE
        }
        // tip/basePay only when this drop IS the job's sole drop — i.e. it carries the WHOLE receipt.
        // The apportioner stamps `dropRealizedPay` even on a single drop (its share == the total), so
        // a null-drop bare receipt OR a share equal to the receipt total is the sole-drop signal; a
        // smaller share is a stacked drop, which has no per-drop tip split yet (→ null). A suspect
        // full-receipt drop (#653) is never the sole drop — its siblings already carry the receipt.
        val receipt = p.parsedPay
        val soleDrop = !suspectFullReceipt && receipt != null &&
            soleDropOfReceipt(p.dropRealizedPay, receipt.total)
        val tip = if (soleDrop) receipt.totalTip else null
        val basePay = if (soleDrop) receipt.totalBasePay else null

        // Session time is allocated once in sequence order, even when completedAt runs backward.
        val prevAt = ctx?.legState?.completionHighWater?.let { maxOf(it, ctx.startedAt) } ?: ctx?.startedAt
        val realizedMinutes = prevAt?.let { (completedAt - it).coerceAtLeast(0L) / 60_000.0 }
        val completionHighWater = maxOf(ctx?.legState?.completionHighWater ?: completedAt, completedAt)

        // #688 phase B: consume this drop's per-leg mileage from the session leg accumulator.
        //  - milesToDropoff = this drop's own taskId entry (unambiguous).
        //  - milesToStore   = one store leg of THIS job, stamped ONLY on a leg-measured row (milesToDropoff
        //    != null). Exact NORMALIZED-chain store-form match wins (#688 review Fix 3 — the #159
        //    StoreKeys SSOT, so a payout form-drift like "StoreX #55" still matches the pickup form;
        //    a null payload storeName can't match, the #526/#557 "Unknown store" family), else the
        //    oldest unclaimed leg of the job (FIFO); claimed once (DEV-DECISION 2: no fabricated split —
        //    a shared-store stack's first drop claims the whole store leg, the sibling gets null).
        //  - A LEGACY row (missed DELIVERY_ARRIVED ⇒ milesToDropoff null) stamps NO store leg (#688
        //    review Fix 4) and retains the existing closed-store-leg retirement policy below.
        //    #1108: measured legs are provenance; the job and session budgets control money independently.
        val legState = ctx?.legState ?: LegState()
        val milesToDropoff = legState.pendingDropoffLegs[p.taskId]
        val storeLegs = legState.pendingStoreLegs
        val claimIdx = if (milesToDropoff != null) {
            val exact = if (p.storeName != null) {
                storeLegs.indexOfFirst {
                    it.jobId == p.jobId && it.storeName != null &&
                        StoreKeys.normalizedChain(it.storeName) == StoreKeys.normalizedChain(p.storeName)
                }
            } else {
                -1
            }
            if (exact >= 0) exact else storeLegs.indexOfFirst { it.jobId == p.jobId }
        } else {
            -1
        }
        val milesToStore = claimIdx.takeIf { it >= 0 }?.let { storeLegs[it].miles }

        // Allocation is forward-only: no completion rewrites a sibling's frozen row.
        val budget = legState.jobMileageBudgets[p.jobId]
        val remaining = budget?.let { (it.measured - it.allocated).coerceAtLeast(0.0) }
        val legSum = milesToDropoff?.let { (milesToStore ?: 0.0) + it }
        // A budget with no inbound anchor that has measured nothing knows no mileage: fold null, never a false 0.0.
        val jobAllocation = remaining?.takeUnless { !budget.anchored && budget.measured == 0.0 }
            ?.let { if (legSum != null) minOf(legSum, it) else it }
        val sessionRemaining = (legState.sessionMeasured - legState.sessionAllocated).coerceAtLeast(0.0)
        val realizedMiles = jobAllocation?.takeUnless { legState.sessionBudgetWithheld }?.let { minOf(it, sessionRemaining) }
        val milesBasis = when {
            realizedMiles == null -> MilesBasis.UNKNOWN
            legSum == null -> MilesBasis.LEGACY_SPAN
            realizedMiles < legSum - MILES_BASIS_TOLERANCE -> MilesBasis.BUDGET_CAPPED
            else -> MilesBasis.LEG_SUM
        }

        // Frozen economy — immutable historical fact.
        val (frozenCpm, costBasis) = when {
            ctx?.lastEvaluatedCostPerMile != null -> ctx.lastEvaluatedCostPerMile to CostBasis.OFFER_FROZEN
            currentCostPerMile != null -> currentCostPerMile to CostBasis.CURRENT_FALLBACK
            else -> null to CostBasis.NONE
        }
        // The fuel/non-fuel split is populated ONLY off the OFFER_FROZEN basis — the offer's own
        // evaluation carried it. CURRENT_FALLBACK/NONE deliveries have no split (the live economy read
        // supplies a bare cpm, not its components), so they stay null → the 4-step waterfall falls back
        // to 3-step for those rows (#659). By construction frozenFuelPerMile + frozenNonFuelPerMile ≈
        // frozenCostPerMile when all present.
        val frozenFuelPerMile = if (costBasis == CostBasis.OFFER_FROZEN) ctx?.lastEvaluatedFuelPerMile else null
        val frozenNonFuelPerMile = if (costBasis == CostBasis.OFFER_FROZEN) ctx?.lastEvaluatedNonFuelPerMile else null
        // #1133: a missing receipt does not erase recorded driving cost. Keep realizedPay null and
        // payBasis untouched so unknown pay remains distinguishable from a $0 receipt. A later
        // DELIVERY_ADJUSTMENT supplying pay recomputes net using this row's miles and frozen cpm.
        val netProfit = NetProfit.realized(realizedPay, realizedMiles, frozenCpm)

        val offerHashes = validOfferHashes(p.jobOfferHashes)
        val delivery = DeliveryFold(
            eventSequenceId = event.sequenceId,
            sessionId = sid,
            platform = platformWire,
            jobId = p.jobId,
            taskId = p.taskId,
            storeName = p.storeName,
            customerHash = p.customerHash,
            addressHash = p.addressHash,
            phaseStartedAt = p.phaseStartedAt,
            arrivedAt = p.arrivedAt,
            completedAt = completedAt,
            deadlineMillis = p.deadlineMillis,
            realizedPay = realizedPay,
            payBasis = payBasis,
            tip = tip,
            cashTip = null, // machine completions never carry a driver cash tip (#688)
            basePay = basePay,
            odometerAtCompletion = odo,
            realizedMiles = realizedMiles,
            realizedMinutes = realizedMinutes,
            frozenCostPerMile = frozenCpm,
            frozenFuelPerMile = frozenFuelPerMile,
            frozenNonFuelPerMile = frozenNonFuelPerMile,
            netProfit = netProfit,
            costBasis = costBasis,
            // #159 B1/B2: persist the FULL receipt store-form set on the one completion that carries
            // parsedPay (null on receipt-less sibling drops), so resolution reads running keys from
            // ROWS — every store of a multi-store stack stays keyed even after a payout-less re-run.
            payoutStoreForms = p.parsedPay?.customerTips
                ?.mapNotNull { it.type.takeIf { t -> t.isNotBlank() } }
                ?.takeIf { it.isNotEmpty() },
            milesToStore = milesToStore,
            milesToDropoff = milesToDropoff,
            milesBasis = milesBasis,
            jobOfferCount = offerHashes?.size,
            soleOfferHash = offerHashes?.singleOrNull(),
            jobOfferHashes = offerHashes,
            odometerAtArrival = legState.dropoffArrivalOdometers[p.taskId]
                ?.takeIf { it.arrivedAt == p.arrivedAt }?.odometer,
        )

        // #691: mark the job receipted once any drop folds RECEIPT EVIDENCE, so a later receipt-less
        // sibling of the same job is denied the offer-pay estimate (the mixed-receipt guard above).
        // Includes SUSPECT_FULL_RECEIPT (#653): its money was nulled, but the receipt still HAPPENED,
        // so it proves the job is not receipt-less. SSOT with the DAO hydration IN-list.
        val jobReceipted = payBasis in PayBasis.RECEIPT_EVIDENCE
        val newCtx = ctx?.copy(
            deliveries = ctx.deliveries + 1,
            deliveredJobIds = ctx.deliveredJobIds + p.jobId,
            receiptedJobIds = if (jobReceipted) ctx.receiptedJobIds + p.jobId else ctx.receiptedJobIds,
            // Advance the miles anchor only when this drop had an odometer, so a null-odometer drop
            // preserves the anchor available to a newly observed job. Completion time only advances
            // to the maximum seen, regardless of the timestamp order of the event log.
            prevDropOdometer = odo ?: ctx.prevDropOdometer,
            lastEventAt = maxOf(ctx.lastEventAt, e.occurredAt),
            lastOdometer = ctx.endpointAfter(odo),
            // #688: consume the claimed store leg + this drop's dropoff leg, then advance the leg
            // anchor to the completion odometer (null ⇒ anchor unchanged, miles roll forward).
            legState = legState.copy(
                dropoffArrivalOdometers = legState.dropoffArrivalOdometers - p.taskId,
                completionHighWater = completionHighWater,
                sessionAllocated = legState.sessionAllocated + (realizedMiles ?: 0.0),
                jobMileageBudgets = if (budget != null && realizedMiles != null) {
                    legState.jobMileageBudgets + (p.jobId to budget.copy(allocated = budget.allocated + realizedMiles))
                } else legState.jobMileageBudgets,
                prevLegOdometer = odo ?: legState.prevLegOdometer,
                pendingStoreLegs = when {
                    // Leg-measured row: consume the single claimed store leg.
                    claimIdx >= 0 -> storeLegs.filterIndexed { i, _ -> i != claimIdx }
                    // Preserve #688's conservative session-wide retirement of already-closed
                    // store legs (or unknown closure order). #1108 budgets independently prevent
                    // a sibling's surviving dropoff leg from spending the same job miles again.
                    milesToDropoff == null -> storeLegs.filter { leg ->
                        leg.closedAtOdometer != null && odo != null && leg.closedAtOdometer > odo
                    }
                    // Leg-measured row that found no store leg to claim: leave the queue untouched.
                    else -> storeLegs
                },
                pendingDropoffLegs = if (milesToDropoff != null) {
                    legState.pendingDropoffLegs - p.taskId
                } else {
                    legState.pendingDropoffLegs
                },
            ),
        )
        // #159: every DELIVERY_COMPLETED re-triggers store resolution for its job (job-scoped). The
        // payout is NOT threaded — resolution reads payoutStoreForms from the committed rows (B1).
        val resolution = StoreResolution(
            sessionId = sid,
            platform = platformWire,
            jobId = p.jobId,
            offerHashes = p.jobOfferHashes,
        )
        return FoldOutcome(context = newCtx, delivery = delivery, resolution = resolution)
    }

    /**
     * A completed pickup (#159) → one [PickupFold] visits row. `PICKUP_CONFIRMED` carries the full
     * `phaseStartedAt/arrivedAt/confirmedAt` progression; `storeKey` is stamped later by resolution.
     * Advances liveness like any session-attributed event (the pre-#159 `else` branch behaviour).
     */
    fun foldPickupConfirmed(event: SequencedAppEvent, context: SessionFoldContext?): FoldOutcome {
        val e = event.event
        val p = e.payload as? PickupPayload
            ?: return FoldOutcome(context = context, skip = "PICKUP_CONFIRMED: missing/malformed payload")
        val sid = e.sessionId
        val ctx = sid?.let { resolveContext(context, it, e.occurredAt) }
        val platformWire = ctx?.platform?.wire ?: Platform.Unknown.wire
        val pickup = PickupFold(
            eventSequenceId = event.sequenceId,
            sessionId = sid,
            platform = platformWire,
            jobId = p.jobId,
            taskId = p.taskId,
            storeName = p.storeName,
            phaseStartedAt = p.phaseStartedAt,
            arrivedAt = p.arrivedAt,
            confirmedAt = p.confirmedAt ?: e.occurredAt,
            deadlineMillis = p.deadlineMillis,
            activity = p.activity,
            storeAddress = p.storeAddress,
            odometerAtConfirmation = event.metadata?.odometer,
            jobOfferHashes = validOfferHashes(p.jobOfferHashes),
        )
        // #688: PICKUP_CONFIRMED advances the leg anchor only (parked — keeps the departure point
        // fresh for the to-dropoff leg), alongside the existing liveness advance.
        val odo = event.metadata?.odometer
        val newCtx = ctx?.let { it.advance(e.occurredAt, odo).copy(legState = it.legState.advanceAnchor(odo)) }
        return FoldOutcome(context = newCtx, pickup = pickup)
    }

    /** A payload's job offer hashes as the read model keeps them: distinct, or null when empty or any is blank. */
    private fun validOfferHashes(hashes: List<String>): List<String>? =
        hashes.takeIf { it.isNotEmpty() && it.all(String::isNotBlank) }?.distinct()
}
