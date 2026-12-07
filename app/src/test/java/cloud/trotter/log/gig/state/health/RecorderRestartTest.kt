package cloud.trotter.log.gig.state.health

import android.content.ContextWrapper
import android.content.Intent
import cloud.trotter.log.gig.restart.AppRelauncher
import cloud.trotter.log.gig.restart.RestartActivity
import cloud.trotter.log.gig.restart.RestartSequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * #917: the restart. One app-owned helper opens the restart activity once per process, however often Restart is
 * tapped; the restart process ends the main process before it opens a fresh one, and clears nothing.
 */
@RunWith(RobolectricTestRunner::class)
class RecorderRestartTest {

    private class Recording : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val started = mutableListOf<Intent>()
        override fun startActivity(intent: Intent) {
            started += intent
        }
    }

    @Test
    fun `a second tap does not restart twice`() {
        val context = Recording()
        val relauncher = AppRelauncher(context)
        assertTrue(relauncher.relaunch())
        assertFalse(relauncher.relaunch())
        assertEquals(listOf(RestartActivity::class.java.name), context.started.map { it.component?.className })
        assertTrue("from outside an activity", context.started.single().flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun `the main process ends before the fresh one opens, then the restart process ends`() {
        val order = mutableListOf<String>()
        RestartSequence.run(
            mainPids = listOf(4_101),
            kill = { order += "kill $it" },
            launchMain = { order += "launch" },
            exit = { order += "exit" },
        )
        assertEquals(listOf("kill 4101", "launch", "exit"), order)
    }

    @Test
    fun `only the restart process skips the runtime start`() {
        assertTrue(RestartActivity.isRestartProcess("cloud.trotter.log.gig.debug:restart"))
        assertFalse(RestartActivity.isRestartProcess("cloud.trotter.log.gig.debug"))
        assertFalse(RestartActivity.isRestartProcess(null))
    }
}
