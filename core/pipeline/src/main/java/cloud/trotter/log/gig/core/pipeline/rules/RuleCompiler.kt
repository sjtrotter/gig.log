package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import cloud.trotter.log.gig.domain.pipeline.StateMachineContract
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.IdleSurface
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferSurface
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.util.Locale

/**
 * Compiles a parsed `rules.json` [JsonElement] tree into typed lambda rulesets.
 *
 * All rule types (screen, click, notification) compile through [compileRules]
 * with a [RuleContext] that determines predicate vocabulary and parse input source.
 *
 * The compilation happens once at startup; the resulting lambdas are pure JVM closures
 * with no further JSON parsing on the hot path.
 *
 * Security caps enforced at compile time:
 * - [MAX_DEPTH] — maximum nesting depth of predicate objects
 * - [MAX_REGEX_LENGTH] — maximum characters in any regex pattern (match TIME needs no cap:
 *   rule patterns run on a non-backtracking engine, #1053)
 * - [MAX_RULES_PER_FILE] — maximum rules in one platform file (enforced at load)
 * - [MAX_BRANCHES_PER_RULE] — maximum branches in one rule
 * - [MAX_EFFECTS_PER_RULE] — maximum effects a rule may declare
 *
 * **This is the public facade (#239).** Rule/branch assembly (this file) is the
 * only logic that stays here; the predicate, parse-expression, and effect-entry
 * compilers that used to live in this one 1,776-line object are now extracted
 * `internal object`s — [PredicateCompiler], [ParseExpressionCompiler],
 * [EffectEntryCompiler] — plus package-level [CompilerHelpers]-style helpers in
 * `CompilerHelpers.kt`. Every external call site (`JsonRuleInterpreter`,
 * `TransformRegistry`, `Ruleset`, and every test under `rules/`) is unaffected —
 * `RuleCompiler.compileNodePred`/`compileTreePred`/`compileNotifPred`/
 * `compileEffectEntry`/`compileTransitionOverrides`/`compileRegex` are thin
 * delegates to the extracted objects, and every constant stays exactly where it
 * was. This is a pure move: no logic changed, no signature changed.
 */
object RuleCompiler {

    const val MAX_DEPTH = 20
    const val MAX_REGEX_LENGTH = 200

    /**
     * Maximum number of rules a single platform file may declare, summed across
     * its `screens` + `clicks` + `notifications` arrays (#419). Enforced at load
     * ([JsonRuleInterpreter.loadSingle]); an over-cap file is rejected as a typed
     * [RuleCompileException] and skipped WHOLE (the platform loads nothing behind
     * the #432 fail-closed gate — better than admitting a DoS bundle).
     *
     * Rationale: before this, only the 1 MB byte cap
     * ([JsonRuleInterpreter.MAX_FILE_BYTES]) bounded a bundle, and a 1 MB file can
     * pack tens of thousands of tiny rules. [Ruleset.matchFirst] is a LINEAR scan
     * over the merged ruleset on EVERY accessibility event; per-pattern time is
     * bounded (#680/#418) but the AGGREGATE scan is not — an oversized bundle is a
     * sustained-CPU DoS.
     *
     * Measured baseline (2026-07-05 generated assets): doordash = 103 rules
     * (72 screens + 14 clicks + 17 notifications), uber = 34. This cap is ~5× the
     * largest, so ordinary rules-repo growth never trips it; a future breach fires
     * the `DefaultRulesIntegrationTest` caps canary at test time BEFORE the runtime
     * reject.
     */
    const val MAX_RULES_PER_FILE = 500

    /**
     * Maximum number of branches a single rule may declare (#419). Every branch is
     * evaluated in order inside [Ruleset.matchFirst], so an unbounded branch list
     * is the same linear-scan-per-frame DoS as [MAX_RULES_PER_FILE] at rule scope.
     * Checked from the raw branch array in [compileRule] BEFORE the branches
     * compile, fail-closed as a [RuleCompileException].
     *
     * Measured baseline (2026-07-05): max 13 branches (the doordash multi-branch
     * `sensitive.known` rule). This cap is ~5× generous.
     */
    const val MAX_BRANCHES_PER_RULE = 64

    /**
     * Maximum number of effects a single rule may declare, summed across every
     * branch's `effects` + `transitionOverrides` (#419). Effects fire at
     * recognition time, so an unbounded list is an amplification vector. Checked in
     * [compileRule], fail-closed as a [RuleCompileException].
     *
     * Measured baseline (2026-07-05): max 2 effects in any rule (both platforms).
     * This cap is intentionally loose (effects are cheap) — an anti-DoS ceiling,
     * not a style bound.
     */
    const val MAX_EFFECTS_PER_RULE = 32

    /**
     * Maximum nesting depth of a parse expression (#590). The `each`/`extract`,
     * `join`, and `coalesce` compilers ([ParseExpressionCompiler]) recurse into
     * `compileParseExpression` with NO structural bound of their own — a
     * pathologically nested parse block would overflow the JVM stack at COMPILE
     * time. A [StackOverflowError] is an [Error], not an [Exception], so it
     * ESCAPES the `Exception`-only catch in [JsonRuleInterpreter.loadSingle] (a
     * fail-OPEN crash of the rule load / classification path). This guard rejects
     * over-deep parse expressions as a typed [RuleCompileException] instead — fail
     * closed. Generous: real rules nest < 10.
     */
    const val MAX_PARSE_DEPTH = 64

    /**
     * Maximum nesting depth of raw rule JSON accepted before it reaches
     * kotlinx-serialization's recursive-descent parser (#590). The parser
     * overflows the stack on pathological nesting; the resulting
     * [StackOverflowError] escapes the `Exception`-only loader catch (fail
     * open). [parseBoundedJson] pre-scans depth and rejects past this bound as
     * a typed [RuleCompileException] before the recursive parser runs. Generous
     * (real rule files nest < 10); matches [MAX_PARSE_DEPTH].
     */
    const val MAX_JSON_DEPTH = 64

    /**
     * Parse rule JSON with a fail-CLOSED nesting bound (#590). A cheap linear
     * pre-scan counts `{`/`[` nesting (skipping string literals + escapes) and
     * throws [RuleCompileException] past [MAX_JSON_DEPTH] BEFORE
     * [Json.parseToJsonElement] — whose recursive descent would otherwise
     * [StackOverflowError] (an [Error] that escapes the loader's
     * `Exception`-only catch, a fail-open crash). The only place the rule
     * loader turns a raw string into JSON.
     */
    fun parseBoundedJson(jsonString: String): JsonElement {
        assertJsonDepthWithinBound(jsonString)
        return kotlinx.serialization.json.Json.parseToJsonElement(jsonString)
    }

    /** Linear depth pre-scan for [parseBoundedJson]; string-literal aware. */
    private fun assertJsonDepthWithinBound(json: String) {
        var depth = 0
        var maxDepth = 0
        var inString = false
        var i = 0
        while (i < json.length) {
            val c = json[i]
            if (inString) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > maxDepth) maxDepth = depth
                        if (depth > MAX_JSON_DEPTH) {
                            throw RuleCompileException(
                                "Rule JSON nesting depth exceeds MAX_JSON_DEPTH=$MAX_JSON_DEPTH",
                            )
                        }
                    }
                    '}', ']' -> if (depth > 0) depth--
                }
            }
            i++
        }
    }

    // ==========================================================================
    //  Permission introspection
    // ==========================================================================

    /**
     * Scan compiled rules and return the set of [PermissionTier] values
     * used by any effect verb. Used at rule-load time to determine what
     * permissions a ruleset requires.
     */
    fun enumeratePermissions(
        rules: List<CompiledRule<*>>,
    ): Set<cloud.trotter.log.gig.domain.pipeline.PermissionTier> {
        val tiers = mutableSetOf<cloud.trotter.log.gig.domain.pipeline.PermissionTier>()
        for (rule in rules) {
            for (branch in rule.branches) {
                for (effect in branch.effects) {
                    tiers.add(effect.verb.tier)
                }
                for ((_, overrideEffects) in branch.transitionOverrides) {
                    for (effect in overrideEffects) {
                        tiers.add(effect.verb.tier)
                    }
                }
            }
        }
        tiers.remove(cloud.trotter.log.gig.domain.pipeline.PermissionTier.NONE)
        return tiers
    }

    /**
     * Enumerate the app-owned actions a compiled ruleset's bindings enable
     * (#422, refit by #425) — one [RuleCapability] per (rule, action) whose
     * well-known target bind name (`RuleAction.targetBindName`) the rule
     * binds. The unit of user consent (#1167); distinct branch definitions
     * share one capability, and inherited duplicates count as one layout.
     * [source] is recorded for provenance only — consent is uniform
     * regardless of where the rule came from.
     *
     * The key hashes `(ruleId, action, the SORTED SET of canonical binding definitions)` —
     * repointing any branch or adding a layout forces re-consent, while
     * reordering branches preserves consent. The
     * execution gate (#417) looks grants up from this enumeration at fire
     * time; nothing is threaded through the effect pipeline.
     */
    fun enumerateCapabilities(
        rules: List<CompiledRule<*>>,
        source: String,
    ): List<cloud.trotter.log.gig.domain.capability.RuleCapability> =
        CapabilityEnumerator.enumerate(rules, source)

    // ==========================================================================
    //  Unified rule compilation
    // ==========================================================================

    /**
     * Compile a JSON array of rule objects into typed [CompiledRule] instances.
     * The [context] determines predicate vocabulary and parse input source.
     */
    fun <TInput> compileRules(
        array: JsonArray,
        context: RuleContext,
        platformId: String? = null,
    ): List<CompiledRule<TInput>> {
        // #293 item 4: per-rule fault isolation, OPT-IN (review F1). A rule
        // skips (WARN with id + reason, no rule-body text — P7) instead of
        // failing the whole file ONLY when BOTH:
        //   • the rejection is tagged [RuleCompileException.isolable] — a
        //     rule-authoring-level validation whose worst case is one
        //     recognition surface degrading to UNKNOWN (→ scrubbed — safe); AND
        //   • the rule is NOT part of the sensitive LAYER (id carries
        //     `.sensitive.`, `overrideable == false`, or an unreadable id) —
        //     never silently thin the sensitive block, whose coverage the #432
        //     check only guarantees as ≥1-survives, not all-survive.
        // Everything else — every UNTAGGED throw — rejects the WHOLE file (the
        // conservative pre-#293 status quo). The default direction is the
        // point: a future security/Pledge/DoS check (#419 caps, #598/#620/#624
        // capture-PII guards, #425 actuation, #590 depth bounds) that forgets
        // to consider isolation fails LOUD (over-reject), never as a silent
        // per-rule downgrade — Principle 6: do not trust call-site discipline.
        val rules = mutableListOf<CompiledRule<TInput>>()
        for (element in array) {
            val obj = element.jsonObject
            try {
                rules += compileRule<TInput>(obj, context, platformId)
            } catch (e: RuleCompileException) {
                if (!e.isolable || rawRuleIsSensitive(obj)) throw e
                Timber.tag("Rules").w(
                    "Skipping malformed %s rule '%s' (non-sensitive; frame → UNKNOWN → scrubbed): %s",
                    context.name.lowercase(Locale.ROOT), rawRuleId(obj), e.message,
                )
            }
        }
        // Enforce unique priorities within the same rule type
        val seen = mutableMapOf<Int, String>()
        for (rule in rules) {
            val existing = seen.put(rule.priority, rule.id)
            if (existing != null) {
                throw RuleCompileException(
                    "Duplicate priority ${rule.priority} in ${context.name.lowercase(Locale.ROOT)} rules: " +
                        "'$existing' and '${rule.id}'. Priorities must be unique per rule type.",
                )
            }
        }
        return rules
    }

    @Suppress("UNCHECKED_CAST")
    private fun <TInput> compileRule(
        obj: JsonObject,
        context: RuleContext,
        platformId: String? = null,
    ): CompiledRule<TInput> {
        // #293 item 3: typed id/priority — a missing/mistyped field is a
        // RuleCompileException naming the field, never a raw NPE/CCE from `!!`.
        val id = requireStringField(obj, "id", ruleId = null)
        val priority = requirePriority(obj, id)

        // #293 item 5: unknown top-level rule keys (the `"overridable"` typo,
        // `"if_"`) are a typed reject naming them, not a silent default.
        validateKnownKeys(obj, knownRuleKeys(context), scope = "rule", ruleId = id)

        // #293 item 8: each rule id must carry the file's platform prefix. A
        // mis-prefixed id silently never matches today (Platform.fromRuleId reads
        // the leading segment) — make it loud. Platform-agnostic: the prefix is
        // whatever the file's platform_id declares, never a hardcoded platform.
        if (platformId != null) {
            val platformRoot = platformId.substringBefore('.')
            if (!id.startsWith("$platformRoot.")) {
                throw ruleError(
                    id,
                    "id must start with the file's platform prefix '$platformRoot.' " +
                        "(platform_id='$platformId')",
                )
            }
        }

        val overrideable = obj["overrideable"]?.jsonPrimitive?.booleanOrNull ?: true

        // Rule-level bindings (screen rules only)
        val ruleBindObj = obj["bind"]?.jsonObject
        val ruleBindings = if (context == RuleContext.SCREEN && ruleBindObj != null) {
            compileBindBlock(ruleBindObj)
        } else emptyList()

        val ruleState = parseStateBlock(obj["state"] as? JsonObject, id)

        // Rule-level parse (inherited by branches unless overridden)
        val ruleParseObj = obj["parse"]?.jsonObject
        val ruleParseAs = ruleParseObj?.get("as")?.jsonPrimitive?.content

        // Rule-level redact directives. Screen rules use a `redact` ARRAY of node
        // predicates (#598); notification rules use a `redact` OBJECT keyed by
        // field (#620). Compiled into distinct carriers so neither context can
        // read the other's shape.
        val redact = if (context == RuleContext.SCREEN) {
            obj["redact"]?.jsonArray?.let { RedactBlockCompiler.compileRedactBlock(it) } ?: CompiledRedact.EMPTY
        } else CompiledRedact.EMPTY
        val notifRedact = if (context == RuleContext.NOTIFICATION) {
            obj["redact"]?.jsonObject?.let { RedactBlockCompiler.compileNotifRedactBlock(it) } ?: CompiledNotifRedact.EMPTY
        } else CompiledNotifRedact.EMPTY

        // #620 review F5: a `redact` on a CLICK-context rule silently vanishes —
        // `redact` compiles only for SCREEN, `notifRedact` only for NOTIFICATION —
        // the same silent-no-op class we reject for branch-level redact (VET V3).
        // Reject it (click envelopes carry app-vocabulary button labels, no PII).
        if (context == RuleContext.CLICK && "redact" in obj) {
            throw RuleCompileException(
                "Rule '$id': `redact` is not supported on CLICK rules — a click envelope carries " +
                    "app-vocabulary button labels, not customer PII. Remove the redact block.",
            )
        }

        // #598 fail-closed: a screen rule that hashes customer PII in its parse
        // (`sha256` transform) MUST declare a non-empty `redact` block. The hash
        // side (parse output) and the disk side (envelope) can't drift — a rule
        // that hashes a name but ships the raw text in the capture is the exact
        // #598 bug. Scoped to SCREEN so a notification sha256 doesn't trip it.
        if (context == RuleContext.SCREEN && redact.isEmpty() && RedactBlockCompiler.jsonUsesSha256(obj)) {
            throw RuleCompileException(
                "Screen rule '$id' uses the sha256 transform but declares no 'redact' block " +
                    "(#598): a rule that hashes customer PII in its parse must redact the same raw " +
                    "nodes from the capture envelope, or the plaintext ships to disk. Add a " +
                    "top-level \"redact\": [ { \"find\": <nodePred>, \"keepPrefix\": [ ... ] } ].",
            )
        }

        // #733/#745 lint: POSITIONAL + BIDIRECTIONAL guard on `normalizeCustomerName`.
        // (a) a `customerNameHash` parse chain that hashes MUST place `normalizeCustomerName`
        //     immediately BEFORE `sha256` — else the same customer's name renders differently
        //     across surfaces (pickup "Brandy S" vs arrival "Brandy Smith") and hashes to
        //     DIFFERENT values, breaking the store-lineage join (the D6 NULL-store bug).
        // (b) `normalizeCustomerName` may NOT appear anywhere unless immediately FOLLOWED by
        //     `sha256` — a bare canonicalization would persist the customer's canonical name in
        //     the clear (a Pledge leak); it is a hash pre-image transform, nothing else.
        // Keyed on the enumerated CONTRACT field name (#8), not a platform. SCREEN-scoped.
        if (context == RuleContext.SCREEN) {
            RedactBlockCompiler.validateCustomerNameNormalization(obj, id)
        }

        // #419: bound the branch count from the RAW array, before compiling — an
        // over-cap branch list is a linear-scan-per-frame DoS at rule scope, and
        // rejecting here avoids compiling the pathological list at all.
        val rawBranchCount = (obj["branches"] as? JsonArray)?.size ?: 1
        if (rawBranchCount > MAX_BRANCHES_PER_RULE) {
            throw RuleCompileException(
                "Rule '$id' declares $rawBranchCount branches, exceeding " +
                    "MAX_BRANCHES_PER_RULE=$MAX_BRANCHES_PER_RULE",
            )
        }

        val branches: List<CompiledBranch<TInput>> = if ("branches" in obj) {
            // #1222: rule-level rejects apply to every branch, before its own rejects.
            val ruleRejectChecks = compileRejects<TInput>(obj["reject"], context)
            obj["branches"]!!.jsonArray.map { branchElement ->
                val branchObj = branchElement.jsonObject
                // #624 (VET V3): `redact` is a WHOLE-RULE directive — compileBranch
                // never reads it, so a `redact` inside a branches[] entry would
                // silently no-op and a rule author would believe their branch masks
                // capture PII when it does not. Reject at compile time. This is
                // enforced ONLY for branches[] entries, NOT the branchless whole-rule
                // compileBranch call below, which legitimately carries top-level redact.
                if ("redact" in branchObj) {
                    throw RuleCompileException(
                        "Rule '$id': a `redact` block inside a branches[] entry is not supported — " +
                            "redact masks capture-envelope nodes for the ENTIRE recognized frame, " +
                            "not per-branch. Move it to the rule's top level.",
                    )
                }
                // #293 item 5: unknown branch keys are a typed reject naming them.
                validateKnownKeys(branchObj, knownBranchKeys(context), scope = "branch", ruleId = id)
                compileBranch(branchObj, context, ruleState.flow, ruleState.modeHint, ruleId = id,
                    ruleParseBlock = ruleParseObj, ruleParseAs = ruleParseAs, ruleBindObj = ruleBindObj,
                    ruleOfferSurface = ruleState.offerSurface, ruleIdleSurface = ruleState.idleSurface,
                    ruleRejectChecks = ruleRejectChecks)
            }
        } else {
            listOf(compileBranch(obj, context, ruleState.flow, ruleState.modeHint, ruleId = id,
                ruleOfferSurface = ruleState.offerSurface, ruleIdleSurface = ruleState.idleSurface))
        }

        // #419: bound the total effect count across all branches (own effects +
        // transitionOverrides). Effects fire at recognition time; an unbounded
        // list is an amplification vector. Fail closed as a RuleCompileException.
        val effectCount = branches.sumOf { branch ->
            branch.effects.size + branch.transitionOverrides.values.sumOf { it.size }
        }
        if (effectCount > MAX_EFFECTS_PER_RULE) {
            throw RuleCompileException(
                "Rule '$id' declares $effectCount effects, exceeding " +
                    "MAX_EFFECTS_PER_RULE=$MAX_EFFECTS_PER_RULE",
            )
        }

        // #1167: the consent unit is (rule, action); the declaration is load-validated
        // like REQUIRED_FIELDS_BY_FLOW / EFFECT_INTENTS — a bound action must be
        // declared, a declared action must be bound.
        if (context == RuleContext.SCREEN) {
            val boundActions: Set<RuleAction> = (ruleBindings + branches.flatMap { it.bindings })
                .mapNotNull { RuleAction.byTargetBindName[it.name] }
                .toSet()
            val enables = obj["enables"]
            val declared: Set<RuleAction> = if (enables == null) {
                emptySet()
            } else {
                val actions = (enables as? JsonArray)?.mapNotNull { element ->
                    val wire = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                    RuleAction.entries.find { it.wire == wire }
                }
                if (enables !is JsonArray || actions == null || actions.size != enables.size ||
                    actions.toSet().size != actions.size
                ) {
                    throw RuleCompileException(
                        "Rule '$id': 'enables' must be an array of distinct action wire names " +
                            "(${RuleAction.entries.joinToString { it.wire }}); got ${describe(enables)}",
                    )
                }
                actions.toSet()
            }
            if (declared != boundActions) {
                throw RuleCompileException(
                    "Rule '$id': 'enables' must declare exactly the actions its bindings aim — " +
                        "bound {${boundActions.map { it.wire }.sorted().joinToString()}} " +
                        "declared {${declared.map { it.wire }.sorted().joinToString()}} (#1167)",
                )
            }
        }

        return CompiledRule(id, priority, overrideable, ruleBindings, branches, redact, notifRedact)
    }

    /** Shape-only diagnostic: never include untrusted rule-body text in the rejection log. */
    private fun describe(enables: JsonElement): String {
        if (enables !is JsonArray) return "not an array"
        val unknownCount = enables.count { element ->
            val wire = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            RuleAction.entries.none { it.wire == wire }
        }
        return if (unknownCount > 0) {
            "${enables.size} element(s), $unknownCount unknown/non-string"
        } else {
            "duplicate entries"
        }
    }

    private fun <TInput> compileRejects(
        json: JsonElement?,
        context: RuleContext,
    ): List<(TInput) -> Boolean> = json?.jsonArray?.map { entry ->
        compilePredicate<TInput>(entry, context)
    } ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun <TInput> compileBranch(
        obj: JsonObject,
        context: RuleContext,
        ruleFlow: Flow? = null,
        ruleModeHint: Mode? = null,
        ruleId: String? = null,
        ruleParseBlock: JsonObject? = null,
        ruleParseAs: String? = null,
        ruleBindObj: JsonObject? = null,
        ruleOfferSurface: OfferSurface? = null,
        ruleIdleSurface: IdleSurface? = null,
        ruleRejectChecks: List<(TInput) -> Boolean> = emptyList(),
    ): CompiledBranch<TInput> {
        val targetName = ruleId?.let { deriveTargetFromId(it) }
            ?: throw RuleCompileException("Branch has no rule id to derive target from")

        // Branch-level state overrides rule-level defaults
        val branchState = parseStateBlock(obj["state"] as? JsonObject, "$targetName-branch")

        // The ONE idleSurface/flow check (#1335): every rule reaches it, branchless rules through the
        // whole-rule branch, and it reads the RESOLVED pair, which a single state block cannot see.
        val idleSurface = branchState.idleSurface ?: ruleIdleSurface
        validateIdleSurface(idleSurface, branchState.flow ?: ruleFlow, "$targetName-branch")

        // Intent (explicit or derived); a click intent is a closed vocabulary (#1322)
        val intent = obj["intent"]?.jsonPrimitive?.content ?: targetName
        if (context == RuleContext.CLICK) validateClickIntent(intent, ruleId)

        // --- Bindings (screen rules only) ---
        val effectiveBindObj = if (context == RuleContext.SCREEN) {
            obj["bind"]?.jsonObject ?: ruleBindObj
        } else null
        val bindings = effectiveBindObj?.let { compileBindBlock(it) } ?: emptyList()

        // --- Phase 2: Reject ---
        val rejectChecks = ruleRejectChecks + compileRejects<TInput>(obj["reject"], context)

        // --- Phase 3: Require ---
        val requireJson = obj["require"]
        val predicate: ((TInput) -> Boolean)? = requireJson?.let {
            compilePredicate(it, context)
        }

        // --- Phase 4: Parse ---
        val parseBlock = obj["parse"]?.jsonObject ?: ruleParseBlock
        val parseAs = parseBlock?.get("as")?.jsonPrimitive?.content ?: ruleParseAs

        // --- Parse-field contract validation (shape M3 + per-flow D6 + effect-intent D1) ---
        // Declared field names, hoisted once: the SAME set feeds all three checks, and each must be
        // able to see "no parse block ⇒ zero declared fields" (a missing required field for a flow
        // or effect-intent is exactly the no-parse case the #762 guard must catch).
        val parseFields = parseBlock?.get("fields")?.jsonObject
        // #1069: every declaration-only parse field is validated against its contract vocabulary (one table,
        // `StateMachineContract.PARSE_DECLARATION_LITERALS`, shared with the census draft tool).
        parseFields?.forEach { (name, spec) ->
            StateMachineContract.PARSE_DECLARATION_LITERALS[name]?.let { allowed -> validateDeclarationLiteral(name, spec, allowed, ruleId) }
        }
        if (declaredLiteral(parseFields?.get("quoteBasis"))?.content == StateMachineContract.QUOTE_BASIS_INCREMENTAL &&
            declaredLiteral(parseFields?.get("offerScope"))?.content != StateMachineContract.OFFER_SCOPE_ADD_ON) {
            throw RuleCompileException(
                "Rule '$ruleId': quoteBasis incremental requires offerScope add_on",
                isolable = true,
            )
        }
        val declaredFields = parseFields?.keys ?: emptySet()
        if (parseAs != null) {
            ParsedFieldsFactory.validateShapeFields(parseAs, declaredFields, ruleId)
        }
        // #762 D6: a SCREEN rule/branch that drives a flow with declared required fields must parse
        // them, even absent a parse block. Screen-scoped because flows are a screen-rule contribution.
        if (context == RuleContext.SCREEN) {
            val flowWire = (branchState.flow ?: ruleFlow)?.wire
            if (flowWire != null) {
                validateFlowFields(
                    flowWire,
                    StateMachineContract.REQUIRED_FIELDS_BY_FLOW[flowWire],
                    declaredFields,
                    ruleId,
                )
            }
        }
        // #762 D1: a NOTIFICATION rule/branch whose resolved intent is effect-bearing must declare
        // the fields the effect consumer needs. Unknown intents stay legal (informational).
        if (context == RuleContext.NOTIFICATION) {
            validateEffectIntentFields(intent, declaredFields, ruleId)
        }

        // The parser AND the #1036 metadata describing it are produced by the same arm: a branch
        // that gets no parser also gets no evidence/required fields, so nothing can report a
        // shortfall on a parse that never ran (a CLICK branch has no parser at all). Deriving the
        // metadata from a separate `if` beside this `when` was review finding R6 — two conditions
        // for one fact, free to drift.
        val parse: BranchParse<TInput> = when (context) {
            RuleContext.SCREEN -> {
                if (parseBlock != null) {
                    val compiled = ParseExpressionCompiler.compileScreenParseBlock(parseBlock, parseAs, ruleId)
                    BranchParse(
                        parser = { input, bindings -> compiled.parse(input as UiNode, bindings) },
                        evidenceFields = compiled.evidenceFields,
                        requiredFields = requiredShapeFields(parseAs),
                    )
                } else {
                    BranchParse.none()
                }
            }
            RuleContext.NOTIFICATION -> {
                if (parseBlock != null) {
                    val compiled = ParseExpressionCompiler.compileNotificationParseBlock(parseBlock, parseAs, ruleId)
                    BranchParse(
                        parser = { input, _ -> compiled.parse(input as RawNotificationData) },
                        evidenceFields = compiled.evidenceFields,
                        requiredFields = requiredShapeFields(parseAs),
                    )
                } else {
                    BranchParse.none()
                }
            }
            RuleContext.CLICK -> {
                // Click rules currently don't have parse blocks
                BranchParse.none()
            }
        }

        // --- Phase 5: Validate ---
        val validators = obj["validate"]?.jsonArray?.map { entry ->
            ParseExpressionCompiler.compileValidateEntry(entry.jsonObject)
        } ?: emptyList()

        // --- Effects (observational/app-internal only; actuation rejected in compileEffectEntry, #425) ---
        val effects = obj["effects"]?.jsonArray?.map { compileEffectEntry(it.jsonObject) } ?: emptyList()

        // --- Transition overrides (screen rules) ---
        val transitionOverrides = obj["transitionOverrides"]?.jsonObject?.let {
            compileTransitionOverrides(it)
        } ?: emptyMap()

        // --- Click-specific: screenIs ---
        val screenIs = compileScreenIs(obj["screenIs"], ruleId)

        return CompiledBranch(
            predicate = predicate,
            rejectChecks = rejectChecks,
            parser = parse.parser,
            parseEvidenceFields = parse.evidenceFields,
            requiredParseFields = parse.requiredFields,
            validators = validators,
            effects = effects,
            bindings = bindings,
            shape = parseAs,
            intent = intent,
            flow = branchState.flow ?: ruleFlow,
            modeHint = branchState.modeHint ?: ruleModeHint,
            offerSurface = branchState.offerSurface ?: ruleOfferSurface,
            idleSurface = idleSurface,
            screenIs = screenIs,
            transitionOverrides = transitionOverrides,
        )
    }

    /**
     * #1069: a declaration-only parse field is a load-validated literal, never a value extracted from a frame.
     * Accepts the `{"literal": "<v>"}` object form AND the bare string form the notification parse already
     * accepts as a constant (fable review F5); the message derives its vocabulary from the contract table.
     */
    private fun declaredLiteral(spec: JsonElement?): JsonPrimitive? =
        when (spec) {
            is JsonPrimitive -> spec
            is JsonObject -> spec["literal"] as? JsonPrimitive
            else -> null
        }

    internal fun validateDeclarationLiteral(name: String, spec: JsonElement, allowed: Set<String>, ruleId: String) {
        val literal = declaredLiteral(spec)
        if (literal == null || !literal.isString || literal.content !in allowed) {
            val value = literal?.content ?: "non-literal"
            throw RuleCompileException(
                "Rule '$ruleId': unknown $name '$value' (supported: ${allowed.joinToString(", ")})",
                isolable = true,
            )
        }
    }

    /** Test seam kept for the #1069 suite: the `presentationIdentity` entry of the declaration table. */
    internal fun validatePresentationIdentity(spec: JsonElement, ruleId: String) =
        validateDeclarationLiteral("presentationIdentity", spec, StateMachineContract.SUPPORTED_PRESENTATION_IDENTITIES, ruleId)

    /**
     * Compile a click branch's `screenIs` constraint (#1104). Accepts EITHER a single string or a
     * non-empty array of strings, and yields the set of screen targets the branch will match on
     * (`null` = unconstrained). `Ruleset.matchFirst` then asks `screenTarget in branch.screenIs`.
     *
     * Why an array at all: DoorDash's confirm-decline tap is dispatched 24–229 ms BEFORE the
     * confirm sheet's own frame is admitted, so the classifier still holds the PREVIOUS screen as
     * that platform's target and the single-valued constraint dropped the fielded decline to
     * UNKNOWN (#1104). The widening is per rule, enumerated, and stays a real gate.
     *
     * Fail LOUD on anything else — an empty array (which would read as "constrained" while
     * matching nothing, silently disabling the rule), a non-string member, or a non-string
     * non-array value. Rule JSON is untrusted input on the #192 CDN path; a malformed constraint
     * must reject the FILE, never degrade to "unconstrained" (that would turn a screen-scoped
     * actuation target into a global one).
     */
    private fun compileScreenIs(element: JsonElement?, ruleId: String?): Set<String>? {
        if (element == null) return null
        val id = ruleId ?: "?"
        fun target(e: JsonElement): String {
            val prim = e as? JsonPrimitive
            if (prim == null || !prim.isString) {
                throw RuleCompileException(
                    "Rule '$id': every 'screenIs' entry must be a screen-target STRING; got '$e'",
                )
            }
            return prim.content
        }
        return when (element) {
            is JsonArray -> {
                if (element.isEmpty()) {
                    throw RuleCompileException(
                        "Rule '$id': 'screenIs' is an EMPTY array — a constraint that matches no " +
                            "screen silently disables the rule. Name the target(s), or omit " +
                            "'screenIs' to leave the branch unconstrained.",
                    )
                }
                element.map { target(it) }.toSet()
            }
            else -> setOf(target(element))
        }
    }

    /**
     * A branch's compiled parse: the extractor plus the #1036 metadata describing it. Bundled so
     * the `when (context)` arm that decides whether a parser exists is the ONE place that decides
     * whether there is anything to measure.
     */
    private data class BranchParse<TInput>(
        val parser: (TInput, Bindings) -> Map<String, Any?>,
        val evidenceFields: Map<String, ParseFieldKind>,
        val requiredFields: Set<String>,
    ) {
        companion object {
            /** No parser ⇒ nothing declared, nothing required, nothing measurable. */
            fun <TInput> none() = BranchParse<TInput>(
                parser = { _, _ -> emptyMap() },
                evidenceFields = emptyMap(),
                requiredFields = emptySet(),
            )
        }
    }

    /**
     * The fields [shape]'s contract names as load-bearing (#1036 review R2). Reads the SAME
     * `ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE` map the compile-time declaration check above
     * uses — the map stays one owner, and this just carries its verdict to match time.
     */
    private fun requiredShapeFields(shape: String?): Set<String> =
        shape?.let { ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE[it] }.orEmpty()

    // ==========================================================================
    //  Context-dispatched predicate compilation
    // ==========================================================================

    /**
     * Compile a predicate JSON element into a type-safe lambda.
     * The [context] determines which predicate vocabulary is used.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <TInput> compilePredicate(
        json: JsonElement,
        context: RuleContext,
    ): (TInput) -> Boolean = when (context) {
        RuleContext.SCREEN -> {
            val pred = compileTreePred(json)
            pred as (TInput) -> Boolean
        }
        RuleContext.CLICK -> {
            val pred = compileNodePred(json)
            pred as (TInput) -> Boolean
        }
        RuleContext.NOTIFICATION -> {
            val pred = compileNotifPred(json)
            pred as (TInput) -> Boolean
        }
    }

    // ==========================================================================
    //  Bind block compiler
    // ==========================================================================

    private fun compileBindBlock(obj: JsonObject): List<Binding> = obj.entries.map { (name, spec) ->
        val specObj = spec.jsonObject
        val optional = specObj["optional"]?.jsonPrimitive?.booleanOrNull ?: false
        val findSpec = specObj["find"] ?: throw RuleCompileException("Binding '$name' has no 'find'")
        val nodePred = compileNodePred(findSpec)
        val find: (UiNode) -> UiNode? = { tree -> tree.findNode(nodePred) }
        // Raw definition retained for capability-key pinning (#422/#425).
        Binding(name, find, optional, defJson = specObj)
    }

    // ==========================================================================
    //  State block parser (ADR-0005)
    // ==========================================================================

    data class ParsedStateBlock(
        val flow: Flow? = null,
        val modeHint: Mode? = null,
        val offerSurface: OfferSurface? = null,
        val idleSurface: IdleSurface? = null,
    )

    private fun validateIdleSurface(surface: IdleSurface?, flow: Flow?, ruleId: String) {
        if (surface != null && flow != Flow.Idle) {
            throw RuleCompileException("Rule '$ruleId': idleSurface requires flow: idle")
        }
    }

    fun parseStateBlock(stateObj: JsonObject?, ruleId: String): ParsedStateBlock {
        if (stateObj == null) return ParsedStateBlock()

        val flowStr = stateObj["flow"]?.jsonPrimitive?.content
        val modeStr = stateObj["modeHint"]?.jsonPrimitive?.content
            ?: stateObj["mode"]?.jsonPrimitive?.content

        val flow = flowStr?.let {
            Flow.fromWire(it)
                ?: throw RuleCompileException("Rule '$ruleId': unknown flow value '$it'")
        }
        val modeHint = modeStr?.let {
            Mode.fromWire(it)
                ?: throw RuleCompileException("Rule '$ruleId': unknown mode value '$it'")
        }
        // #1104/#1114: which offer surface the rule renders — load-validated vocabulary
        // (StateMachineContract.SUPPORTED_OFFER_SURFACES), never a platform screen name in Kotlin.
        val offerSurface = stateObj["offerSurface"]?.jsonPrimitive?.content?.let {
            OfferSurface.fromWire(it)
                ?: throw RuleCompileException("Rule '$ruleId': unknown offerSurface value '$it'")
        }

        val idleSurface = stateObj["idleSurface"]?.jsonPrimitive?.content?.let {
            IdleSurface.fromWire(it)
                ?: throw RuleCompileException("Rule '$ruleId': unknown idleSurface value '$it'")
        }
        return ParsedStateBlock(flow, modeHint, offerSurface, idleSurface)
    }

    // ==========================================================================
    //  Rule→state contract validation (#762 D6/D1)
    // ==========================================================================

    /**
     * D6 — per-flow required parse fields (#762). A SCREEN rule/branch that drives [flowWire] must
     * declare every field in [required] in its parse block; enforced **even when the rule has no
     * parse block** ([declaredFields] empty). [required] is passed in (rather than looked up here)
     * so the check is unit-testable against a synthetic contract independent of the — currently
     * empty — production [StateMachineContract.REQUIRED_FIELDS_BY_FLOW]. A `null`/empty [required]
     * (the common case: flow not in the contract) is a no-op.
     *
     * Fail-closed and **isolable** (mirrors [ParsedFieldsFactory.validateShapeFields]): the worst
     * case of skipping a malformed non-sensitive rule is one screen surface degrading to UNKNOWN →
     * scrubbed — safe — while the sensitive belt in [compileRules] still rejects the whole file if
     * the offending rule is sensitive-layer.
     */
    fun validateFlowFields(
        flowWire: String?,
        required: Set<String>?,
        declaredFields: Set<String>,
        ruleId: String?,
    ) {
        if (flowWire == null || required.isNullOrEmpty()) return
        val missing = required - declaredFields
        if (missing.isNotEmpty()) {
            throw RuleCompileException(
                "Rule '${ruleId ?: "?"}' drives flow '$flowWire' but its parse block is missing " +
                    "required field(s): ${missing.joinToString(", ") { "'$it'" }} — the flow's " +
                    "lifecycle handling consumes them, and a missing field silently misfolds rather " +
                    "than failing loud. Declare them in parse.fields (or relax the contract).",
                isolable = true,
            )
        }
    }

    /**
     * D1 — effect-bearing notification intent field contract (#762). A NOTIFICATION rule/branch
     * whose resolved [intent] is a key in [StateMachineContract.EFFECT_INTENTS] must declare every
     * field the effect consumer reads. An intent NOT in the map is **informational by construction**
     * and is always allowed with no fields — never reject an unknown intent (the OTA/data-driven
     * recognition contract, [cloud.trotter.log.gig.domain.state.NotificationIntent]). Fail-closed
     * and isolable, like [validateFlowFields].
     */
    fun validateEffectIntentFields(intent: String, declaredFields: Set<String>, ruleId: String?) {
        val required = StateMachineContract.EFFECT_INTENTS[intent] ?: return
        val missing = required - declaredFields
        if (missing.isNotEmpty()) {
            throw RuleCompileException(
                "Notification rule '${ruleId ?: "?"}' declares effect-bearing intent '$intent' but " +
                    "its parse block is missing field(s): ${missing.joinToString(", ") { "'$it'" }}. " +
                    "The effect that consumes '$intent' requires them; an intent with no effect " +
                    "consumer is informational and needs no fields.",
                isolable = true,
            )
        }
    }

    // ==========================================================================
    //  Extracted-compiler delegates (#239) — thin forwards, zero call-site churn
    // ==========================================================================

    /** Delegates to [PredicateCompiler.compileTreePred]. */
    fun compileTreePred(json: JsonElement, depth: Int = 0): (UiNode) -> Boolean =
        PredicateCompiler.compileTreePred(json, depth)

    /** Delegates to [PredicateCompiler.compileNodePred]. */
    fun compileNodePred(json: JsonElement, depth: Int = 0): (UiNode) -> Boolean =
        PredicateCompiler.compileNodePred(json, depth)

    /** Delegates to [PredicateCompiler.compileNotifPred]. */
    fun compileNotifPred(json: JsonElement, depth: Int = 0): (RawNotificationData) -> Boolean =
        PredicateCompiler.compileNotifPred(json, depth)

    /** Delegates to [EffectEntryCompiler.compileEffectEntry]. Security-critical
     *  (#425 actuation-verb reject) — semantics unchanged by the extraction. */
    internal fun compileEffectEntry(obj: JsonObject): CompiledEffect =
        EffectEntryCompiler.compileEffectEntry(obj)

    /** Delegates to [EffectEntryCompiler.compileTransitionOverrides]. */
    internal fun compileTransitionOverrides(
        obj: JsonObject,
    ): Map<String, List<CompiledEffect>> = EffectEntryCompiler.compileTransitionOverrides(obj)

    /**
     * Compile a rule-supplied regex through the [RegexSafety] seam (length cap + fail-loud
     * parsing, #418/#1053). Kept here as the compiler's call site / public entry point; the
     * security logic lives in [RegexSafety] (audit #11), and the linear-time match bound is a
     * property of the [BoundedRegex] engine it returns.
     */
    internal fun compileRegex(pattern: String): BoundedRegex = RegexSafety.compileRegex(pattern)

    // ==========================================================================
    //  Helpers
    // ==========================================================================

    /**
     * THE id→name derivation (#404): strips the platform prefix.
     * "doordash.screen.idle_map" → "idle_map". Used for classification
     * targets here and intent fallbacks in [Ruleset] — one rule, one owner.
     */
    internal fun deriveTargetFromId(id: String): String {
        val parts = id.split(".", limit = 3)
        return if (parts.size >= 3) parts[2] else id
    }
}
