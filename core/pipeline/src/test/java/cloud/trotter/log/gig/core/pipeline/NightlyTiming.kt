package cloud.trotter.log.gig.core.pipeline

import org.junit.Assert.assertTrue

/**
 * #1783: a wall-clock assertion runs only in the nightly exploration run, never on PR CI.
 *
 * A millisecond budget is a property of whatever core a shared runner hands the test, so on the PR
 * path it is a flake (`RegexReDoSTest` turned master red once with no code change behind it). The
 * deterministic facts a timing test stands for (RE2J routing, the measured `programSize()`, the
 * each-count) are asserted on every run by the test itself; the timing is measured on every run and
 * enforced only under [PropSeeds.EXPLORE_PROPERTY], the flag the nightly `prop-explore.yml` sets.
 * A class that uses this helper must be in the root `build.gradle.kts` exploration filter, or the
 * nightly never runs its timing.
 */
internal object NightlyTiming {

    /** True when millisecond budgets are enforced (the nightly exploration run). */
    val enforced: Boolean get() = PropSeeds.exploring

    /** Asserts `elapsedMs < budgetMs` in the nightly run; a no-op on the PR path. */
    fun assertUnder(budgetMs: Long, elapsedMs: Long, message: () -> String) {
        if (!enforced) return
        assertTrue(message(), elapsedMs < budgetMs)
    }
}
