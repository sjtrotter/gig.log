package cloud.trotter.log.gig.domain.pipeline

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform

/**
 * The unified event type that the pipeline produces and the state machine
 * consumes. Extends [StateEvent] so it can flow through the existing
 * state machine merge alongside engine events.
 *
 * The `platform` for an observation defaults to [Platform.fromRuleId] on
 * [ruleId]; subtypes that receive no ruleId ([Timeout], [UiInput], [Loopback])
 * carry an explicit `targetPlatform` that takes precedence (#342 / #438 8a).
 */
sealed interface Observation : cloud.trotter.log.gig.domain.model.state.StateEvent {
    override val timestamp: Long
    val captureId: String?
    val ruleId: String?
    val metadata: ReplayMetadata

    /** Derived platform from [ruleId]. */
    val platform: Platform get() = Platform.fromRuleId(ruleId)

    /**
     * An observation that carries flow/mode/parsed-field state contributions.
     * This is the IR boundary between rules (Layer 2) and the state machine
     * (Layer 3).
     */
    sealed interface FlowObservation : Observation {
        val flow: Flow?
        val modeHint: Mode?
        val parsed: ParsedFields
        /** Platform-specific screen/event identity for debugging and bridging. */
        val target: String?
        /** Rule-originated side effects to execute. */
        val effects: List<RequestedEffect>
        /**
         * Named UI targets the matched rule's `bind` block resolved on this
         * screen (#425) — e.g. `"declineButton"` → the decline button's
         * [NodeRef]. Recognition-layer *data*; the app-owned `RuleAction`
         * registry decides whether anything is ever done with them.
         */
        val targets: Map<String, NodeRef>
        /** Per-trigger overrides that replace built-in transition defaults. */
        val transitionOverrides: Map<TransitionTrigger, List<RequestedEffect>>
    }

    /** A screen classification from the accessibility window pipeline. */
    data class Screen(
        override val timestamp: Long,
        override val captureId: String?,
        override val ruleId: String?,
        override val metadata: ReplayMetadata,
        override val flow: Flow?,
        override val modeHint: Mode?,
        override val parsed: ParsedFields,
        override val target: String? = null,
        override val effects: List<RequestedEffect> = emptyList(),
        override val targets: Map<String, NodeRef> = emptyMap(),
        override val transitionOverrides: Map<TransitionTrigger, List<RequestedEffect>> = emptyMap(),
        /**
         * The rule-declared offer surface this frame renders (#1104/#1114, `state.offerSurface`) —
         * `DECLINE_CONFIRM` for the confirm-decline sheet; null when the rule declares nothing
         * (the card, or a non-offer surface). Recognition-layer DATA the offer lifecycle reads.
         */
        val offerSurface: cloud.trotter.log.gig.domain.state.OfferSurface? = null,
        /** Rule-declared no-orders evidence; bare Idle does not establish abandonment (#1312). */
        val idleSurface: cloud.trotter.log.gig.domain.state.IdleSurface? = null,
        /**
         * Rules that matched this frame while their declared parse yielded nothing (#1036) —
         * the winning rule, plus any branch that matched-then-`Skip`ped on the way to it.
         *
         * A DIAGNOSTIC passenger, carried here for one reason: the counting must happen
         * POST-admission (after the content/platform gates and `FrameGate` dedup), or a dasher
         * parked on a rotted screen inflates the census with debounced duplicates and a disabled
         * platform accrues counts at all. Classification is where the evidence exists; admission
         * is where it may be counted; this is the ride between them. Nothing reads it to decide
         * anything, and it is never serialized into a capture envelope.
         */
        val parseShortfalls: List<ParseShortfall> = emptyList(),
        /**
         * The winning branch's shape (`CompiledBranch.shape`, #1571); null for an UNKNOWN frame or a branch that
         * declares none. A DIAGNOSTIC passenger beside [parseShortfalls]: the parse-rot tracker reads it to tell
         * whether a healthy frame counts toward its rule's parse sample. Nothing reads it to decide anything, and it is
         * never serialized into a capture envelope.
         */
        val matchedShape: String? = null,
        /**
         * When the screen's tree was READ (#1056), on the same clock as [timestamp]; null when unknown (a hand-built
         * or replay-harness frame), and then [timestamp] stands in. [timestamp] is when the frame was classified, which
         * can be later: a tree read before a resume and still buffered is classified after it. The settle gate's
         * freshness test reads this so such a frame cannot confirm a park re-based by the resume.
         */
        val acquiredAt: Long? = null,
        /**
         * #1708: gig.log's GPS odometer total in miles, read once when the state manager admitted this frame
         * (`StateManagerV2`) and journaled with it; a replay reads the journaled value and never samples. Null when
         * the odometer had not loaded, or for a hand-built, replay-harness or pre-#1708 journal frame. A number, never
         * a location. The stale-shift rule freezes it as the shift's mileage cutoff (`OdometerWitness`).
         */
        val odometerMiles: Double? = null,
    ) : FlowObservation

    /** A click/tap event classified by the click pipeline. */
    data class Click(
        override val timestamp: Long,
        override val captureId: String?,
        override val ruleId: String?,
        override val metadata: ReplayMetadata,
        override val flow: Flow?,
        override val modeHint: Mode?,
        override val parsed: ParsedFields,
        override val target: String? = null,
        override val effects: List<RequestedEffect> = emptyList(),
        override val targets: Map<String, NodeRef> = emptyMap(),
        override val transitionOverrides: Map<TransitionTrigger, List<RequestedEffect>> = emptyMap(),
        /** The last classified screen target when this click occurred. */
        val screenTarget: String? = null,
        /**
         * The RULE that produced [screenTarget] (#910). Recognition context for the
         * capture stage only: a tapped node is serialized in isolation, so the click
         * envelope inherits the screen rule's `redact` block to mask customer PII the
         * screen envelope already masks. Null when the screen was UNKNOWN or
         * unattributable — the inheritance is fail-open, and nothing in the state
         * machine reads this.
         */
        val screenRuleId: String? = null,
    ) : FlowObservation

    /** A notification event classified by the notification pipeline. */
    data class Notification(
        override val timestamp: Long,
        override val captureId: String?,
        override val ruleId: String?,
        override val metadata: ReplayMetadata,
        override val flow: Flow?,
        override val modeHint: Mode?,
        override val parsed: ParsedFields,
        override val target: String? = null,
        override val effects: List<RequestedEffect> = emptyList(),
        override val targets: Map<String, NodeRef> = emptyMap(),
        override val transitionOverrides: Map<TransitionTrigger, List<RequestedEffect>> = emptyMap(),
        /**
         * The notification path's [Screen.parseShortfalls] (#1036) — a push rule's anchors are the
         * platform's own WORDING, which rots exactly the way a view id does. `Click` carries no
         * such field on purpose: click rules have no parser at all, so a click can never have one.
         */
        val parseShortfalls: List<ParseShortfall> = emptyList(),
    ) : FlowObservation

    /** A timeout fired by the state machine's internal timer system. */
    data class Timeout(
        override val timestamp: Long,
        override val captureId: String? = null,
        override val ruleId: String? = null,
        override val metadata: ReplayMetadata = ReplayMetadata.EMPTY,
        val type: TimeoutType,
        /**
         * The platform region this timer belongs to. Timeouts carry no ruleId, so
         * without an explicit target they derive [Platform.Unknown] and the owning
         * region never sees the fire — the pause-safety timer was dead (#342).
         * Null = not platform-scoped.
         */
        val targetPlatform: Platform? = null,
        /**
         * Typed context from the original ScheduleTimeout (#366) — e.g. the
         * deferred-click target for click-after-settle. Serializable, so the
         * journal replays it losslessly.
         */
        val payload: ObservationPayload? = null,
    ) : Observation {
        override val platform: Platform get() = targetPlatform ?: Platform.fromRuleId(ruleId)
    }

    /** A UI interaction event from the bubble HUD or overlay. */
    data class UiInput(
        override val timestamp: Long,
        override val captureId: String? = null,
        override val ruleId: String? = null,
        override val metadata: ReplayMetadata = ReplayMetadata.EMPTY,
        val action: String,
        /**
         * The platform the offer being acted on belongs to (#438 item 8a). Like
         * [Timeout.targetPlatform] (#342), a UiInput carries no ruleId, so without an
         * explicit target it derives [Platform.Unknown] and post-#682 never steps any
         * region — an identity-less accept/decline would land nowhere. The bubble/
         * notification dispatch stamps the acted offer's platform. Null = not scoped.
         */
        val targetPlatform: Platform? = null,
        /** The offer this input targets (#438 item 8a) — correlates the tap to its offer. */
        val offerHash: String? = null,
        /** The shift an [ACTION_END_SHIFT] command ends (#1533); it acts only on this exact live session. */
        val sessionId: String? = null,
        /** The dasher's chosen end instant for [ACTION_END_SHIFT] (#1533); null = the command's own time. */
        val endAt: Long? = null,
    ) : Observation {
        override val platform: Platform get() = targetPlatform ?: Platform.fromRuleId(ruleId)

        companion object {
            /** The dasher ends a live shift by hand from Home (#1533). */
            const val ACTION_END_SHIFT = "end_shift"
        }
    }

    /** A loopback event from the side-effect engine back into the state machine. */
    data class Loopback(
        override val timestamp: Long,
        override val captureId: String? = null,
        override val ruleId: String? = null,
        override val metadata: ReplayMetadata = ReplayMetadata.EMPTY,
        val effect: String,
        /**
         * The platform the looped-back offer belongs to (#438 item 8a) — same
         * identity-less-observation problem as [UiInput.targetPlatform]: the eval
         * loopback carries no ruleId, so the owning region never sees it. Stamped
         * from the [AppEffect.EvaluateOffer]'s effect-carried platform. Null = not scoped.
         */
        val targetPlatform: Platform? = null,
        /** Typed loopback context (#366) — e.g. the landed offer evaluation. */
        val payload: ObservationPayload? = null,
    ) : Observation {
        override val platform: Platform get() = targetPlatform ?: Platform.fromRuleId(ruleId)

        companion object {
            /** Effect token for the async offer-evaluation loopback (#402). */
            const val EFFECT_OFFER_EVALUATED = "offer_evaluated"
            const val EFFECT_ARRIVAL_ESTIMATED = "arrival_estimated"
        }
    }
}

/**
 * Timeout types used by the state machine's internal timer system.
 */
enum class TimeoutType {
    SESSION_PAUSED_SAFETY,
    SETTLE_UI,

    /**
     * Wakes the state machine when a [PendingDestructive] grace deadline
     * lapses (#431), so commits fire on time instead of waiting for the next
     * observation. Carries no handler logic of its own: the stepper's lazy
     * expiry (which runs before timeout handling) performs the commit.
     */
    GRACE_COMMIT,

    /**
     * Wakes the state machine when a `PendingModeResume` grace deadline lapses
     * (#605), committing a graced screen-implied resume out of [Mode.Paused].
     * Like [GRACE_COMMIT] it carries no handler logic — the stepper's lazy
     * expiry performs the mode flip. A SEPARATE type (not [GRACE_COMMIT] reuse)
     * is REQUIRED because both graces belong to the SAME platform region, so even
     * the (type, platform) timer key (#438 item 1) would not separate them: sharing
     * [GRACE_COMMIT] would cross-cancel a live `TASK_RETIRE`/`SESSION_END` grace
     * timer (re-opening #431).
     */
    MODE_RESUME_COMMIT,

    /**
     * Wakes the state machine when a `PendingSessionPay` settle deadline lapses
     * (#1029), committing a parked dash running-total read that stood
     * unchallenged for its window. Like [GRACE_COMMIT] and [MODE_RESUME_COMMIT]
     * it carries no handler logic — the stepper's lazy expiry performs the
     * commit. A SEPARATE type is REQUIRED for the same reason [MODE_RESUME_COMMIT]
     * is: the park shares the platform region with both other graces, so the
     * (type, platform) timer key (#438 item 1) would cross-cancel a live
     * destructive or resume timer if the type were reused. It is also the ONLY
     * thing that can land a settled figure at all — see `PlatformRegion.pendingSessionPay`
     * for why (FrameGate identity dedup), stated canonically there.
     */
    SESSION_PAY_SETTLE,

    /**
     * Expires a presented offer whose overlay can vanish without emitting a frame (#438 B3 /
     * vet H1). Armed by EffectMap on offer push ([cloud.trotter.log.gig.core.state.OfferEffects],
     * the [GRACE_COMMIT] mechanism — NEVER inside a reducer), deadline the card's countdown end
     * else `presentedAt` + a 120s de-facto TTL, carried as `deadlineMs`; cancelled on resolution.
     * The fire carries the presentation's instance key and `offerHash` in its
     * [Observation.Timeout.payload] and resolves by instance (by hash for a pre-#1119 timer), and
     * NO-OPS on an accept-latched / accepted-pending-consumption offer — both TTLs land inside the
     * accept grace, and timing-out an accepted survivor would pool a live accept and destroy the
     * mint (the #526 regression the survival rule prevents). Crash recovery re-arms it for a
     * restored card and times out one already past it (#1076).
     */
    OFFER_EXPIRY,

    /**
     * #1119 S2 (council round 6): wakes the state machine when a store-less hold's cap lapses, so the held frame
     * mints its bare job within the cap even when no later frame arrives (a de-duplicated task screen). Like
     * [GRACE_COMMIT] it carries no handler logic — the stepper's lapse check performs the release. A SEPARATE type
     * for the same reason as [MODE_RESUME_COMMIT]: the (type, platform) timer key would otherwise cross-cancel.
     */
    STORELESS_HOLD,
    ;

    companion object {
        /**
         * The wake timers owned by a [cloud.trotter.log.gig.domain.state.PlatformRegion]'s own
         * deadline-bearing pendings (#1054 round 5) — the ONE definition of that set.
         *
         * Two consumers, and they have to agree. `AppState.pendingDeadlineTimers()` decides which
         * of these a crash recovery re-arms, and `SideEffectEngine` SKIPS arming or cancelling one
         * while `recovering == true`: a replayed arm is scheduled against a replayed frame's
         * timestamp, so it can only fire early (and an early fire past the restored deadline
         * COMMITS, it does not merely no-op) or log a spurious `Timer Expired` WARN into the
         * shareable log. The recovery reconcile is their sole authoritative armer.
         *
         * `OFFER_EXPIRY` joined in #1076: the presented offer is region state, and the recovery
         * re-arms its expiry at the card's own deadline (or times the card out), so a replayed arm
         * has nothing to add. `SETTLE_UI` is deliberately absent: a deferred tap lives only in its
         * timer's payload and is not recovered (the journal stores no screen targets, so the
         * replay never re-emits its arm).
         */
        val REGION_TIMERS: Set<TimeoutType> = setOf(
            GRACE_COMMIT,
            MODE_RESUME_COMMIT,
            SESSION_PAY_SETTLE,
            SESSION_PAUSED_SAFETY,
            STORELESS_HOLD,
            OFFER_EXPIRY,
        )
    }
}
