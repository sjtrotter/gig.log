package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Compiles screen (`UiNode`) and notification `parse:`/`validate:` blocks
 * into typed field extractors (#239 extraction from `RuleCompiler`, pure
 * move — no behavior change). [RuleCompiler] keeps no public forwards here —
 * every entry point ([compileScreenParseBlock], [compileNotificationParseBlock],
 * [compileValidateEntry]) is called only from `RuleCompiler.compileBranch`,
 * which is why they stay package-`internal` rather than gaining a facade
 * delegate (no external caller referenced them directly before this move —
 * verified against every `RuleCompiler.*` call site in the repo).
 */
internal object ParseExpressionCompiler {

    /** Maximum elements harvested by an `each`/`findAll` expression (#590 DoS
     *  bound) — moved from `RuleCompiler.MAX_EACH_SIZE`; scoped to parse-expression
     *  compiling, its only consumer. */
    private const val MAX_EACH_SIZE = 50

    /**
     * The screen parse-expression selector keys in the order `compileParseExpression` tests them:
     * an object carrying two of them compiles as the first (#1568). [RemoteRuleAdmission] reads
     * this to judge the expression the compiler will actually build; `ParseSelectorOrderPinTest`
     * pins it to the dispatch below.
     */
    val SCREEN_SELECTORS = listOf(
        "literal", "findAll", "each", "presence", "conditionalEnum", "find", "textAfterLabel",
        "siblingOf", "join", "coalesce", "read",
    )

    /**
     * Every key `compileNotifParseExpression` reads (#1568). A notification expression is a
     * `literal`, or a read of the field named by `from`; any other key is ignored, so
     * [RemoteRuleAdmission] refuses a notification customer field that carries one.
     * `ParseSelectorOrderPinTest` pins this to that function.
     */
    val NOTIFICATION_KEYS = setOf("literal", "from", "find", "group", "transform", "fallback")

    // ==========================================================================
    //  Screen parse block compiler
    // ==========================================================================

    /**
     * A compiled parse block: the extractor, plus what each declared field can actually YIELD
     * (#1036). The two are produced by ONE pass over the block, so the parse and the metadata
     * describing it structurally cannot disagree.
     *
     * [evidenceFields] holds only the fields that say something about THIS frame —
     * [ParseFieldKind.CONSTANT] fields are dropped, because a constant can neither evidence rot
     * on its own nor be allowed to MASK a dead extraction beside it by staying non-null forever.
     * A field the rule declares `optional` (#1049) is dropped too: its null is a designed absence.
     */
    data class CompiledScreenParse(
        val parse: (UiNode, Bindings) -> Map<String, Any?>,
        val evidenceFields: Map<String, ParseFieldKind>,
    )

    /** The notification edition of [CompiledScreenParse]. */
    data class CompiledNotifParse(
        val parse: (RawNotificationData) -> Map<String, Any?>,
        val evidenceFields: Map<String, ParseFieldKind>,
    )

    /**
     * Compile a `parse:` block for screen rules.
     * Operates on UiNode tree with optional bindings. [shape] is the branch's resolved `as` (#1049: an `optional`
     * field is checked against it).
     */
    fun compileScreenParseBlock(parseObj: JsonObject, shape: String?, ruleId: String?): CompiledScreenParse {
        val fieldsObj = parseObj["fields"]?.jsonObject
            ?: return CompiledScreenParse({ _, _ -> emptyMap() }, emptyMap())

        val fields = ParseFieldOptionality.namedFields(fieldsObj, shape, ruleId)
        val compiledFields: List<Pair<String, ScreenExpr>> =
            fields.map { it.name to compileParseExpression(it.expression) }

        return CompiledScreenParse(
            parse = { tree, bindings ->
                val result = mutableMapOf<String, Any?>()
                for ((name, expr) in compiledFields) {
                    result[name] = expr.eval(tree, bindings)
                }
                result
            },
            evidenceFields = evidenceFieldsOf(fields, compiledFields.map { it.second.kind }),
        )
    }

    /**
     * Drop the constants and the `optional` fields (#1049); keep declaration order so a rendered field list is
     * stable. An optional field is out whether or not it resolves, so a resolved one cannot hide a dead one beside it.
     */
    private fun evidenceFieldsOf(
        fields: List<ParseFieldOptionality.NamedField>,
        kinds: List<ParseFieldKind>,
    ): Map<String, ParseFieldKind> =
        fields.zip(kinds)
            .filterNot { (field, kind) -> field.optional || kind == ParseFieldKind.CONSTANT }
            .associateTo(LinkedHashMap<String, ParseFieldKind>()) { (field, kind) -> field.name to kind }

    // ==========================================================================
    //  Notification parse block compiler
    // ==========================================================================

    /**
     * Compile a `parse:` block for notification rules.
     * Operates on RawNotificationData string fields.
     *
     * Supported parse expressions for notifications:
     * - `from:` — selects a notification field (title, text, bigText, tickerText, subText, fullString)
     * - `find:` — regex match on the selected field
     * - `group:` — capture group index (default 0 = whole match)
     * - `transform:` — apply transforms from TransformRegistry
     * - `literal:` — constant value
     * - `fallback:` — default if extraction returns null
     */
    fun compileNotificationParseBlock(
        parseObj: JsonObject,
        shape: String?,
        ruleId: String?,
    ): CompiledNotifParse {
        val fieldsObj = parseObj["fields"]?.jsonObject
            ?: return CompiledNotifParse({ emptyMap() }, emptyMap())

        val fields = ParseFieldOptionality.namedFields(fieldsObj, shape, ruleId)
        val extractors: List<Pair<String, NotifExpr>> =
            fields.map { it.name to compileNotifParseExpression(it.expression) }

        return CompiledNotifParse(
            parse = { raw ->
                val result = mutableMapOf<String, Any?>()
                for ((name, expr) in extractors) {
                    result[name] = expr.eval(raw)
                }
                result
            },
            evidenceFields = evidenceFieldsOf(fields, extractors.map { it.second.kind }),
        )
    }

    /**
     * Compile a single notification parse expression, with the [ParseFieldKind] it can yield
     * (#1036) — decided in the SAME dispatch that builds the extractor.
     */
    private fun compileNotifParseExpression(spec: JsonElement): NotifExpr {
        if (spec is JsonPrimitive) {
            val value = spec.content
            return NotifExpr({ _ -> value }, ParseFieldKind.CONSTANT)
        }

        val obj = spec as? JsonObject
            ?: throw RuleCompileException("Notification parse expression must be an object or string")

        // Literal
        if ("literal" in obj) {
            val value = resolveLiteral(obj["literal"]!!)
            return NotifExpr({ _ -> value }, ParseFieldKind.CONSTANT)
        }

        // From + find pattern
        val fromField = obj["from"]?.jsonPrimitive?.content
            ?: throw RuleCompileException(
                "Notification parse expression requires 'from' or 'literal'. Keys: ${obj.keys}",
            )
        val findPattern = obj["find"]?.jsonPrimitive?.content
        val group = obj["group"]?.jsonPrimitive?.intOrNull ?: 0
        val transformSpec = obj["transform"]
        val fallbackVal = obj["fallback"]

        // Validate transform specs at compile time (fail fast on typos)
        transformSpec?.let { TransformRegistry.validateTransformSpec(it) }
        // Compile the find regex ONCE (#362) — it used to recompile per
        // notification, per field, violating the no-hot-path-parsing contract.
        val findRegex = findPattern?.let { compileRegex(it) }

        val eval: (RawNotificationData) -> Any? = { raw ->
            val sourceText = readNotificationField(raw, fromField)

            val rawValue = if (findRegex != null && sourceText != null) {
                // #1053 round 5 — an unevaluable match yields NO field, never a wrong one (#745).
                try {
                    findRegex.find(sourceText)?.groupValues?.getOrNull(group)
                } catch (e: RegexEvaluationFailed) {
                    null
                }
            } else {
                sourceText
            }

            val transformed = if (rawValue != null && transformSpec != null) {
                TransformRegistry.applyAny(transformSpec, rawValue)
            } else rawValue

            transformed ?: fallbackVal?.let { resolveLiteral(it) }
        }
        // A declared `fallback` is a value the rule stands behind when extraction misses, so the
        // field always resolves — it can no more evidence rot than a literal can (#1036).
        return NotifExpr(eval, kindFor(fallbackVal != null))
    }

    /** `CONSTANT` when the expression can never come back empty, else `NULLABLE` (#1036). */
    private fun kindFor(alwaysResolves: Boolean): ParseFieldKind =
        if (alwaysResolves) ParseFieldKind.CONSTANT else ParseFieldKind.NULLABLE

    /**
     * Read a named field from a notification.
     */
    private fun readNotificationField(raw: RawNotificationData, field: String): String? = when (field) {
        "title" -> raw.title
        "text" -> raw.text
        "bigText" -> raw.bigText
        "tickerText" -> raw.tickerText
        "subText" -> raw.subText
        "fullString" -> raw.toFullString()
        else -> throw RuleCompileException("Unknown notification field: '$field'")
    }

    // ==========================================================================
    //  Screen parse expression compiler
    // ==========================================================================

    /**
     * Compile a single parse expression for screen rules. [depth] bounds the
     * `each`/`join`/`coalesce` recursion at [RuleCompiler.MAX_PARSE_DEPTH]
     * (#590) — a fail-closed [RuleCompileException] in place of a stack-overflowing
     * crash.
     */
    private fun compileParseExpression(
        spec: JsonElement,
        depth: Int = 0,
    ): ScreenExpr {
        if (depth > RuleCompiler.MAX_PARSE_DEPTH)
            throw RuleCompileException(
                "Parse expression nesting exceeds MAX_PARSE_DEPTH=${RuleCompiler.MAX_PARSE_DEPTH}",
            )

        if (spec is JsonPrimitive) {
            val value = spec.content
            return ScreenExpr({ _, _ -> value }, ParseFieldKind.CONSTANT)
        }

        val obj = spec as? JsonObject
            ?: throw RuleCompileException("Parse expression must be an object or string literal")
        // A named field's flag is removed before its expression compiles, so one here sits on a nested expression.
        if (ParseFieldOptionality.KEY in obj) {
            throw RuleCompileException(
                "'${ParseFieldOptionality.KEY}' belongs on a named parse field, not a nested expression",
                isolable = true,
            )
        }

        // Validate transform specs at compile time (fail fast on typos)
        obj["transform"]?.let { TransformRegistry.validateTransformSpec(it) }

        val fromName = obj["from"]?.jsonPrimitive?.content?.removePrefix("$")

        // #1036 — each arm names the [ParseFieldKind] its own extractor can yield, in the SAME
        // dispatch that builds it. A hand-mirrored "is this a literal?" scan beside this `when`
        // was the first shape of this signal and it was blind to five never-null forms
        // (`each`/`findAll` return an empty List, `presence` a Boolean, an `else`-bearing
        // `conditionalEnum` and any `fallback`-bearing extraction a declared default) — one such
        // field on a rule pinned the whole signal silent, and they sit on exactly the money
        // surfaces this exists to watch. Adding an arm below without a kind is now a compile error.
        // #1053 round 6 — EVERY arm below is wrapped so a `RegexEvaluationFailed` makes THIS FIELD
        // null and leaves the rest of the parsed map intact. Wrapped here, at the one dispatch, so
        // an arm added later is covered without anyone remembering to: the seven arms that evaluate
        // a compiled node predicate (`find`, `siblingOf`, `findAll`, `each`, `presence`,
        // `conditionalEnum`, `textAfterLabel`) had no catch of their own, so the exception reached
        // `Ruleset`'s generic parse catch — which replaces the ENTIRE map with `emptyMap()` and logs
        // once per FRAME. A good `totalPay` was being lost along with a failing `merchantName`, a
        // validator could then skip the branch, and the per-frame warning drowned the one
        // per-pattern WARN `BoundedRegex` already emits.
        //
        // `PredicateCompiler` still propagates — the redaction boundary has to be able to see this
        // exception, and a redact `find` compiles through the very same predicates.
        return failNullOnEvaluationFailure(
            when {
            "literal" in obj -> ScreenExpr(compileLiteral(obj), ParseFieldKind.CONSTANT)
            // A COLLECTION resolves to a List that may be EMPTY — "found nothing" wearing a
            // non-null value, which is precisely the rot shape on a line-item/orders parse.
            "findAll" in obj -> ScreenExpr(compileFindAll(obj, fromName), ParseFieldKind.COLLECTION)
            "each" in obj -> ScreenExpr(compileEach(obj, fromName, depth), ParseFieldKind.COLLECTION)
            // `presence` answers a yes/no about the tree: it is never null, and "absent" is a
            // real answer, not a miss.
            "presence" in obj -> ScreenExpr(compilePresence(obj, fromName), ParseFieldKind.CONSTANT)
            "conditionalEnum" in obj ->
                ScreenExpr(compileConditionalEnum(obj, fromName), kindFor(hasElseCase(obj)))
            "find" in obj -> ScreenExpr(compileFind(obj, fromName), kindFor("fallback" in obj))
            "textAfterLabel" in obj ->
                ScreenExpr(compileTextAfterLabel(obj, fromName), kindFor("fallback" in obj))
            "siblingOf" in obj -> ScreenExpr(compileSiblingOf(obj, fromName), kindFor("fallback" in obj))
            "join" in obj -> ScreenExpr(compileJoin(obj, depth), kindFor("fallback" in obj))
            // A coalesce resolves whenever ANY of its alternatives always resolves — it decides
            // its own kind off the branches it already compiled.
            "coalesce" in obj -> compileCoalesce(obj, depth)
            "read" in obj && fromName != null ->
                ScreenExpr(compileReadFromBinding(obj, fromName), kindFor("fallback" in obj))
            else -> throw RuleCompileException("Unknown parse expression keys: ${obj.keys}")
            },
        )
    }

    /**
     * Wrap a compiled screen expression so an unevaluable rule regex yields **null for that field**
     * rather than escaping to the generic parse catch and discarding the whole map (#1053 round 6).
     *
     * Fail-null, the #745 posture: a field we could not evaluate is absent, never wrong. The
     * expression's declared [ParseFieldKind] is preserved untouched — the #1036 shortfall census
     * reads that kind, and an evaluation failure is not the anchor rot that signal exists to name.
     */
    private fun failNullOnEvaluationFailure(expr: ScreenExpr): ScreenExpr {
        // #1630: a shadow candidate's expression is metered inside the fail-null catch; a live one is unchanged.
        val eval = ShadowFuel.expression(expr.eval)
        return expr.copy(
            eval = { node, bindings ->
                try {
                    eval(node, bindings)
                } catch (e: RegexEvaluationFailed) {
                    null
                }
            },
        )
    }

    /** True when a `conditionalEnum` declares an `else` arm — then it always resolves (#1036). */
    private fun hasElseCase(obj: JsonObject): Boolean =
        obj["conditionalEnum"]!!.jsonArray.any { "else" in it.jsonObject }

    /** A compiled screen parse expression + the [ParseFieldKind] it can yield (#1036). */
    private data class ScreenExpr(
        val eval: (UiNode, Bindings) -> Any?,
        val kind: ParseFieldKind,
    )

    /** The notification edition of [ScreenExpr]. */
    private data class NotifExpr(
        val eval: (RawNotificationData) -> Any?,
        val kind: ParseFieldKind,
    )

    private fun compileLiteral(obj: JsonObject): (UiNode, Bindings) -> Any? {
        val value = obj["literal"]!!
        return when (value) {
            is JsonPrimitive -> {
                val v: Any? = when {
                    value.booleanOrNull != null -> value.booleanOrNull
                    value.intOrNull != null -> value.intOrNull
                    value.longOrNull != null -> value.longOrNull
                    else -> value.content
                }
                ;{ _, _ -> v }
            }
            else -> { _, _ -> value.toString() }
        }
    }

    private fun compileFind(obj: JsonObject, fromName: String?): (UiNode, Bindings) -> Any? {
        val applyTransform = ShadowFuel.transform()
        val findPred = compileNodePred(obj["find"]!!)
        val readProp = obj["read"]?.jsonPrimitive?.content
        val read = readProp?.let { ShadowFuel.propertyReader(it) }
        val transformSpec = obj["transform"]
        val fallbackVal = obj["fallback"]
        val rejectIfSpec = obj["rejectIf"]?.let { compileNodePred(it) }

        // Parse navigation ONCE at compile time (#362) — unknown navigation
        // verbs now fail rule loading, not the first live match.
        val navFn = obj["navigate"]?.let { compileNavigation(it) }

        return { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            var foundNode = startNode.findNode(findPred)

            if (foundNode != null && navFn != null) {
                foundNode = navFn(foundNode)
            }

            if (foundNode != null && rejectIfSpec != null && rejectIfSpec(foundNode)) {
                foundNode = null
            }

            val rawValue = if (foundNode != null && read != null) {
                read(foundNode)
            } else if (foundNode != null && readProp == null) {
                foundNode.text
            } else null

            val transformed = if (rawValue != null && transformSpec != null) {
                applyTransform(transformSpec, rawValue)
            } else rawValue

            transformed ?: fallbackVal?.let { resolveLiteral(it) }
        }
    }

    private fun compileSiblingOf(obj: JsonObject, fromName: String?): (UiNode, Bindings) -> Any? {
        val applyTransform = ShadowFuel.transform()
        val findPred = compileNodePred(obj["siblingOf"]!!)
        val offset = obj["offset"]?.jsonPrimitive?.intOrNull ?: 1
        val read = ShadowFuel.propertyReader(obj["read"]?.jsonPrimitive?.content ?: "text")
        val transformSpec = obj["transform"]

        return { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            val labelNode = startNode.findNode(findPred)
            val siblingNode = labelNode?.sibling(offset)

            val rawValue = if (siblingNode != null) {
                read(siblingNode)
            } else null

            if (rawValue != null && transformSpec != null) {
                applyTransform(transformSpec, rawValue)
            } else rawValue
        }
    }

    private fun compileFindAll(obj: JsonObject, fromName: String?): (UiNode, Bindings) -> Any? {
        val findPred = compileNodePred(obj["findAll"]!!)
        val read = ShadowFuel.propertyReader(obj["read"]?.jsonPrimitive?.content ?: "text")

        return { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            val nodes = startNode.findNodes(findPred).take(MAX_EACH_SIZE)
            nodes.mapNotNull(read)
        }
    }

    private fun compileTextAfterLabel(obj: JsonObject, fromName: String?): (UiNode, Bindings) -> Any? {
        val applyTransform = ShadowFuel.transform()
        val label = obj["textAfterLabel"]!!.jsonPrimitive.content
        val offset = obj["offset"]?.jsonPrimitive?.intOrNull ?: 1
        val transformSpec = obj["transform"]

        val extract: (UiNode, Bindings) -> Any? = { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            val rawValue = startNode.textAfterLabel(label, offset)
            if (rawValue != null && transformSpec != null) {
                applyTransform(transformSpec, rawValue)
            } else rawValue
        }
        // #1630: the label search reads the start node's whole `allText`; a metered candidate pays for it first.
        return ShadowFuel.expression(extract) { tree, bindings ->
            ShadowFuel.allTextCost(if (fromName != null) bindings[fromName] ?: tree else tree)
        }
    }

    private fun compilePresence(obj: JsonObject, fromName: String?): (UiNode, Bindings) -> Any? {
        val presenceSpec = obj["presence"]!!.jsonObject
        val check = when {
            "exists" in presenceSpec -> {
                val nodePred = compileNodePred(presenceSpec["exists"]!!)
                val fn: (UiNode) -> Boolean = { tree -> tree.findNode(nodePred) != null }
                fn
            }
            "allTextContains" in presenceSpec -> {
                val text = presenceSpec["allTextContains"]!!.jsonPrimitive.content
                    .lowercase(java.util.Locale.ROOT)
                val fn: (UiNode) -> Boolean = { tree ->
                    tree.allTextLowerJoined.contains(text)
                }
                ShadowFuel.predicate(fn) { tree -> ShadowFuel.joinedScanCost(tree, 1) }
            }
            else -> {
                val pred = compileTreePred(JsonObject(presenceSpec))
                pred
            }
        }

        return { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            check(startNode)
        }
    }

    private fun compileConditionalEnum(obj: JsonObject, fromName: String?): (UiNode, Bindings) -> Any? {
        val cases = obj["conditionalEnum"]!!.jsonArray
        data class Case(val check: (UiNode) -> Boolean, val value: String)

        val compiledCases = mutableListOf<Case>()
        var elseValue: String? = null

        for (entry in cases) {
            val entryObj = entry.jsonObject
            if ("else" in entryObj) {
                elseValue = entryObj["else"]!!.jsonPrimitive.content
            } else {
                val pred = compileTreePred(entryObj["if"]!!)
                val value = entryObj["then"]!!.jsonPrimitive.content
                compiledCases.add(Case(pred, value))
            }
        }

        return { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            compiledCases.firstOrNull { it.check(startNode) }?.value ?: elseValue
        }
    }

    private fun compileEach(obj: JsonObject, fromName: String?, depth: Int = 0): (UiNode, Bindings) -> Any? {
        val findPred = compileNodePred(obj["each"]!!)
        val scopeSpec = obj["scope"]
        val meteredScope = ShadowFuel.compilingMetered
        val excludeSpec = obj["exclude"]?.let { compileNodePred(it) }
        val extractObj = obj["extract"]?.jsonObject
            ?: throw RuleCompileException("'each' requires 'extract' block")

        val compiledExtract: List<Pair<String, (UiNode, Bindings) -> Any?>> =
            extractObj.entries.map { (name, spec) ->
                // Item-level kinds are inert: `each` reports COLLECTION for the whole field, and
                // an item's own shortfall is not separately observable (#1036).
                name to compileParseExpression(spec, depth + 1).eval
            }

        return { tree, bindings ->
            val startNode = if (fromName != null) bindings[fromName] ?: tree else tree
            val rawNodes = startNode.findNodes(findPred).take(MAX_EACH_SIZE)

            val scopedNodes = if (scopeSpec != null) {
                val ancestorN = scopeSpec.jsonPrimitive.content
                    .removePrefix("ancestor(").removeSuffix(")").toIntOrNull() ?: 1
                // #1630: a shadow candidate's scope walk is charged per step and stops at the root.
                rawNodes.mapNotNull {
                    if (meteredScope) ShadowFuel.meteredAncestor(it, ancestorN) else it.ancestor(ancestorN)
                }.distinct()
            } else rawNodes

            val filtered = if (excludeSpec != null) {
                scopedNodes.filter { !excludeSpec(it) }
            } else scopedNodes

            filtered.map { itemNode ->
                val itemFields = mutableMapOf<String, Any?>()
                for ((name, expr) in compiledExtract) {
                    itemFields[name] = expr(itemNode, bindings)
                }
                itemFields
            }
        }
    }

    private fun compileJoin(obj: JsonObject, depth: Int = 0): (UiNode, Bindings) -> Any? {
        val applyTransform = ShadowFuel.transform()
        val partsArray = obj["join"]!!.jsonArray
        val separator = obj["separator"]?.jsonPrimitive?.content ?: ""
        val skipNulls = obj["skipNulls"]?.jsonPrimitive?.booleanOrNull ?: true
        val transformSpec = obj["transform"]

        val compiledParts = partsArray.map { compileParseExpression(it, depth + 1).eval }

        return { tree, bindings ->
            val values = compiledParts.map { it(tree, bindings)?.toString() }
            val joined = if (skipNulls) {
                values.filterNotNull().joinToString(separator)
            } else {
                values.joinToString(separator) { it ?: "" }
            }
            val result: Any? = joined.ifBlank { null }
            if (result != null && transformSpec != null) {
                applyTransform(transformSpec, result.toString())
            } else result
        }
    }

    private fun compileCoalesce(obj: JsonObject, depth: Int = 0): ScreenExpr {
        // #549 hardening: coalesce returns the first non-null branch verbatim — it does NOT apply a
        // top-level transform. Silently dropping one would be a privacy footgun: a PII coalesce whose
        // sha256 sat at the top level (instead of inside each branch) would emit the RAW value. Reject
        // it at compile time so the transform must live in each branch (where it actually runs).
        if ("transform" in obj) {
            throw RuleCompileException(
                "coalesce does not apply a top-level 'transform' — put the transform inside each " +
                    "branch (a top-level transform would be silently dropped, which for a PII field " +
                    "would leak the raw value)",
            )
        }
        val exprs = obj["coalesce"]!!.jsonArray.map { compileParseExpression(it, depth + 1) }

        // #1036 — the alternatives are compiled ONCE and their kinds read off that same pass: a
        // coalesce always resolves iff one of its branches always does. Re-compiling them to ask
        // would double-spend the #590 regex budget on the recognition load path.
        return ScreenExpr(
            eval = { tree, bindings -> exprs.firstNotNullOfOrNull { it.eval(tree, bindings) } },
            kind = kindFor(exprs.any { it.kind == ParseFieldKind.CONSTANT }),
        )
    }

    private fun compileReadFromBinding(obj: JsonObject, fromName: String): (UiNode, Bindings) -> Any? {
        val applyTransform = ShadowFuel.transform()
        val read = ShadowFuel.propertyReader(obj["read"]!!.jsonPrimitive.content)
        val transformSpec = obj["transform"]

        return { _, bindings ->
            val node = bindings[fromName]
            val rawValue = if (node != null) read(node) else null
            if (rawValue != null && transformSpec != null) {
                applyTransform(transformSpec, rawValue)
            } else rawValue
        }
    }

    // ==========================================================================
    //  Validate entry compiler
    // ==========================================================================

    fun compileValidateEntry(obj: JsonObject): (Map<String, Any?>) -> ValidateOutcome {
        val assertName = obj["assert"]!!.jsonPrimitive.content
        ValidateRegistry.validateAssertionName(assertName)
        val onFail = obj["onFail"]?.jsonPrimitive?.content ?: "skip"
        // A typo'd onFail used to coerce silently to "skip" (#362).
        if (onFail !in setOf("skip", "dropParsed")) {
            throw RuleCompileException(
                "Unknown onFail: '$onFail' (expected 'skip' or 'dropParsed')",
                isolable = true, // authoring typo — the rule isolates (#293 item 4)
            )
        }

        // #1630: a shadow candidate's validator is metered; a live one is returned as built.
        return ShadowFuel.validator { parsed ->
            val outcome = ValidateRegistry.validate(assertName, obj, parsed)
            when (outcome) {
                is ValidateOutcome.Pass -> ValidateOutcome.Pass
                else -> if (onFail == "dropParsed") ValidateOutcome.DropParsed else ValidateOutcome.Skip
            }
        }
    }

    // -- delegated predicate compiling (kept in PredicateCompiler; called here
    //    for 'find'/'presence'/'conditionalEnum' expressions) --------------------

    private fun compileNodePred(json: JsonElement) = PredicateCompiler.compileNodePred(json)
    private fun compileTreePred(json: JsonElement) = PredicateCompiler.compileTreePred(json)
}
