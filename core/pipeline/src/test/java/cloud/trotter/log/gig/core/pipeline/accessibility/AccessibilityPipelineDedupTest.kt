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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class AccessibilityPipelineDedupTest {

    private fun primaryActionButton(): UiNode = UiNode(
        viewIdResourceName = "com.doordash.driverapp:id/primary_action_button",
        className = "android.widget.Button",
        isClickable = true,
    )

    private fun otherButton(): UiNode = UiNode(
        viewIdResourceName = "com.doordash.driverapp:id/secondary_action_button",
        className = "android.widget.Button",
        isClickable = true,
    )

    @Test
    fun `same node and same screen produces same hash`() {
        val a = clickDedupHash(primaryActionButton(), "offer_popup_confirm_decline")
        val b = clickDedupHash(primaryActionButton(), "offer_popup_confirm_decline")
        assertEquals(a, b)
    }

    @Test
    fun `same node on different screens produces different hash`() {
        // The bug this fix addresses: a primary_action_button tapped on
        // pickup_pre_arrival ("Arrived at store") and again on
        // offer_popup_confirm_decline ("Decline offer") must not collide.
        val onPickup = clickDedupHash(primaryActionButton(), "pickup_pre_arrival")
        val onConfirmDecline = clickDedupHash(primaryActionButton(), "offer_popup_confirm_decline")
        assertNotEquals(onPickup, onConfirmDecline)
    }

    @Test
    fun `same node with null screen on both produces same hash`() {
        val a = clickDedupHash(primaryActionButton(), null)
        val b = clickDedupHash(primaryActionButton(), null)
        assertEquals(a, b)
    }

    @Test
    fun `different nodes on same screen produce different hash`() {
        val primary = clickDedupHash(primaryActionButton(), "offer_popup")
        val other = clickDedupHash(otherButton(), "offer_popup")
        assertNotEquals(primary, other)
    }

    private class RecordingBus : CaptureBus {
        override val isEnabled = true
        val admittedHashes = mutableListOf<Int?>()
        var diskOnly = 0
        override fun offer(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String { admittedHashes += contentHash; return captureId }

        override fun offerDiskOnly(
            captureId: String, source: String, classification: String?, platform: String,
            envelopeJson: String, contentHash: Int?,
        ): String { diskOnly++; return captureId }
    }

    /**
     * #1342: after the drawer is admitted, main-window surfaces no rule recognizes are UNKNOWN, so each distinct one
     * is captured and published to the census instead of being deduped as the drawer. A repeat of one of them, and
     * the unchanged drawer after them, are still suppressed.
     */
    @Test
    fun `distinct unrecognized surfaces after the drawer each reach capture and the census`() = runTest {
        val doordash = requireNotNull(Platform.DoorDash.packageName)
        val drawer = "side_nav_drawer"
        val frames = listOf(drawer, drawer, "pause_offers_sheet", "shopping_list_sheet", "pause_offers_sheet", drawer)
        fun tree(id: String) = UiNode(viewIdResourceName = id, children = listOf(UiNode(text = "row"))).restoreParents()
        val content = mock<ContentChangedPipeline> {
            on { output() } doAnswer { flowOf(*frames.map { TreeSnapshot(tree(it), doordash) }.toTypedArray()) }
        }
        val state = mock<StateChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
        val windows = mock<WindowsChangedPipeline> { on { output() } doAnswer { emptyFlow() } }
        val source = mock<AccessibilitySource> { on { events } doAnswer { MutableSharedFlow() } }
        val classifier = mock<ObservationClassifier> { on { isReady } doReturn true }
        val generation = RuleGeneration()
        whenever(classifier.classifyFrame(any<PipelineEvent>())).doAnswer { invocation ->
            val recognized = (invocation.arguments[0] as PipelineEvent.Screen).tree.viewIdResourceName == drawer
            Classified(
                Observation.Screen(
                    timestamp = 1_000L, captureId = null,
                    ruleId = "doordash.screen.$drawer".takeIf { recognized },
                    metadata = ReplayMetadata.EMPTY, flow = null, modeHint = null, parsed = ParsedFields.None,
                    target = if (recognized) drawer else UNKNOWN_TARGET,
                ),
                generation,
            )
        }
        val preferences = object : PlatformPreferences {
            override val enabledPlatforms = MutableStateFlow(setOf(Platform.DoorDash))
            override val enabledPackages = MutableStateFlow(setOf(doordash))
            override val graceConfig = MutableStateFlow(emptyMap<Platform, GraceConfig>())
        }
        val bus = RecordingBus()
        val stats = PipelineStats()
        val publisher = mock<SkeletonPublisher>()
        val pipeline = AccessibilityPipeline(
            content, state, windows, source, classifier, CaptureWriter(bus, stats), preferences, stats,
            mock<RecognitionHealthMonitor>(), publisher, mock<ShadowWorker>(),
        )
        val forwarded = mutableListOf<String?>()
        backgroundScope.launch { pipeline.output().collect { forwarded += (it as Observation.FlowObservation).target } }
        runCurrent()

        assertEquals("only the drawer reaches the state machine, once", listOf(drawer), forwarded)
        assertEquals("the drawer and both new surfaces are captured, each once", 3, bus.admittedHashes.toSet().size)
        assertEquals(3, bus.admittedHashes.size)
        assertEquals(
            "each admitted screen is published to the census",
            3,
            mockingDetails(publisher).invocations.count { it.method.name == "publish" },
        )
        assertEquals("the repeated drawer, the repeated surface and the drawer after them", 3L, stats.suppressedDuplicateCount)
        assertEquals("an already-captured surface is not saved again", 0, bus.diskOnly)
    }
}
