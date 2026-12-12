package cloud.trotter.log.gig.domain.action

/**
 * App-owned vocabulary of actions the state machine may perform on a
 * third-party platform app (#425, #422 PR 2).
 *
 * This is the actuation half of the recognition/actuation split: rulesets
 * (untrusted, forkable — #192) expose named **target bindings** (pure data —
 * "this node is the decline button"); the app decides *whether* to act and
 * executes the tap. A rule can never declare an action — the `click` effect
 * verb was removed and rejected at compile time. A platform supports an
 * action iff its ruleset binds [targetBindName] on the relevant screen;
 * a missing binding means the action is unavailable there (fail to manual).
 *
 * [verification] is the app-owned trust anchor for the tap itself: since the
 * binding definition comes from the (future-CDN, untrusted) ruleset, the
 * executor re-checks the *resolved live node* against this expectation at
 * tap time — see `UiInteractionHandler.performVerifiedClick`. Consent
 * (#422/#417) is keyed per (rule, action), the key pinned to the sorted set of
 * every branch's binding definition (#1167) via `RuleCapability`.
 *
 * [hasAutomaticTrigger] (#1457) says whether the app has any code path that fires this action by
 * itself (an AUTOMATION trigger). Only those actions are asked for in the consent prompt, and
 * `SideEffectEngine` refuses an AUTOMATION fire of an action without the flag. Accept and Decline
 * are flagged off today: they fire only from the dasher's own press, which is its own consent.
 *
 * Future step, not built (#1457): before an action's automation ships, add a `consentEpoch` to this
 * enum and join it to the capability key hash, omitted while it is 1 so today's keys stay
 * byte-identical. Bumping it for an action changes every key for that action, including keys a
 * ruleset that is not loaded right now computes when it returns, so old grants stop matching while
 * other actions' decisions stay. The test then: a returning stale ruleset is undecided.
 */
enum class RuleAction(
    val wire: String,
    /** Well-known bind name a platform ruleset exposes for this action. */
    val targetBindName: String,
    /** Tap-time expectation the resolved live node must satisfy. */
    val verification: TargetExpectation,
    /** True when the app has an automatic trigger for this action (#1457); see the class doc. */
    val hasAutomaticTrigger: Boolean,
    /**
     * True when the tap decides an offer (#1239). An AUTOMATION fire of such an action carries the [OfferTapBinding]
     * of the offer it was armed for, and `SideEffectEngine` refuses it unless that offer is still the platform's live
     * presented offer.
     */
    val actsOnOffer: Boolean,
) {
    /**
     * Tap the offer screen's Accept button. "Add to route" is DoorDash's
     * stacked-offer variant of the same control.
     */
    ACCEPT_OFFER(
        wire = "accept_offer",
        targetBindName = "acceptButton",
        verification = TargetExpectation(labelPattern = Regex("(?i)\\baccept\\b|\\badd to route\\b")),
        hasAutomaticTrigger = false,
        actsOnOffer = true,
    ),

    /**
     * Tap the offer screen's initial Decline button. The platform's confirm
     * dialog is finished by [CONFIRM_DECLINE] when the dasher opted into
     * quick-declines (#577); otherwise the dasher confirms it manually.
     */
    DECLINE_OFFER(
        wire = "decline_offer",
        targetBindName = "declineButton",
        verification = TargetExpectation(labelPattern = Regex("(?i)\\bdecline\\b")),
        hasAutomaticTrigger = false,
        actsOnOffer = true,
    ),

    /**
     * Tap the SECOND ("are you sure?") decline button on DoorDash's
     * confirm-decline dialog — the quick-decline auto-confirm (#577). Fired via
     * AUTOMATION only when the dasher enabled quick-declines; gated at the
     * engine edge. Label-verified ("decline") + package-scoped like every tap.
     */
    CONFIRM_DECLINE(
        wire = "confirm_decline",
        targetBindName = "confirmDeclineButton",
        verification = TargetExpectation(labelPattern = Regex("(?i)\\bdecline\\b")),
        hasAutomaticTrigger = true,
        actsOnOffer = true,
    ),

    /**
     * Tap the chevron that expands the post-delivery pay breakdown so the
     * parser can read the line items. The control carries no text, so the
     * expectation is package-scope only — acceptable for a read-only,
     * low-stakes expansion tap.
     */
    EXPAND_EARNINGS(
        wire = "expand_earnings",
        targetBindName = "expandButton",
        verification = TargetExpectation(labelPattern = null),
        hasAutomaticTrigger = true,
        actsOnOffer = false,
    ),
    ;

    companion object {
        private val byWire: Map<String, RuleAction> = entries.associateBy { it.wire }

        /** Bind-name → action lookup used by capability enumeration (#422). */
        val byTargetBindName: Map<String, RuleAction> = entries.associateBy { it.targetBindName }

        fun fromWire(wire: String): RuleAction? = byWire[wire]
    }
}

/**
 * App-owned verification an action's resolved target must pass at tap time.
 *
 * The binding *definition* is consent-pinned at load (#422), but a
 * byte-identical definition can resolve to a different control after a
 * platform UI update — and the screen can change between decision and tap.
 * This expectation is the runtime check that is independent of the ruleset:
 * the executor collects the candidate node's own text/contentDescription plus
 * its descendants' (platform buttons often label via a child TextView) and
 * requires a [labelPattern] match. `labelPattern == null` means the action is
 * label-free (e.g. an icon-only chevron) and package scoping is the only bar.
 *
 * Note: patterns match the *platform app's* display language (en-US for the
 * alpha); locale-aware patterns are tracked with the i18n work (#428).
 */
data class TargetExpectation(
    val labelPattern: Regex?,
) {
    /** True if [labels] (node + descendant texts) satisfy this expectation. */
    fun matchesLabels(labels: List<String>): Boolean =
        labelPattern == null || labels.any { labelPattern.containsMatchIn(it) }
}
