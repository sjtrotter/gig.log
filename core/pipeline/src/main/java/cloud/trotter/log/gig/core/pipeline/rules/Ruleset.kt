package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.ParseShortfall
import cloud.trotter.log.gig.domain.pipeline.RequestedEffect
import cloud.trotter.log.gig.domain.pipeline.TransitionTrigger
import timber.log.Timber

/**
 * Immutable, pre-sorted list of compiled rules. Generic over input type.
 *
 * Rules are sorted ascending by [CompiledRule.priority] (lower = evaluated first).
 * [matchFirst] runs the pipeline (bind/reject/require/parse/validate) and returns
 * the first surviving branch as a [RuleMatchResult].
 *
 * For screen rules, `TInput` is [UiNode] (full tree, supports bindings).
 * For click rules, `TInput` is [UiNode] (single node, no bindings).
 * For notification rules, `TInput` is `RawNotificationData`.
 */
class Ruleset<TInput>(
    rules: List<CompiledRule<TInput>>,
    /**
     * Rules evaluated before every rule in [rules], priority-ordered (#1568): a generation's
     * bundled guard, its bundled `overrideable: false` rules, which no remote rule can precede.
     */
    guard: List<CompiledRule<TInput>> = emptyList(),
) {

    private val sorted: List<CompiledRule<TInput>> = (guard + rules).sortedBy { it.priority }

    /**
     * Match-time evaluation order (#419): the [guard] rules, then the NON-overrideable
     * rules ([CompiledRule.overrideable] == false), priority-ordered, THEN the
     * overrideable rules, priority-ordered. Partitioned ONCE at construction,
     * never per-frame. A ruleset with no guard is the two-partition order of #419.
     *
     * This makes `overrideable: false` structurally real. Previously the
     * sensitive-screen block relied only on priority-0-first + unique-priority +
     * first-match, and the parsed [CompiledRule.overrideable] flag was inert — a
     * replacement bundle (or a future multi-source merge, #192) that gamed
     * priorities, giving a non-sensitive rule a priority number below a sensitive
     * rule's, could pre-empt the sensitive classification. Evaluating the
     * non-overrideable partition first means no priority value in any later/other
     * source can pre-empt a non-overrideable (sensitive) classification.
     *
     * Byte-inert for today's assets: the only shipped `overrideable: false` rules
     * are the priority-0 `sensitive.known` blocks (and the priority-0
     * `crimson_balance` notification), which a pure-priority sort already put
     * first — so this partition leaves the evaluation order identical. The broad
     * `sensitive.catchall` fallback is `overrideable: true` (priority 999): a
     * deliberate last-resort that specific recognition is meant to override, so it
     * stays in the overrideable partition and keeps its last position.
     */
    private val evalOrder: List<CompiledRule<TInput>> = guard.sortedBy { it.priority } +
        rules.sortedBy { it.priority }.let { r -> r.filterNot { it.overrideable } + r.filter { it.overrideable } }

    /**
     * [evalOrder] pre-partitioned by the rule-id platform namespace (#435 item 1).
     *
     * [matchFirst] used to allocate a fresh filtered list per event via a linear
     * `id.startsWith("$platformWire.")` scan over every rule — on the recognition
     * hot path, once per frame. The partition is a pure function of the immutable
     * rule set, so it is computed ONCE here and looked up by key at match time.
     *
     * Platform-agnostic (principle 8): the key is the rule-id's own namespace
     * prefix — the first dotted segment (`doordash` in `doordash.screen.offer`) —
     * NOT a hardcoded platform literal. `groupBy` preserves [evalOrder]'s encounter
     * order within each group, so each partition keeps the non-overrideable-first,
     * priority-ordered sequence [matchFirst] relies on (#419). Using
     * `substringBefore('.', "")` makes a dotless id group under `""` (never a valid
     * `platformWire`), byte-identical to the old `startsWith` filter which likewise
     * never matched a dotless id.
     *
     * DELIBERATE divergence from `Platform.fromRuleId` (the registry's prefix
     * resolver): `fromRuleId` uses `substringBefore('.')` with NO default, so a
     * dotless id resolves the whole id as its wire — while this partition buckets
     * a dotless id under `""`, preserving the old filter's exclusion semantics.
     * Real rule ids are always `<wire>.<section>.<name>` (wires are non-empty and
     * dot-free — see the `Platform` KDoc), so the divergence is unreachable in
     * practice; documented at both sites so neither is "unified" blindly.
     */
    private val evalOrderByPlatform: Map<String, List<CompiledRule<TInput>>> =
        evalOrder.groupBy { it.id.substringBefore('.', "") }

    /**
     * The rule-id namespaces (platform wires) [matchFirst] can recognize a frame for (#1715): those with
     * at least one rule carrying a branch that is neither sensitive nor noise. A sensitive or noise match
     * is dropped by the content gate before admission, so a platform with only those rules, or none,
     * admits nothing but UNKNOWN frames. Keyed exactly as [evalOrderByPlatform], the partition
     * [matchFirst] reads, so it answers for the same rules. A branch with no shape counts.
     */
    val recognizingPlatforms: Set<String> = evalOrderByPlatform
        .filterValues { rules -> rules.any { rule -> rule.branches.any { it.recognizes } } }
        .keys

    private val CompiledBranch<TInput>.recognizes: Boolean
        get() = shape.let { it == null || it !in BLOCKING_SHAPES }

    /** Rule lookup by id (#598) — the capture-redaction seam fetches a
     *  recognized rule's compiled `redact` block without exposing the list. */
    private val byId: Map<String, CompiledRule<TInput>> = sorted.associateBy { it.id }

    val ruleCount: Int get() = sorted.size

    /** The compiled rule with this id, or null if none. */
    fun ruleById(id: String): CompiledRule<TInput>? = byId[id]

    /**
     * Evaluate the rules against [input] and return the first match, or null if
     * no rule matches (caller should fall back to UNKNOWN).
     *
     * Rules are walked in [evalOrder]: the non-overrideable partition first
     * (priority-ordered), then the overrideable partition (priority-ordered) — so
     * a non-overrideable (sensitive) classification can never be pre-empted by a
     * lower-priority-number rule from another/later source (#419).
     *
     * @param input The input to match against (UiNode tree, clicked node, or notification).
     * @param platformWire When non-null, only rules whose ID starts with this prefix are evaluated.
     * @param screenTarget When non-null, rules with a `screenIs` constraint only match
     *   if it is one of the targets that constraint enumerates (#1104 made it a set). Used for
     *   click rules; a null target matches no constrained branch.
     * @param onParseShortfall Diagnostic sink for #1036: called for every branch that MATCHED
     *   while its declared parse yielded nothing — the winning branch, and any branch a `Skip`
     *   validator discarded on the way to it. Never consulted for a classification decision;
     *   omitting it changes nothing but the telemetry.
     */
    fun matchFirst(
        input: TInput,
        platformWire: String? = null,
        screenTarget: String? = null,
        onParseShortfall: ((ParseShortfall) -> Unit)? = null,
    ): RuleMatchResult? {
        val rules = if (platformWire != null) {
            // Pre-partitioned at construction (#435 item 1) — no per-frame filter alloc.
            evalOrderByPlatform[platformWire] ?: emptyList()
        } else {
            evalOrder
        }
        for (rule in rules) {
          // #1053 round 5 — a rule whose own predicate cannot be EVALUATED (a match that blew the
          // stack) does not match, and evaluation moves on to the next rule. Fail-closed for
          // recognition: an unevaluable rule cannot claim a frame.
          //
          // The catch is HERE and deliberately NOT inside PredicateCompiler, because a redact
          // entry's `find` compiles through the very same `compileNodePred`. Swallowing the failure
          // at the predicate would hand redaction a `false` — "no entry matched" — and ship the node
          // RAW, which is the exact fail-open this round exists to close. Each boundary has to
          // choose its own safe answer; see BoundedRegex.evaluating.
          try {
            // Phases 1-5 (bindings, rejects, require, parse, validators): the shared per-rule evaluation (#1630).
            val hit = RuleEvaluation.firstSurvivingBranch(
                rule, input, screenTarget,
                onParseError = { e ->
                    Timber.w(e, "Parse error in rule '${rule.id}'")
                    emptyMap()
                },
                // #1036 — matched, but did the declared parse yield anything? Measured against
                // the RAW parser output, before `DropParsed` applies: a `DropParsed` validator is a
                // DECLARED decision to discard a parse, not the silent anchor rot this signal names.
                // A thrown parse (rawFields empty) DOES count — it yielded nothing either.
                //
                // Reported for every predicate-matched branch, a `Skip`-discarded one included (review
                // R5): a branch that matched, parsed nothing, and was then skipped by its own validator
                // is exactly the case where a lower-priority text rule claims the frame and the rot
                // leaves no trace at all. #1560: the report carries whether the branch was skipped, so
                // the parse-rot tracker can tell a rotted winner from a skipped sibling branch of a
                // healthy one. #1093: an OPTIONAL bind that resolved nothing rides the same sink — the
                // target anchor can rot exactly like a parse anchor.
                onPredicateMatched = { m ->
                    onParseShortfall?.let { sink ->
                        RuleEvaluation.shortfallOf(rule.id, m.branch, m.rawFields, m.bindings, m.skipped)?.let(sink)
                    }
                },
            ) ?: continue
            val branch = hit.branch
            val rawFields = hit.rawFields
            val dropParsed = hit.dropParsed
            val allBindings = hit.bindings
            val effectiveFields = if (dropParsed) emptyMap() else rawFields

            // Add intent to fields so ParsedFieldsFactory can access it
            val fieldsWithIntent = if (branch.intent != null) {
                effectiveFields + ("intent" to branch.intent)
            } else {
                effectiveFields
            }

            // Resolve compiled effects against parsed fields
            val resolvedEffects = resolveEffects(
                branch.effects, rule.id, rawFields,
            )

            // Resolve transition overrides
            val resolvedOverrides = resolveTransitionOverrides(
                branch.transitionOverrides, rule.id,
            )

            // Expose resolved bindings as named targets (#425) —
            // recognition-layer data for the app-owned action registry.
            // #1149 review S5: references are built for the RETURNED branch only, after validation,
            // and only for ACTION-target binds (RuleAction.byTargetBindName) — the owner walk, label
            // scan and sha256 run once per classification, never for a Skip-discarded branch or a
            // parse-scope bind. A REFUSED bind (R1: foreign / no owner) emits NO reference; its
            // refusal and any unprovable fingerprint (R7/S7) are reported from this same branch.
            val refused = mutableListOf<String>()
            val unprovable = mutableListOf<Pair<String, String>>()
            val targets = buildMap {
                for ((name, node) in allBindings) {
                    if (node == null || name !in RuleAction.byTargetBindName) continue
                    val ref = buildNodeRef(node)
                    if (ref == null) { refused += name; continue }
                    put(name, ref)
                    when {
                        // T9: an action DESIGNED label-free (a null label expectation, e.g. EXPAND_EARNINGS:
                        // "the control carries no text") is not unprovable for lacking a label — 2b cannot
                        // apply and that is known; counting it would WARN on every collapsed receipt.
                        ref.labelHintHashes.isEmpty() -> if (RuleAction.byTargetBindName.getValue(name).verification.labelPattern != null) {
                            unprovable += name to "no letter-bearing label"
                        }
                        !ref.labelHintsComplete -> unprovable += name to "incomplete bind-time label scan"
                    }
                }
            }
            if (refused.isNotEmpty() || unprovable.isNotEmpty()) onParseShortfall?.invoke(
                ParseShortfall(
                    ruleId = rule.id,
                    refusedBindings = refused.sorted(),
                    unprovableBindings = unprovable.map { it.first }.sorted(),
                    unprovableReasons = unprovable.toMap(),
                    shape = branch.shape,
                ),
            )

            return RuleMatchResult(
                ruleId = rule.id,
                intent = branch.intent ?: RuleCompiler.deriveTargetFromId(rule.id),
                shape = branch.shape,
                flow = branch.flow,
                modeHint = branch.modeHint,
                offerSurface = branch.offerSurface,
                idleSurface = branch.idleSurface,
                fields = fieldsWithIntent,
                effects = resolvedEffects,
                targets = targets,
                transitionOverrides = resolvedOverrides,
            )
          } catch (e: RegexEvaluationFailed) {
            // WARNed once per pattern inside BoundedRegex; here it is just "this rule is out".
            continue
          }
        }
        return null
    }

    // =========================================================================
    // Effect resolution
    // =========================================================================

    /**
     * Resolve [CompiledEffect]s to [RequestedEffect]s. All rule effects are
     * observational/app-internal (#425) — no targets, no consent keys.
     *
     * Template interpolation: `{fieldName}` references in args values and
     * dedupeKey are resolved against [parsedFields].
     */
    private fun resolveEffects(
        effects: List<CompiledEffect>,
        ruleId: String,
        parsedFields: Map<String, Any?> = emptyMap(),
    ): List<RequestedEffect> = effects.map { effect ->
        RequestedEffect(
            verb = effect.verb,
            args = resolveTemplateArgs(effect.args, parsedFields),
            onlyIf = effect.onlyIf,
            dedupeKey = effect.dedupeKey?.let { resolveTemplate(it, parsedFields) },
            throttleMs = effect.throttleMs,
            ruleId = ruleId,
        )
    }

    /**
     * Resolve compiled transition overrides (wire-keyed) into
     * [TransitionTrigger]-keyed [RequestedEffect] lists.
     */
    private fun resolveTransitionOverrides(
        overrides: Map<String, List<CompiledEffect>>,
        ruleId: String,
    ): Map<TransitionTrigger, List<RequestedEffect>> {
        if (overrides.isEmpty()) return emptyMap()
        val result = mutableMapOf<TransitionTrigger, List<RequestedEffect>>()
        for ((wireKey, compiledEffects) in overrides) {
            val trigger = TransitionTrigger.fromWire(wireKey)
            if (trigger == null) {
                Timber.w("Unknown transition trigger '%s' in rule '%s'; skipping", wireKey, ruleId)
                continue
            }
            result[trigger] = compiledEffects.map { effect ->
                RequestedEffect(
                    verb = effect.verb,
                    args = effect.args,
                    onlyIf = effect.onlyIf,
                    dedupeKey = effect.dedupeKey,
                    throttleMs = effect.throttleMs,
                    ruleId = ruleId,
                )
            }
        }
        return result
    }

    // =========================================================================
    // Template interpolation
    // =========================================================================

    companion object {
        const val MAX_TEMPLATE_VALUE_LENGTH = 256
        private val TEMPLATE_PATTERN = Regex("""\{(\w+)\}""")

    }

    private fun resolveTemplateArgs(
        args: Map<String, String>,
        fields: Map<String, Any?>,
    ): Map<String, String> {
        if (args.isEmpty() || fields.isEmpty()) return args
        if (args.values.none { it.contains('{') }) return args
        return args.mapValues { (_, value) -> resolveTemplate(value, fields) }
    }

    private fun resolveTemplate(template: String, fields: Map<String, Any?>): String {
        if (!template.contains('{')) return template
        return TEMPLATE_PATTERN.replace(template) { match ->
            val fieldName = match.groupValues[1]
            val value = fields[fieldName]
            if (value != null) sanitizeTemplateValue(value.toString()) else match.value
        }
    }

    private fun sanitizeTemplateValue(value: String): String {
        return value
            .replace(Regex("[\\p{Cc}\\p{Cn}]"), "")
            .take(MAX_TEMPLATE_VALUE_LENGTH)
    }

    /** #1149 review R1: null when the bind is REFUSED (foreign / no owner) — no reference, nothing tappable. */
    private fun buildNodeRef(node: UiNode): NodeRef? {
        val pathParts = mutableListOf<String>()
        var current: UiNode? = node
        var depth = 0
        while (current != null && depth < 8) {
            val cls = current.className?.substringAfterLast('.') ?: "?"
            val idx = current.parent?.children?.indexOf(current) ?: 0
            pathParts.add(0, "$cls[$idx]")
            current = current.parent
            depth++
        }
        // #1149 review L2: the fingerprint is the bound node's ACTION OWNER's (as at fire time), over the
        // shared label horizon (I2), with completeness (J3) and the owner's class (the 2b filter).
        val hints = NodeRef.bindHintsOf(node)
        if (hints.refused) return null
        return NodeRef(
            viewIdSuffix = node.viewIdResourceName,
            text = node.text?.take(50),
            classNameHint = node.className,
            boundsInScreen = node.boundsInScreen,
            pathFingerprint = pathParts.joinToString("/"),
            labelHintHashes = hints.labelHintHashes,
            labelHintsComplete = hints.complete,
            ownerClassHint = hints.ownerClassHint,
        )
    }
}
