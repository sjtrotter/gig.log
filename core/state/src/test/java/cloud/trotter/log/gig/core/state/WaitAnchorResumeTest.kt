package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferIntent
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.PoolEntryVia
import cloud.trotter.log.gig.domain.state.SessionIntent
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1347: the resume edge of the bubble's waiting anchor ([PlatformRegion.lastResumedAt]) through pause,
 * resume, offers and the shift end, end to end through [StateMachine]. The anchor must be the resume,
 * never a declined or expired offer. (The HUD combination with job completions: `StateCardMapperTest`.)
 */
class WaitAnchorResumeTest {
    private val platform = Platform.DoorDash
    private val machine = StateMachine(
        flowStepper = FlowRegionStepper(),
        platformStepper = PlatformRegionStepper(),
        crossPlatformStepper = CrossPlatformRegionStepper(),
        transitionPolicy = TransitionPolicy(),
        effectMap = EffectMap(),
    )

    private fun AppState.region(): PlatformRegion = regions.platforms.getValue(platform)

    private fun screen(at: Long, flow: Flow? = null, hint: Mode? = null, parsed: ParsedFields = ParsedFields.None) =
        Observation.Screen(
            timestamp = at, captureId = "cap-$at", ruleId = "doordash.screen.test",
            metadata = ReplayMetadata.EMPTY, flow = flow, modeHint = hint, parsed = parsed,
        )

    private fun pause(at: Long) = screen(at, hint = Mode.Paused,
        parsed = ParsedFields.PausedFields(remainingText = "30:00", remainingMillis = 1_800_000))

    private fun offer(at: Long, hash: String) = screen(at, Flow.OfferPresented,
        parsed = ParsedFields.OfferFields(parsedOffer = ParsedOffer(offerHash = hash, payAmount = 6.5, distanceMiles = 3.0)))

    private fun click(at: Long, intent: String) = Observation.Click(
        timestamp = at, captureId = "cap-$at", ruleId = "doordash.click.test", metadata = ReplayMetadata.EMPTY,
        flow = null, modeHint = null, parsed = ParsedFields.ClickFields(intent = intent),
    )

    private fun decline(at: Long) = click(at, OfferIntent.DECLINE)

    private fun AppState.then(obs: Observation) = machine.step(this, obs).newState

    private fun wake(state: AppState): AppState {
        val pend = state.region().pendingModeResume!!
        return state.then(Observation.Timeout(
            timestamp = pend.deadline, type = TimeoutType.MODE_RESUME_COMMIT, targetPlatform = platform,
            payload = ObservationPayload.GraceWake(pend.wakeId.value),
        ))
    }

    /** Dash start at 1 000, a pause at [pauseAt] and an online hint at [resumeAt] (the grace arms). */
    private fun pausedWithResumePending(resumeAt: Long, pauseAt: Long = 60_000, from: AppState? = null): AppState {
        var state = from ?: AppState().then(screen(1_000, Flow.Idle, Mode.Online))
        if (from == null) assertNull("no resume before the first pause", state.region().lastResumedAt)
        state = state.then(pause(pauseAt))
        assertEquals(Mode.Paused, state.region().mode)
        state = state.then(screen(resumeAt, Flow.Idle, Mode.Online))
        assertNotNull("the online hint arms the resume grace", state.region().pendingModeResume)
        assertEquals(Mode.Paused, state.region().mode)
        return state
    }

    @Test
    fun `a timer-committed resume is the anchor, and an offer declined or expired after it does not move it`() {
        val resumeAt = 600_000L
        // The idle screen does not change, so FrameGate admits no further frame: the wake commits.
        var state = wake(pausedWithResumePending(resumeAt))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals("the first online hint, not the wake", resumeAt, state.region().lastResumedAt)
        val session = state.region().session

        state = state.then(offer(700_000, "first")).then(decline(705_000)).then(screen(706_000, Flow.Idle, Mode.Online))
        assertEquals("a declined offer is not an edge", resumeAt, state.region().lastResumedAt)
        // Expiry through the offer's own OFFER_EXPIRY timer, not an idle frame.
        val presented = machine.step(state, offer(800_000, "second"))
        val expiry = presented.effects.filterIsInstance<AppEffect.ScheduleTimeout>()
            .single { it.type == TimeoutType.OFFER_EXPIRY }
        assertTrue(expiry.payload is ObservationPayload.OfferExpiry)
        state = presented.newState.then(Observation.Timeout(
            timestamp = 800_000 + expiry.durationMs, type = TimeoutType.OFFER_EXPIRY,
            targetPlatform = platform, payload = expiry.payload,
        ))
        assertNull("the timer expired the offer", state.region().presentedOffer())
        assertEquals(PoolEntryVia.EXPIRY_TIMER, state.region().offerPool.single { it.offer.offerHash == "second" }.via)
        assertEquals("an expired offer is not an edge", resumeAt, state.region().lastResumedAt)
        assertEquals("the same shift resumed", session, state.region().session)
    }

    @Test
    fun `a frame-committed resume is the anchor at the first online hint`() {
        val resumeAt = 600_000L
        var state = pausedWithResumePending(resumeAt)
        val deadline = state.region().pendingModeResume!!.deadline
        state = state.then(offer(deadline + 1, "first"))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals(resumeAt, state.region().lastResumedAt)
        state = state.then(decline(deadline + 5_000)).then(screen(deadline + 6_000, Flow.Idle, Mode.Online))
        assertEquals(resumeAt, state.region().lastResumedAt)
    }

    @Test
    fun `an offer that flips a pause to online at once is the resume`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        state = state.then(offer(300_000, "first"))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals(300_000L, state.region().lastResumedAt)
    }

    @Test
    fun `work after a resume does not move it`() {
        var state = wake(pausedWithResumePending(600_000))
        state = state.then(offer(700_000, "first")).then(click(705_000, OfferIntent.ACCEPT))
            .then(screen(710_000, Flow.TaskPickupNavigation))
        assertEquals("work is not a resume", 600_000L, state.region().lastResumedAt)
    }

    @Test
    fun `a later pause moves the anchor to its own resume`() {
        var state = wake(pausedWithResumePending(600_000))
        state = state.then(offer(700_000, "first")).then(decline(705_000)).then(screen(706_000, Flow.Idle, Mode.Online))
        state = wake(pausedWithResumePending(1_500_000, pauseAt = 1_000_000, from = state))
        assertEquals(1_500_000L, state.region().lastResumedAt)
    }

    @Test
    fun `a pause that went offline and came back inside the end grace is still a resume`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        state = state.then(screen(600_000, Flow.Idle, Mode.Offline))
        assertEquals(Mode.Offline, state.region().mode)
        val session = state.region().session
        assertNotNull("the end is graced", state.region().pendingDestructive)
        state = state.then(screen(601_000, Flow.Idle, Mode.Online))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals("the same shift", session, state.region().session)
        assertEquals("the pause ended here", 601_000L, state.region().lastResumedAt)
    }

    @Test
    fun `a pause ended by its safety timeout and resumed inside the end grace is still a resume`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        val safety = state.region().pauseSafety!!
        state = state.then(Observation.Timeout(
            timestamp = safety.deadline, type = TimeoutType.SESSION_PAUSED_SAFETY, targetPlatform = platform,
            payload = ObservationPayload.GraceWake(safety.wakeId.value),
        ))
        assertEquals(Mode.Offline, state.region().mode)
        val session = state.region().session
        state = state.then(screen(safety.deadline + 1_000, Flow.Idle, Mode.Online))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals("the same shift", session, state.region().session)
        assertEquals(safety.deadline + 1_000, state.region().lastResumedAt)
    }

    @Test
    fun `an online offline flash with no pause is not a resume`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online))
        state = state.then(screen(5_000, Flow.Idle, Mode.Offline)).then(screen(6_000, Flow.Idle, Mode.Online))
        assertEquals(Mode.Online, state.region().mode)
        assertNotNull(state.region().session)
        assertNull(state.region().lastResumedAt)
    }

    @Test
    fun `a pause left by the end-shift tap and resumed by an offer inside the grace is a resume`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        state = state.then(click(61_000, SessionIntent.END_SHIFT_CONFIRM))
        assertNotNull("the tap arms the end", state.region().pendingDestructive)
        state = state.then(screen(62_000, Flow.Idle, Mode.Offline))
        assertEquals(Mode.Offline, state.region().mode)
        val session = state.region().session
        // The offer cancels the tap-armed end before the mode moves (EndShiftTap.yieldToWork).
        state = state.then(offer(65_000, "first"))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals("the same shift", session, state.region().session)
        assertEquals(65_000L, state.region().lastResumedAt)
        state = state.then(decline(66_000)).then(screen(67_000, Flow.Idle, Mode.Online))
        assertEquals("the decline does not move it", 65_000L, state.region().lastResumedAt)
        assertNull(state.region().pausedSince)
    }

    @Test
    fun `a pause survives a restore mid-pause and stamps at the resume`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        assertEquals(60_000L, state.region().pausedSince)
        state = restored(state)
        assertEquals("the pause survives the snapshot", 60_000L, state.region().pausedSince)
        state = wake(state.then(screen(600_000, Flow.Idle, Mode.Online)))
        assertEquals(600_000L, state.region().lastResumedAt)
        assertNull(state.region().pausedSince)
    }

    @Test
    fun `a pause survives a restore mid-grace and stamps at the return`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        state = restored(state.then(screen(600_000, Flow.Idle, Mode.Offline)))
        state = state.then(screen(601_000, Flow.Idle, Mode.Online))
        assertEquals(Mode.Online, state.region().mode)
        assertEquals(601_000L, state.region().lastResumedAt)
    }

    @Test
    fun `a pause whose end grace commits leaves nothing for the next shift`() {
        var state = AppState().then(screen(1_000, Flow.Idle, Mode.Online)).then(pause(60_000))
        state = state.then(screen(600_000, Flow.Idle, Mode.Offline))
        val end = state.region().pendingDestructive!!
        state = state.then(Observation.Timeout(
            timestamp = end.deadline, type = TimeoutType.GRACE_COMMIT, targetPlatform = platform,
            payload = ObservationPayload.GraceWake(end.wakeId.value),
        ))
        assertNull(state.region().session)
        assertNull("the pause belongs to the ended shift", state.region().pausedSince)
        assertNull(state.region().lastResumedAt)
    }

    @Test
    fun `the shift end clears the resume`() {
        var state = wake(pausedWithResumePending(600_000))
        assertEquals(600_000L, state.region().lastResumedAt)
        state = state.then(screen(700_000, Flow.SessionEnded, Mode.Offline))
        val end = state.region().pendingDestructive!!
        state = state.then(screen(end.deadline + 1, Flow.Idle, Mode.Offline))
        assertNull(state.region().session)
        assertNull("a resume belongs to its shift", state.region().lastResumedAt)
        assertNull(state.region().pausedSince)
    }

    /** A crash and restore: the state is encoded, decoded and scrubbed, as `StateManagerV2` restores it. */
    private fun restored(state: AppState): AppState =
        StateJson.decodeFromString<AppState>(StateJson.encodeToString(state)).recoveryHygiene(state.timestamp)
}
