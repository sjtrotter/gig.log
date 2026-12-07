package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.action.OfferTapBinding
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.model.cards.FlowCardSnapshot
import cloud.trotter.log.gig.domain.model.chat.ChatLineKind
import cloud.trotter.log.gig.domain.model.chat.ChatPersona
import cloud.trotter.log.gig.core.state.model.RegionDecisions
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferReceivedPayload
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.OfferIntent
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.wake
import timber.log.Timber

/**
 * #438 item 7 (B3, vet L4) — the offer-lifecycle effect diffs, extracted from the retired
 * `EffectMap.diffFlowRegion` (which had diffed the shared global R0 offer slot). `internal`
 * extensions on [EffectMap] (mirroring the [OfferLifecycle] stepper move; [EffectMap] is past the
 * #237 ceiling). Diffs THIS platform's owned [PlatformRegion.pendingOffers] before/after a step.
 *
 * **Event payload shapes AND emission edges are both contract** (vet H2): the projector and the
 * replay oracles must see identical OFFER_* streams for single-platform sessions, so this mirrors
 * the pre-B3 scalar logic verbatim on the single PRESENTED offer of the owned list.
 *
 * #1119 S2: the OUTCOME of an offer is no longer read off this diff. The stepper decides it (`OfferLifecycle`,
 * `OfferPool.kt`) and records an `OfferOutcomeDecision`; this function emits each one first, in order, keyed
 * `log:<type>:<instanceKey>` so an instance can log one outcome however its leave, link or shift end is replayed. A
 * pooled offer posts no chat line; a link or a confirmed decline does.
 */
internal fun EffectMap.diffOfferLifecycle(
    prev: PlatformRegion,
    next: PlatformRegion,
    obs: Observation,
    sessionId: String?,
    decisions: RegionDecisions,
): List<AppEffect> = buildList {
    for (d in decisions.offerOutcomes) {
        val payload = OfferPayload(
            offerHash = d.offer.offerHash,
            parsedOffer = d.offer.offerFields.parsedOffer,
            evaluation = d.offer.evaluation,
            outcome = d.outcome,
            presentedAt = d.offer.presentedAt,
            decidedAt = d.decidedAt,
            returnFlow = d.offer.returnFlow,
            description = d.description,
            offerInstanceId = d.instanceKey,
            linkedJobId = d.linkedJobId,
            ambiguousJobIds = d.ambiguousJobIds,
            declineEvidence = d.declineEvidence,
        )
        add(logEffect(d.sessionId, d.outcome, d.occurredAt, payload, effectKeyOverride = "log:${d.outcome}:${d.instanceKey}"))
        // #601: the chat states what actually happened, off the SAME logged outcome. #881: a direct offer taking a
        // match display's slot is expected, so it posts no line.
        if (d.announce && !d.supersededByDirect) {
            add(
                AppEffect.UpdateBubble(
                    outcomeCardText(d.outcome) + (if (d.replaced) ", replaced by a new offer" else ""),
                    persona = ChatPersona.Dispatcher,
                    sessionId = d.sessionId,
                    kind = ChatLineKind.OFFER_OUTCOME,
                ),
            )
        }
    }

    // The single PRESENTED offer (accepted-pending-consumption survivors excluded), so this diff is
    // the exact scalar prevOffer/nextOffer of the pre-B3 R0 slot, per platform.
    val prevOffer = prev.pendingOffers.lastOrNull { it.acceptedAt == null }
    val nextOffer = next.pendingOffers.lastOrNull { it.acceptedAt == null }
    val platform = next.platform

    // Offer presented (fresh receive). OFFER_RECEIVED logged with the full parsed offer; the rich
    // evaluation lands on the closing OFFER_ACCEPTED/DECLINED/TIMEOUT payload. The EvaluateOffer
    // platform is the OFFER's own provenance (#438 8a) so the eval loopback lands on the owning
    // region. Arms the OFFER_EXPIRY safety timer (vet H1).
    if (prevOffer == null && nextOffer != null) {
        val offer = nextOffer.offerFields
        val receivedPayload = OfferReceivedPayload(
            offerHash = nextOffer.offerHash,
            parsedOffer = offer.parsedOffer,
            presentedAt = nextOffer.presentedAt,
            platform = platform.name,
            returnFlow = nextOffer.returnFlow,
            offerInstanceId = nextOffer.instanceKey,
        )
        add(logEffect(sessionId, AppEventType.OFFER_RECEIVED, obs.timestamp, receivedPayload))
        add(evaluateOffer(nextOffer))
        addAll(armOfferExpiry(nextOffer, platform, obs))
    }

    // Offer's presented hash changed. TWO sub-cases (#830):
    //   (a) REPLACE — a genuinely different presentation (different or null presentationKey): the OLD
    //       offer left (#1119 S2: its outcome, if it has one yet, is a stepper decision emitted above;
    //       a pooled one has none) — AND, since #1069, log the NEW offer's own OFFER_RECEIVED: a replace
    //       is a second offer (the DoorDash default path for consecutive same-store offers), and
    //       `AppEffect.LogEvent` is the ONLY `app_events` writer (a rule `log` effect is a DEBUG line),
    //       so without it the second offer had an outcome row but no received row.
    //   (b) ENRICH-AS-VARIANT — a churned re-render of the SAME physical presentation
    //       (matching non-null presentationKey): the offer did NOT leave, so NO OFFER_TIMEOUT and no
    //       "offer replaced" bubble — that would log a phantom outcome + a resolution card for an
    //       offer still on screen.
    // BOTH cancel the OLD hash's heads-up banner, re-evaluate the new variant (economics moved by
    // definition), and re-ARM the OFFER_EXPIRY timer with the NEW hash:
    //   * Heads-up cancel — [cloud.trotter.log.gig.ui.bubble.BubbleManager.offerNotificationId] is
    //     keyed PER offerHash, so a churned variant's fresh heads-up posts under a NEW id on its
    //     eval-land; the OLD hash's banner would otherwise strand until the OS timeout AND a tap on
    //     it would carry a stale hash that no longer matches the presented offer (→ abort to manual,
    //     #438 B3 MED-1). Dismissing it keeps exactly ONE live offer banner per presentation — the
    //     #457 intent, applied to the churned hash. (This is the ONE deviation from #830's design
    //     comment, which said enrich emits no cancel; the comment assumed the heads-up updates
    //     in place, which the per-hash notification id does not provide.)
    //   * Timer re-arm — the outstanding timer's payload carries the OLD hash and would match
    //     nothing on fire, so a churning offer would otherwise never time out. For the variant the
    //     deadline stays anchored on the ORIGINAL presentedAt ([armOfferExpiry] computes
    //     `presentedAt + ttl`, and enrich KEPT presentedAt) so churn can never extend an offer's
    //     TTL; the (type,platform) timer key makes the re-arm a supersede.
    if (prevOffer != null && nextOffer != null && prevOffer.offerHash != nextOffer.offerHash) {
        val replaced = !samePresentation(prevOffer, nextOffer)
        if (replaced) {
            // #1069 (fable review F1): the replacing offer is a NEW offer — its OFFER_RECEIVED row.
            add(
                logEffect(
                    sessionId, AppEventType.OFFER_RECEIVED, obs.timestamp,
                    OfferReceivedPayload(
                        offerHash = nextOffer.offerHash,
                        parsedOffer = nextOffer.offerFields.parsedOffer,
                        presentedAt = nextOffer.presentedAt,
                        platform = platform.name,
                        returnFlow = nextOffer.returnFlow,
                        offerInstanceId = nextOffer.instanceKey,
                    ),
                ),
            )
        }
        // #457/#830: dismiss the OLD hash's heads-up (dead offer on replace, stale-hash banner on a
        // churn) so a tap can't resolve against a hash that is no longer presented.
        add(AppEffect.CancelOfferNotification(prevOffer.offerHash))
        add(evaluateOffer(nextOffer))
        addAll(armOfferExpiry(nextOffer, platform, obs))
    }

    // Evaluation landed (async loopback) → the heads-up notification + spoken read, both off the
    // evaluation. Keyed on eval arriving in state (same offer, null → non-null). This block fires on
    // the eval-land STEP, where the presented hash is stable (the #830 enrich-as-variant step CLEARS
    // the evaluation, so `landedEval` is null there — the eval lands on a LATER loopback step whose
    // hash matches), so the same-hash condition still holds for every landing, variant or not.
    // #1104: a SAME-hash refresh whose countdown end MOVED — either direction, any amount — re-arms
    // the OFFER_EXPIRY timer for the new end and, when the evaluation already landed, re-posts the
    // heads-up notification with the fresh expiry anchors (no re-speak, no chat card). Re-arming on
    // every change is the only stateless way to keep the timer honest: the effect diff never learns
    // which deadline was actually armed, so a slack-tolerant compare against the PREVIOUS frame let
    // small per-frame drifts accumulate past the armed end and fire the stale timer on a live offer
    // (Astra r4). The (type, platform) timer key makes each arm a supersede.
    if (prevOffer != null && nextOffer != null && prevOffer.offerHash == nextOffer.offerHash) {
        // #1773: the first card frame after a restore of a presentation whose request died with the process asks for
        // its one retry: a full evaluation of the same instance, with no receive and no cancel. It carries this
        // frame's store leg, so it is never also an address hand-over.
        // #1729: otherwise the same presentation's frame that first shows the store's address (a parsed field,
        // whatever the platform) hands it to the evaluation waiting at the edge. No receive, no cancel, no second
        // evaluation.
        if (!prevOffer.evaluationRequested && nextOffer.evaluationRequested && nextOffer.evaluation == null) {
            add(evaluateOffer(nextOffer, recoveryRetry = true))
        } else if (prevOffer.offerFields.pickupLeg?.address == null && nextOffer.offerFields.pickupLeg?.address != null) {
            add(evaluateOffer(nextOffer, addressRefresh = true))
        }
        val newEnd = nextOffer.countdownExpiresAt
        if (newEnd != null && newEnd != prevOffer.countdownExpiresAt) {
            addAll(armOfferExpiry(nextOffer, platform, obs))
            val eval = nextOffer.evaluation
            if (eval != null && prevOffer.evaluation != null) {
                add(
                    AppEffect.PostOfferNotification(
                        refreshOnly = true,
                        evaluation = eval, offer = offerCardOf(nextOffer, eval), pending = nextOffer, offerHash = nextOffer.offerHash,
                        platform = nextOffer.platform, job = next.activeJob,
                    )
                )
            }
        }
    }

    val landedEval = nextOffer?.evaluation
    if (prevOffer != null && nextOffer != null && landedEval != null &&
        prevOffer.offerHash == nextOffer.offerHash && prevOffer.evaluation == null
    ) {
        val offerCard = offerCardOf(nextOffer, landedEval)
        // The heads-up notification live-updates on EVERY landing (a re-quoted card should show the
        // fresh numbers — a feature). The spoken read and the chat row fire ONCE per physical
        // presentation (#830): only when the PREVIOUS state had no eval-landed marker, so a churning
        // offer that re-evaluates on each variant is read aloud and logged exactly once.
        add(
            AppEffect.PostOfferNotification(
                landedEval, offerCard, nextOffer, nextOffer.offerHash, nextOffer.platform,
                job = next.activeJob, requote = prevOffer.firstEvalLandedAt != null,
            )
        )
        if (prevOffer.firstEvalLandedAt == null) {
            add(AppEffect.PostOfferChat(nextOffer, nextOffer.platform, next.activeJob, sessionId))
            add(AppEffect.SpeakOffer(nextOffer, nextOffer.platform, next.activeJob))
        }
    }

    // The presented offer left presentation this step (pooled, declined, an accept becoming a survivor). Its
    // heads-up and its expiry timer go with it; its outcome, if it has one yet, was emitted above (#1119 S2).
    if (prevOffer != null && nextOffer == null) {
        add(AppEffect.CancelOfferNotification(prevOffer.offerHash))
        addAll(cancelOfferExpiry(platform))
    }

    // Click feedback (ACK) — instant "Accepting…/Declining…" for a tap on the presented offer,
    // scoped to the OBSERVING platform (a click steps only obs.platform's region). #601: an ACK,
    // not an outcome claim — the committed card fires from the resolution block above.
    if (obs.platform == platform && obs is Observation.Click && prevOffer != null && nextOffer != null) {
        val fields = obs.parsed as? cloud.trotter.log.gig.domain.state.ParsedFields.ClickFields
        val declineCommitted = (nextOffer.declineCommittedAt ?: prevOffer.declineCommittedAt)
        when (fields?.intent) {
            OfferIntent.ACCEPT ->
                if (declineCommitted != null) {
                    Timber.w(
                        "Accept click ignored (#594): decline already committed at %d — decline stands",
                        declineCommitted,
                    )
                    add(
                        AppEffect.UpdateBubble(
                            "Already declined. Accept won't go through.",
                            persona = ChatPersona.Dispatcher,
                            sessionId = sessionId,
                            kind = ChatLineKind.ACTION_ACK,
                        )
                    )
                } else {
                    add(
                        AppEffect.UpdateBubble(
                            "Accepting…", persona = ChatPersona.Dispatcher, sessionId = sessionId,
                            kind = ChatLineKind.ACTION_ACK,
                        )
                    )
                }
            OfferIntent.DECLINE -> add(
                AppEffect.UpdateBubble(
                    "Declining…", persona = ChatPersona.Dispatcher, sessionId = sessionId, kind = ChatLineKind.ACTION_ACK,
                )
            )
        }
    }
}

/** #1119 S2: schedule/cancel the store-less hold's cap wake — the [PlatformRegion.heldWorkFrame] mirror of the graces. */
internal fun EffectMap.diffHeldWorkTimer(prev: PlatformRegion, next: PlatformRegion, obs: Observation): List<AppEffect> =
    diffDeadlineTimer(
        prev = prev.heldWorkFrame?.wake,
        next = next.heldWorkFrame?.wake,
        type = TimeoutType.STORELESS_HOLD,
        platform = next.platform,
        obs = obs,
    )

/**
 * Arm the [TimeoutType.OFFER_EXPIRY] safety timer for a presented offer (vet H1) — the
 * GRACE_COMMIT mechanism (an effect, never a reducer arm). Deadline = the card's own countdown end
 * ([PendingOffer.countdownExpiresAt] — `frame timestamp + remaining seconds`, refreshed per frame,
 * #1104), else `presentedAt + 120s` de-facto TTL. NEVER `presentedAt + countdown`: the countdown is
 * the REMAINING time at the frame that read it, so on a platform that re-renders the card (DoorDash
 * 8.97.8 every ~3 s) that formula fires the timer a millisecond after any refreshed frame and
 * times out a live offer (Astra #1104 r3). The payload carries the presentation's instance key (#1119 S2) and its
 * offerHash, so the fire resolves by instance (by hash only for a pre-S2 timer, vet M5).
 *
 * #1076: the arm carries that deadline as `deadlineMs`, like every region timer, so an arm that waits behind a
 * backlog in the engine's queue still fires on the deadline rather than a full window late.
 */
private fun EffectMap.armOfferExpiry(
    offer: PendingOffer,
    platform: Platform,
    obs: Observation,
): List<AppEffect> {
    val deadline = offer.expiryDeadline()
    return listOf(
        AppEffect.ScheduleTimeout(
            durationMs = (deadline - obs.timestamp).coerceAtLeast(1L),
            type = TimeoutType.OFFER_EXPIRY,
            platform = platform,
            payload = offer.expiryPayload(),
            deadlineMs = deadline,
        ),
    )
}

/**
 * When a presented offer's [TimeoutType.OFFER_EXPIRY] fires: the card's own countdown end, else `presentedAt` plus
 * the default TTL. The one definition, read by the live arm and by crash recovery (#1076), which times out a
 * restored card past it and re-arms one before it.
 */
internal fun PendingOffer.expiryDeadline(): Long =
    countdownExpiresAt ?: (presentedAt + EffectMap.OFFER_EXPIRY_DEFAULT_MS)

/** The identity an [TimeoutType.OFFER_EXPIRY] fire resolves by: this presentation's instance key, then its hash. */
internal fun PendingOffer.expiryPayload(): ObservationPayload.OfferExpiry =
    ObservationPayload.OfferExpiry(offerHash, instanceKey)

/**
 * The heads-up / bubble offer snapshot for [offer] (#578 — ONE builder so the two can't drift).
 * #1104: the countdown anchors are the offer's own frame-anchored expiry and the bar's total is the
 * presentation→expiry span — never presentedAt + a REFRESHED remaining count.
 */
private fun offerCardOf(offer: PendingOffer, evaluation: OfferEvaluation): FlowCardSnapshot.Offer {
    val expiresAt = offer.countdownExpiresAt
    return FlowCardSnapshot.Offer.from(
        parsedOffer = offer.offerFields.parsedOffer,
        evaluation = evaluation,
        offerHash = offer.offerHash,
        phaseStartedAt = offer.presentedAt,
        expiresAt = expiresAt,
        countdownSeconds = expiresAt?.let { ((it - offer.presentedAt) / 1000L).toInt() },
    )
}

/**
 * The evaluation request for [offer]: its parsed offer, its store leg (#1729; null unless its rule declares
 * `distanceBasis: "delivery_leg"`) and its presentation's instance key, all plain data. The edge decides the trip
 * distance from them; the platform is the offer's own provenance (#438 8a).
 */
private fun evaluateOffer(offer: PendingOffer, addressRefresh: Boolean = false, recoveryRetry: Boolean = false) =
    AppEffect.EvaluateOffer(
        parsedOffer = offer.offerFields.parsedOffer,
        offerHash = offer.offerHash,
        platform = offer.platform,
        pickupLeg = offer.offerFields.pickupLeg,
        instanceKey = offer.instanceKey,
        addressRefresh = addressRefresh,
        recoveryRetry = recoveryRetry,
    )

private fun EffectMap.cancelOfferExpiry(platform: Platform): List<AppEffect> =
    listOf(AppEffect.CancelTimeout(TimeoutType.OFFER_EXPIRY, platform))

/**
 * Are these two presented offers the SAME physical presentation (#830)? Mirrors the stepper's
 * `isSamePresentation`: true iff both carry a non-null, matching
 * [cloud.trotter.log.gig.domain.model.offer.ParsedOffer.presentationKey]. Fail-CLOSED — a null key
 * on either side reads as NOT the same, so the effect diff falls back to the pre-#830 replace
 * treatment (the old offer leaves, the new one is received + re-spoken). Kept in lockstep with the stepper so
 * a hash change the stepper enriched-as-variant is diffed as an enrich here, and one it replaced is
 * diffed as a replace — the two must never disagree.
 */
private fun samePresentation(prev: PendingOffer, next: PendingOffer): Boolean {
    val prevKey = prev.offerFields.parsedOffer.presentationKey ?: return false
    val nextKey = next.offerFields.parsedOffer.presentationKey ?: return false
    return prevKey == nextKey
}

/**
 * HUD-initiated accept/decline (bubble buttons / own-notification actions) → perform the app-owned
 * action, aimed by the target the offer rule bound (#425). #438 B3 (vet M4): resolves the offer by
 * the tap's OWN carried identity — `(platform, offerHash)` against that platform's owned
 * `pendingOffers`. The pre-B3 global-flow `OfferPresented` gate is GONE (it dropped the headline
 * multiplatform case — acting on a buried Uber overlay offer from its heads-up while DoorDash owns
 * the screen). Found → act; not found → WARN + abort to manual. A UiInput never changes flow.
 */
internal fun EffectMap.diffOfferAction(obs: Observation, next: cloud.trotter.log.gig.domain.state.AppState): List<AppEffect> {
    if (obs !is Observation.UiInput) return emptyList()
    val action = when (obs.action) {
        OfferIntent.ACCEPT -> cloud.trotter.log.gig.domain.action.RuleAction.ACCEPT_OFFER
        OfferIntent.DECLINE -> cloud.trotter.log.gig.domain.action.RuleAction.DECLINE_OFFER
        else -> return emptyList()
    }
    val platform = obs.platform.takeIf { it != Platform.Unknown }
    // Resolve the acted offer within its OWN platform's list, by carried offerHash. The
    // presented-offer fallback applies ONLY to a hash-less legacy dispatch: a tap that CARRIED a
    // hash which no longer matches is a stale banner racing a replacement — it must WARN + abort
    // to manual (spec M4; adversarial-review MED-1), never act on the offer that replaced it.
    val region = platform?.let { next.regions.platforms[it] }
    val offer = region?.let { r ->
        if (obs.offerHash != null) r.pendingOffers.firstOrNull { it.offerHash == obs.offerHash }
        else r.presentedOffer()
    }
    val target = offer?.targets?.get(action.targetBindName)
    return when {
        platform == null || offer == null -> {
            Timber.w(
                "Offer action %s dropped (#438 B3): no offer for carried identity " +
                    "(platform=%s, offerHash=%s) — aborting to manual",
                action.wire, platform?.wire, obs.offerHash,
            )
            emptyList()
        }
        target == null -> {
            Timber.w(
                "No '%s' target bound for %s — %s unavailable, leaving it to the user (#457)",
                action.targetBindName, platform.wire, action.wire,
            )
            emptyList()
        }
        else -> {
            Timber.i("Offer action %s firing on %s (#457)", action.wire, platform.wire)
            listOf(
                AppEffect.PerformRuleAction(
                    action, platform, target, offer.sourceRuleId,
                    trigger = cloud.trotter.log.gig.domain.action.ActionTrigger.USER,
                    offer = OfferTapBinding.of(offer),
                ),
            )
        }
    }
}
