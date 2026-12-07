package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.action.ActionTrigger
import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.action.OfferTapBinding
import cloud.trotter.log.gig.domain.config.EvidenceCategory
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.model.cards.FlowCardSnapshot
import cloud.trotter.log.gig.domain.state.AcceptedOfferEconomics
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.model.chat.ChatLineKind
import cloud.trotter.log.gig.domain.model.chat.ChatPersona
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.offer.PickupLeg
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.RequestedEffect
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload

sealed class AppEffect {

    /**
     * Optional idempotency key. When non-null, the effect is checked against
     * the `effects_fired` table during crash-recovery replay to prevent
     * duplicate execution. Only effects with observable side effects
     * (DB writes, notifications) need a key.
     */
    open val effectKey: String? get() = null

    /**
     * Log a domain [AppEvent] (the core of event sourcing). Entity assembly —
     * payload encoding + device metadata — happens at the executor edge (#354/#119);
     * the state layer emits pure domain data. `occurredAt` is observation-derived,
     * so the default key is identical between live execution and recovery replay (#300).
     *
     * [effectKeyOverride] lets a caller scope idempotency to a logical identity instead of
     * the observation timestamp — a once-per-thing event whose triggering screen can recur.
     * #518: DELIVERY_COMPLETED keys on the completed task so a re-entered PostTask receipt
     * (PostTask→nav→PostTask→nav) can't fire — and double-count — the same delivery twice
     * (06-17 db: real $23.62 and $11.20 deliveries each logged twice on a receipt flap). The
     * override must itself be replay-stable (taskId is minted deterministically).
     */
    data class LogEvent(
        val event: AppEvent,
        val effectKeyOverride: String? = null,
    ) : AppEffect() {
        override val effectKey: String get() = effectKeyOverride ?: "log:${event.type}:${event.occurredAt}"
    }

    // 2. Update UI (The Bubble)
    //
    // #566: per-task bubbles (a pickup/dropoff heads-up) carry a [dedupeScope] = the task id, so the
    // engine's effects_fired idempotency gate (which only acts on a non-null effectKey) collapses the
    // double fly-away that fired when two EffectMap sites emitted the same "Pickup: <store>" on
    // consecutive frames of one leg. The key is scoped to task + persona + content so it does NOT
    // suppress a legitimate re-emit: the same task switching persona (NAVIGATOR→SHOPPER) or a later,
    // distinct leg at the same store both produce a different key and still fire. One-shot bubbles
    // (offer/session/resume/paused/earnings) leave [dedupeScope] null → effectKey null → never deduped
    // (they may legitimately recur within the effects_fired window). persona.id for a Customer is the
    // store-flavored label ("<store>'s customer", #568), never raw customer text; merchant names
    // aren't PII; text.hashCode() avoids storing the literal in the table. NOTE: this reuses the
    // recovery-scoped effects_fired table for a cosmetic UI
    // dedup rather than the in-state lastAnnouncedPostTaskTaskId anchor — a deliberate, lighter trade
    // for a LOW cosmetic bug (UpdateBubble is an external effect, suppressed at the recovery gate
    // before markFired, so recovery replays are unaffected).
    data class UpdateBubble(
        val text: String,
        val persona: ChatPersona = ChatPersona.Dispatcher,
        val expand: Boolean = false,
        val dedupeScope: String? = null,
        /**
         * The originating session — the dash this chat line belongs to; null = genuinely
         * session-less, falls back to the active session at save time.
         *
         * #867: the chat save used to read `BubbleManager.activeSessionId` **at save time**, which
         * is the session of whichever platform produced the LAST recognized frame. While
         * multi-apping that flips constantly, so an Uber offer's outcome message could be filed
         * into the DoorDash session's chat — durable corruption of the per-session history, not
         * just the live view. Every emitter that has a session in scope stamps it here (the same
         * per-platform `sessionId` its sibling `logEffect(sessionId, …)` uses), so provenance
         * travels WITH the effect instead of being re-derived at the edge.
         */
        val sessionId: String? = null,
        /** What the line says, so a reader drops by kind and never matches [text] (#1351). */
        val kind: ChatLineKind = ChatLineKind.NOTE,
    ) : AppEffect() {
        override val effectKey: String? get() =
            dedupeScope?.let { "bubble:$it:${persona.id}:${text.hashCode()}" }
    }

    /**
     * Capture an evidence screenshot. [category] is the user-consent bucket
     * the engine's evidence gate (#426) checks against `EvidenceConfig` —
     * null (an effect that never declared one) never fires.
     */
    data class CaptureScreenshot(
        val filenamePrefix: String, // e.g. "offer" or "payout"
        val category: EvidenceCategory?,
        val metadata: String? = null // Optional context
    ) : AppEffect()

    data class ProcessTipNotification(
        val amount: Double,
        val storeName: String,
        val deliveredAt: String,
    ) : AppEffect()

    // Dash Paused!
    data class ScheduleTimeout(
        /**
         * How long to wait. **Ignored by the engine whenever [deadlineMs] is set** (#1054 round 4) —
         * that is the authority, and this is then only what a scheduler that did not understand
         * `deadlineMs` would fall back to.
         */
        val durationMs: Long,
        val type: TimeoutType,
        /**
         * Platform region this timer belongs to — threaded through TimeoutEvent →
         * Observation.Timeout so the fire routes back to the owning region instead
         * of Platform.Unknown (#342). Null = not platform-scoped.
         */
        val platform: Platform? = null,
        /**
         * Typed payload carried through the timer back into [Observation.Timeout]
         * (#366) — e.g. the deferred-click context when a downstream effect's
         * firing must wait for the UI to settle.
         */
        val payload: ObservationPayload? = null,
        /**
         * Absolute wall-clock instant the timer must fire at. When present the scheduler computes
         * the remainder at SCHEDULING time and [durationMs] is ignored (#1054 round 2).
         *
         * The engine is a queue: `process` enqueues into an UNLIMITED channel that one worker
         * drains in order, so an effect emitted during a crash-recovery burst can wait behind the
         * whole tail's effects before its timer is actually started — and a duration computed at
         * emit time then runs the FULL length late. `SideEffectEngine.scheduleTimer` REPLACES by
         * (type, platform), which prevents a duplicate timer, not a stale duration.
         *
         * Set by [cloud.trotter.log.gig.core.state.StateManagerV2]'s recovery re-arm AND, since
         * #1054 round 4, by every region-timer arm in `ModeEffects.diffDeadlineTimer`: a stepper
         * deadline IS a wall-clock instant (`obs.timestamp` is stamped from
         * `System.currentTimeMillis()` at capture), so handing it over makes a tail-REPLAYED arm
         * land on time instead of a full window late. The `OFFER_EXPIRY` and `SETTLE_UI` arms carry
         * it too since #1076, so every arm the state machine emits sets it (a settle arm is still
         * never replayed: the journal stores no screen targets).
         */
        val deadlineMs: Long? = null,
    ) : AppEffect()
    data class CancelTimeout(
        val type: TimeoutType,
        /**
         * Platform region whose timer of [type] to cancel (#438 item 1) — MUST match
         * the [ScheduleTimeout.platform] of the timer being cancelled. The engine keys
         * its timer registry by (type, platform), so two paused platforms hold their own
         * SESSION_PAUSED_SAFETY timer and one platform's resume-cancel no longer kills the
         * other's. Null = the non-platform-scoped timer of this type.
         */
        val platform: Platform? = null,
    ) : AppEffect()

    /**
     * #1056: look at [platform]'s screen again. Emitted when a session comes back Online on the SAME
     * session (a confirmed resume out of Paused, or an Offline-to-Online heal of a graced offline). The
     * frame gate drops a screen identical to the last admitted one, so without this an unchanged idle pill
     * never reaches the machine after a timer-confirmed resume, and a running total parked before the
     * pause, re-based UNCONFIRMED, can never get the fresh sighting that confirms it (#1055 H1).
     *
     * [after] is the resume edge's `obs.timestamp`, the instant the park was re-based to (`since`): only a frame
     * read strictly after it may spend the re-admission, the same strict test the park's confirmation uses.
     *
     * Unkeyed: repeating it costs one extra admitted frame. External, so a recovery replay skips it: the
     * restarted process's gate is empty anyway.
     */
    data class ReadmitScreen(val platform: Platform, val after: Long) : AppEffect()

    data object StartOdometer : AppEffect()
    data object StopOdometer : AppEffect()
    data object PauseOdometer : AppEffect()   // pause GPS while stationary; session total preserved
    data object ResumeOdometer : AppEffect()  // resume GPS after stationary pause

    /**
     * #556: a Shop & Deliver pickup just completed — fold its measured pace ([itemsShopped] over
     * [shopDurationMs] in-store) into the learned overall items/min. Idempotent per task so a
     * re-observed confirm can't double-count (mirrors the #518 DELIVERY_COMPLETED keying).
     */
    data class RecordShopRate(
        val platform: Platform,
        val itemsShopped: Int,
        val shopDurationMs: Long,
        val storeName: String?,
        val jobId: String,
        val taskId: String,
    ) : AppEffect() {
        // #588: platform-namespaced dedup key — a per-platform learned rate; the taskId is
        // per-platform-unique already, the wire prefix keeps the namespace disjoint (mirrors #438-B4).
        override val effectKey: String get() = "shop_rate:${platform.wire}:$taskId"
    }

    /**
     * #823 Phase 1: a units-denominated Shop & Deliver pickup just completed — fold its measured
     * items:units ratio ([itemsShopped] actually shopped vs the offer's quoted [offerUnitCount]) into
     * the learned per-platform ratio. Emitted alongside [RecordShopRate] only when the job's accepted
     * offer was units-denominated. Idempotent per task (same keying discipline).
     */
    data class RecordItemsPerUnitRatio(
        val platform: Platform,
        val offerUnitCount: Int,
        val itemsShopped: Int,
        val jobId: String,
        val taskId: String,
    ) : AppEffect() {
        override val effectKey: String get() = "items_per_unit_ratio:${platform.wire}:$taskId"
    }
    /**
     * Evaluate the pending offer. [offerHash] rides the async round-trip so the result
     * can be correlated back — a replaced offer must never inherit the previous offer's
     * evaluation (#345). [platform] is the offer's own provenance (derived from its
     * `sourceRuleId`, #438 item 8a) so the eval loopback can stamp identity onto the
     * result — an identity-less loopback lands on no region post-#682.
     */
    data class EvaluateOffer(
        val parsedOffer: ParsedOffer,
        val offerHash: String,
        val platform: Platform,
        /**
         * #1729: the offer's store leg, set exactly when its rule declares `distanceBasis: "delivery_leg"`. The edge
         * resolves the trip distance from it (a bounded wait and a lookup); null resolves to the parsed miles at once.
         */
        val pickupLeg: PickupLeg? = null,
        /** #1729: the presentation that asked; a result that waited lands only on it (`ObservationPayload.EvaluationResult`). */
        val instanceKey: String? = null,
        /**
         * #1729: the same presentation's frame that first showed the store's address. It hands that address to the
         * evaluation already waiting for it and is never evaluated on its own; the engine drops it otherwise.
         */
        val addressRefresh: Boolean = false,
        /**
         * #1773: the one retry for a presentation whose request died with the process. A full evaluation, but its store
         * leg comes from the in-memory cache only (no lookup is sent); without one, the parsed miles.
         */
        val recoveryRetry: Boolean = false,
    ) : AppEffect()

    /**
     * #823 Phase 2 — ask the engine (which owns the economy + learned pace) to re-price a
     * single-shop job's time at arrival; answered by Loopback(EFFECT_ARRIVAL_ESTIMATED).
     */
    data class EvaluateArrival(
        val platform: Platform,
        val jobId: String,
        val taskId: String,
        val accepted: AcceptedOfferEconomics,
        val observedItems: Int,
        /** #823 (Astra r2): the request this effect answers — the landing accepts only a result for THIS latch. */
        val requestedAt: Long,
    ) : AppEffect()

    /** Speak the offer story aloud. Fires on eval-landing. */
    data class SpeakOffer(val pending: PendingOffer, val platform: Platform, val job: Job?) : AppEffect()

    /**
     * The presentation's one chat row (the offer summary line), emitted beside [SpeakOffer] under the
     * same once-per-presentation rule: a re-quote, an enrich-as-variant hash change and a deadline
     * refresh write no second row. Not debounced behind [PostOfferNotification], so cancelling an old
     * hash's pending post can never lose it. [sessionId] is the originating session; null =
     * genuinely session-less, falls back to the active session at save time. Same #867 contract as
     * [UpdateBubble.sessionId], so the row is filed to the offer's own session rather than the
     * last-recognized-frame active one.
     */
    data class PostOfferChat(
        val pending: PendingOffer,
        val platform: Platform,
        val job: Job?,
        val sessionId: String?,
    ) : AppEffect()

    /**
     * Post the offer evaluation as a heads-up notification with Accept/Decline actions. Emitted by
     * [EffectMap] when the async evaluation lands on the pending offer (eval null → non-null) — not
     * fired inline from the [EvaluateOffer] loopback handler — so the offer's UI side-effects stay
     * first-class and testable. The app layer builds the shared story for text, persona and figures.
     */
    data class PostOfferNotification(
        val evaluation: OfferEvaluation,
        /** Legacy snapshot retained at the notification boundary; views render [pending]. */
        val offer: FlowCardSnapshot.Offer,
        val pending: PendingOffer,
        /** Keys the engine's delayed post so [CancelOfferNotification] can abort it (#436). */
        val offerHash: String?,
        /**
         * The offer's platform (#438 item 8a), derived from its `sourceRuleId`. Rides the
         * notification's Accept/Decline PendingIntent extras so the dispatched [UiInput]
         * carries a real target platform instead of deriving [Platform.Unknown].
         */
        val platform: Platform,
        /**
         * #1104: true when this post only REFRESHES an already-surfaced offer's countdown anchors
         * (the card's deadline moved on a same-hash re-render) — the handler updates the existing
         * notification silently; a fresh post (false) alerts once. The chat row is
         * [PostOfferChat]'s, never this post's. LAST so positional constructions stay valid.
         */
        val refreshOnly: Boolean = false,
        val requote: Boolean = false,
        /**
         * S2g: the platform's active job at the same step as [pending], so the heads-up maps an add-on
         * to the same COMBINED card the bubble shows (the bubble passes `region.activeJob`). Null when
         * no job is open.
         */
        val job: Job? = null,
    ) : AppEffect()

    /**
     * Abort a pending (not-yet-posted) offer notification (#436). Emitted by
     * [EffectMap] when the offer resolves (accept/decline/timeout): the post
     * is delayed ~750ms behind the screenshot settle, so without this an
     * actionable Accept/Decline heads-up could land AFTER the offer was
     * already gone.
     */
    data class CancelOfferNotification(val offerHash: String?) : AppEffect()

    /**
     * Perform an app-owned [RuleAction] on the platform app (#425) — the only
     * path by which gig.log ever taps a third-party UI. [targetRef] is the
     * ruleset-bound target (recognition data); the executor re-resolves it
     * against the live tree scoped to the platform's package and verifies the
     * node against the action's app-owned expectation before clicking.
     * [sourceRuleId] is the rule that supplied the binding — consent-gate
     * provenance (#422/#417). [trigger] records who initiated the fire: an
     * AUTOMATION fire must be covered by a granted capability at the engine's
     * consent gate, while a USER fire is its own consent (#417); integrity
     * checks (tier, package, label, throttle) apply to both.
     *
     * [offer] (#1239) is the offer an offer-control tap ([RuleAction.actsOnOffer]) was armed for:
     * its hash, presentation key, presentation instance and evaluation version. An AUTOMATION fire
     * of such an action is refused when it is null or no longer the platform's live presented
     * offer at dispatch. A USER fire carries it but is not gated on it.
     */
    data class PerformRuleAction(
        val action: RuleAction,
        val platform: Platform,
        val targetRef: NodeRef,
        val sourceRuleId: String?,
        val trigger: ActionTrigger,
        val offer: OfferTapBinding? = null,
    ) : AppEffect()

    /**
     * A rule-originated side effect.
     *
     * [keySuffix] disambiguates otherwise-identical effects across discrete
     * occurrences of the same rule (#604): a notification's rule-declared
     * effects have no per-arrival identity of their own (no dedupeKey), so
     * without a suffix every arrival of e.g. `doordash.notification.new_order`
     * collapses onto one global `effects_fired` key — the first notification
     * fires it, every later one silently no-ops as "already fired". Screen
     * observations pass `null` here: their cross-frame dedup (e.g.
     * `offer-ss-{parsedHash}`) is intended and must NOT be suffixed.
     */
    data class RequestEffect(
        val effect: RequestedEffect,
        val keySuffix: String? = null,
    ) : AppEffect() {
        override val effectKey: String
            get() = "effect:${effect.ruleId}:${effect.dedupeKey ?: effect.verb.wire}" +
                keySuffix?.let { ":$it" }.orEmpty()
    }

    data class StartSession(val sessionId: String, val platformName: String) : AppEffect() {
        override val effectKey: String get() = "start_session:$sessionId"
    }
    data class EndSession(
        val platformName: String? = null,
        /**
         * The session that just ENDED (#867) — the chat copy this effect posts belongs to it, not
         * to whatever session is active when the effect executes. Load-bearing on a grace-lapsed
         * end: the commit can ride a `GRACE_COMMIT` timer or a FOREIGN platform's frame, by which
         * point `BubbleManager.activeSessionId` is the other platform's dash (the #867 class); and
         * even single-app the ending region's session is already null at execute time, which would
         * file the line session-less. Null only for a caller with no session in scope.
         */
        val sessionId: String? = null,
    ) : AppEffect()
}