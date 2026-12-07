package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.privacy.MaskTokens
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.NotifTextField
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import cloud.trotter.log.gig.domain.pipeline.RequestedEffect
import cloud.trotter.log.gig.domain.pipeline.TransitionTrigger
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode

/**
 * The context in which a rule is compiled and evaluated.
 * Determines predicate vocabulary, parse input source, and binding support.
 */
enum class RuleContext {
    /** Screen rules: tree predicates, UiNode tree input, binding support. */
    SCREEN,
    /** Click rules: node predicates, single UiNode input. */
    CLICK,
    /** Notification rules: notification predicates, RawNotificationData input. */
    NOTIFICATION,
}

/** Resolved bindings: name -> found UiNode (null if optional and not found). */
typealias Bindings = Map<String, UiNode?>

/**
 * What a compiled parse expression can YIELD (#1036) — the vocabulary the matched-but-parsed-
 * nothing signal reasons in. Decided at compile time, in the same dispatch that builds the
 * extractor ([ParseExpressionCompiler.compileParseExpression]), because the runtime value alone
 * cannot answer it: a constant `true` and an extracted `true` are the same Boolean.
 */
enum class ParseFieldKind {
    /**
     * Always resolves, whatever the frame says — a `literal`, a bare primitive spec, a
     * `presence` check, an `else`-bearing `conditionalEnum`, or any extraction declaring a
     * `fallback`. Such a field is evidence of nothing: it can neither show rot on its own nor
     * be allowed to hide it by staying non-null beside a dead extraction.
     */
    CONSTANT,

    /** Resolves to a value or to null — the ordinary anchored extraction. */
    NULLABLE,

    /**
     * Resolves to a LIST that may be empty (`each`, `findAll`). An empty list is "found
     * nothing" wearing a non-null value — exactly the rot shape on a line-item or orders parse,
     * and the reason a plain null check was blind to the money surfaces (#1036 review R1).
     */
    COLLECTION,

    ;

    /** Did this field come back with nothing to say about the frame? */
    fun isUnresolved(value: Any?): Boolean = when (this) {
        CONSTANT -> false
        NULLABLE -> value == null
        COLLECTION -> value == null || (value is Collection<*> && value.isEmpty())
    }
}

/**
 * A named binding declaration compiled from a `bind:` block.
 * Bindings are a screen-rule concept; click and notification rules have no bindings.
 *
 * [defJson] retains the binding's raw JSON definition (the `bind` entry value:
 * `find` predicate + flags) so capability enumeration can content-pin consent
 * keys to it (#422/#425). Null only for programmatically-built bindings.
 */
data class Binding(
    val name: String,
    val find: (UiNode) -> UiNode?,
    val optional: Boolean = false,
    val defJson: kotlinx.serialization.json.JsonElement? = null,
)

/**
 * A single branch within a [CompiledRule]. Generic over the input type.
 *
 * The pipeline runs in order per branch:
 * 1. **bind** — resolve branch-scoped bindings (screen rules only)
 * 2. **reject** — any true → skip this branch
 * 3. **require** — must return true for the branch to match
 * 4. **parse** — extract typed fields from the input
 * 5. **validate** — assert parsed field constraints
 *
 * For screen rules, `TInput` is [UiNode] (full tree).
 * For click rules, `TInput` is [UiNode] (single tapped node).
 * For notification rules, `TInput` is `RawNotificationData`.
 */
data class CompiledBranch<TInput>(
    val predicate: ((TInput) -> Boolean)? = null,
    val rejectChecks: List<(TInput) -> Boolean> = emptyList(),
    val parser: ((TInput, Bindings) -> Map<String, Any?>) = { _, _ -> emptyMap() },
    /**
     * The fields whose value is EVIDENCE about the frame [parser] ran on, and what each can
     * yield (#1036) — the branch's declared parse fields minus the [ParseFieldKind.CONSTANT]
     * ones. Empty when the branch declares no parse block, declares only constants, or runs in
     * a context with no parser at all (clicks).
     *
     * Carried on the compiled branch because the runtime field map cannot answer the question:
     * a constant and an extraction are both just a non-null value in it. Declaration order is
     * preserved so any rendering of the set is stable.
     */
    val parseEvidenceFields: Map<String, ParseFieldKind> = emptyMap(),
    /**
     * The fields this branch's parse SHAPE names as load-bearing —
     * `ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE` for [shape], e.g. `post_task.totalPay`
     * (#1036 review R2). The compiler already proves they are DECLARED; this carries them to
     * match time so a rule can also be caught leaving one null while its other fields parse —
     * the partial rot that preceded 8.93.7's total receipt failure by a release.
     */
    val requiredParseFields: Set<String> = emptySet(),
    val validators: List<(Map<String, Any?>) -> ValidateOutcome> = emptyList(),
    val effects: List<CompiledEffect> = emptyList(),
    val bindings: List<Binding> = emptyList(),
    val shape: String? = null,
    val intent: String? = null,
    val flow: Flow? = null,
    val modeHint: Mode? = null,
    val offerSurface: cloud.trotter.log.gig.domain.state.OfferSurface? = null,
    val idleSurface: cloud.trotter.log.gig.domain.state.IdleSurface? = null,
    /**
     * Click-rule screen constraint: the branch matches only when the platform's last admitted
     * screen target is IN this set. `null` is unconstrained; the compiler rejects an empty array,
     * so a non-null value always names at least one target.
     *
     * A SET, not a single value, since #1104: the confirm-decline tap is dispatched 24–229 ms
     * BEFORE the confirm sheet's own frame is admitted, so the classifier still holds the
     * PREVIOUS screen (`offer_popup`) as the platform's target and a single-valued constraint
     * dropped the fielded decline to UNKNOWN — the offer then expired. Widening is the rule
     * author's call, declared per rule, and it stays a genuine gate: every target the branch
     * accepts is enumerated, so the constraint is never "any screen" by accident.
     */
    val screenIs: Set<String>? = null,
    val transitionOverrides: Map<String, List<CompiledEffect>> = emptyMap(),
)

/**
 * A compiled rule. Generic over the input type (`TInput`).
 *
 * Single-target rules normalise to a one-element [branches] list.
 * Rules are sorted ascending by [priority] (lower = evaluated first).
 * Rule-level [bindings] are shared across all branches and resolved once per rule.
 *
 * [redact] carries the rule-declared capture-redaction directives (#598) — a
 * screen-rule concept only. It is applied at capture time to the SERIALIZED
 * envelope; recognition, parse, and the state machine always run on the
 * original tree.
 */
data class CompiledRule<TInput>(
    val id: String,
    val priority: Int,
    val overrideable: Boolean = true,
    val bindings: List<Binding> = emptyList(),
    val branches: List<CompiledBranch<TInput>>,
    val redact: CompiledRedact = CompiledRedact.EMPTY,
    val notifRedact: CompiledNotifRedact = CompiledNotifRedact.EMPTY,
)

/**
 * A per-field notification redact masker (#620). Notifications are flat strings
 * (no tree), so masking is keyed by field name ([NotifTextField], the #666 SSOT
 * on [RawNotificationData]) rather than a node predicate.
 */
sealed interface NotifFieldMask {
    /**
     * Mask the whole field value, preserving an optional leading [keepPrefix].
     *
     * [plainMask] is the flat-string twin of [CompiledRedactEntry.plainMask] (#795), added for
     * #987: the earnings-deposit push is a FIXED clause whose only variable is the dasher's own
     * banking amount, so the `<4hex>` distinctness suffix would be an inversion oracle over that
     * amount (a few candidates per bucket), not the 16 bits of an already-one-way customer hash
     * the suffix was designed for. When set, the masked portion is the plain
     * [CompiledRedact.REDACTED] constant (the keepPrefix is still honored) and no hash is taken.
     */
    data class Whole(
        val keepPrefix: List<String> = emptyList(),
        val plainMask: Boolean = false,
    ) : NotifFieldMask

    /**
     * Mask only the [group] capture of [regex] within the field, keeping the
     * rest — e.g. the STORE in "<name>'s order is ready for pickup at <store>"
     * (merchants are not PII).
     */
    data class RegexGroup(val regex: BoundedRegex, val group: Int) : NotifFieldMask
}

/**
 * The compiled `redact` block for a notification rule (#620) — the flat-string
 * analogue of [CompiledRedact]. Masks recognized customer PII (chat title/body,
 * order-ready customer name) in the serialized notification envelope only; the
 * ORIGINAL [RawNotificationData] drove recognition/parse and owns the dedup
 * `contentHash`. Reuses [CompiledRedact.mask] so notification masks get the same
 * `[redacted:<4hex>]` distinctness + fail-closed contract as screen redaction.
 */
data class CompiledNotifRedact(
    val fields: Map<NotifTextField, NotifFieldMask>,
) {
    fun isEmpty(): Boolean = fields.isEmpty()

    /**
     * Return a masked COPY of [raw] for envelope serialization. The original is
     * never mutated; callers must read the dedup `contentHash` off the ORIGINAL
     * (a masked copy recomputes a different hash). Iterates the #666
     * [RawNotificationData.textFields] SSOT rather than hand-listing the 5 fields.
     */
    fun apply(raw: RawNotificationData): RawNotificationData = raw.withTextFields(
        raw.textFields().associate { (field, value) -> field to maskField(field, value) },
    )

    private fun maskField(field: NotifTextField, value: String?): String? {
        if (value == null) return null
        // #1053 round 5 — an unevaluable capture regex masks the WHOLE field, for the same reason
        // maskNode masks the whole node: "we could not tell" must never resolve to the raw value.
        return try {
            when (val m = fields[field]) {
                null -> value
                is NotifFieldMask.Whole ->
                    CompiledRedact.mask(value, m.keepPrefix, plainMask = m.plainMask)
                is NotifFieldMask.RegexGroup -> maskGroup(value, m.regex, m.group)
            }
        } catch (e: RegexEvaluationFailed) {
            CompiledRedact.REDACTED
        }
    }

    private fun maskGroup(value: String, regex: BoundedRegex, group: Int): String {
        // FAIL CLOSED (#620 review F2b): if the capture regex drifts from the
        // require gate (the rule matched but this pattern doesn't, or the group is
        // absent), masking the group would ship the RAW field. A recognized frame
        // must never ship raw PII, so mask the WHOLE field instead.
        val match = regex.find(value) ?: return CompiledRedact.REDACTED
        val g = match.groups[group] ?: return CompiledRedact.REDACTED
        // Reuse the SSOT mask (no keepPrefix — the group IS the token to hash).
        val masked = CompiledRedact.mask(g.value, emptyList()) ?: CompiledRedact.REDACTED
        return value.replaceRange(g.range, masked)
    }

    companion object {
        val EMPTY = CompiledNotifRedact(emptyMap())
    }
}

/**
 * Optional canonicalization applied to a redact entry's masked token BEFORE the
 * `<4hex>` distinctness hash (#733). Keeps the mask hex equal to the persisted
 * `customerNameHash` when the parse normalizes the same token (the #623 invariant).
 */
enum class RedactNormalize {
    /** Canonicalize a customer NAME via [customerNameKey] before hashing. */
    CUSTOMER_NAME,
}

/**
 * A single compiled `redact` directive (#598). When [find] matches a node, ALL
 * of that node's serialized string fields — `text`, `contentDescription` and
 * (since #835) `stateDescription`, per the [UiNode.scrubbableStrings] SSOT — are
 * masked in the serialized capture
 * envelope only. [keepPrefix] preserves a leading marker label so a replayed
 * redacted capture still recognizes — e.g. "Deliver to <name>" is masked to
 * "Deliver to [redacted:<4hex>]", keeping the "Deliver to " require anchor while
 * the customer name is dropped. An address node (no marker) takes no keepPrefix
 * and is masked whole. The `<4hex>` distinctness suffix is #623 — see [mask].
 *
 * [normalize] (#733) opts a customer-NAME entry into canonical-key hashing so the
 * mask hex derives from the SAME token the parse's `normalizeCustomerName` +
 * `sha256` chain persists. Set ONLY on name entries; addresses/instructions never
 * normalize (canonicalizing an address would degrade its mask distinctness).
 */
data class CompiledRedactEntry(
    val find: (UiNode) -> Boolean,
    val keepPrefix: List<String> = emptyList(),
    val normalize: RedactNormalize? = null,
    /**
     * When true, mask to the plain [CompiledRedact.REDACTED] constant with NO
     * `<4hex>` distinctness suffix (#795). The suffix is safe for a large plaintext
     * space (a customer name is one of billions — 16 bits of an already-one-way hash
     * leaks nothing usable, #623), but a node whose ENTIRE text is a small-space
     * secret — a 4-digit delivery PIN keypad node (10 000 possibilities < the 65 536
     * the 4 hex chars distinguish, so the prefix is very often INJECTIVE over the
     * space → the exact PIN is recoverable by brute force) — must be masked WITHOUT
     * the distinctness hash. Mutually exclusive with [normalize] (both are
     * hash-shaping knobs; a plain mask has no hash to shape) — rejected at compile.
     */
    val plainMask: Boolean = false,
    /**
     * Fixed labels this entry keeps (#1730): a field of a matched node whose whole value equals one
     * (case-insensitive) is left as written; every other field of the node masks. The keep is per FIELD,
     * so an anchor node's companion fields (a `stateDescription` beside an anchor `contentDescription`)
     * still mask.
     */
    val keepExact: List<String> = emptyList(),
    /**
     * A trailing suffix to drop from the HASH PREIMAGE only (#1217): the `For <name> by <h:mm>` picker row keys on
     * the name, not on the due time. The masked value is unchanged (the whole remainder after [keepPrefix] still
     * masks to one token). Mutually exclusive with [plainMask], which has no hash to shape; see [CompiledRedact.mask].
     */
    val stripSuffix: BoundedRegex? = null,
    /**
     * When true, the matched node OWNS its subtree (#1228): it and every descendant mask every present scrubbable
     * field to the plain [CompiledRedact.REDACTED] constant, and no entry is evaluated below it, so a descendant's
     * `keepExact` cannot reopen a draft a composite text input renders in a child. Compiled only beside [plainMask]
     * and without [keepPrefix], [keepExact], [normalize] or [stripSuffix].
     */
    val maskSubtree: Boolean = false,
) {
    /** Mask one field of a node this entry matched, keeping it only when it is exactly a [keepExact] label. */
    fun maskField(value: String?): String? =
        if (value != null && keepExact.any { it.equals(value, ignoreCase = true) }) {
            value
        } else {
            CompiledRedact.mask(value, keepPrefix, normalize, plainMask, stripSuffix)
        }
}

/**
 * The redact entry a node takes ([entry], null when none matched or a selector [failed]) and whether the node owns
 * its subtree (#1228): a `maskSubtree` match, or a selector failure at or before the last `maskSubtree` entry.
 */
internal class RedactSelection(val entry: CompiledRedactEntry?, val failed: Boolean, val ownsSubtree: Boolean)

/**
 * The compiled `redact` block for a screen rule (#598) — "recognition is data"
 * extended to privacy. The mechanism is DECLARED, not inferred from bindings:
 * most PII-bearing screens (dropoff_handoff, pickup_arrival) bind nothing that
 * could drive masking, so the rule states which nodes carry customer PII.
 *
 * [apply] returns a masked COPY of the tree for envelope serialization; the
 * original tree is never mutated (parent back-references are dropped on the
 * copy, which serialization ignores). The rebuild is top-down via
 * [UiNode.copy]; recognition, parse, and the dedup contentHash all run on the
 * original tree.
 */
data class CompiledRedact(
    val entries: List<CompiledRedactEntry>,
) {
    fun isEmpty(): Boolean = entries.isEmpty()

    /** Return a redacted copy of [tree] with matched node text/desc masked. */
    fun apply(tree: UiNode): UiNode = maskNode(tree)

    /** The last entry that can establish subtree ownership; a selector failing at or before it masks its subtree. */
    private val lastSubtreeEntry: Int = entries.indexOfLast { it.maskSubtree }

    /**
     * Which entry [node] takes, first match wins, and whether it owns its subtree (#1228). The one decision
     * [maskNode] masks by and the shadow mask scan prices by.
     */
    internal fun select(node: UiNode): RedactSelection {
        for ((index, entry) in entries.withIndex()) {
            val hit = try {
                entry.find(node)
            } catch (_: RegexEvaluationFailed) {
                return RedactSelection(entry = null, failed = true, ownsSubtree = index <= lastSubtreeEntry)
            }
            if (hit) return RedactSelection(entry = entry, failed = false, ownsSubtree = entry.maskSubtree)
        }
        return RedactSelection(entry = null, failed = false, ownsSubtree = false)
    }

    private fun maskNode(node: UiNode): UiNode {
        // #1053 round 5 — a redact selector that cannot be EVALUATED masks the whole node.
        //
        // `find` is an ordinary compiled node predicate, so it can raise RegexEvaluationFailed when
        // a pattern's match blows the stack. The old behaviour turned that into `false` inside
        // BoundedRegex, which read here as "no entry matched" and shipped the node RAW — fail-OPEN,
        // silently, on the one code path whose entire job is not leaking customer PII. There is no
        // reading of "we could not tell whether this node carries PII" that justifies the raw
        // value, so the answer is the plain `[redacted]` constant: no keepPrefix (we do not know
        // which entry would have matched, so we cannot honour its prefix) and no distinctness hash.
        // #1228: when the failed entry or a later one is a `maskSubtree` entry, the node might have owned its
        // subtree, so the whole subtree masks plain.
        val selection = select(node)
        if (selection.ownsSubtree) return maskOwned(node)
        if (selection.failed) return plainMasked(node).copy(children = node.children.map { maskNode(it) })
        val match = selection.entry
        // #835: mask EVERY serialized string field of the matched node via the
        // UiNode scrubbable-fields SSOT — `stateDescription` used to be skipped
        // here, so a matched node's `state` shipped verbatim. Each field is
        // masked from its OWN content, so the #623 distinctness suffix, the #889
        // short-token floor and the #795 plainMask semantics apply per field
        // exactly as they did for text/desc.
        val maskedSelf =
            if (match != null) {
                node.mapScrubbableStrings { match.maskField(it) }
            } else {
                node
            }
        return maskedSelf.copy(children = node.children.map { maskNode(it) })
    }

    /** [node] and every descendant plain-masked, structure intact; no entry is evaluated inside (#1228). */
    private fun maskOwned(node: UiNode): UiNode =
        plainMasked(node).copy(children = node.children.map { maskOwned(it) })

    // #1147: an ABSENT field stays absent — it carries nothing to leak, and writing the mask into every null
    // scrub-contract field would stamp phantom pane/role/uid/… keys onto the envelope. Every PRESENT value (empty
    // included) is masked whole.
    private fun plainMasked(node: UiNode): UiNode = node.mapScrubbableStrings { it?.let { REDACTED } }

    companion object {
        /**
         * Fail-closed mask written when the distinctness hash can't be computed
         * (#362/#623): a redacted node still ships redacted, never the raw value.
         */
        const val REDACTED = MaskTokens.REDACTED
        val EMPTY = CompiledRedact(emptyList())

        /**
         * #889 — the minimum length a token must have to EARN the `<4hex>`
         * distinctness suffix. Below it, [mask] degrades to the plain [REDACTED]
         * constant, rule-independently.
         *
         * Why 4: the suffix addresses 16 bits = 65 536 buckets, so it stops being
         * an oracle only when the token's own plaintext space is much larger than
         * that. Per character-class:
         *  - len 1 — ~10^2 values: the prefix is injective, the source inverts in
         *    ~100 guesses (the FIELDED defect — a `dropoff_pin_entry` single-glyph
         *    keypad echo shipped as `[redacted:5fec]`).
         *  - len 2 — 10^2 (digits) … ~9×10^3 (printable): still ≤ the hash space.
         *  - len 3 — 10^3 (digits), 1.8×10^4 (lowercase alpha), 2.4×10^5 (mixed
         *    alnum): at or near the space, i.e. a few hundred thousand guesses.
         *  - len 4 — 1.5×10^7 over alnum, ~226 candidates per bucket: no longer
         *    an inversion oracle for generic text.
         * So ≤3 is the defensible floor for generic text; every genuine
         * name/address/instruction token this masks is ≥4 (and short customer
         * names are covered by the `normalize` exemption below).
         *
         * This floor does NOT subsume #795's declared [CompiledRedactEntry.plainMask]:
         * it bounds LENGTH, not ALPHABET, so a 4-digit PIN (10^4 < 65 536) sits ABOVE
         * the floor and still needs the rule to declare `plainMask`. The two controls
         * compose — the engine backstops short tokens no rule anticipated, the rule
         * declares bounded-alphabet secrets it knows about.
         */
        internal const val MIN_HASH_MASK_TOKEN_LENGTH = 4

        /**
         * #889 — may [token] carry the `<4hex>` distinctness suffix?
         *
         * A `normalize: customerName` entry (#733) is EXEMPT from the length floor,
         * deliberately:
         *  1. **The invariant.** The mask hex must equal the first 4 hex of the
         *     `customerNameHash` the parse persists for the same customer (#623).
         *     A short-name customer ("Bo", "Al B") would mask plain here while the
         *     parse still persists the full hash — the mask↔hash invariant breaks
         *     for exactly those customers.
         *  2. **It costs the attacker nothing.** For a normalized name the 4 hex is a
         *     PREFIX of a hash the app persists by design (`customerNameHash` in the
         *     event log), so degrading the mask removes no capability — it only
         *     destroys per-customer replay distinctness. For a glyph/keypad node
         *     there is no parse and no persisted hash: the mask suffix is the ONLY
         *     copy of that value, which is what makes its reversibility a net new
         *     leak. That asymmetry is the whole justification for scoping the floor
         *     to non-normalized entries.
         *
         * Note the exemption cannot collide with #795: the compiler rejects
         * `plainMask` + `normalize` together, so a normalized entry never reaches the
         * plain arm by declaration either.
         *
         * The exemption is DECLARATION-scoped: a rule could tag a glyph-shaped entry
         * `normalize: customerName` and bypass the floor. Accepted — this guard is an
         * accident backstop (a predicate matching content its author never foresaw),
         * not a defense against a hostile ruleset, which could simply omit `redact`
         * altogether. Ruleset integrity is #416's signature-verification boundary.
         */
        private fun hashSuffixIsSafe(token: String, normalize: RedactNormalize?): Boolean =
            normalize != null || token.length >= MIN_HASH_MASK_TOKEN_LENGTH

        /**
         * Mask [value], preserving a leading [keepPrefix] marker (#598), and
         * append a per-customer distinctness suffix (#623): the masked portion
         * becomes `[redacted:<4hex>]`, where `<4hex>` is the first four hex chars
         * of the sha256 of the keepPrefix-STRIPPED, TRIMMED token.
         *
         * When [plainMask] is set (#795) the suffix is SKIPPED entirely and the
         * masked portion is the plain [REDACTED] constant (keepPrefix still honored)
         * — for a small-space secret (a 4-digit PIN keypad node) whose `<4hex>` form
         * would be reversible; see [CompiledRedactEntry.plainMask]. #889 adds the
         * rule-INDEPENDENT half of that same guard: a token shorter than
         * [MIN_HASH_MASK_TOKEN_LENGTH] degrades to the plain constant whether or not
         * the rule declared anything, so a predicate that happens to match a single
         * glyph can never ship an invertible suffix.
         *
         * Frame-invariance: the token hashed is the customer string itself (after
         * stripping the marker prefix and trimming, and — when [normalize] is set —
         * canonicalizing via [customerNameKey], #733), NOT the whole node text — so
         * the SAME customer under different frame prefixes ("Deliver to X" vs
         * "Heading to X" vs "Verify items for X") AND different name renderings
         * ("Brandy S" vs "Brandy Smith") redacts to the SAME suffix, and two
         * DIFFERENT customers redact to DIFFERENT suffixes. The strip/trim/normalize
         * mirrors the parse's `stripPrefixes`/`trim`/`normalizeCustomerName`/`sha256`
         * chain, so the suffix equals the first 4 hex of the `customerNameHash` the
         * parse already persists — 16 bits of an already-one-way hash, no new
         * information (#623).
         *
         * [stripSuffix] (#1217) removes a trailing match from the token after the prefix strip and trim and before
         * [normalize], so "John by 12:28" hashes as "John". It shapes the preimage only: the output still masks the
         * whole remainder. A pattern that does not match at the token's end leaves the token whole.
         *
         * FAIL CLOSED (#362): if [sha256OrNull] returns null (or the normalized key
         * is blank, or [stripSuffix] cannot be evaluated or leaves nothing), emit the plain [REDACTED] constant
         * — never the raw [value]. The
         * "[redacted" prefix is kept so any `contains("[redacted")`/`startsWith`
         * check (the #624 backstop, any test scanner) still classifies the output as
         * redacted.
         *
         * `internal` (not private) so the #620 notification per-field maskers
         * reuse this ONE definition (SSOT) instead of copying it.
         */
        internal fun mask(
            value: String?,
            keepPrefix: List<String>,
            normalize: RedactNormalize? = null,
            plainMask: Boolean = false,
            stripSuffix: BoundedRegex? = null,
        ): String? {
            if (value == null) return null
            val prefix = keepPrefix.firstOrNull { value.startsWith(it, ignoreCase = true) }
            // [plainMask] (#795): a small-space secret (a PIN keypad node) must NOT get the
            // distinctness suffix — the 4 hex chars are reversible over a 4-digit space. Emit
            // the plain [REDACTED] constant (keepPrefix still honored), skipping the hash entirely.
            val hex = if (plainMask) {
                null
            } else {
                val trimmed = if (prefix != null) value.substring(prefix.length).trim() else value.trim()
                val stripped = if (stripSuffix != null) withoutSuffix(trimmed, stripSuffix) else trimmed
                val token = when (normalize) {
                    RedactNormalize.CUSTOMER_NAME -> stripped?.let { customerNameKey(it) }
                    null -> stripped
                }
                // #889: a token too short to have a plaintext space larger than the
                // suffix's 65 536 buckets is INVERTIBLE from those 4 hex chars, so it
                // degrades to the plain constant — engine-level and rule-independent,
                // so no rule can ship a brute-forceable token by forgetting `plainMask`.
                // See [hashSuffixIsSafe] for the floor + the `normalize` exemption.
                token?.takeIf { hashSuffixIsSafe(it, normalize) }?.let { sha256OrNull(it) }?.take(4)
            }
            val masked = if (hex != null) "[redacted:$hex]" else REDACTED
            return if (prefix != null) prefix + masked else masked
        }

        /**
         * [token] without a [suffix] match that runs to its end, re-trimmed; [token] itself when there is no such
         * match. Null when the pattern cannot be evaluated or nothing is left, so [mask] emits the plain constant.
         */
        private fun withoutSuffix(token: String, suffix: BoundedRegex): String? {
            val match = try {
                suffix.find(token)
            } catch (e: RegexEvaluationFailed) {
                return null
            }
            val name = if (match != null && match.range.last == token.lastIndex) {
                token.substring(0, match.range.first).trim()
            } else {
                token
            }
            return name.ifEmpty { null }
        }
    }
}

/**
 * Unified result of matching any rule type (screen, click, or notification).
 * The consumer uses [shape] + [fields] with [ParsedFieldsFactory] to produce
 * typed `ParsedFields`.
 *
 * [targets] are the rule's resolved bindings as `NodeRef` fingerprints
 * (#425) — recognition-layer data the app-owned `RuleAction` registry may
 * later aim a tap with. Only bindings that resolved to a node appear.
 */
data class RuleMatchResult(
    val ruleId: String,
    val intent: String,
    val shape: String? = null,
    val flow: Flow? = null,
    val modeHint: Mode? = null,
    val offerSurface: cloud.trotter.log.gig.domain.state.OfferSurface? = null,
    val idleSurface: cloud.trotter.log.gig.domain.state.IdleSurface? = null,
    val fields: Map<String, Any?> = emptyMap(),
    val effects: List<RequestedEffect> = emptyList(),
    val targets: Map<String, cloud.trotter.log.gig.domain.pipeline.NodeRef> = emptyMap(),
    val transitionOverrides: Map<TransitionTrigger, List<RequestedEffect>> = emptyMap(),
)

/**
 * A compiled effect from a rule's `effects:` (or legacy `actions:`) block.
 *
 * Purely observational/app-internal (#425): actuating verbs left the rule
 * vocabulary, so compiled effects carry no target and no consent key. Taps
 * are app-owned `RuleAction`s aimed by the rule's *bindings* instead.
 */
data class CompiledEffect(
    val verb: cloud.trotter.log.gig.domain.pipeline.EffectVerb,
    val args: Map<String, String> = emptyMap(),
    val onlyIf: cloud.trotter.log.gig.domain.pipeline.ParsedFieldsGate? = null,
    val dedupeKey: String? = null,
    val throttleMs: Long? = null,
)
