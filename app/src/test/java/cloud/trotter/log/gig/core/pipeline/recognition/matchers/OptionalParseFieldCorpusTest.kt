package cloud.trotter.log.gig.core.pipeline.recognition.matchers

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.ParseShortfall
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1049 on the golden corpus, through the shipped rules: a field the rules mark `optional` is a designed absence, so
 * its screens stop reporting total parse rot when it is empty, while a skeleton frame of an unannotated rule (an empty
 * `starting_point_name`, a shopping list drawn before its counts) still reports.
 */
class OptionalParseFieldCorpusTest {

    private val ruleset = TestRulesetFactory.screenRuleset

    private class Won(val file: String, val fields: Map<String, Any?>, val shortfalls: List<ParseShortfall>)

    private fun shortfallsOf(node: UiNode, ruleId: String): Pair<String?, List<ParseShortfall>> {
        val shortfalls = mutableListOf<ParseShortfall>()
        val winner = ruleset.matchFirst(node, onParseShortfall = { shortfalls += it })?.ruleId
        return winner to shortfalls.filter { it.ruleId == ruleId }
    }

    /** The fixtures of [folder] that the rule of the same name wins, with its raw fields and its own shortfalls. */
    private fun won(folder: String): List<Won> {
        val ruleId = "doordash.screen.$folder"
        return TestResourceLoader.loadSnapshots("snapshots/$folder").mapNotNull { (file, node, _) ->
            val shortfalls = mutableListOf<ParseShortfall>()
            val result = ruleset.matchFirst(node, onParseShortfall = { shortfalls += it })
            if (result?.ruleId != ruleId) null else Won(file, result.fields, shortfalls.filter { it.ruleId == ruleId })
        }
    }

    @Test
    fun `an empty optional field reports no parse rot`() {
        for ((folder, field) in listOf(
            "waiting_for_offer" to "sessionPay",
            "waiting_for_offer" to "waitTimeEstimate",
            "dash_along_the_way" to "spotSaveDeadline",
            "idle_map" to "sessionType",
        )) {
            val frames = won(folder)
            val empty = frames.filter { it.fields[field] == null }
            assertTrue("$folder: no corpus frame leaves $field empty, so this case is vacuous", empty.isNotEmpty())
            for (frame in frames) {
                assertFalse("$folder/${frame.file}", frame.shortfalls.any { it.hasParseTrigger })
            }
        }
    }

    @Test
    fun `a set-end-time frame with an empty starting point still reports`() {
        val skeletons = won("set_dash_end_time").filter { it.fields["zoneName"] == null }
        assertTrue("the corpus holds set-end-time frames with an empty starting point", skeletons.isNotEmpty())
        for (frame in skeletons) {
            assertTrue("set_dash_end_time/${frame.file}", frame.shortfalls.any { it.allNullFieldCount > 0 })
        }
    }

    @Test
    fun `a shopping list drawn before its counts still reports`() {
        val ruleId = "doordash.screen.pickup_shopping"
        val fixtures = TestResourceLoader.loadSnapshots("snapshots/pickup_shopping")
        assertTrue(fixtures.isNotEmpty())
        for ((file, node, _) in fixtures) {
            val (winner, shortfalls) = shortfallsOf(node.withoutCounts().restoreParents(), ruleId)
            assertTrue("pickup_shopping/$file still recognized, winner $winner", winner == ruleId)
            assertTrue("pickup_shopping/$file", shortfalls.any { it.allNullFieldCount > 0 })
        }
    }

    private val count = Regex("""^(To shop|Done) \(\d+\)$""")

    private fun UiNode.withoutCounts(): UiNode = copy(
        text = text?.takeUnless { count.matches(it) },
        contentDescription = contentDescription?.takeUnless { count.matches(it) },
        children = children.map { it.withoutCounts() },
    )
}
