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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * #1056: a running total first seen while Paused lands after the resume without waiting for the pill to change.
 *
 * The issue's sequence, through the REAL `AccessibilityPipeline` (its real `FrameGate` admission) and the REAL
 * [StateMachine]. Only the edges are scripted: the classifier's verdict per frame, and the accessibility sources.
 * Screen frames enter the pipeline and reach the machine only if the gate admits them; timers and notifications
 * step the machine directly, as they never pass the accessibility gate. A step's [AppEffect.ReadmitScreen] goes to
 * the pipeline's `readmit` as `SideEffectEngine` routes it (`SideEffectEngineTest` pins that branch), either at once
 * or held back to model a busy engine queue. `readmit` marks the gate and asks the source for a re-read of the
 * window (`requestResample`); here that re-read is the window's current classification. The pipeline's clock is
 * scripted: it stamps each tree when it is read (its acquisition time), which may be earlier than the scripted
 * observation timestamp (when it was classified).
 *
 * 1. @10500 the dash is Paused with $16.70 committed.
 * 2. @11000 the receipt reads $25.20: the park freezes and the resume grace arms.
 * 3. @12000 the idle pill reads $25.20: the park moves to the pill (#1055 H3).
 * 4. @19001 the grace timer confirms the resume: the park is re-based UNCONFIRMED (#1055 H1).
 * 5. The re-read of the unchanged pill is the fresh sighting that confirms it, and the settle timer commits $25.20.
 *
 * Before #1056 the pill was dropped by the gate and the total stayed $16.70 until it changed; the control keeps
 * that shape visible.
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

    /** How a step's [AppEffect.ReadmitScreen] reaches the pipeline. */
    private enum class Engine { PROMPT, DELAYED, NONE }

    /**
     * The pipeline's clock: the next scripted readings in call order, else [now]. In the pipeline it is read for the
     * readmission mark and for each tree's acquisition stamp, and nowhere else.
     */
    private class ScriptedClock : Clock() {
        var now = 0L
        val readings = ArrayDeque<Long>()
        override fun millis(): Long = readings.removeFirstOrNull() ?: now
        override fun instant(): Instant = Instant.ofEpochMilli(millis())
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    /** The production accessibility pipeline over scripted sources. */
    private class Sensing(private val scope: TestScope, private val doordash: String) {
        private val frames = MutableSharedFlow<TreeSnapshot>(extraBufferCapacity = 16)
        private val verdicts = ArrayDeque<Observation.Screen>()
        private val forwarded = mutableListOf<Observation>()
        private var drained = 0
        val clock = ScriptedClock()

        /** What a re-read of the window classifies as right now; null = nothing readable. */
        var window: Observation.Screen? = null
        val pipeline: AccessibilityPipeline

        init {
            val generation = RuleGeneration()
            val content = mock<ContentChangedPipeline> { on { output() } doReturn frames }
            val stateChanged = mock<StateChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
            val windows = mock<WindowsChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
            val source = mock<AccessibilitySource> { on { events } doAnswer { MutableSharedFlow() } }
            // The real one emits a window-state envelope that the state-changed path re-reads (pinned in
            // `AccessibilitySourceResampleTest`); here the re-read is the window's current verdict.
            doAnswer { call -> window?.let { push(it, resampleAfter = call.getArgument<Long>(0)) }; Unit }
                .whenever(source).requestResample(any())
            val classifier = mock<ObservationClassifier> { on { isReady } doReturn true }
            whenever(classifier.classifyFrame(any<PipelineEvent>())).doAnswer {
                Classified(requireNotNull(verdicts.removeFirstOrNull()) { "no scripted verdict for this frame" }, generation)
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
                mock<RecognitionHealthMonitor>(), mock<SkeletonPublisher>(), mock<ShadowWorker>(), clock,
            )
            scope.backgroundScope.launch { pipeline.output().collect { forwarded += it } }
            scope.runCurrent()
        }

        /**
         * Queue one screen frame classified as [obs]; it is processed on the next [drain]. Unless readings are
         * scripted, its tree is stamped as read at [Observation.Screen.timestamp]. A frame with [resampleAfter]
         * carries the trigger `StateChangedPipeline` gives the app's own re-read for a resume at that instant.
         */
        fun push(obs: Observation.Screen, resampleAfter: Long? = null) {
            verdicts.addLast(obs)
            clock.now = obs.timestamp
            val trigger = resampleAfter?.let {
                TreeSnapshot.Trigger(
                    TreeSnapshot.Trigger.Reason.RESAMPLE, changeTypes = 0, coalescedEvents = 1, spanMs = 0L,
                    resampleAfter = it,
                )
            }
            check(frames.tryEmit(TreeSnapshot(tree = TREE, packageName = doordash, trigger = trigger)))
        }

        /** Run the pipeline and return what the gate forwarded since the last drain. */
        fun drain(): List<Observation> {
            scope.runCurrent()
            return forwarded.drop(drained).also { drained = forwarded.size }
        }
    }

    private inner class Dash(scope: TestScope, val engine: Engine) {
        var state = AppState()
        val sensing = Sensing(scope, doordash)
        private val held = mutableListOf<AppEffect.ReadmitScreen>()

        /** Every observation stepped, with whether the park was unconfirmed after it (null = no park). */
        val trail = mutableListOf<Pair<Observation, Boolean?>>()

        fun step(obs: Observation) {
            val t = machine.step(state, obs)
            state = t.newState
            trail += obs to state.regions.platforms[Platform.DoorDash]?.pendingSessionPay?.unconfirmed
            val readmits = t.effects.filterIsInstance<AppEffect.ReadmitScreen>()
            when (engine) {
                Engine.PROMPT -> readmit(readmits)
                Engine.DELAYED -> held += readmits
                Engine.NONE -> Unit
            }
        }

        /** The held-back readmissions finally run on the engine's worker. */
        fun flushEngine() {
            val due = held.toList()
            held.clear()
            readmit(due)
        }

        private fun readmit(effects: List<AppEffect.ReadmitScreen>) {
            effects.forEach { sensing.pipeline.readmit(it.platform, it.after) }
            if (effects.isNotEmpty()) admitted()
        }

        /** Feed what the gate forwarded to the machine; true when anything was. */
        private fun admitted(): Boolean {
            val out = sensing.drain()
            out.forEach(::step)
            return out.isNotEmpty()
        }

        /** A screen frame: it reaches the machine only if the real gate admits it. */
        fun screen(obs: Observation.Screen): Boolean {
            sensing.window = obs
            sensing.push(obs)
            return admitted()
        }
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

    private fun Dash.unconfirmed(): Boolean = requireNotNull(doorDash.pendingSessionPay).unconfirmed

    /** The receipt's total is this dash's only while it owns the job the receipt describes (#1103): fixture. */
    private fun Dash.openJob() {
        val job = Job(jobId = "job-1", offerStoreHint = emptyList(), parentOfferHash = null, startedAt = t0 - settle)
        state = state.copy(
            regions = state.regions.copy(
                platforms = state.regions.platforms + (Platform.DoorDash to doorDash.copy(activeJob = job)),
            ),
        )
    }

    /** Steps 1 to 3: the dash paused with $25.20 parked on the pill; returns it and the resume instant. */
    private fun TestScope.pausedOnThePill(engine: Engine): Pair<Dash, Long> {
        val dash = Dash(this, engine)
        assertTrue(dash.screen(idle(16.70, t0 - 2 * settle)))
        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, t0 - settle))
        assertEquals("the premise: $16.70 committed", 16.70, dash.earnings(), 0.0001)
        dash.openJob()

        assertTrue(dash.screen(pausedIdle(t0 + 500L)))
        assertEquals(Mode.Paused, dash.doorDash.mode)
        assertTrue(dash.screen(receipt(t0 + 1_000L, sessionEarnings = 25.20)))
        assertTrue("the pill's first $25.20 frame is admitted", dash.screen(idle(25.20, t0 + 2_000L)))
        assertEquals("the park moved to the pill", Flow.Idle, dash.doorDash.pendingSessionPay?.flow)
        return dash to requireNotNull(dash.doorDash.pendingModeResume).deadline + 1L
    }

    @Test
    fun `the resume re-reads the unchanged pill and the total commits`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.PROMPT)
        // The pill is still on screen; a re-read after the resume classifies it at that moment.
        dash.sensing.window = idle(25.20, resumeAt + 100L)

        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))
        assertEquals("the resume committed", Mode.Online, dash.doorDash.mode)
        assertFalse("the re-read pill confirms the re-based park", dash.unconfirmed())
        assertFalse("and the next identical frame dedups as before", dash.screen(idle(25.20, resumeAt + 1_500L)))

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals("$25.20 lands without a value change", 25.20, dash.earnings(), 0.0001)
        assertNull(dash.doorDash.pendingSessionPay)
    }

    @Test
    fun `a busy engine - the identical frame dropped before the readmission is recovered by the re-read`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.DELAYED)
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))
        assertTrue("re-based unconfirmed (#1055 H1)", dash.unconfirmed())

        // Sensing runs on while the readmission waits in the queue: the next pill frame is dropped as before.
        assertFalse("dropped before the readmission runs", dash.screen(idle(25.20, resumeAt + 200L)))
        assertTrue(dash.unconfirmed())

        // The screen is static, so no further event comes. The queued readmission marks the gate and re-reads.
        dash.sensing.window = idle(25.20, resumeAt + 400L)
        dash.flushEngine()
        assertFalse("the re-read is admitted and confirms", dash.unconfirmed())

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals(25.20, dash.earnings(), 0.0001)
    }

    @Test
    fun `a flow-less notification first after the resume does not spend the re-admission`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.DELAYED)
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))

        // The push steps the machine but never passes the accessibility gate.
        dash.step(flowlessNotification(resumeAt + 200L))
        assertTrue("a push is not a sighting of the pill", dash.unconfirmed())
        assertEquals(16.70, dash.earnings(), 0.0001)

        dash.sensing.window = idle(25.20, resumeAt + 400L)
        dash.flushEngine()
        assertFalse("the pill is still re-read and admitted after the push", dash.unconfirmed())

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals(25.20, dash.earnings(), 0.0001)
    }

    @Test
    fun `a stale identical frame reaching the gate after the mark does not spend the re-admission`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.DELAYED)
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))

        // A pill read before the resume is still in the stream when the readmission runs.
        dash.sensing.push(idle(25.20, resumeAt + 300L))
        dash.sensing.window = idle(25.20, resumeAt + 500L)
        // Clock readings in call order: the stale tree's read, then the fresh re-read.
        dash.sensing.clock.readings += listOf(resumeAt - 200L, resumeAt + 450L)
        dash.flushEngine()

        val pills = dash.trail.map { it.first }.filter { it.timestamp > resumeAt && it is Observation.Screen }
        assertEquals("only the fresh re-read reached the machine", listOf(resumeAt + 500L), pills.map { it.timestamp })
        assertFalse("and it confirms the park", dash.unconfirmed())

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals(25.20, dash.earnings(), 0.0001)
    }

    @Test
    fun `mark, since and a stale read on one instant - the stale frame cannot spend it and the re-read commits`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.DELAYED)
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))
        assertEquals("since is the resume instant", resumeAt, requireNotNull(dash.doorDash.pendingSessionPay).since)

        // A pill read AT the resume instant is still in the stream when the readmission (marked at that same
        // instant) runs, and the clock has not moved when the re-read is taken.
        dash.sensing.push(idle(25.20, resumeAt + 300L))
        dash.sensing.window = idle(25.20, resumeAt + 500L)
        dash.sensing.clock.readings += listOf(resumeAt, resumeAt)
        dash.flushEngine()

        val reached = dash.trail.map { it.first }.filterIsInstance<Observation.Screen>().filter { it.timestamp > resumeAt }
        assertEquals("the stale frame was refused at the gate; only the re-read reached the machine", 1, reached.size)
        assertEquals("the re-read is stamped past the mark", resumeAt + 1, reached.single().acquiredAt)
        assertFalse("and it confirms the park", dash.unconfirmed())

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals(25.20, dash.earnings(), 0.0001)
    }

    @Test
    fun `overlapping requests - an older re-read stamped after a newer readmit stays below the newer mark`() = runTest {
        val sensing = Sensing(this, doordash)
        sensing.push(idle(25.20, 1_000L))
        assertEquals("the pill is admitted once", 1, sensing.drain().size)

        // Two resumes in a row, at 5000 and then 6000, before either re-read has been processed. The older re-read's
        // tree is read at 5500 (before the newer resume) but stamped after the newer readmit ran.
        sensing.window = idle(25.20, 5_010L)
        sensing.pipeline.readmit(Platform.DoorDash, after = 5_000L)
        sensing.window = idle(25.20, 6_010L)
        sensing.pipeline.readmit(Platform.DoorDash, after = 6_000L)
        sensing.clock.readings += listOf(5_500L, 6_000L)

        val admitted = sensing.drain().filterIsInstance<Observation.Screen>()
        assertEquals("only the newer re-read is admitted", listOf(6_010L), admitted.map { it.timestamp })
        assertEquals("lifted to its own after + 1", 6_001L, admitted.single().acquiredAt)
    }

    @Test
    fun `a tree read before the resume and classified after it does not confirm the park`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.DELAYED)
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))

        // The same figure on the same surface, but a different identity (the zone line rendered), so the gate
        // admits it on its own. It was read before the resume and classified after it.
        val zoned = idle(25.20, resumeAt + 300L).let {
            it.copy(parsed = (it.parsed as ParsedFields.IdleFields).copy(zoneName = "zone"))
        }
        dash.sensing.push(zoned)
        dash.sensing.window = zoned.copy(timestamp = resumeAt + 500L)
        dash.sensing.clock.readings += listOf(resumeAt - 200L, resumeAt + 450L)
        dash.flushEngine()

        val afterResume = dash.trail.filter { it.first is Observation.Screen && it.first.timestamp > resumeAt }
        assertEquals("both frames reached the machine", 2, afterResume.size)
        assertEquals("the pre-resume read left the park unconfirmed", true, afterResume[0].second)
        assertEquals("the re-read confirmed it", false, afterResume[1].second)

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals(25.20, dash.earnings(), 0.0001)
    }

    @Test
    fun `without the re-admission the gate drops the pill and the total stays stale - the control`() = runTest {
        val (dash, resumeAt) = pausedOnThePill(Engine.NONE)
        dash.step(timer(TimeoutType.MODE_RESUME_COMMIT, resumeAt))

        assertFalse("the pre-#1056 shape: the identical pill is dropped", dash.screen(idle(25.20, resumeAt + 1_000L)))

        dash.step(timer(TimeoutType.SESSION_PAY_SETTLE, resumeAt + settle))
        assertEquals("the unconfirmed park is dropped; $16.70 stays", 16.70, dash.earnings(), 0.0001)
        assertNull(dash.doorDash.pendingSessionPay)
    }

    private companion object {
        val TREE = UiNode(viewIdResourceName = "pill").restoreParents()
    }
}
