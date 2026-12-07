package cloud.trotter.log.gig.core.pipeline.notification

import android.app.Notification
import android.os.Process
import android.service.notification.StatusBarNotification
import cloud.trotter.log.gig.core.pipeline.census.SkeletonPublisher
import cloud.trotter.log.gig.domain.capture.CensusSink
import cloud.trotter.log.gig.domain.capture.NoOpCensusEnvelopeSink
import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.rules.JsonRuleInterpreter
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.core.pipeline.rules.ScreenRedactionSource
import cloud.trotter.log.gig.core.pipeline.notification.input.NotificationSource
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import cloud.trotter.log.gig.core.pipeline.PlatformAppVersions

/**
 * #599 adversarial F2 — pins the PIPELINE ORDERING the sensitive block rests
 * on: a sensitive-classified notification must die at the shared content gate
 * BEFORE [CaptureWriter] and before being forwarded. The classification and
 * gate behaviors are unit-tested elsewhere; this test exists so a refactor
 * that reorders `NotificationPipeline.output()` (capture above the gate)
 * cannot go green. Runs the REAL pipeline against the PRODUCTION rulesets.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationPipelineSensitiveOrderingTest {

    private val censusSink: CensusSink = mock { on { isEnabled } doReturn true }
    private val captureBus: CaptureBus = mock { on { isEnabled } doReturn true }
    private val platformPrefs: PlatformPreferences = mock {
        on { enabledPlatforms } doReturn MutableStateFlow(setOf(Platform.DoorDash, Platform.Uber))
        on { enabledPackages } doReturn MutableStateFlow(Platform.watchedPackages)
    }
    private val classifier = ObservationClassifier(
        mock<JsonRuleInterpreter> {
            on { generation } doReturn RuleGeneration(notifications = TestRulesetFactory.notificationRuleset)
            on { isLoaded } doReturn true
        },
        mock<ReplayMetadataProvider> { on { current() } doReturn ReplayMetadata.EMPTY },
        PlatformAppVersions.NONE,
    )
    private val source = NotificationSource()
    private val pipeline = NotificationPipeline(
        source = source,
        filter = NotificationFilter(platformPrefs),
        classifier = classifier,
        captureWriter = CaptureWriter(captureBus, PipelineStats()),
        platformPreferences = platformPrefs,
        stats = PipelineStats(),
        skeletonPublisher = SkeletonPublisher(censusSink, PipelineStats(), NoOpCensusEnvelopeSink),
    )

    private fun sbn(channelId: String, title: String, text: String, platform: Platform = Platform.DoorDash): StatusBarNotification {
        val n = Notification.Builder(RuntimeEnvironment.getApplication(), channelId)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        val packageName = requireNotNull(platform.packageName)
        @Suppress("DEPRECATION")
        return StatusBarNotification(
            packageName, packageName,
            1, null, 0, 0, 0, n, Process.myUserHandle(), System.currentTimeMillis(),
        )
    }

    @Test
    fun `sensitive balance notification never reaches the capture bus or the output flow`() = runTest {
        whenever(captureBus.offer(any(), any(), anyOrNull(), any(), any(), anyOrNull()))
            .thenReturn("cap-1")
        val forwarded = mutableListOf<Observation.Notification>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pipeline.output().collect { forwarded += it } }
        advanceUntilIdle()

        // The pledge-blocked banking notification (synthetic text/amount).
        source.emit(
            sbn(
                channelId = "dasher-notification-messages",
                title = "You're building momentum!",
                text = "Your DoorDash Crimson Savings Jar balance is now \$12.34",
            )
        )
        advanceUntilIdle()

        verify(captureBus, never()).offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())
        assertTrue("sensitive notification must not be forwarded", forwarded.isEmpty())
        verify(censusSink, never()).offer(any())

        // CONTROL — the harness actually flows: a benign new-order notification
        // is captured AND forwarded (proves the empty assertions above are not
        // an artifact of a dead pipeline).
        source.emit(
            sbn(
                channelId = "dasher-notification-channel-new-order-v2",
                title = "New Delivery!",
                text = "New order: go to Chipotle",
            )
        )
        advanceUntilIdle()

        verify(captureBus, times(1)).offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())
        assertEquals(1, forwarded.size)
        assertEquals("new_order", forwarded.single().target)
        verify(censusSink, never()).offer(any())
        job.cancel()
    }
    @Test fun `noise notification never reaches capture census or output`() = runTest {
        val forwarded = mutableListOf<Observation.Notification>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pipeline.output().collect { forwarded += it } }
        source.emit(sbn("synthetic-status", "You are currently online", "", Platform.Uber))
        advanceUntilIdle()
        verify(captureBus, never()).offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())
        verify(censusSink, never()).offer(any())
        assertTrue(forwarded.isEmpty())
    }

    /** #1714: a notification already showing when the listener connects passes the same gates and is never relayed. */
    @Test fun `already showing sensitive notification never reaches capture census or output`() = runTest {
        whenever(captureBus.offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())).thenReturn("cap-1")
        val forwarded = mutableListOf<Observation.Notification>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pipeline.output().collect { forwarded += it } }

        source.emitAlreadyShowing(
            sbn(
                channelId = "dasher-notification-messages",
                title = "You're building momentum!",
                text = "Your DoorDash Crimson Savings Jar balance is now \$12.34",
            )
        )
        advanceUntilIdle()

        verify(captureBus, never()).offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())
        verify(censusSink, never()).offer(any())
        assertTrue(forwarded.isEmpty())

        // CONTROL: an already-showing offer push is classified and captured, and still not relayed.
        source.emitAlreadyShowing(
            sbn(
                channelId = "dasher-notification-channel-new-order-v2",
                title = "New Delivery!",
                text = "New order: go to Chipotle",
            )
        )
        advanceUntilIdle()

        verify(captureBus, times(1)).offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())
        assertTrue("an already-showing notification is never relayed", forwarded.isEmpty())
    }

}
