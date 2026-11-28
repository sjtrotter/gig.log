package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #1712 — the Instacart shift edges through the production rules and the real state machine, built from the
 * fielded Shop frames (`snapshots/online/`, `snapshots/offline/`, `snapshots/UNKNOWN/negative/`) and Go online
 * taps (`clicks/instacart/`), re-stamped onto one clock.
 *
 * - **The go-online race.** The Go online button stays drawn for about a second after the tap, so offline-rendered
 *   frames follow the click (at least 8 of the 35 fielded offline-home frames sit within about a second of a tap).
 *   The click records intent and moves no mode; the offline frames only confirm the offline mode; the first online
 *   frame ("Looking for a batch", sometimes beside the still-drawn button) starts the shift, and it stays open.
 * - **The go-offline slider.** It emits no click, so the offline home is what ends the shift, through the
 *   platform's graced offline edge.
 * - **The stray online frame.** Fielded `e508d7` draws "Looking for batches..." 44 ms after a go-offline
 *   transition frame and 0.46 s before the offline home. The shift still ends once the offline grace runs out.
 *
 * No per-platform `GraceConfig` entry is involved: Instacart takes the defaults through `TransitionPolicy`.
 * Hand-written correct behaviour, never `replay == db`.
 */
class InstacartShiftEdgeReplayTest {

    private fun screen(folder: String, hash: String, atMs: Long): SessionReplay.ScreenInput {
        val name = java.io.File("src/test/resources/snapshots/$folder").list().orEmpty().single { it.endsWith("__$hash.json") }
        return SessionReplay.ScreenInput(SessionReplay.loadScreenFrame("snapshots/$folder/$name", atMs))
    }

    private fun tap(hash: String, atMs: Long): SessionReplay.ClickInput {
        val name = java.io.File("src/test/resources/clicks/instacart").list().orEmpty().single { it.endsWith("__$hash.json") }
        return SessionReplay.loadClickFrame("clicks/instacart/$name").copy(atMs = atMs)
    }

    private fun offline(hash: String, atMs: Long) = screen("offline", hash, atMs)
    private fun online(hash: String, atMs: Long) = screen("online", hash, atMs)

    private fun instacart(step: SessionReplay.ReplayStep) = step.stateAfter.regions.platforms[Platform.Instacart]

    private fun count(steps: List<SessionReplay.ReplayStep>, type: AppEventType) = steps.sumOf { s -> s.events.count { it.type == type } }

    /** Folds [inputs], then the GRACE_COMMIT wake just past whatever end the last step left pending. */
    private fun foldThenGrace(inputs: List<SessionReplay.ReplayInput>): List<SessionReplay.ReplayStep> {
        val steps = SessionReplay.reduceMixed(inputs)
        val pending = instacart(steps.last())?.pendingDestructive
            ?: throw AssertionError("the offline home must arm the graced shift end")
        return SessionReplay.reduceMixed(inputs + SessionReplay.graceCommit(pending.deadline + 1, Platform.Instacart))
    }

    @Test
    fun `a Go online tap with one offline frame behind it starts the shift and the slider's offline home ends it`() {
        val inputs = listOf(
            offline(SETTLED_OFFLINE, T0),
            tap(GO_ONLINE_TAP, T0 + 600),
            offline(RACE_OFFLINE, T0 + 650), // still drawn 50 ms after the tap
            online(AFTER_TAP_WITH_BUTTON, T0 + 1_400),
            online(LOOKING_FOR_BATCHES, T0 + 3_000),
        )
        val started = SessionReplay.reduceMixed(inputs)
        val click = started.single { it.observation.ruleId == "instacart.click.go_online" }
        assertEquals("the click moves no mode", Mode.Offline, instacart(click)?.mode)
        assertNull("no shift before an online frame", started.takeWhile { it.observation.ruleId != "instacart.screen.online" }.lastOrNull()?.let(::instacart)?.session)
        val open = instacart(started.last())
        assertEquals(Mode.Online, open?.mode)
        assertNotNull("the shift is open at the end", open?.session)
        assertEquals("one shift start", 1, count(started, AppEventType.DASH_START))

        val ended = foldThenGrace(inputs + offline(OFFLINE_AFTER_SLIDER, T0 + 600_000))
        assertNull("the offline home ends the shift", instacart(ended.last())?.session)
        assertEquals(Mode.Offline, instacart(ended.last())?.mode)
        assertEquals(1, count(ended, AppEventType.DASH_START))
        assertEquals(1, count(ended, AppEventType.DASH_STOP))
    }

    @Test
    fun `three offline frames between the tap and the first online frame still start one open shift`() {
        val steps = SessionReplay.reduceMixed(
            listOf(
                offline(SETTLED_OFFLINE_4507, T0),
                tap(GO_ONLINE_TAP_4507, T0 + 600),
                offline(RACE_OFFLINE, T0 + 650),
                offline(SETTLED_OFFLINE, T0 + 900),
                offline(SETTLED_OFFLINE_4507, T0 + 1_300),
                online(AFTER_TAP_ALONE, T0 + 1_800),
                online(LOOKING_LATE, T0 + 4_000),
            ),
        )
        assertEquals(1, steps.count { it.observation.ruleId == "instacart.click.go_online" })
        val last = instacart(steps.last())
        assertEquals(Mode.Online, last?.mode)
        assertNotNull("the shift is open at the end", last?.session)
        assertNull("nothing is pending against it", last?.pendingDestructive)
        assertEquals(1, count(steps, AppEventType.DASH_START))
        assertEquals(0, count(steps, AppEventType.DASH_STOP))
    }

    @Test
    fun `a stray online frame inside the go-offline sequence does not keep the shift open`() {
        val offlineAt = T0 + 120_000 + 459
        val steps = foldThenGrace(
            listOf(
                online(LOOKING_FOR_BATCHES, T0),
                online(LOOKING_LATE, T0 + 60_000),
                screen("UNKNOWN/negative", GO_OFFLINE_TRANSITION, T0 + 119_956),
                online(STRAY_ONLINE, T0 + 120_000), // 44 ms after the transition frame
                offline(OFFLINE_AFTER_SLIDER, offlineAt), // 0.46 s later
            ),
        )
        assertEquals(1, count(steps, AppEventType.DASH_START))
        assertEquals(1, count(steps, AppEventType.DASH_STOP))
        val last = instacart(steps.last())
        assertNull("the shift ended", last?.session)
        assertEquals(Mode.Offline, last?.mode)
    }

    private companion object {
        const val T0 = 1_795_000_000_000L

        const val SETTLED_OFFLINE = "c34557"
        const val RACE_OFFLINE = "55cfad"
        const val SETTLED_OFFLINE_4507 = "7b82fd"
        const val OFFLINE_AFTER_SLIDER = "acac52"
        const val GO_ONLINE_TAP = "dd3d44"
        const val GO_ONLINE_TAP_4507 = "ad91ef"
        const val AFTER_TAP_WITH_BUTTON = "3e1dd9"
        const val AFTER_TAP_ALONE = "06ea19"
        const val LOOKING_FOR_BATCHES = "f09216"
        const val LOOKING_LATE = "70174b"
        const val STRAY_ONLINE = "e508d7"
        const val GO_OFFLINE_TRANSITION = "27c63f"
    }
}
