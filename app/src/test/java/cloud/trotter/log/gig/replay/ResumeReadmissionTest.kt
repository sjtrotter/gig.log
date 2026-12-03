package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.Classified
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.RecognitionHealthMonitor
import cloud.trotter.log.gig.core.pipeline.accessibility.AccessibilityPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.accessibility.event.type.window.content_changed.ContentChangedPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.event.type.window.state_changed.StateChangedPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.event.type.window.windows_changed.WindowsChangedPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.input.AccessibilitySource
import cloud.trotter.log.gig.core.pipeline.census.SkeletonPublisher
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.core.pipeline.shadow.ShadowWorker
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.CrossPlatformRegionStepper
import cloud.trotter.log.gig.core.state.EffectMap
import cloud.trotter.log.gig.core.state.FlowRegionStepper
import cloud.trotter.log.gig.core.state.PlatformRegionStepper
import cloud.trotter.log.gig.core.state.StateMachine
import cloud.trotter.log.gig.core.state.TransitionPolicy
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.settings.GraceConfig
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * #1056: a running total first seen while Paused lands after the resume without waiting for the pill to change.
 *
 * The issue's sequence, through the REAL `AccessibilityPipeline` (its real `FrameGate` admission) and the REAL
 * [StateMachine]. Only the edges are scripted: the classifier's verdict per frame, and the accessibility sources.
 * Screen frames enter the pipeline and reach the machine only if the gate admits them; timers and notifications
 * step the machine directly, as they never pass the accessibility gate. A step's [AppEffect.ReadmitScreen] is routed
 * to the pipeline's `readmit` exactly as `SideEffectEngine` routes it (`SideEffectEngineTest` pins that branch).
 *
 * 1. @10500 the dash is Paused with $16.70 committed.
 * 2. @11000 the receipt reads $25.20: the park freezes and the resume grace arms.
 * 3. @12000 the idle pill reads $25.20: the park moves to the pill (#1055 H3).
 * 4. @19001 the grace timer confirms the resume: the park is re-based UNCONFIRMED (#1055 H1).
 * 5. The next pill frame, identical to the one at @12000, is the fresh sighting that confirms it, and the settle
 *    timer commits $25.20.
 *
 * Before #1056 the frame in step 5 was dropped by the gate and the total stayed $16.70 until the pill changed;
 * the control case keeps that shape visible.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ResumeReadmissionTest {

    private val settle = GraceConfig.SESSION_PAY_SETTLE_MS
    private val t0 = 10_000L
    private val doordash = requireNotNull(Platform.DoorDash.packageName)

    private val machine = StateMachine(
        flowStepper = FlowRegionStepper(),
        platformStepper = PlatformRegionStepper(),
        crossPlatformStepper = CrossPlatformRegionStepper(),
        transitionPolicy = TransitionPolicy(),
        effectMap = EffectMap(),
    )

    /** The production accessibility pipeline over scripted sources; [frame] pushes one screen through it. */
    private class Sensing(private val scope: TestScope, private val doordash: String) {
        private val frames = MutableSharedFlow<TreeSnapshot>(extraBufferCapacity = 16)
        private var verdict: Observation.Screen? = null
        val forwarded = mutableListOf<Observation>()
        val pipeline: AccessibilityPipeline

        init {
            val generation = RuleGeneration()
            val content = mock<ContentChangedPipeline> { on { output() } doReturn frames }
            val stateChanged = mock<StateChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
            val windows = mock<WindowsChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
            val source = mock<AccessibilitySource> { on { events } doAnswer { MutableSharedFlow() } }
            val classifier = mock<ObservationClassifier> { on { isReady } doReturn true }
            whenever(classifier.classifyFrame(any<PipelineEvent>())).doAnswer {
                Classified(requireNotNull(verdict) { "no scripted verdict for this frame" }, generation)
            }
            val preferences = object : PlatformPreferences {
                override val enabledPlatforms = MutableStateFlow(setOf(Platform.DoorDash))
                override val enabledPackages = MutableStateFlow(setOf(doordash))
                override val graceConfig = MutableStateFlow(emptyMap<Platform, GraceConfig>())
            }
            val captures = object : CaptureBus {
                override val isEnabled = false
                override fun offer(
                    captureId: String, source: String, classification: String?, platform: String,
                    envelopeJson: String, contentHash: Int?,
                ): String? = null
            }
            val stats = PipelineStats()
            pipeline = AccessibilityPipeline(
                content, stateChanged, windows, source, classifier, CaptureWriter(captures, stats), preferences, stats,
                mock<RecognitionHealthMonitor>(), mock<SkeletonPublisher>(), mock<ShadowWorker>(),
            )
            scope.backgroundScope.launch { pipeline.output().collect { forwarded += it } }
            scope.runCurrent()
        }

        /** Push one screen frame whose classification is [obs]; returns what the gate forwarded, or null. */
        fun frame(obs: Observation.Screen): Observation? {
            val before = forwarded.size
            verdict = obs
            check(frames.tryEmit(TreeSnapshot(TREE, doordash)))
            scope.runCurrent()
            return forwarded.drop(before).singleOrNull()
        }
    }

    private class Dash(var state: AppState, val routeReadmit: Boolean, val sensing: Sensing)

    private fun Dash.step(obs: Observation) {
        val t = machine.step(state, obs)
        state = t.newState
        if (routeReadmit) {
            t.effects.filterIsInstance<AppEffect.ReadmitScreen>().forEach { sensing.pipeline.readmit(it.platform) }
        }
    }

    /** A screen frame: it reaches the machine only if the real gate admits it. */
    private fun Dash.screen(obs: Observation.Screen): Boolean {
        val admitted = sensing.frame(obs) ?: return false
        step(admitted)
        return true
    }

    private fun idle(sessionPay: Double?, timestamp: Long) = Observation.Screen(
        timestamp = timestamp,
        captureId = null,
        ruleId = "doordash.screen.waiting_for_offer",
        metadata = ReplayMetadata.EMPTY,
        flow = Flow.Idle,
        modeHint = Mode.Online,
        parsed = ParsedFields.IdleFields(sessionPay = sessionPay),
        target = "waiting_for_offer",
    )

    private fun pausedIdle(timestamp: Long) = Observation.Screen(
        timestamp = timestamp,
        captureId = null,
        ruleId = "doordash.screen.pause_sheet",
        metadata = ReplayMetadata.EMPTY,
        flow = Flow.Idle,
        modeHint = Mode.Paused,
        parsed = ParsedFields.PausedFields(remainingText = "5:00", remainingMillis = 300_000L),
        target = "pause_sheet",
    )

    private fun receipt(timestamp: Long, sessionEarnings: Double) = Observation.Screen(
        timestamp = timestamp,
        captureId = null,
        ruleId = "doordash.screen.delivery_summary_expanded",
        metadata = ReplayMetadata.EMPTY,
        flow = Flow.PostTask,
        modeHint = Mode.Online,
        parsed = ParsedFields.PostTaskFields(totalPay = 0.0, sessionEarnings = sessionEarnings),
        target = "delivery_summary_expanded",
    )

    /** A DoorDash push that parses to no screen flow; it has its own gate in the notification pipeline. */
    private fun flowlessNotification(timestamp: Long) = Observation.Notification(
        timestamp = timestamp,
        captureId = null,
        ruleId = "doordash.notification.demand_nudge",
        metadata = ReplayMetadata.EMPTY,
        flow = null,
        modeHint = null,
        parsed = ParsedFields.None,
    )

    private fun timer(type: TimeoutType, timestamp: Long) = Observation.Timeout(
        timestamp = timestamp,
        type = type,
        targetPlatform = Platform.DoorDash,
    )

    private val Dash.doorDash: PlatformRegion get() = requireNotNull(state.regions.platforms[Platform.DoorDash])

    private fun Dash.earnings(): Double = doorDash.session?.runningEarnings ?: Double.NaN

    /** The receipt's total is this dash's only while it owns the job the receipt describes (#1103): fixture. */
    private fun Dash.openJob() {
        val job = Job(jobId = "job-1", offerStoreHint = emptyList(), parentOfferHash = null, startedAt = t0 - settle)
        state = state.copy(
            regions = state.regions.copy(
                platforms = state.regions.platforms + (Platform.DoorDash to doorDash.copy(activeJob = job)),
            ),
        )
    }

    /** Steps 1 to 4: returns the dash right after the timer-confirmed resume, and the resume instant. */
    private fun TestScope.pausedThenResumed(routeReadmit: Boolean): Pair<Dash, Long> {
        val dash = Dash(AppState(), routeReadmit, Sensing(this, doordash))
        assertTrue(dash.screen(idle(16.70, t0 - 2 * settle)))
        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, t0 - settle))
        assertEquals("the premise: $16.70 committed", 16.70, dash.earnings(), 0.0001)
        dash.openJob()

        assertTrue(dash.screen(pausedIdle(t0 + 500L)))
        assertEquals(Mode.Paused, dash.doorDash.mode)
        assertTrue(dash.screen(receipt(t0 + 1_000L, sessionEarnings = 25.20)))
        assertTrue("the pill's first $25.20 frame is admitted", dash.screen(idle(25.20, t0 + 2_000L)))
        assertEquals("the park moved to the pill", Flow.Idle, dash.doorDash.pendingSessionPay?.flow)

        val resumeAt = requireNotNull(dash.doorDash.pendingModeResume).deadline + 1L
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))
        assertEquals("the resume committed", Mode.Online, dash.doorDash.mode)
        assertTrue("re-based unconfirmed (#1055 H1)", requireNotNull(dash.doorDash.pendingSessionPay).unconfirmed)
        return dash to resumeAt
    }

    @Test
    fun `the unchanged pill after a confirmed resume is admitted and commits the total`() = runTest {
        val (dash, resumeAt) = pausedThenResumed(routeReadmit = true)

        assertTrue(
            "the identical pill frame is admitted once after the re-admission",
            dash.screen(idle(25.20, resumeAt + 1_000L)),
        )
        assertNotNull(dash.doorDash.pendingSessionPay)
        assertFalse("the fresh sighting confirms the park", requireNotNull(dash.doorDash.pendingSessionPay).unconfirmed)
        assertFalse("and the next identical frame dedups as before", dash.screen(idle(25.20, resumeAt + 1_500L)))

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals("$25.20 lands without a value change", 25.20, dash.earnings(), 0.0001)
        assertNull(dash.doorDash.pendingSessionPay)
    }

    @Test
    fun `a flow-less notification first after the resume does not spend the re-admission`() = runTest {
        val (dash, resumeAt) = pausedThenResumed(routeReadmit = true)

        // The push steps the machine but never passes the accessibility gate.
        dash.step(flowlessNotification(resumeAt + 200L))
        assertTrue("a push is not a sighting of the pill", requireNotNull(dash.doorDash.pendingSessionPay).unconfirmed)
        assertEquals(16.70, dash.earnings(), 0.0001)

        assertTrue("the pill is still admitted after the push", dash.screen(idle(25.20, resumeAt + 1_000L)))
        assertFalse(requireNotNull(dash.doorDash.pendingSessionPay).unconfirmed)

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals(25.20, dash.earnings(), 0.0001)
    }

    @Test
    fun `without the re-admission the gate drops the pill and the total stays stale - the control`() = runTest {
        val (dash, resumeAt) = pausedThenResumed(routeReadmit = false)

        assertFalse("the pre-#1056 shape: the identical pill is dropped", dash.screen(idle(25.20, resumeAt + 1_000L)))

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals("the unconfirmed park is dropped; $16.70 stays", 16.70, dash.earnings(), 0.0001)
        assertNull(dash.doorDash.pendingSessionPay)
    }

    private companion object {
        val TREE = UiNode(viewIdResourceName = "pill").restoreParents()
    }
}
