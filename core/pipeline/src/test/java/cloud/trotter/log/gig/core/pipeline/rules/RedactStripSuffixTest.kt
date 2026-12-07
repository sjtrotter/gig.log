package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * #1217: a screen redact entry's `stripSuffixRegex` shapes the hash preimage only. The whole remainder after the
 * kept prefix still masks; the suffix decides which part of it is hashed. Every failure masks plain, never raw.
 */
class RedactStripSuffixTest {

    private fun entry(spec: String): CompiledRedactEntry = RuleCompiler.compileRules<UiNode>(
        Json.parseToJsonElement(
            """[{"id":"test.screen.picker","priority":10,"require":{"exists":{"hasText":"Select an Order"}},"redact":[$spec]}]""",
        ).jsonArray,
        RuleContext.SCREEN,
    ).single().redact.entries.single()

    private val byTime = """{"find":{"hasTextStartsWith":"For "},"keepPrefix":["For "],"normalize":"customerName",""" +
        """"stripSuffixRegex":"\\s+by\\s+\\d{1,2}:\\d{2}$"}"""

    private fun hex(key: String) = sha256OrNull(key)!!.take(4)

    @Test
    fun `the suffix leaves the preimage and the whole remainder still masks`() {
        assertEquals("For [redacted:${hex("john")}]", entry(byTime).maskField("For John by 12:28"))
        assertEquals("For [redacted:${hex("jane d")}]", entry(byTime).maskField("For Jane D by 12:35"))
    }

    @Test
    fun `an absent suffix hashes the whole remainder`() {
        assertEquals("For [redacted:${hex("john s")}]", entry(byTime).maskField("For John Smith"))
    }

    @Test
    fun `a match that stops short of the end is ignored`() {
        val unanchored = entry(byTime.replace("""\\d{2}$""", """\\d{2}"""))
        assertEquals("For [redacted:${hex("john b")}]", unanchored.maskField("For John by 12:28 today"))
    }

    @Test
    fun `nothing left after the strip masks plain`() {
        val greedy = entry(byTime.replace("""\\s+by""", """\\s*by"""))
        assertEquals("For ${CompiledRedact.REDACTED}", greedy.maskField("For by 12:28"))
    }

    @Test
    fun `a suffix that cannot be evaluated masks plain, never the name`() {
        val deep = CompiledRedactEntry(
            find = { true },
            keepPrefix = listOf("For "),
            normalize = RedactNormalize.CUSTOMER_NAME,
            stripSuffix = BoundedRegex(
                com.google.re2j.Pattern.compile("^((.?){200}){100}$", com.google.re2j.Pattern.CASE_INSENSITIVE),
            ),
        )
        var masked: Result<String?>? = null
        val probe = Thread(null, { masked = runCatching { deep.maskField("For John by 12:28") } }, "strip-probe", 1024L * 1024)
        probe.start()
        probe.join()
        assertEquals("For ${CompiledRedact.REDACTED}", masked!!.getOrThrow())
    }

    @Test
    fun `an absent field stays absent`() {
        val node = CompiledRedact(listOf(entry(byTime))).apply(UiNode(text = "For John by 12:28"))
        assertTrue(node.text!!.startsWith("For [redacted:"))
        assertNull(node.contentDescription)
        assertNull(node.stateDescription)
    }

    @Test
    fun `stripSuffixRegex must be a loadable regex string, and never beside plainMask`() {
        val bad = listOf(
            JsonPrimitive(""),
            JsonPrimitive(" "),
            JsonPrimitive("(unclosed"),
            JsonPrimitive("(?=lookahead)$"),
            JsonPrimitive("x".repeat(RuleCompiler.MAX_REGEX_LENGTH + 1)),
        ).map { """{"find":{"hasText":"x"},"stripSuffixRegex":$it}""" } + listOf(
            """{"find":{"hasText":"x"},"stripSuffixRegex":1}""",
            """{"find":{"hasText":"x"},"stripSuffixRegex":["a$"]}""",
            """{"find":{"hasText":"x"},"plainMask":true,"stripSuffixRegex":"a$"}""",
        )
        for (spec in bad) {
            try {
                entry(spec)
                fail("$spec must not compile")
            } catch (e: RuleCompileException) {
                assertTrue(e.message!!, e.message!!.contains("stripSuffixRegex") || e.message!!.contains("egex"))
            }
        }
    }
}
