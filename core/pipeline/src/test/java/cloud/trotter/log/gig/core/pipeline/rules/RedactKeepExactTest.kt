package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.accessibility.UiNodeTextField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * #1730: a redact entry's `keepExact` keeps a FIELD, never a node. A field whose whole value is one of the labels
 * (case-insensitive) stays; every other field of the matched node masks, so a value riding beside an anchor label
 * cannot pass with it.
 */
class RedactKeepExactTest {

    private fun rule(redact: String) = RuleCompiler.compileRules<UiNode>(
        Json.parseToJsonElement(
            """[{"id":"test.screen.thread","priority":10,"require":{"exists":{"hasDesc":"Batch details"}},"redact":$redact}]""",
        ).jsonArray,
        RuleContext.SCREEN,
    ).single()

    private val keepAnchors = """[
        {"find":{"hasDesc":"Batch details"},"keepExact":["Batch details"],"plainMask":true},
        {"find":{"any":[{"isLeaf":true},{"isLeaf":false}]},"plainMask":true}
    ]"""

    @Test
    fun `the anchor field stays and every companion field on its node masks`() {
        val anchor = UiNode(
            contentDescription = "Batch details",
            text = "Alex",
            stateDescription = "Alex",
            paneTitle = "Alex",
            roleDescription = "Alex",
            hintText = "Alex",
            tooltipText = "Alex",
            errorText = "Alex",
            clickActionLabel = "Alex",
            uniqueId = "Alex",
        )
        val masked = rule(keepAnchors).redact.apply(UiNode(children = listOf(anchor))).children.single()
        for ((field, value) in masked.scrubbableStrings()) {
            if (field == UiNodeTextField.CONTENT_DESCRIPTION) {
                assertEquals("Batch details", value)
            } else {
                assertEquals("$field", CompiledRedact.REDACTED, value)
            }
        }
    }

    @Test
    fun `the keep is exact and case-insensitive, and a value that starts with a label masks whole`() {
        val tree = UiNode(
            children = listOf(
                UiNode(contentDescription = "BATCH DETAILS"),
                UiNode(contentDescription = "Batch details for Alex"),
                UiNode(text = "Batch details"),
            ),
        )
        val masked = rule(keepAnchors).redact.apply(tree).children
        assertEquals("BATCH DETAILS", masked[0].contentDescription)
        assertEquals(CompiledRedact.REDACTED, masked[1].contentDescription)
        assertEquals("not an anchor node: the second entry masks it", CompiledRedact.REDACTED, masked[2].text)
    }

    @Test
    fun `keepExact composes with keepPrefix on the fields it does not keep`() {
        val r = rule("""[{"find":{"hasTextStartsWith":"Gather "},"keepPrefix":["Gather "],"keepExact":["Next"],"plainMask":true}]""")
        val masked = r.redact.apply(UiNode(text = "Gather Alex's bags", stateDescription = "Next", hintText = "Alex"))
        assertEquals("Gather [redacted]", masked.text)
        assertEquals("Next", masked.stateDescription)
        assertEquals(CompiledRedact.REDACTED, masked.hintText)
    }

    @Test
    fun `keepExact accepts only an array of non-blank strings`() {
        for (bad in listOf("\"Send\"", "[1]", "[null]", "[\"\"]", "[\" \"]", "{\"a\":\"b\"}")) {
            try {
                rule("""[{"find":{"hasDesc":"Send"},"keepExact":$bad}]""")
                fail("keepExact $bad must not compile")
            } catch (e: RuleCompileException) {
                assertTrue(e.message!!, e.message!!.contains("keepExact"))
            }
        }
    }
}
