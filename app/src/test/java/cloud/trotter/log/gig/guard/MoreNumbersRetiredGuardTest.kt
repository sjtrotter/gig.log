package cloud.trotter.log.gig.guard

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1513 retired the More numbers tier with the Plan tab's heatmap: its last reader went, so the `analytics_show_more`
 * setting and the switch were deleted. Nothing in main sources may read or render either again.
 */
class MoreNumbersRetiredGuardTest {

    @Test
    fun noMainSourceReadsTheRetiredSettingOrRendersTheSwitch() {
        val root = RepoRoot.locate()
        val retired = Regex("""analytics_show_more|analyticsShowMore|AnalyticsShowMore|MoreNumbersToggle|common_more_numbers|common_fewer_numbers""")
        val readers = listOf("app", "feature", "core", "domain").flatMap { module ->
            File(root, module).walkTopDown()
                .onEnter { it.name != "build" }
                .filter { it.isFile && it.extension in setOf("kt", "xml") && "/src/main/" in it.invariantSeparatorsPath }
                .filter { retired.containsMatchIn(it.readText()) }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .toList()
        }
        assertTrue("the retired More numbers tier is still read in $readers", readers.isEmpty())
    }
}
