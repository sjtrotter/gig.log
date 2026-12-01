package cloud.trotter.log.gig.core.pipeline.recognition.matchers

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.core.pipeline.rules.Ruleset
import cloud.trotter.log.gig.test.util.SnapshotLibrarian
import cloud.trotter.log.gig.test.util.SnapshotSecurityScanner
import cloud.trotter.log.gig.test.util.TestResourceLoader
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.AfterClass
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class UnknownScreenAnalysisTest(filename: String, node: UiNode) {

    private val myFilename = filename
    private val myNode = node

    companion object {
        private const val FOLDER = "UNKNOWN"

        private val screenRuleset: Ruleset<UiNode> by lazy {
            TestRulesetFactory.screenRuleset
        }

        /** Graduations the prune's at-cap safe held back this run (#1308); the class fails on any. */
        private val heldAtCap = mutableListOf<SnapshotLibrarian.HeldAtCap>()

        /** Files whose archive or prune threw this run (#1308); the class fails on any. */
        private val intakeErrors = mutableListOf<String>()

        @JvmStatic
        @BeforeClass
        fun setUp() {
            heldAtCap.clear()
            intakeErrors.clear()
        }

        @JvmStatic
        @AfterClass
        fun tearDown() = SnapshotLibrarian.failIfIntakeIncomplete(heldAtCap, intakeErrors)

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): Collection<Array<Any>> {
            return try {
                TestResourceLoader.loadForParameterized(FOLDER)
            } catch (_: Exception) {
                println("No UNKNOWN snapshots found. Create folder 'snapshots/$FOLDER' to use this tool.")
                emptyList()
            }
        }
    }

    @Test
    fun `verify unknown and analyze`() {
        println("\n  INSPECTING: $myFilename")

        // --- STEP 1: CLASSIFY (JSON ruleset) ---
        val result = screenRuleset.matchFirst(myNode)
        val identifiedScreen = result?.intent ?: "UNKNOWN"

        // Sensitive screens are a hard stop: they must be hand-redacted and moved to
        // SENSITIVE/. Never graduate them and never run the X-ray (it prints raw text).
        val securityReport = SnapshotSecurityScanner.scan(myNode)
        if (identifiedScreen.startsWith("sensitive") || securityReport.isToxic) {
            SnapshotSecurityScanner.printReport(securityReport)
            fail("Sensitive data detected in $myFilename. Redact and move to SENSITIVE/.")
            return
        }

        // A screen becoming recognized is PROGRESS, not a failure. Graduate it into the
        // regression corpus using the same archive mechanism the inbox processor uses
        // (redact + move + prune), so it settles in a single pass. The move is visible in
        // `git status` for review — if a graduation looks wrong, the rule over-matched.
        if (identifiedScreen != "UNKNOWN") {
            println("   GRADUATED: now recognized as '$identifiedScreen' (was UNKNOWN).")
            try {
                val target = SnapshotLibrarian.archiveSnapshot(myFilename, FOLDER, identifiedScreen)
                // Name the newcomer so the prune's at-cap safe can protect the incumbents (#929);
                // a held newcomer fails the run at the end, never silently (#1308).
                val held = SnapshotLibrarian.pruneFolder(target, addedFilename = myFilename)
                if (held == null) {
                    println("   MOVED → snapshots/$identifiedScreen/$myFilename")
                } else {
                    heldAtCap += held
                }
            } catch (e: Exception) {
                println("   ERROR graduating $myFilename: ${e.message}")
                intakeErrors += SnapshotLibrarian.intakeError(myFilename, e)
            }
            return
        }

        println("   CONFIRMED: still UNKNOWN.")
        println("   GENERATING ANALYSIS REPORT...")

        // --- STEP 2: ANALYSIS ---
        val candidates = collectMatcherCandidates(myNode)

        if (candidates.isEmpty()) {
            println("   No usable text or IDs found in this tree!")
            return
        }

        // Text Anchors
        val textNodes = candidates.filter { !it.text.isNullOrBlank() }
        if (textNodes.isNotEmpty()) {
            println("\n   TEXT ANCHORS (Use for unique phrases):")
            textNodes.forEach { println("      \"${it.text}\"") }
        }

        // Content Descriptions
        val descNodes = candidates.filter { !it.contentDescription.isNullOrBlank() }
        if (descNodes.isNotEmpty()) {
            println("\n   CONTENT DESCRIPTIONS (Icons/Buttons):")
            descNodes.forEach { println("      \"${it.contentDescription}\"") }
        }

        // Resource IDs
        val idNodes = candidates.filter { !it.viewIdResourceName.isNullOrBlank() }
        if (idNodes.isNotEmpty()) {
            println("\n   RESOURCE IDs (Use with caution):")
            idNodes.forEach {
                println("      ${it.viewIdResourceName}  (Class: ${it.className})")
            }
        }
        println("\n---------------------------------------------------")
    }

    private fun collectMatcherCandidates(root: UiNode): List<UiNode> {
        val results = mutableListOf<UiNode>()
        fun walk(node: UiNode) {
            if (!node.text.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank() ||
                !node.viewIdResourceName.isNullOrBlank()
            ) {
                results.add(node)
            }
            node.children.forEach { walk(it) }
        }
        walk(root)
        return results
    }
}
