package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.core.pipeline.NightlyTiming
import cloud.trotter.log.gig.core.pipeline.PropSeeds
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #590 🔴 Invariant 2, re-based on #1053 — an ACCEPTED rule regex has BOUNDED match time.
 *
 * The invariant is unchanged; what changed is that it is now **true**. The original version proved
 * only that a 200 ms watchdog fired on the host JVM — and #1053 established the watchdog could
 * never fire on Android at all, because `Matcher.reset(CharSequence)` stringifies its input and
 * hands the match to native ICU, which exposes no timeout to `java.util.regex`. So the property was
 * being asserted in the one place it did not need to hold.
 *
 * Rule patterns now compile onto RE2J (see [BoundedRegex]), a non-backtracking engine, so the
 * property is structural and the assertion can be direct: **generated patterns match in bounded
 * wall-clock time**, measured on the calling thread with no watchdog to hide behind. The generator
 * is deliberately biased toward the catastrophic shapes — ambiguous alternation under an outer
 * quantifier, optional-inside-star — that a backtracking engine explodes on, and that the retired
 * compile-time heuristic could not detect.
 *
 * **Determinism (#878).** The seed below pins PR CI, so a failure is a reproducible finding rather
 * than a dice roll; bump it **deliberately** to explore new samples. Unseeded breadth lives on the
 * `-Dgiglog.propExplore=true` path ([PropSeeds]).
 *
 * **Timing is nightly-only (#1783).** The millisecond budget is measured on every run and enforced
 * only on that exploration path ([NightlyTiming]). PR CI asserts the structural facts: the pattern
 * compiles through the rule seam onto RE2J, its measured program sits under
 * [RegexSafety.MAX_PROGRAM_SIZE], and the match returns (a backtracking engine never would) with a
 * consistent answer.
 */
class RegexBudgetPropertyTest {

    private companion object {
        /** #878 pinned seed — pins PR CI. Bump deliberately to explore new samples. */
        const val SEED = 0x0590_0002L

        /**
         * Wall-clock ceiling for a single match. Linear beats exponential by many orders of
         * magnitude on these inputs, so this is a cushion for a cold JIT on shared CI, not a fit.
         * 50 ms flaked at 72 ms once CI ran four test JVMs on four cores (#1547's `--parallel`); a
         * backtracking engine on the 4 001-char pumping input takes seconds or never returns.
         * Enforced in the nightly only (#1783).
         */
        const val BUDGET_MS = 500L
    }

    /** Each shape with its `containsMatchIn` answer on [pumpingInput]. */
    private val catalog = listOf(
        "(a|aa)+$" to false,
        "(a?)*b" to false,
        "(.*a){20}" to true,
        "(a+)+$" to false,
        "(\\d+\\s*)+" to false,
    )

    /** A pumping amplifier: a long run of the class + a non-matching tail. */
    private fun pumpingInput(): String = "a".repeat(4_000) + "!"

    /** The match's answer and its elapsed milliseconds. */
    private data class Timed(val matched: Boolean, val ms: Long)

    /**
     * Match [regex] against [input] on THIS thread and time it. No worker, no watchdog: a bound
     * that needs a second thread to observe is exactly the bound #1053 found to be unenforceable
     * where it mattered. If the engine could backtrack, this call would simply never return —
     * which is a louder failure than a timeout, and an honest one.
     */
    private fun timedMatch(regex: BoundedRegex, input: CharSequence): Timed {
        regex.containsMatchIn("a") // warm the engine; measure the match, not class loading
        val start = System.nanoTime()
        val matched = regex.containsMatchIn(input)
        return Timed(matched, (System.nanoTime() - start) / 1_000_000)
    }

    private fun assertUnderProgramCap(pattern: String, regex: BoundedRegex) {
        val size = regex.programSize()
        assertTrue(
            "<$pattern> compiled to $size instructions, over MAX_PROGRAM_SIZE=${RegexSafety.MAX_PROGRAM_SIZE}",
            size <= RegexSafety.MAX_PROGRAM_SIZE,
        )
    }

    @Test
    fun `soundness catalog - every shape a heuristic cannot catch is provably bounded`() {
        for ((pattern, expected) in catalog) {
            val bounded = RuleCompiler.compileRegex(pattern) // must COMPILE — nothing rejects these now
            assertUnderProgramCap(pattern, bounded)
            val (matched, ms) = timedMatch(bounded, pumpingInput())
            assertEquals("catalog pattern <$pattern> on the pumping input", expected, matched)
            NightlyTiming.assertUnder(BUDGET_MS, ms) {
                "catalog pattern <$pattern> took ${ms}ms, over the ${BUDGET_MS}ms bound"
            }
        }
    }

    // --- Pattern grammar: well-formed regexes biased toward catastrophic shapes
    //     (ambiguous alternation + outer quantifier, optional-inside-star). Under the old
    //     heuristic most of these were rejected at compile and the property never saw them;
    //     RE2J accepts them all, so every sample is now a real measurement. ------------------

    private val atom = Arb.element("a", "b", "\\w", "\\d", ".")
    private val quant = Arb.element("", "*", "+", "?", "{2}", "{2,}")
    private val unit = Arb.bindPair(atom, quant) { a, q -> "$a$q" }

    private val group = Arb.bind3(unit, unit, quant) { u1, u2, q -> "($u1|$u2)$q" }

    @Test
    fun `property - every accepted generated pattern bounds its match`() = runTest {
        // Counted so the property cannot pass vacuously: a run that measured nothing is a broken
        // generator, not a green property.
        val accepted = java.util.concurrent.atomic.AtomicInteger()
        val piece = Arb.element(0, 1) // 0 = unit, 1 = group
        checkAll(
            PropSeeds.samples(200),
            PropSeeds.config(SEED),
            Arb.list(piece, 1..3),
            unit, group, Arb.element("", "$"),
        ) { shape, u, g, anchor ->
            val body = shape.joinToString("") { if (it == 0) u else g }
            val pat = body + anchor
            // A rejection is a FAILURE, not a skip (#1053 round 4). The generator's grammar is
            // entirely inside the accepted language — small atoms, one level of grouping, bounds of
            // 2 — so the load-time guards must accept every draw. Silently skipping rejections let
            // the property pass vacuously if a guard ever over-rejected, which is precisely the
            // regression the guards are most likely to introduce.
            val bounded = try {
                RuleCompiler.compileRegex(pat)
            } catch (e: RuleCompileException) {
                throw AssertionError(
                    "generated pattern <$pat> was REJECTED at load, but the generator only emits " +
                        "patterns inside the accepted language — a load-time guard is " +
                        "over-rejecting: ${e.message}",
                    e,
                )
            }
            accepted.incrementAndGet()
            assertUnderProgramCap(pat, bounded)
            val input = pumpingInput()
            val (matched, ms) = timedMatch(bounded, input)
            // The match returned; its answer must agree with the seam's other entry point.
            assertEquals("<$pat>: containsMatchIn and find disagree", matched, bounded.find(input) != null)
            NightlyTiming.assertUnder(BUDGET_MS, ms) {
                "accepted pattern <$pat> took ${ms}ms, over the ${BUDGET_MS}ms bound"
            }
        }
        assertTrue(
            "the property measured ${accepted.get()} patterns — a run that measures nothing is a " +
                "broken generator, not a passing property",
            accepted.get() >= 100,
        )
    }
}

// --- Tiny Arb combinators (kept local; kotest-property has no 2/3-arg map) ---

private fun <A, B> Arb.Companion.bindPair(a: Arb<A>, b: Arb<B>, f: (A, B) -> String): Arb<String> =
    io.kotest.property.arbitrary.arbitrary { rs -> f(a.sample(rs).value, b.sample(rs).value) }

private fun <A, B, C> Arb.Companion.bind3(a: Arb<A>, b: Arb<B>, c: Arb<C>, f: (A, B, C) -> String): Arb<String> =
    io.kotest.property.arbitrary.arbitrary { rs -> f(a.sample(rs).value, b.sample(rs).value, c.sample(rs).value) }
