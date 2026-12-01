package cloud.trotter.log.gig.core.pipeline.accessibility

import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.Classified
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.RecognitionHealthMonitor
import cloud.trotter.log.gig.core.pipeline.accessibility.event.type.window.content_changed.ContentChangedPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.event.type.window.state_changed.StateChangedPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.event.type.window.windows_changed.WindowsChangedPipeline
import cloud.trotter.log.gig.core.pipeline.accessibility.input.AccessibilitySource
import cloud.trotter.log.gig.core.pipeline.census.SkeletonPublisher
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.core.pipeline.shadow.ShadowWorker
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.settings.GraceConfig
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * #1722: once `FrameGate`'s shared 200-frame UNKNOWN cap is spent (here by one busy platform), another platform's new
 * UNKNOWN screen is still saved to disk, through the census-ineligible path. That frame reaches no health sample,
 * shadow worker, census publish or census boundary read, and the forwarded stream and the `dupSuppressed` /
 * `unknownDropped` counters equal those of the same input with captures off (the pre-#1722 diagnostic stream).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnknownCaptureAfterDiagnosticCapTest {
    private val doordash = requireNotNull(Platform.DoorDash.packageName)
    private val uber = requireNotNull(Platform.Uber.packageName)
    private val generation = RuleGeneration()

    private class RecordingBus(override val isEnabled: Boolean) : CaptureBus {
        val admitted = mutableListOf<String>()
        val diskOnly = mutableListOf<String>()
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String { admitted += platform; return captureId }

        override fun offerDiskOnly(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String { diskOnly += platform; return captureId }
    }

    private class Run(
        val forwarded: List<String?>,
        val dupSuppressed: Long,
        val unknownDropped: Long,
        val healthSamples: Int,
        val shadowOffers: Int,
        val publishes: Int,
        val boundaryReads: Int,
        val bus: RecordingBus,
    )

    /** One distinct, text-free layout per id (the view id changes `stableHash`). */
    private fun tree(id: String) = UiNode(viewIdResourceName = id, children = listOf(UiNode(text = "row"))).restoreParents()

    private fun observation(id: String) = Observation.Screen(
        timestamp = 1_000L, captureId = null,
        ruleId = "doordash.screen.$id".takeIf { id.startsWith("live") },
        metadata = ReplayMetadata.EMPTY, flow = null, modeHint = null, parsed = ParsedFields.None,
        target = if (id.startsWith("live")) id else UNKNOWN_TARGET,
    )

    private val frames: List<Pair<String, String>> =
        (1..200).map { "dd_unknown_$it" to doordash } + // spends FrameGate's shared cap
            listOf(
                "live_a" to doordash,
                "uber_new_layout" to uber, // refused by the spent gate
                "dd_unknown_201" to doordash, // refused too: same platform as the flood, under its own disk cap
                "uber_new_layout" to uber, // a repeat: the disk limit dedups it
                "live_b" to doordash,
            )

    private fun TestScope.replay(capturesOn: Boolean): Run {
        val content = mock<ContentChangedPipeline> {
            on { output() } doAnswer { flowOf(*frames.map { (id, pkg) -> TreeSnapshot(tree(id), pkg) }.toTypedArray()) }
        }
        val state = mock<StateChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
        val windows = mock<WindowsChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
        val source = mock<AccessibilitySource> { on { events } doAnswer { MutableSharedFlow() } }
        val classifier = mock<ObservationClassifier> { on { isReady } doReturn true }
        whenever(classifier.classifyFrame(any<PipelineEvent>())).doAnswer { invocation ->
            val event = invocation.arguments[0] as PipelineEvent.Screen
            Classified(observation(event.tree.viewIdResourceName!!), generation)
        }
        val preferences = object : PlatformPreferences {
            override val enabledPlatforms = MutableStateFlow(setOf(Platform.DoorDash, Platform.Uber))
            override val enabledPackages = MutableStateFlow(setOf(doordash, uber))
            override val graceConfig = MutableStateFlow(emptyMap<Platform, GraceConfig>())
        }
        val bus = RecordingBus(isEnabled = capturesOn)
        val stats = PipelineStats()
        val health = mock<RecognitionHealthMonitor>()
        val publisher = mock<SkeletonPublisher>()
        val worker = mock<ShadowWorker>()
        val pipeline = AccessibilityPipeline(
            content, state, windows, source, classifier, CaptureWriter(bus, stats), preferences, stats,
            health, publisher, worker,
        )
        val forwarded = mutableListOf<String?>()
        backgroundScope.launch { pipeline.output().collect { forwarded += (it as Observation.FlowObservation).target } }
        runCurrent()
        return Run(
            forwarded = forwarded,
            dupSuppressed = stats.suppressedDuplicateCount,
            unknownDropped = stats.droppedUnknownCount,
            healthSamples = calls(health, "onScreenAdmitted"),
            shadowOffers = calls(worker, "offer"),
            publishes = calls(publisher, "publish"),
            boundaryReads = calls(publisher, "clearBoundary"),
            bus = bus,
        )
    }

    private fun calls(mock: Any, method: String) = mockingDetails(mock).invocations.count { it.method.name == method }

    @Test fun `another platform's new screen is saved after the shared diagnostic cap is spent`() = runTest {
        val on = replay(capturesOn = true)
        assertEquals("the uber layout went to the census-ineligible disk path, once", listOf("uber"), on.bus.diskOnly.filter { it == "uber" })
        assertEquals("the flood's own refused new layout is also saved under its own cap", 1, on.bus.diskOnly.count { it == "doordash" })
        assertEquals("only gate-admitted frames reach the census-eligible offer", 202, on.bus.admitted.size)
    }

    @Test fun `the diagnostic stream is identical to the same input with captures off`() = runTest {
        val on = replay(capturesOn = true)
        val off = replay(capturesOn = false)
        assertEquals(listOf("live_a", "live_b"), off.forwarded)
        assertEquals(off.forwarded, on.forwarded)
        assertEquals(off.dupSuppressed, on.dupSuppressed)
        assertEquals(off.unknownDropped, on.unknownDropped)
        assertEquals(3L, on.dupSuppressed)
        assertEquals(200L, on.unknownDropped)
        assertEquals(off.healthSamples, on.healthSamples)
        assertEquals(202, on.healthSamples)
        assertEquals(off.shadowOffers, on.shadowOffers)
        assertEquals(202, on.shadowOffers)
        assertEquals(off.publishes, on.publishes)
        assertEquals(202, on.publishes)
        assertEquals(off.boundaryReads, on.boundaryReads)
        assertEquals(202, on.boundaryReads)
        assertEquals("captures off: nothing written", 0, off.bus.admitted.size + off.bus.diskOnly.size)
    }
}
