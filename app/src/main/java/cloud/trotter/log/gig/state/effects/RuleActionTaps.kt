package cloud.trotter.log.gig.state.effects

import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.LiveAppState
import cloud.trotter.log.gig.domain.action.ActionTrigger
import cloud.trotter.log.gig.domain.action.OfferTapBinding
import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.action.logSuffix
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.pipeline.PermissionTier
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The engine's action throttle: effect key → when it last fired. Shared by the rule-effect throttle and the
 * `RuleAction` tap throttle ([RuleActionTaps]), one map as before the split.
 */
internal class ActionThrottle {
    private val lastFiredAt = ConcurrentHashMap<String, Long>()

    operator fun get(key: String): Long? = lastFiredAt[key]

    /**
     * Record a throttle stamp, pruning stale entries first (#436): the map gains a key per offer/action and
     * previously grew unboundedly over a long session. Entries older than [ENTRY_TTL_MS] (≥ any declared
     * throttle window) can never gate again — drop them once the map is past [PRUNE_THRESHOLD].
     */
    fun stamp(key: String, now: Long) {
        if (lastFiredAt.size > PRUNE_THRESHOLD) {
            val cutoff = now - ENTRY_TTL_MS
            lastFiredAt.entries.removeIf { it.value < cutoff }
        }
        lastFiredAt[key] = now
    }

    /** Put [key] back to what it held before an attempt ([prior] null = no stamp). */
    fun restore(key: String, prior: Long?) {
        if (prior == null) lastFiredAt.remove(key) else lastFiredAt[key] = prior
    }

    private companion object {
        /** Prune the throttle map past this size (#436) — a slow per-offer leak otherwise. */
        const val PRUNE_THRESHOLD = 256

        /** Entries older than this can never gate again (≥ any declared throttle window). */
        const val ENTRY_TTL_MS = 10 * 60 * 1000L
    }
}

/**
 * The ONLY path that taps a third-party app (#425), split out of [SideEffectEngine] (principle 3). The target is
 * ruleset data; everything that decides whether/where the tap lands is app-owned: the throttle, the live tier
 * check, the consent gate (#417 — an AUTOMATION fire must be covered by a granted, content-pinned capability
 * looked up by (sourceRuleId, action); a USER fire is its own consent), and the package + label verification in
 * the handler.
 */
internal class RuleActionTaps(
    private val permissionTierChecker: PermissionTierChecker,
    private val capabilityGrants: RuleCapabilityGrants,
    private val strategyRepository: StrategyRepository,
    private val uiInteractionHandler: UiInteractionHandler,
    private val liveState: LiveAppState,
    private val clock: Clock,
    private val throttle: ActionThrottle,
) {
    private val offerTapRefusalCount = AtomicLong()

    /** #1239: automated offer taps refused this process because their offer was not the live presented one. */
    val offerTapRefusals: Long get() = offerTapRefusalCount.get()

    /**
     * Run the gates, then the tap.
     *
     * @return false when a gate stopped the tap before it was attempted: the engine then skips the `markFired`
     *   tail. True once the click was attempted, landed or not.
     */
    suspend fun perform(effect: AppEffect.PerformRuleAction): Boolean {
        val throttleKey = "action:${effect.action.wire}:${effect.platform.wire}"
        val now = clock.millis()
        if ((throttle[throttleKey] ?: 0L) + RULE_ACTION_THROTTLE_MS > now) {
            // .i not .v (#457): a throttled USER offer tap would otherwise be
            // invisible under release log filtering — one of the silent drop
            // points a shade Accept/Decline could die at.
            Timber.tag("Effects").i(
                "Throttled action %s (%s) — within %dms of the last fire",
                throttleKey, effect.trigger, RULE_ACTION_THROTTLE_MS,
            )
            return false
        }
        if (!permissionTierChecker.isGranted(PermissionTier.ACCESSIBILITY)) {
            Timber.tag("Effects").w("Denied %s — ACCESSIBILITY tier not granted (fail closed)", effect.action.wire)
            return false
        }
        // #1457: an automatic tap exists only for an action the app has an automatic
        // trigger for. Accept and Decline fire only from the dasher's press, so a grant on
        // them never authorizes an AUTOMATION fire (fail closed, before the grant lookup).
        if (effect.trigger == ActionTrigger.AUTOMATION && !effect.action.hasAutomaticTrigger) {
            Timber.tag("Effects").w(
                "Denied %s — the action has no automatic trigger (fail closed)",
                effect.action.wire,
            )
            return false
        }
        if (effect.trigger == ActionTrigger.AUTOMATION &&
            !capabilityGrants.isActionGranted(effect.sourceRuleId, effect.action)
        ) {
            Timber.tag("Effects").w(
                "Denied %s — no granted capability for rule '%s' (fail closed)",
                effect.action.wire, effect.sourceRuleId,
            )
            return false
        }
        // #577 quick-decline: the auto-confirm of DoorDash's 2nd ("are you sure?") decline
        // button fires ONLY when the dasher enabled quick-declines. The setting is the consent;
        // gating here (not in the pure reducer) keeps EffectMap config-free. Off → no-op, the
        // dasher confirms manually.
        if (effect.action == RuleAction.CONFIRM_DECLINE &&
            !strategyRepository.automationConfig.first().quickDeclinesEnabled
        ) {
            Timber.tag("Effects").i("Skipped %s — quick declines off (dasher confirms manually)", effect.action.wire)
            return false
        }
        // #1239: an automatic offer tap is for the offer it was armed for, checked against the state NOW:
        // after every suspending read above, so nothing suspends between this check and the tap.
        val staleOffer = if (effect.trigger == ActionTrigger.AUTOMATION && effect.action.actsOnOffer) {
            OfferTapBinding.refusal(effect.offer, liveState.current().regions.platforms[effect.platform])
        } else null
        if (staleOffer != null) {
            Timber.tag("Effects").w(
                "Denied %s on %s — not the live presented offer (%s; offer %s, instance %s; %d refused; fail closed)",
                effect.action.wire, effect.platform.wire, staleOffer, effect.offer?.offerHash,
                effect.offer?.instanceKey, offerTapRefusalCount.incrementAndGet(),
            )
            return false
        }
        // #1102: remember what the throttle held BEFORE this attempt. A tap that never
        // lands must not start (or extend) the window — see the restore below.
        val priorStamp = throttle[throttleKey]
        throttle.stamp(throttleKey, now)
        Timber.tag("Effects").i(
            "Performing %s on %s%s", effect.action.wire, effect.platform.wire, effect.offer.logSuffix(),
        )
        // #602: performVerifiedClick is suspend because it bounded-retries a
        // transient "no live windows" read (a SystemUI shade/lock takeover
        // between a notification tap and the re-resolve). We're already inside
        // the engine's suspend serialized worker, so the inline delay (<=1.5s,
        // only on that one branch) just stalls the effect queue rather than
        // reordering effects vs. subsequent state — the simpler choice over
        // detaching, which the engine's "detach long waits" guidance means for
        // genuinely multi-second waits, not this. Retry is USER-taps only
        // (#618 F2): an AUTOMATION fire follows a live recognition ms earlier,
        // so an empty enumeration there is a real departure, not a race.
        val clicked = uiInteractionHandler.performVerifiedClick(
            ref = effect.targetRef,
            expectedPackage = effect.platform.packageName,
            expectation = effect.action.verification,
            description = "${effect.action.wire} on ${effect.platform.wire} [${effect.sourceRuleId}]",
            allowRetry = effect.trigger == ActionTrigger.USER,
        )
        if (clicked || effect.trigger == ActionTrigger.USER) {
            // #618 F3: the retry can stretch stamp→dispatch to ~1.5s, which would
            // let a queued duplicate fire ~100ms after a late-landing tap. Re-stamp
            // at completion so the 1000ms spacing anchors to the actual dispatch.
            // A USER tap keeps this stamp even when it FAILED (#1102 review): its
            // bounded #602 retry can exhaust ~1.5 s, and rolling the window back would
            // let a queued duplicate start another retry that could land on a
            // REPLACEMENT offer's button — a USER tap is not gated on its offer binding.
            throttle.stamp(throttleKey, clock.millis())
        } else {
            // #1102: a tap that did NOT land is not a fire. The fielded receipt failures
            // were all the same shape — the bind's bounds were captured while the sheet
            // was still sliding, the settled re-render was admitted ~600 ms later and
            // re-armed a fresh SETTLE_UI with live bounds, and THAT retry was swallowed
            // here as "within 1000ms of the last fire" (7 of 7 across the 09-13 and 09-15
            // pulls). Restore the throttle to what it held before this attempt, so the
            // re-armed tap is judged against the last tap that actually landed. Scoped to
            // AUTOMATION taps (a deferred SETTLE_UI action, armed only by a newly ADMITTED
            // frame, no in-handler retry): nothing widens — every retry is still a full
            // re-resolve behind the same package, label and consent gates.
            throttle.restore(throttleKey, priorStamp)
            Timber.tag("Effects").w(
                "%s did not fire — target failed resolution/verification (fail closed, user acts manually)",
                effect.action.wire,
            )
        }
        return true
    }

    companion object {
        /**
         * Throttle between repeated firings of the same `RuleAction` per
         * platform (#425) — an app-owned bound on automated taps that no
         * ruleset content can loosen. Carried over from the former expand
         * click's rule-declared `throttleMs`.
         */
        const val RULE_ACTION_THROTTLE_MS = 1000L
    }
}
