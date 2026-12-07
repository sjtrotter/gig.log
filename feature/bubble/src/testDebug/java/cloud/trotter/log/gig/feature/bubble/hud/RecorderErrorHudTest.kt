package cloud.trotter.log.gig.feature.bubble.hud

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.state.Flow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #917: a stopped recorder replaces whatever the HUD shows (live figures, an offer's actions, the log) the moment its
 * health changes, with no state-machine transition; recovery brings the normal HUD back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class RecorderErrorHudTest : HudScreenFixture() {

    private val alarm = RecorderAlarm("gig.log stopped recording", "Shifts and pay are not being saved.", "Restart app")
    private var stopped by mutableStateOf(false)
    private var flow by mutableStateOf(Flow.Idle)
    private var logOpen by mutableStateOf(false)
    private var restarts = 0

    private fun showHud() {
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides clock) {
                    HudScreen(
                        state(flow = flow, logOpen = logOpen), null, onDockClick = {},
                        stateCard = { Text("State slot") }, offer = { Text("Offer slot") }, log = { Text("Log slot") },
                        recorderAlarm = if (stopped) alarm else null, onRestart = { restarts++ },
                    )
                }
            }
        }
        settle()
    }

    private fun health(isStopped: Boolean) {
        compose.runOnIdle { stopped = isStopped }
        settle()
    }

    @Test fun `the alarm replaces live, offer and log content and recovery restores each`() {
        showHud()
        val views = listOf(
            Triple("live", { flow = Flow.Idle; logOpen = false }, "State slot"),
            Triple("offer", { flow = Flow.OfferPresented; logOpen = false }, "Offer slot"),
            Triple("log", { flow = Flow.Idle; logOpen = true }, "Log slot"),
        )
        for ((name, enter, slot) in views) {
            compose.runOnIdle { enter() }
            settle()
            compose.onNodeWithText(slot).assertIsDisplayed()

            health(isStopped = true)
            compose.onNodeWithTag("hud.recorderStopped").assertIsDisplayed()
            compose.onNodeWithText(slot).assertDoesNotExist()
            compose.onNodeWithTag("hud.top.online").assertDoesNotExist()
            compose.onNodeWithTag("hud.dock").assertDoesNotExist()

            health(isStopped = false)
            compose.onNodeWithTag("hud.recorderStopped").assertDoesNotExist()
            compose.onNodeWithText(slot).assertIsDisplayed()
            assertEquals("no restart without a tap ($name)", 0, restarts)
        }
    }

    @Test fun `Restart app calls back`() {
        stopped = true
        showHud()
        compose.onNodeWithText("Restart app").performClick()
        settle()
        assertEquals(1, restarts)
    }
}
