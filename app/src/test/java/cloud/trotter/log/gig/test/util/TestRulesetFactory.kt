package cloud.trotter.log.gig.test.util

import android.content.Context
import android.content.res.AssetManager
import cloud.trotter.log.gig.core.pipeline.rules.JsonRuleInterpreter
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.core.pipeline.rules.Ruleset
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import kotlinx.coroutines.runBlocking
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import kotlin.concurrent.thread

/**
 * Shared test helper that loads and compiles all production rule files
 * (both source scopes, #1712) from the `:core:pipeline` module's generated output without a device.
 *
 * Replaces the deleted TestMatcherFactory / TestParserFactory — JSON rules
 * are now the single source of truth.
 */
object TestRulesetFactory {

    /**
     * The FULL test corpus (#1712): every rule file in both source scopes, the baseline
     * (`matchers/rules/`, bundled by every build) and the unbound scope (`matchers/rules-unbound/`,
     * bundled only by a build whose `distribution` row reads the unbound platforms). Every
     * whole-corpus scan reads this, so a rule in either scope is compiled and checked by the same tests.
     *
     * The rules are GENERATED (#635), never committed: `:core:pipeline:rulesTestCorpus` assembles
     * this dir from the two imports. Unit tests do NOT run AGP asset merge, so `:app`'s test tasks
     * depend on it (app/build.gradle.kts). Which rules a BUILD bundles is pinned per build by
     * `AccessibilityPackageParityTest` and, on the merged assets, `:app:verifyBundledRules`.
     */
    val rulesDir: String by lazy { generatedDir("core/pipeline/build/generated/rules-test-corpus/rules", "rulesTestCorpus") }

    /** The baseline scope only: what every build bundles (`:core:pipeline:importMatchersRules`). */
    val baselineRulesDir: String by lazy {
        generatedDir("core/pipeline/build/generated/assets/importMatchersRules/rules", "importMatchersRules")
    }

    /** The unbound scope only (`:core:pipeline:importUnboundMatchersRules`). */
    val unboundRulesDir: String by lazy {
        generatedDir("core/pipeline/build/generated/rules-unbound/rules", "importUnboundMatchersRules")
    }

    /** Resolved at first access relative to the Gradle working directory (app/, or the repo root). */
    private fun generatedDir(generated: String, task: String): String {
        val candidates = listOf(
            "../$generated", // from app/ (the unit-test working dir)
            generated,       // from repo root
        )
        return candidates.firstOrNull { File(it).isDirectory }
            ?: error(
                "Cannot find GENERATED rules directory. Working dir: ${File(".").absolutePath}\n" +
                    "Searched: ${candidates.joinToString { File(it).absolutePath }}\n" +
                    "Run ':core:pipeline:$task' first; ':app:testDebugUnitTest' declares it as a dependency."
            )
    }

    /**
     * An [AssetManager] serving the generated rule files at `rules/`, the path the production loader
     * reads. [transform] rewrites a file's text by name (default: unchanged).
     */
    fun generatedAssets(transform: (file: String, json: String) -> String = { _, json -> json }): AssetManager {
        val dir = File(rulesDir)
        val assets = mock<AssetManager>()
        whenever(assets.list("rules")).thenReturn(dir.list())
        whenever(assets.list("rules/shadow")).thenReturn(File(dir, "shadow").list() ?: emptyArray())
        whenever(assets.open(any<String>())).thenAnswer {
            val file = File(dir, it.getArgument<String>(0).removePrefix("rules/"))
            transform(file.name, file.readText()).byteInputStream()
        }
        return assets
    }

    /**
     * The shipped rules as the app loads them (#1568): the real [JsonRuleInterpreter.loadDefaults]
     * over the generated files, so the corpus suites read the generation the batch loader builds.
     */
    val generation: RuleGeneration by lazy {
        // Built on its own thread: Mockito's stubbing state is per thread, and the first read is
        // often the argument of a caller's `on { generation } doReturn ...`, where creating the
        // loader's mocks would leave that stubbing unfinished.
        var built: Result<RuleGeneration>? = null
        thread { built = runCatching { loadBundled() } }.join()
        built!!.getOrThrow()
    }

    private fun loadBundled(): RuleGeneration {
        val assets = generatedAssets()
        val context = mock<Context> { on { this.assets } doReturn assets }
        val interpreter = JsonRuleInterpreter(context, mock<RuleCapabilityGrants>())
        runBlocking { interpreter.loadDefaults() }
        return interpreter.generation ?: error("the bundled rules did not load")
    }

    val screenRuleset: Ruleset<UiNode> get() = generation.screens

    val clickRuleset: Ruleset<UiNode> get() = generation.clicks

    val notificationRuleset: Ruleset<RawNotificationData> get() = generation.notifications
}
