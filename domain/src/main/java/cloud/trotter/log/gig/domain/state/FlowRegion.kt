package cloud.trotter.log.gig.domain.state

import kotlinx.serialization.Serializable

import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation

/**
 * Region 0 — ground-truth screen interpretation.
 *
 * Reflects what the worker is looking at right now. Updates fast, transient.
 *
 * Flow region transitions on every accepted [FlowObservation]. No
 * plausibility gating — whatever rules say we're seeing, we believe.
 * Implausibility is handled at Region 2+.
 *
 * #438 item 7 (B3): offers no longer live here. They are **per-platform durable
 * state with screen-driven inputs** (an Uber `SYSTEM_ALERT_WINDOW` offer pending
 * behind a DoorDash screen; an offer surviving being buried; an offer needing an
 * expiry timer because its overlay can vanish without a frame) — the definition of
 * R2+, not R0's "fast, transient". They moved onto [PlatformRegion.pendingOffers].
 */
@Serializable
data class FlowRegion(
    val flow: Flow = Flow.Idle,
    val sourceRuleId: String? = null,
    val activePlatform: Platform? = null,
    val lastObservedAt: Long = 0,
)

/**
 * An offer that has been presented and is awaiting accept/decline/timeout.
 *
 * #438 item 7 (B3): owned by [PlatformRegion.pendingOffers] (a per-platform list, N≥1 —
 * ADR-0007's list-shaped slot). Today the list holds at most one presented offer per platform
 * (the single-offer replace semantics of the pre-B3 R0 slot, applied per platform); N>1 becomes
 * reachable only when #251's match-screen parse populates it.
 *
 * @param returnFlow The flow to return to on decline/timeout.
 * @param targets Named UI targets the offer rule bound on this screen
 *   (#425) — e.g. `"acceptButton"`/`"declineButton"` `NodeRef`s — retained
 *   so a later `UiInput` accept/decline can resolve the button to tap. The
 *   app-owned `RuleAction` registry consumes these; an absent name means the
 *   action is unavailable on this platform. The N>1 click→offer correlation
 *   contract (#251/vet M5) resolves a click to the offer whose [targets] contain
 *   the clicked node.
 * @param sourceRuleId The rule that matched the offer screen and supplied
 *   [targets] — consent-gate provenance (#422/#417) AND the offer's [platform] provenance.
 * @param declineCommittedAt Set (once) when a DECLINE-intent click is observed. CONTRACT: a
 *   ruleset must only emit `intent = decline_offer` for the control that COMMITS the decline
 *   server-side (DoorDash: the confirm sheet's button — its click rule is screen-scoped to
 *   `offer_popup_confirm_decline`; the offer card's first decline is the separate
 *   `initial_decline` intent). Once set, the offer's outcome is DECLINED regardless of any
 *   later click — the platform has already processed the decline, so a "Review offer"→Accept
 *   race cannot un-decline it (#594). [lastClickIntent] keeps recording the literal last click
 *   for forensics; this latch, not [lastClickIntent], decides the outcome.
 * @param acceptClickAt Set (once) the moment an ACCEPT-intent click first latches while the offer
 *   is still presented (#438 B3) — the honest accept moment, which becomes the minted job's
 *   [AcceptedOfferEconomics.acceptedAt] (the pre-B3 accept-stash captured the same click time).
 * @param acceptedAt Set (once) when the own flow leaves offer-presentation with the accept latch
 *   set (#438 B3, replacing the #526 accept stash) — its value is [acceptClickAt] (the honest
 *   accept moment). A non-null value marks the offer **accepted-pending-consumption**: its
 *   `OFFER_ACCEPTED` event already fired at that edge, and it now survives in the list purely so
 *   the mint can consume it — including across the F3 teardown race where a `waiting_for_offer`
 *   frame lands between the accept click and the first task frame. Consumed by the task edge
 *   (`acceptInputsFromPending`), cleared on supersession/revocation/session-end/accept-grace lapse.
 * @param firstEvalLandedAt Set (once) to the `obs.timestamp` of the FIRST evaluation that lands on
 *   this physical presentation (#830). Speak-once marker: `AppEffect.SpeakOffer` fires only when the
 *   previous state's marker was null, so a live-re-quoting card that churns through several
 *   enrich-as-variants (each re-evaluated) is read aloud ONCE per presentation while the heads-up
 *   notification still live-updates on every landing. PRESERVED across enrich-as-variant (the
 *   presentation is the same physical offer); reset only when the presentation is replaced/resolved
 *   and a fresh [PendingOffer] is minted.
 */
@Serializable
data class PendingOffer(
    val offerHash: String,
    val offerFields: ParsedFields.OfferFields,
    val presentedAt: Long,
    val evaluation: OfferEvaluation? = null,
    val returnFlow: Flow,
    val lastClickIntent: String? = null,
    val targets: Map<String, cloud.trotter.log.gig.domain.pipeline.NodeRef> = emptyMap(),
    val sourceRuleId: String? = null,
    val declineCommittedAt: Long? = null,
    val acceptClickAt: Long? = null,
    val acceptedAt: Long? = null,
    val firstEvalLandedAt: Long? = null,
    /**
     * When the platform's confirm-decline sheet was LAST observed over this presentation
     * (#1104/#1114; every admitted sighting overwrites it), preserved across enrich-as-variant. The
     * frame gate admits an unchanged sheet once, so this can be the sheet's first frame, not its
     * last (#1398): its age is never read. Never a commit: #1119 S2 reads it only at the leave,
     * where a sighting with no later card frame ([lastCardFrameAt]) DEMOTES the pooled offer — it
     * stays recorded but can never be linked.
     */
    val declineSheetSeenAt: Long? = null,
    /**
     * When the card's own countdown will reach zero (#1104): `frame timestamp + remaining seconds`,
     * refreshed on every card frame that carries a countdown, kept when a frame lacks one. A frame
     * exit at/after this instant (minus the platform's slack) is an EXPIRY whatever else was seen — the
     * evidence that separates a real decline from a cancelled sheet whose offer then ran out. The
     * expiry timer's own leave does not read it (#1610: a sheet with no card after it demotes).
     */
    val countdownExpiresAt: Long? = null,
    /**
     * #1119 S2: this presentation's identity, `"<platform wire>:<presentedAt>"`, minted with the presentation and kept by
     * every enrich. Null only on a presentation built before S2 or by hand; [instanceKey] covers both.
     */
    val instanceId: String? = null,
    /**
     * #1119 S2: `obs.timestamp` of the last admitted card frame of this presentation (the fresh push, a same-hash
     * enrich or an enrich-as-variant; never the confirm-decline sheet). A card frame after the last sheet sighting
     * means the dasher came back from the sheet, so the sighting demotes nothing.
     */
    val lastCardFrameAt: Long? = null,
    /**
     * #1097: `obs.timestamp` of the first admitted frame of this sheet opening that carried the confirm-decline
     * button binding; null = no automatic confirm tap armed. The sheet is admitted more than once per decline, so
     * without this latch each frame armed its own tap. Recognizing the sheet never sets it: a frame without the binding arms nothing. A card frame
     * after it ([lastCardFrameAt], the sheet was cancelled) clears it, a new presentation starts null, and crash
     * recovery drops it (an armed tap does not survive the crash). Default null, so an older snapshot decodes.
     */
    val confirmDeclineArmedAt: Long? = null,
    /**
     * #1773: this presentation's evaluation was asked for in THIS process. True for every offer the machine builds (a
     * fresh presentation, an enrich-as-variant, the retry below) and, being `@Transient`, in a decoded snapshot. Only
     * crash recovery clears it, on an offer with no evaluation (`recoveryHygiene`), because its request died with the
     * process. The first card frame of that presentation after the restore sets it again, and that edge asks for the
     * one retry (`OfferEffects`). Never persisted, so no snapshot or journal row changes.
     */
    @kotlinx.serialization.Transient
    val evaluationRequested: Boolean = true,
) {
    /** #1119 S2: the one identity every pool, timer, outcome and effect key reads. */
    val instanceKey: String get() = instanceId ?: "$offerHash@$presentedAt"

    /**
     * The offer's own platform (#438 item 7/8a), from its [sourceRuleId] via the [Platform]
     * registry — NOT the global `FlowRegion.activePlatform` mirror this pack removes. The single
     * SSOT for deriving an offer's platform (the former `EffectMap.offerPlatform` /
     * `BubbleViewModel` inline chain / `offerBelongsToRegion` all route here). [Platform.Unknown]
     * when the offer carries no attributed rule provenance.
     */
    val platform: Platform get() = Platform.fromRuleId(sourceRuleId)

    /**
     * How the platform presented this offer (#881) — a read-through to the parsed offer's own
     * [cloud.trotter.log.gig.domain.model.offer.ParsedOffer.offerKind], NOT a second copy (the
     * parse is the single source; a stored duplicate would drift on enrich-as-variant). Null on
     * every platform whose ruleset has no such concept. Read by the #830 replace diff to tell a
     * direct-preempts-match supersession from an anomalous clobber.
     */
    val offerKind: cloud.trotter.log.gig.domain.model.offer.OfferKind?
        get() = offerFields.parsedOffer.offerKind
}
