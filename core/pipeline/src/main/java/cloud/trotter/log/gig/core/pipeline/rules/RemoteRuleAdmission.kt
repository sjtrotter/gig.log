package cloud.trotter.log.gig.core.pipeline.rules

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** True when [this] rule has branches and every one of them has the sensitive (blocking) shape. */
internal val CompiledRule<*>.isSensitiveShape: Boolean
    get() = branches.isNotEmpty() && branches.all { it.shape == SENSITIVE_SHAPE }

internal const val SENSITIVE_SHAPE = "sensitive"

/** The noise shape: a match the content gate drops, like [SENSITIVE_SHAPE], but without the block's pledge. */
internal const val NOISE_SHAPE = "noise"

/** The shapes whose match the content gate drops before admission, so they never recognize a frame (#1715). */
internal val BLOCKING_SHAPES: Set<String> = setOf(SENSITIVE_SHAPE, NOISE_SHAPE)

/**
 * The checks a rule from a remote source must pass, beyond compiling (#1568). Each is decided for
 * one rule; a refusal rejects the whole generation, so the live one stays.
 *
 * - `overrideable: false` is allowed only when every branch has the sensitive shape: a remote rule
 *   may join the front partition only to block a screen.
 * - Every customer field ([ParsedFieldsFactory.CUSTOMER_FIELDS_BY_SHAPE]) the rule parses ends its
 *   transform chain in `sha256`, and the rule declares a non-empty `redact`. This stops a customer
 *   field being parsed unhashed. It cannot stop a signed rule routing a customer's text into a field
 *   stored as-is, such as `storeName`: the rule chooses what each field means (ADR-0013 X2).
 * - #1729: the rule parses no [BUNDLED_ONLY_FIELDS] field, in any shape or nesting. `pickupAddress` is sent to the
 *   phone's geocoder, so a remote rule that pointed it at a customer's street would send that street off the phone;
 *   the field ships only in bundled rules.
 */
internal object RemoteRuleAdmission {

    /** Null when [rule] may enter a generation, else why not (rule id and field names only). */
    fun refusal(raw: JsonObject, rule: CompiledRule<*>, context: RuleContext): String? {
        if (!rule.overrideable && !rule.isSensitiveShape) {
            return "rule '${rule.id}' is overrideable: false without the sensitive shape on every branch"
        }
        val bundledOnly = parseBlocks(raw).flatMap { fieldSpecs(it["fields"] as? JsonObject, BUNDLED_ONLY_FIELDS) }
        if (bundledOnly.isNotEmpty()) {
            return "rule '${rule.id}' parses bundled-only field(s) ${bundledOnly.map { it.first }.distinct()}"
        }
        val customerFields = customerFieldSpecs(raw)
        val hashed: (JsonElement) -> Boolean = if (context == RuleContext.NOTIFICATION) {
            { spec -> notificationHashesLast(spec) }
        } else {
            { spec -> hashesLast(spec) }
        }
        val unhashed = customerFields.filterNot { (_, spec) -> hashed(spec) }.map { it.first }
        if (unhashed.isNotEmpty()) {
            return "rule '${rule.id}' parses customer field(s) ${unhashed.distinct()} without sha256 last"
        }
        if (customerFields.isNotEmpty() && !declaresRedact(rule, context)) {
            return "rule '${rule.id}' parses a customer field but declares no redact"
        }
        return null
    }

    private fun declaresRedact(rule: CompiledRule<*>, context: RuleContext): Boolean = when (context) {
        RuleContext.SCREEN -> !rule.redact.isEmpty()
        RuleContext.NOTIFICATION -> !rule.notifRedact.isEmpty()
        RuleContext.CLICK -> false
    }

    /**
     * Every (field name, spec) the rule parses that its shape marks as customer text, read from the
     * raw JSON the way the compiler resolves it: a branch's own `parse` block, else the rule's, and
     * the block's `as`, else the rule's. Fields nested in any sub-expression (`extract` blocks,
     * `coalesce` arms, `join` parts) count under the same shape, whichever selector the compiler
     * picks, so discovery can only over-find.
     */
    private fun customerFieldSpecs(raw: JsonObject): List<Pair<String, JsonElement>> {
        val ruleShape = shapeOf(raw["parse"] as? JsonObject)
        return parseBlocks(raw).flatMap { block ->
            val names = ParsedFieldsFactory.CUSTOMER_FIELDS_BY_SHAPE[shapeOf(block) ?: ruleShape]
                ?: return@flatMap emptyList()
            fieldSpecs(block["fields"] as? JsonObject, names)
        }
    }

    /** Every parse block the rule can use: each branch's own, else the rule's (and the rule's when it has no branches). */
    private fun parseBlocks(raw: JsonObject): List<JsonObject> {
        val ruleParse = raw["parse"] as? JsonObject
        val blocks = (raw["branches"] as? JsonArray)
            ?.map { branch -> ((branch as? JsonObject)?.get("parse") as? JsonObject) ?: ruleParse }
            ?: listOf(ruleParse)
        return blocks.filterNotNull()
    }

    private fun shapeOf(parse: JsonObject?): String? =
        (parse?.get("as") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun fieldSpecs(fields: JsonObject?, names: Set<String>): List<Pair<String, JsonElement>> =
        fields.orEmpty().flatMap { (name, spec) ->
            (if (name in names) listOf(name to spec) else emptyList()) + nestedSpecs(spec, names)
        }

    private fun nestedSpecs(spec: JsonElement, names: Set<String>): List<Pair<String, JsonElement>> {
        val obj = spec as? JsonObject ?: return emptyList()
        val alternatives = listOfNotNull(obj["coalesce"], obj["join"]).flatMap { (it as? JsonArray).orEmpty() }
        return fieldSpecs(obj["extract"] as? JsonObject, names) + alternatives.flatMap { nestedSpecs(it, names) }
    }

    /**
     * True when the value [spec] produces is a `sha256` output, judged on the expression the compiler
     * selects ([ParseExpressionCompiler.SCREEN_SELECTORS]): a `coalesce` whose every arm is, or a read
     * whose `transform` ends in `sha256`. A spec naming two selectors is refused outright, and
     * constants and the collection, enum and presence forms are never a hashed read.
     */
    private fun hashesLast(spec: JsonElement): Boolean {
        val obj = spec as? JsonObject ?: return false
        // `read` also rides inside the read forms, so it never conflicts with another selector.
        if (ParseExpressionCompiler.SCREEN_SELECTORS.count { it != "read" && it in obj } > 1) return false
        return when (ParseExpressionCompiler.SCREEN_SELECTORS.firstOrNull { it in obj }) {
            "coalesce" -> {
                val arms = obj["coalesce"] as? JsonArray
                arms != null && arms.isNotEmpty() && arms.all { hashesLast(it) }
            }
            in HASHED_READ_FORMS -> endsInSha256(obj)
            else -> false
        }
    }

    /**
     * The notification twin of [hashesLast], on the notification compiler's semantics: a read of
     * the `from` field whose `transform` ends in `sha256`. A key that compiler ignores
     * ([ParseExpressionCompiler.NOTIFICATION_KEYS]), such as a `coalesce`, is refused rather than
     * trusted. The named field's `optional` flag (#1049) is not part of the expression: the
     * compiler strips it before compiling, and so does this check.
     */
    private fun notificationHashesLast(spec: JsonElement): Boolean {
        val obj = spec as? JsonObject ?: return false
        return obj.keys.all { it in ParseExpressionCompiler.NOTIFICATION_KEYS || it == ParseFieldOptionality.KEY } &&
            "literal" !in obj && "from" in obj && endsInSha256(obj)
    }

    private fun endsInSha256(obj: JsonObject): Boolean {
        val last = when (val transform = obj["transform"]) {
            is JsonArray -> transform.lastOrNull()
            else -> transform
        }
        return last is JsonPrimitive && last.isString && last.content == "sha256"
    }

    private val HASHED_READ_FORMS = setOf("find", "textAfterLabel", "siblingOf", "join", "read")

    /** #1729: parse fields only a bundled rule may declare, whatever the shape. */
    val BUNDLED_ONLY_FIELDS: Set<String> = setOf("pickupAddress")
}
