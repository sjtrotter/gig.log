package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.StateMachineContract
import cloud.trotter.log.gig.domain.state.TaskIntent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1322: a click rule's `intent` is a closed vocabulary ([StateMachineContract.CLICK_INTENTS]). A rename such as
 * `complete_delivery` to `complete_delivery_steps` used to compile clean while the stepper stopped reacting to the
 * tap; it now rejects the whole file.
 */
class ClickIntentContractTest {

    private fun file(vararg clicks: String) = """
        { "format_version": 2, "platform_id": "doordash.driver", "clicks": [ ${clicks.joinToString(",")} ] }
    """.trimIndent()

    private val listedClick =
        """{ "id": "doordash.click.take_photo", "priority": 10, "intent": "take_photo", "require": { "hasIdSuffix": "capture_button" } }"""

    private fun compileClicks(json: String) =
        RuleCompiler.compileRules<UiNode>(Json.parseToJsonElement(json).jsonArray, RuleContext.CLICK, "doordash.driver")

    @Test
    fun `an unknown explicit click intent rejects the whole file`() {
        val renamed = """{ "id": "doordash.click.complete_delivery", "priority": 20, "intent": "complete_delivery_steps",
            "require": { "hasText": "Complete delivery" } }"""
        assertNotNull("the listed rule alone loads", compileRuleFile(file(listedClick), "rules/doordash.json"))
        assertNull("one unknown intent drops the file", compileRuleFile(file(listedClick, renamed), "rules/doordash.json"))
    }

    @Test
    fun `the rejection is not isolable and names the intent`() {
        val e = assertThrows(RuleCompileException::class.java) {
            compileClicks("""[{ "id": "doordash.click.complete_delivery", "priority": 20, "intent": "complete_delivery_steps",
                "require": { "hasText": "Complete delivery" } }]""")
        }
        assertFalse(e.isolable)
        assertTrue(e.message!!, "'complete_delivery_steps'" in e.message!!)
    }

    @Test
    fun `a non-identifier intent is described by length, never echoed`() {
        val e = assertThrows(RuleCompileException::class.java) {
            compileClicks("""[{ "id": "doordash.click.x", "priority": 20, "intent": "Tap Here Now!",
                "require": { "hasText": "Go" } }]""")
        }
        assertFalse(e.message!!, "Tap Here" in e.message!!)
        assertTrue(e.message!!, "13 chars" in e.message!!)
    }

    @Test
    fun `a derived intent from a non-identifier rule id echoes neither the id nor the intent`() {
        val e = assertThrows(RuleCompileException::class.java) {
            compileClicks("""[{ "id": "doordash.click.Alice Example", "priority": 20, "require": { "hasText": "Go" } }]""")
        }
        assertFalse(e.message!!, "Alice" in e.message!!)
        assertTrue(e.message!!, "28 chars" in e.message!!)
        assertTrue(e.message!!, "13 chars" in e.message!!)
    }

    @Test
    fun `an intent derived from an unlisted rule id is rejected`() {
        val derived = """{ "id": "doordash.click.complete_delivery_steps", "priority": 20, "require": { "hasText": "Complete" } }"""
        assertNull(compileRuleFile(file(listedClick, derived), "rules/doordash.json"))
    }

    @Test
    fun `an unknown intent on one branch rejects the whole file`() {
        val branched = """{ "id": "doordash.click.complete_delivery", "priority": 20, "branches": [
            { "intent": "complete_delivery", "require": { "hasText": "Complete delivery" } },
            { "intent": "complete_delivery_steps", "require": { "hasText": "Complete steps" } } ] }"""
        assertNull(compileRuleFile(file(listedClick, branched), "rules/doordash.json"))
    }

    @Test
    fun `every listed intent compiles on a click rule`() {
        val rules = StateMachineContract.CLICK_INTENTS.sorted().mapIndexed { i, intent ->
            """{ "id": "doordash.click.r$i", "priority": $i, "intent": "$intent", "require": { "hasText": "T$i" } }"""
        }
        val compiled = compileClicks("[${rules.joinToString(",")}]")
        assertEquals(StateMachineContract.CLICK_INTENTS, compiled.map { it.branches.single().intent }.toSet())
    }

    @Test
    fun `a screen rule intent stays open`() {
        val screen = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement("""[{ "id": "doordash.screen.any", "priority": 10, "intent": "complete_delivery_steps",
                "require": { "exists": { "hasText": "X" } } }]""").jsonArray,
            RuleContext.SCREEN,
        )
        assertEquals("complete_delivery_steps", screen.single().branches.single().intent)
    }

    @Test
    fun `the state-consumed intents are part of the vocabulary`() {
        assertTrue(StateMachineContract.CLICK_INTENTS.containsAll(StateMachineContract.STATE_CLICK_INTENTS))
        assertTrue(TaskIntent.COMPLETE_DELIVERY in StateMachineContract.STATE_CLICK_INTENTS)
    }

    // --- the shipped rules (bundled + unbound scopes) ---

    private val corpus: Map<String, List<JsonObject>> by lazy {
        val dir = File(repoRoot, "core/pipeline/build/generated/rules-test-corpus/rules")
        check(dir.isDirectory) { "generated rules dir missing at ${dir.path}" }
        dir.listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }.associate { f ->
            f.nameWithoutExtension to Json.parseToJsonElement(f.readText()).jsonObject["clicks"]?.jsonArray.orEmpty()
                .map { it.jsonObject }
        }
    }

    /** Every resolved intent of a raw click rule, the compiler's way: a branch's own `intent`, else the id's name. */
    private fun intentsOf(rule: JsonObject): List<String> {
        val derived = RuleCompiler.deriveTargetFromId(rule.getValue("id").jsonPrimitive.content)
        val branches = rule["branches"]?.jsonArray?.map { it.jsonObject } ?: listOf(rule)
        return branches.map { it["intent"]?.jsonPrimitive?.content ?: derived }
    }

    @Test
    fun `every shipped click intent is in the vocabulary`() {
        assertTrue(corpus.isNotEmpty())
        val unlisted = corpus.flatMap { (name, rules) ->
            rules.flatMap { rule -> intentsOf(rule).filterNot { it in StateMachineContract.CLICK_INTENTS }.map { "$name: $it" } }
        }
        assertEquals(emptyList<String>(), unlisted)
    }

    /**
     * The reverse direction, as a report only: a platform need not use every state-consumed intent (Uber has no
     * complete-delivery click, Instacart no accept click), so a gap here is printed, never failed.
     */
    @Test
    fun `report the state-consumed intents each shipped platform does not use`() {
        for ((name, rules) in corpus) {
            val used = rules.flatMap { intentsOf(it) }.toSet()
            val unused = (StateMachineContract.STATE_CLICK_INTENTS - used).sorted()
            println("ClickIntentContractTest: $name has no click rule for $unused")
        }
        val usedAnywhere = corpus.values.flatten().flatMap { intentsOf(it) }.toSet()
        println(
            "ClickIntentContractTest: no shipped click rule uses " +
                "${(StateMachineContract.STATE_CLICK_INTENTS - usedAnywhere).sorted()}",
        )
    }

    private val repoRoot: File by lazy {
        var dir = File(".").absoluteFile.normalize()
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile ?: error("could not locate the repo root")
        dir
    }
}
