package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1056: [AppEffect.ReadmitScreen] is emitted when a session comes back Online on the SAME session (a
 * confirmed resume out of Paused, or the Offline-to-Online heal of a graced offline), for that region's own
 * platform, and on no other edge.
 */
class ScreenReadmissionEffectTest {

    private val effectMap = EffectMap()

    private fun state(platform: Platform, mode: Mode, sessionId: String?) = AppState(
        regions = Regions(
            platforms = mapOf(
                platform to PlatformRegion(
                    platform = platform,
                    mode = mode,
                    session = sessionId?.let { Session(it, startedAt = 100L) },
                ),
            ),
        ),
    )

    private fun resumeTimer(platform: Platform) = Observation.Timeout(
        timestamp = 19_001L,
        type = TimeoutType.MODE_RESUME_COMMIT,
        targetPlatform = platform,
    )

    private fun idle(ruleId: String, modeHint: Mode) = Observation.Screen(
        timestamp = 2_000L,
        captureId = null,
        ruleId = ruleId,
        metadata = ReplayMetadata.EMPTY,
        flow = Flow.Idle,
        modeHint = modeHint,
        parsed = ParsedFields.IdleFields(sessionPay = null),
    )

    private fun readmits(effects: List<AppEffect>) = effects.filterIsInstance<AppEffect.ReadmitScreen>()

    @Test
    fun `a timer-confirmed resume out of Paused re-admits the region's own platform after the resume instant`() {
        val effects = effectMap.diff(
            state(Platform.DoorDash, Mode.Paused, "s1"),
            state(Platform.DoorDash, Mode.Online, "s1"),
            resumeTimer(Platform.DoorDash),
        )

        assertEquals(listOf(AppEffect.ReadmitScreen(Platform.DoorDash, after = 19_001L)), readmits(effects))
    }

    @Test
    fun `the platform is the region's, not a literal`() {
        val effects = effectMap.diff(
            state(Platform.Uber, Mode.Paused, "s1"),
            state(Platform.Uber, Mode.Online, "s1"),
            resumeTimer(Platform.Uber),
        )

        assertEquals(listOf(AppEffect.ReadmitScreen(Platform.Uber, after = 19_001L)), readmits(effects))
    }

    @Test
    fun `the Offline to Online heal of the same session re-admits`() {
        val effects = effectMap.diff(
            state(Platform.DoorDash, Mode.Offline, "s1"),
            state(Platform.DoorDash, Mode.Online, "s1"),
            idle("doordash.screen.waiting_for_offer", Mode.Online),
        )

        assertEquals(
            "the mark is the heal frame's instant",
            listOf(AppEffect.ReadmitScreen(Platform.DoorDash, after = 2_000L)),
            readmits(effects),
        )
    }

    @Test
    fun `a fresh session start does not - its start clears every park`() {
        val effects = effectMap.diff(
            state(Platform.DoorDash, Mode.Offline, null),
            state(Platform.DoorDash, Mode.Online, "s-new"),
            idle("doordash.screen.waiting_for_offer", Mode.Online),
        )

        assertTrue(readmits(effects).isEmpty())
    }

    @Test
    fun `no other mode edge re-admits`() {
        val edges = listOf(
            Mode.Online to Mode.Online,
            Mode.Online to Mode.Paused,
            Mode.Paused to Mode.Offline,
            Mode.Online to Mode.Offline,
            Mode.Paused to Mode.Paused,
        )
        for ((from, to) in edges) {
            val effects = effectMap.diff(
                state(Platform.DoorDash, from, "s1"),
                state(Platform.DoorDash, to, "s1"),
                idle("doordash.screen.waiting_for_offer", to),
            )
            assertTrue("$from -> $to", readmits(effects).isEmpty())
        }
    }
}
