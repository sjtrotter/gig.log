package cloud.trotter.log.gig.guard

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1255: explanations have one screen owner; an empty per-card disclosure is still a violation. */
class OneDisclosurePerScreenGuardTest {
    private val repoRoot: File by lazy { RepoRoot.locate() }
    private val sources: List<File> by lazy {
        listOf("app", "feature", "core").flatMap { module ->
            File(repoRoot, module).walkTopDown()
                .filter { it.isFile && it.extension == "kt" && "/src/main/" in it.invariantSeparatorsPath }
                .toList()
        }
    }

    @Test
    fun eachHostHasExactlyOneFooter() {
        val footerCall = Regex("""\bHowNumbersWorkFooter\s*\(""")
        // SessionDetailScreen does not render a footer, and Recap has none (#1515; the developer's 11-02 call: no
        // "How these numbers work" on the look-back screens). These are the actual footer hosts.
        val hosts = listOf(
            "app/src/main/java/cloud/trotter/log/gig/ui/main/playbook/PlaybookScreen.kt",
            "app/src/main/java/cloud/trotter/log/gig/ui/main/dashboard/DashboardScreen.kt",
        )
        hosts.forEach { path ->
            val text = File(repoRoot, path).readText()
            assertEquals("$path must have exactly one footer", 1, footerCall.findAll(text).count())
        }
    }

    @Test
    fun disclosureCallsBelongOnlyToFooter() {
        val call = Regex("""\bDisclosureRow\s*\(""")
        val declaration = Regex("""\bfun\s+DisclosureRow\s*\(""")
        val allowed = setOf("app/src/main/java/cloud/trotter/log/gig/ui/components/HowNumbersWorkFooter.kt")
        val violations = sources.filter { file ->
            val text = file.readText().replace(declaration, "fun declaration(")
            call.containsMatchIn(text) && file.relativeTo(repoRoot).invariantSeparatorsPath !in allowed
        }
        assertTrue("DisclosureRow calls outside screen controls: $violations", violations.isEmpty())
    }

    @Test
    fun baseNotesBelongOnlyToFooter() {
        assertOwners(
            listOf("disclosure_cash_tips"),
            setOf("app/src/main/java/cloud/trotter/log/gig/ui/components/HowNumbersWorkFooter.kt"),
        )
    }

    @Test
    fun movedNotesBelongOnlyToScreenFooters() {
        assertOwners(
            // The hub's Money and Time notes went with their sections (#1515).
            listOf("patterns_tab_stores_manual_note"),
            setOf("app/src/main/java/cloud/trotter/log/gig/ui/main/playbook/PlaybookScreen.kt"),
        )
    }

    private fun assertOwners(keys: List<String>, allowed: Set<String>) {
        keys.forEach { key ->
            val reference = Regex("""\bR\.string\.$key\b""")
            val owners = sources.filter { reference.containsMatchIn(it.readText()) }
            assertTrue("$key has no owner", owners.isNotEmpty())
            val violations = owners.filter { it.relativeTo(repoRoot).invariantSeparatorsPath !in allowed }
            assertTrue("$key is repeated outside its footer: $violations", violations.isEmpty())
        }
    }
}
