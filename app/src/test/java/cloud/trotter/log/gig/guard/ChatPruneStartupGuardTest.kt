package cloud.trotter.log.gig.guard

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The chat retention prune (#1333) runs from the cold-start path. `GigLogApplication.onCreate` is not unit-testable
 * (Hilt field injection and the real startup sequence), so this scans its source, like `CensusVariantBindingTest`;
 * `ChatPrunerTest` and `ChatDaoTest` cover what the call does.
 */
class ChatPruneStartupGuardTest {
    @Test fun `the application prunes chat lines on every cold start`() {
        val application = File(RepoRoot.locate(), "app/src/main/java/cloud/trotter/log/gig/GigLogApplication.kt").readText()
        val startApp = application.substringAfter("private fun startApp()").substringBefore("private fun scheduleBackgroundWorkers()")
        assertTrue(startApp.contains("applicationScope.launch { chatPruner.prune() }"))
    }
}
