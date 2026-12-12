package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.census.RuleRedactionFields
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.accessibility.UiNodeTextField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * #1228: a redact entry with `maskSubtree` owns the subtree of the node it selects. The node and every descendant
 * plain-mask every present field, absent fields stay absent, the structure stays, and no entry is evaluated inside,
 * so a later `keepExact` cannot reopen a descendant. Names and drafts here are invented.
 */
class RedactMaskSubtreeTest {

    private fun redact(entries: String): CompiledRedact = RuleCompiler.compileRules<UiNode>(
        Json.parseToJsonElement(
            """[{"id":"test.screen.chat","priority":10,"require":{"exists":{"hasText":"Messages"}},"redact":$entries}]""",
        ).jsonArray,
        RuleContext.SCREEN,
    ).single().redact

    private val editableOwns = """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":true}"""

    private val draft = "Riley at the side gate"

    /** An id-less input that carries only a hint; its draft is drawn by a child, beside a send label. */
    private fun compositeInput() = UiNode(
        className = "android.view.View",
        isEditable = true,
        hintText = "Message",
        children = listOf(
            UiNode(className = "android.widget.TextView", text = draft, contentDescription = draft),
            UiNode(className = "android.widget.TextView", text = "Send"),
        ),
    )

    private fun frame() = UiNode(
        className = "android.widget.FrameLayout",
        children = listOf(UiNode(className = "android.widget.TextView", text = "Messages"), compositeInput()),
    ).restoreParents()

    private fun UiNode.walk(): List<UiNode> = listOf(this) + children.flatMap { it.walk() }

    @Test
    fun `an owned input and every descendant mask every present field plain and absent fields stay absent`() {
        val tree = frame()
        val masked = redact("[$editableOwns]").apply(tree)
        for ((raw, copy) in tree.children[1].walk().zip(masked.children[1].walk())) {
            for ((rawField, maskedField) in raw.scrubbableStrings().zip(copy.scrubbableStrings())) {
                val field = rawField.first
                if (rawField.second == null) {
                    assertNull("$field stays absent", maskedField.second)
                } else {
                    assertEquals("$field", CompiledRedact.REDACTED, maskedField.second)
                }
            }
        }
        assertEquals("the sibling outside the input is untouched", "Messages", masked.children[0].text)
        assertEquals("structure intact", tree.walk().map { it.className }, masked.walk().map { it.className })
        assertEquals("the original tree is not mutated", draft, tree.children[1].children[0].text)
    }

    @Test
    fun `a later keepExact entry cannot reopen a descendant of an owned input`() {
        val masked = redact(
            """[$editableOwns, {"find":{"hasText":"Send"},"keepExact":["Send"],"plainMask":true}]""",
        ).apply(frame())
        assertEquals(CompiledRedact.REDACTED, masked.children[1].children[1].text)
    }

    @Test
    fun `without maskSubtree only the selected node masks`() {
        val masked = redact("""[{"find":{"isEditable":true},"plainMask":true}]""").apply(frame())
        assertEquals(CompiledRedact.REDACTED, masked.children[1].hintText)
        assertEquals(draft, masked.children[1].children[0].text)
    }

    @Test
    fun `a selector that fails where it could establish ownership masks the subtree`() {
        val failing = CompiledRedactEntry(find = { node -> if (node.isEditable) throw RegexEvaluationFailed(1) else false })
        val owns = CompiledRedactEntry(find = { it.isEditable }, plainMask = true, maskSubtree = true)
        val masked = CompiledRedact(listOf(failing, owns)).apply(frame())
        val values = masked.children[1].walk().flatMap { node -> node.scrubbableStrings().mapNotNull { it.second } }
        assertTrue(values.toString(), values.isNotEmpty() && values.all { it == CompiledRedact.REDACTED })
        assertEquals("Messages", masked.children[0].text)
    }

    @Test
    fun `a selector that fails after the last maskSubtree entry masks only its node`() {
        val owns = CompiledRedactEntry(find = { it.isEditable }, plainMask = true, maskSubtree = true)
        val failing = CompiledRedactEntry(find = { node -> if (node.hintText != null) throw RegexEvaluationFailed(1) else false })
        val tree = UiNode(hintText = "Search", children = listOf(UiNode(text = "Results"))).restoreParents()
        val masked = CompiledRedact(listOf(owns, failing)).apply(tree)
        assertEquals(CompiledRedact.REDACTED, masked.hintText)
        assertEquals("Results", masked.children.single().text)
    }

    @Test
    fun `the census withholds every field the subtree mask covers`() {
        val tree = frame()
        val fields = RuleRedactionFields.of(tree, redact("[$editableOwns]"))
        val draftNode = tree.children[1].children[0]
        assertEquals(setOf(UiNodeTextField.TEXT, UiNodeTextField.CONTENT_DESCRIPTION), fields.of(draftNode))
        assertEquals(setOf(UiNodeTextField.HINT_TEXT), fields.of(tree.children[1]))
        assertTrue(fields.of(tree.children[0]).isEmpty())
    }

    @Test
    fun `maskSubtree requires plainMask and refuses every keep or hash-shaping option`() {
        val bad = listOf(
            """{"find":{"isEditable":true},"maskSubtree":true}""",
            """{"find":{"isEditable":true},"plainMask":false,"maskSubtree":true}""",
            """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":true,"keepPrefix":["To "]}""",
            """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":true,"keepExact":["Send"]}""",
            """{"find":{"isEditable":true},"maskSubtree":true,"normalize":"customerName"}""",
            """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":true,"stripSuffixRegex":"x$"}""",
            """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":"true"}""",
            """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":1}""",
            """{"find":{"isEditable":true},"plainMask":true,"maskSubtree":null}""",
        )
        for (spec in bad) {
            try {
                redact("[$spec]")
                fail("$spec must not compile")
            } catch (e: RuleCompileException) {
                assertTrue(e.message!!, e.message!!.contains("maskSubtree") || e.message!!.contains("plainMask"))
            }
        }
    }
}
