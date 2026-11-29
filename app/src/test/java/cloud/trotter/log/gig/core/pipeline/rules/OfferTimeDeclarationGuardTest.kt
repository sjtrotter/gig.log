package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1712: rules contract 2 made an offer's platform time optional (`ParsedFieldsFactory.REQUIRED_ONE_OF_BY_SHAPE` is
 * empty), because the evaluator estimates minutes itself and a card that shows no time is still an offer. That
 * loosening must not let the bundled baseline rules, whose cards do show a time, lose it quietly: the time is the
 * offer's deadline (`dueBy`) and part of its default identity hash.
 *
 * So every effective `offer` parse of the baseline set (a branch's own parse block, else the rule's) still declares
 * `deliveryTimeText` or `timeToCompleteMinutes`, and every corpus frame those rules parse as an offer still yields
 * one. This guards the shipped assets only; a feed rule may omit the time (contract 2).
 */
class OfferTimeDeclarationGuardTest {

    private val timeFields = setOf("deliveryTimeText", "timeToCompleteMinutes")

    /** (rule id, declared field names) for every effective offer parse in the baseline rule files. */
    private fun baselineOfferParses(): List<Pair<String, Set<String>>> =
        File(TestRulesetFactory.baselineRulesDir).listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.name }
            .flatMap { file ->
                val root = Json.parseToJsonElement(file.readText()).jsonObject
                listOf("screens", "notifications").flatMap { section ->
                    (root[section] as? JsonArray).orEmpty().flatMap { rule -> effectiveOfferParses(rule.jsonObject) }
                }
            }

    private fun effectiveOfferParses(rule: JsonObject): List<Pair<String, Set<String>>> {
        val id = (rule["id"] as JsonPrimitive).content
        val ruleParse = rule["parse"] as? JsonObject
        val blocks = (rule["branches"] as? JsonArray)?.map { (it.jsonObject["parse"] as? JsonObject) ?: ruleParse }
            ?: listOf(ruleParse)
        return blocks.filterNotNull()
            .filter { ((it["as"] as? JsonPrimitive)?.content ?: (ruleParse?.get("as") as? JsonPrimitive)?.content) == "offer" }
            .map { id to (it["fields"] as? JsonObject).orEmpty().keys }
    }

    @Test
    fun `every baseline offer parse declares the platform's time`() {
        val parses = baselineOfferParses()
        assertTrue("vacuity: the baseline set carries offer rules (${parses.size})", parses.size >= 4)
        parses.forEach { (id, fields) ->
            assertTrue("$id declares an offer parse with no time field: $fields", fields.any { it in timeFields })
        }
    }

    @Test
    fun `every corpus frame a baseline offer rule parses still yields a time`() {
        val offerRules = baselineOfferParses().map { it.first }.toSet()
        val base = File("src/test/resources/snapshots")
        val dirs = base.listFiles { f -> f.isDirectory && f.name !in setOf("INBOX", "UNKNOWN", "SENSITIVE") }.orEmpty()
        var checked = 0
        for (dir in dirs.sortedBy { it.name }) {
            for ((name, node, _) in TestResourceLoader.loadSnapshots("snapshots/${dir.name}")) {
                val match = TestRulesetFactory.screenRuleset.matchFirst(node) ?: continue
                if (match.ruleId !in offerRules || match.shape != "offer") continue
                checked++
                assertTrue(
                    "${dir.name}/$name (${match.ruleId}) parsed no time",
                    timeFields.any { match.fields[it] != null },
                )
            }
        }
        assertTrue("vacuity: the corpus holds baseline offer frames ($checked)", checked >= 30)
    }

    private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())
}
