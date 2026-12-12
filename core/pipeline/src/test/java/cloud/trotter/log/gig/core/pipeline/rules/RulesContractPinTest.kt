package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.pipeline.RuleEngineConstants
import cloud.trotter.log.gig.domain.pipeline.StateMachineContract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * #1568: [RuleEngineConstants.RULES_CONTRACT] is the version of the vocabulary the rule compiler
 * accepts, which a rules feed manifest names. This test fingerprints that vocabulary (the editor
 * schemas without their prose, the load-validated contract tables, the per-file caps) and pins the
 * fingerprint to the contract number, so a vocabulary change cannot ship without a decision.
 *
 * When it fails: if a rule written for the new vocabulary could fail to load on an app built
 * before the change (a new predicate, transform, shape, field, intent or a loosened cap), bump
 * [RuleEngineConstants.RULES_CONTRACT] and pin the printed fingerprint under the new number. If no
 * such rule exists (a tighter cap, a removed unused entry), re-pin it under the current number.
 */
class RulesContractPinTest {

    private val pinned = mapOf(
        // #1601 re-pinned under 1: a rule declaring `receiptTotalScope` still loads on an older app (it ignores the field).
        1 to "12344cc146b43e0f44513f72ef3419317cd0b6f03c51dd0d86acdd340e1c40a7",
        // #1712: an offer's platform time became optional; a timeless offer rule fails to load on a contract-1 app.
        // #1322 re-pinned under 2: click intents became a closed list holding every intent a shipped rule used, so a
        // rule valid here loads on every contract-2 app (the change narrows what loads; it adds nothing).
        2 to "f22fe3693f0f915e8d7651030a43166be6323978355bf62a2f993821de84691b",
        // #1730: the `isScreenReaderFocusable` node predicate and the redact `keepExact` list; a rule using the
        // predicate fails to load on a contract-2 app.
        // #1729 re-pinned under 3: a rule declaring `distanceBasis` still loads on an older app, which ignores it.
        3 to "628369930b8d1fba476bbbe3a9e620153d712e1a3df8e5a9f8f3daae81f6fe6b",
        // #1049: a named parse field's `optional` flag. A contract-3 compiler ignores it, but a contract-3 remote
        // admission refuses a hashed notification customer field that carries it.
        // #1217 re-pinned under 4: a redact entry's `stripSuffixRegex` still loads on an older app, which ignores it and
        // hashes the whole masked remainder.
        4 to "28d98eabe538d671a48a28522c0d50a32a4882c590126291ce3af28d45335ae7",
        // #1228: the `isEditable` node predicate and the redact `maskSubtree` flag; a rule using the predicate fails to
        // load on a contract-4 app.
        5 to "cb89d97410b54e255fe69d8b4f26f38592ba857455b1b0e96ad59b2a44c35ade",
    )

    @Test
    fun `the rules contract number moves with the compiler vocabulary`() {
        val fingerprint = sha256Hex(vocabulary())
        assertEquals(
            "rule vocabulary fingerprint for contract ${RuleEngineConstants.RULES_CONTRACT} " +
                "(see this test's KDoc for what to do)",
            pinned[RuleEngineConstants.RULES_CONTRACT],
            fingerprint,
        )
    }

    private fun vocabulary(): String = buildString {
        for (schema in listOf("docs/rules.schema.json", "docs/rules.fragment.schema.json")) {
            appendLine(canonical(withoutProse(Json.parseToJsonElement(File(repoRoot, schema).readText()))))
        }
        appendLine("format=${RuleEngineConstants.MAX_SUPPORTED_FORMAT_VERSION}")
        appendLine("requiredByShape=${table(ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE)}")
        appendLine("oneOfByShape=${ParsedFieldsFactory.REQUIRED_ONE_OF_BY_SHAPE.toSortedMap().mapValues { (_, groups) -> groups.map { it.sorted() } }}")
        appendLine("customerByShape=${table(ParsedFieldsFactory.CUSTOMER_FIELDS_BY_SHAPE)}")
        appendLine("flows=${StateMachineContract.SUPPORTED_FLOWS.sorted()}")
        appendLine("modes=${StateMachineContract.SUPPORTED_MODES.sorted()}")
        appendLine("idleSurfaces=${StateMachineContract.IDLE_SURFACES.sorted()}")
        appendLine("offerSurfaces=${StateMachineContract.SUPPORTED_OFFER_SURFACES.sorted()}")
        appendLine("declarations=${table(StateMachineContract.PARSE_DECLARATION_LITERALS)}")
        appendLine("verbs=${StateMachineContract.SUPPORTED_VERBS.sorted()}")
        appendLine("triggers=${StateMachineContract.SUPPORTED_TRIGGERS.sorted()}")
        appendLine("requiredByFlow=${table(StateMachineContract.REQUIRED_FIELDS_BY_FLOW)}")
        appendLine("effectIntents=${table(StateMachineContract.EFFECT_INTENTS)}")
        appendLine("clickIntents=${StateMachineContract.CLICK_INTENTS.sorted()}")
        appendLine("actions=${RuleAction.entries.map { it.wire }.sorted()}")
        appendLine(
            "caps=" + listOf(
                MAX_RULE_FILE_BYTES, RuleCompiler.MAX_RULES_PER_FILE, RuleCompiler.MAX_BRANCHES_PER_RULE,
                RuleCompiler.MAX_EFFECTS_PER_RULE, RuleCompiler.MAX_DEPTH, RuleCompiler.MAX_PARSE_DEPTH,
                RuleCompiler.MAX_JSON_DEPTH, RuleCompiler.MAX_REGEX_LENGTH, RegexSafety.MAX_PROGRAM_SIZE,
                RegexSafety.MAX_REPEAT, RegexSafety.MAX_GROUP_DEPTH,
            ),
        )
    }

    private fun table(map: Map<String, Set<String>>) = map.toSortedMap().mapValues { it.value.sorted() }

    /** Annotation keys whose string value is prose: editing them changes no rule's meaning. */
    private val proseKeys = setOf("description", "markdownDescription", "title", "\$comment")

    private fun withoutProse(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.filterNot { (k, v) -> (k in proseKeys && v is JsonPrimitive) || k == "examples" }
                .mapValues { withoutProse(it.value) },
        )
        is JsonArray -> JsonArray(element.map(::withoutProse))
        is JsonPrimitive -> element
    }

    private fun canonical(element: JsonElement): String = when (element) {
        is JsonObject -> element.toSortedMap().entries.joinToString(",", "{", "}") { (k, v) ->
            "${JsonPrimitive(k)}:${canonical(v)}"
        }
        is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
        is JsonPrimitive -> element.toString()
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    private val repoRoot: File by lazy {
        var dir = File(".").absoluteFile.normalize()
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile ?: error("could not locate the repo root")
        dir
    }
}
