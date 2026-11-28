package cloud.trotter.log.gig.guard

import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #1151 review LL11 — the filtered footprint the listener applies on UNDECIDED / DECLINED
 * (`Platform.readablePackages`, via `ServiceInfoPolicy`) REPLACES the service config's
 * `android:packageNames`. Pin the two as equal so "cold-start default == filtered footprint" stays
 * true when a platform is added to one and not the other.
 *
 * #170 — per build, one set in three places: `Platform.readablePackages(row.readsUnboundPlatforms)`, the
 * `packageNames` of the service config that build merges, and its merged `<queries>` (main's plus the build type's
 * manifest). Release and sideload read the bound platforms; debug reads every registry platform with a package.
 *
 * #1712 — the rules come in two source scopes. The BASELINE scope (`matchers/rules/`) is exactly the bound
 * platforms, so adding or removing a baseline ruleset without the registry and the configs fails here. The UNBOUND
 * scope (`matchers/rules-unbound/`) holds rulesets for registry platforms that have a package and are not bound, and
 * no platform sits in both. Per build, the bundled set is the baseline plus, when its row reads the unbound
 * platforms, the unbound scope, and it never names a platform that build does not read (debug may still read a
 * platform with no rules, such as Walmart Spark). `:app:verifyBundledRules` checks the same set on each build's
 * merged assets.
 */
class AccessibilityPackageParityTest {

    private val root = RepoRoot.locate()
    private val builds = BuildTable.rows(root)

    @Test
    fun `the build table holds the three builds and only debug reads the unbound platforms`() {
        assertEquals(setOf("debug", "release", "sideload"), builds.keys)
        assertEquals(setOf("debug"), builds.filterValues { it.readsUnboundPlatforms }.keys)
    }

    @Test
    fun `each build's service config packageNames equals its readable registry`() {
        for ((build, row) in builds) {
            val path = BuildTable.serviceConfigPath(root, build, row)
            val raw = parse(File(root, path)).getAttributeNS(ANDROID_NS, "packageNames")
            assertTrue("$path: android:packageNames must be declared (an absent list means every package)", raw.isNotBlank())
            val declared = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            assertEquals("$build ($path)", Platform.readablePackages(row.readsUnboundPlatforms), declared)
        }
    }

    @Test
    fun `each build's merged queries equal its readable registry`() {
        val main = queries("app/src/main/AndroidManifest.xml")
        for ((build, row) in builds) {
            val merged = main + queries("app/src/$build/AndroidManifest.xml")
            assertEquals(build, Platform.readablePackages(row.readsUnboundPlatforms), merged)
        }
    }

    @Test
    fun `release and sideload read the bound platforms, debug every platform with a package`() {
        assertEquals(Platform.watchedPackages, Platform.readablePackages(includeUnbound = false))
        assertEquals(
            Platform.entries.mapNotNull { it.packageName }.toSet(),
            Platform.readablePackages(includeUnbound = true),
        )
    }

    @Test
    fun `the baseline rule platforms are exactly the bound platforms`() {
        val baseline = rulePlatforms(TestRulesetFactory.baselineRulesDir)
        assertTrue("no baseline rules assets in ${TestRulesetFactory.baselineRulesDir}", baseline.isNotEmpty())
        assertEquals(Platform.boundPlatforms.toSet(), baseline)
        assertEquals(baseline.mapNotNull { it.packageName }.toSet(), Platform.watchedPackages)
    }

    @Test
    fun `the unbound rule platforms are registry platforms with a package that are not bound`() {
        val unbound = rulePlatforms(TestRulesetFactory.unboundRulesDir)
        val eligible = Platform.entries.filter { it.packageName != null && !it.bound }.toSet()
        assertTrue("unbound rules for ${unbound - eligible}, which are bound or have no package", unbound.all { it in eligible })
        assertTrue("no unbound rules assets in ${TestRulesetFactory.unboundRulesDir}", unbound.isNotEmpty())
    }

    @Test
    fun `no platform has rules in both scopes`() {
        val both = rulePlatforms(TestRulesetFactory.baselineRulesDir) intersect rulePlatforms(TestRulesetFactory.unboundRulesDir)
        assertTrue("platforms with rules in both scopes: $both", both.isEmpty())
    }

    @Test
    fun `each build bundles the baseline, plus the unbound scope only when it reads the unbound platforms`() {
        val baseline = rulePlatforms(TestRulesetFactory.baselineRulesDir)
        val unbound = rulePlatforms(TestRulesetFactory.unboundRulesDir)
        for ((build, row) in builds) {
            val bundled = baseline + if (row.readsUnboundPlatforms) unbound else emptySet()
            val readable = Platform.readable(row.readsUnboundPlatforms).toSet()
            assertTrue("$build bundles rules for platforms it does not read: ${bundled - readable}", readable.containsAll(bundled))
            if (!row.readsUnboundPlatforms) assertEquals("$build bundles exactly the bound platforms", readable, bundled)
        }
        // The full test corpus is the union of the two scopes, so every whole-corpus test sees both.
        assertEquals(baseline + unbound, rulePlatforms(TestRulesetFactory.rulesDir))
    }

    /** The registry platform of each live `<wire>.json` rules file in [dir] (shadow files sit under `shadow/`). */
    private fun rulePlatforms(dir: String): Set<Platform> {
        val assets = File(dir).listFiles { f -> f.isFile && f.extension == "json" }.orEmpty()
        return assets.map { file ->
            val platform = Platform.fromWire(file.nameWithoutExtension)
            assertNotNull("rules asset ${file.name} in $dir names no registry platform", platform)
            platform!!
        }.toSet()
    }

    /** The `<queries>` packages of a manifest; none when the file or the block is absent. */
    private fun queries(path: String): Set<String> {
        val file = File(root, path)
        if (!file.isFile) return emptySet()
        val blocks = parse(file).getElementsByTagName("queries")
        return (0 until blocks.length).flatMap { b ->
            val packages = (blocks.item(b) as Element).getElementsByTagName("package")
            (0 until packages.length).map { (packages.item(it) as Element).getAttributeNS(ANDROID_NS, "name") }
        }.toSet()
    }

    private fun parse(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
