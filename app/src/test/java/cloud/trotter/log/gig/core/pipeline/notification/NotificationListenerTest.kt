package cloud.trotter.log.gig.core.pipeline.notification

import android.app.Notification
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.PlatformAppVersions
import cloud.trotter.log.gig.core.pipeline.census.SkeletonPublisher
import cloud.trotter.log.gig.core.pipeline.notification.input.NotificationIntake
import cloud.trotter.log.gig.core.pipeline.notification.input.NotificationPost
import cloud.trotter.log.gig.core.pipeline.notification.input.NotificationSource
import cloud.trotter.log.gig.core.pipeline.rules.JsonRuleInterpreter
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.CensusSink
import cloud.trotter.log.gig.domain.capture.NoOpCensusEnvelopeSink
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * #1714: the listener's intake ([NotificationIntake]). A notification already showing when the listener connects, or
 * when its platform is enabled, is classified once and never relayed to the state machine; a live post is relayed;
 * a removal is logged with its reason and no text. Runs the real classifier on the production rulesets.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationListenerTest {

    private class Harness(scope: CoroutineScope, rulesReady: Boolean, enabled: Set<String>) {
        val rulesLive = MutableStateFlow(rulesReady)
        val packages = MutableStateFlow(enabled)
        val prefs: PlatformPreferences = mock {
            on { enabledPlatforms } doReturn MutableStateFlow(setOf(Platform.DoorDash, Platform.Uber))
            on { enabledPackages } doReturn packages
        }
        val captureBus: CaptureBus = mock { on { isEnabled } doReturn true }
        private val interpreter: JsonRuleInterpreter = mock {
            on { generation } doReturn RuleGeneration(notifications = TestRulesetFactory.notificationRuleset)
            on { isLoaded } doAnswer { rulesLive.value }
            on { loaded } doReturn rulesLive
        }
        private val stats = PipelineStats()
        val source = NotificationSource()
        private val classifier = ObservationClassifier(
            interpreter,
            mock<ReplayMetadataProvider> { on { current() } doReturn ReplayMetadata.EMPTY },
            PlatformAppVersions.NONE,
        )
        val pipeline = NotificationPipeline(
            source = source,
            filter = NotificationFilter(prefs),
            classifier = classifier,
            captureWriter = CaptureWriter(captureBus, stats),
            platformPreferences = prefs,
            stats = stats,
            skeletonPublisher = SkeletonPublisher(mock<CensusSink> { on { isEnabled } doReturn false }, stats, NoOpCensusEnvelopeSink),
        )
        val intake = NotificationIntake(source, classifier, prefs, scope)

        init {
            whenever(captureBus.offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())).thenReturn("cap")
        }
    }

    private fun TestScope.harness(rulesReady: Boolean = true, enabled: Set<String> = setOf(DOORDASH)) =
        Harness(backgroundScope, rulesReady, enabled)

    private fun TestScope.forwardedBy(h: Harness): List<Observation.Notification> {
        val forwarded = mutableListOf<Observation.Notification>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.pipeline.output().collect { forwarded += it } }
        return forwarded
    }

    private fun TestScope.postsTo(h: Harness): List<NotificationPost> {
        val posts = mutableListOf<NotificationPost>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.source.events.collect { posts += it } }
        return posts
    }

    private fun captures(h: Harness, n: Int) =
        verify(h.captureBus, times(n)).offer(any(), any(), anyOrNull(), any(), any(), anyOrNull())

    private fun content(title: String, text: String, ongoing: Boolean = false): Notification =
        Notification.Builder(RuntimeEnvironment.getApplication(), NEW_ORDER_CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(ongoing)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()

    private fun post(
        id: Int,
        postTime: Long,
        text: String = "New order: go to Chipotle",
        title: String = "New Delivery!",
        tag: String? = null,
        ongoing: Boolean = false,
        pkg: String = DOORDASH,
    ): StatusBarNotification {
        @Suppress("DEPRECATION")
        return StatusBarNotification(
            pkg, pkg, id, tag, 0, 0, 0, content(title, text, ongoing), Process.myUserHandle(), postTime,
        )
    }

    private class Lines : Timber.Tree() {
        val lines = mutableListOf<Pair<Int, String>>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += priority to "$tag $message"
        }
    }

    private val log = Lines().also { Timber.plant(it) }

    @After fun uproot() = Timber.uproot(log)

    @Test
    fun connectSeedsExistingNotificationOnce() = runTest {
        val h = harness()
        val forwarded = forwardedBy(h)
        val shown = post(id = 1, postTime = T0)
        val racing = post(id = 2, postTime = T0 + 1, text = "New order: go to Panera")

        h.intake.onConnected { arrayOf(shown, racing) }
        // The live callback for a post made as the listener connected lands before the connect's read.
        h.intake.onPosted(racing)
        runCurrent()

        captures(h, 2)
        assertEquals("only the live post is relayed", listOf(T0 + 1), forwarded.map { it.timestamp })
        assertEquals("new_order", forwarded.single().target)

        // A rebind reads the same active set again; neither version is classified a second time.
        h.intake.onDisconnected()
        h.intake.onConnected { arrayOf(shown, racing) }
        runCurrent()

        captures(h, 2)
        assertEquals(1, forwarded.size)
    }

    @Test
    fun waitsForSubscriberAndRules() = runTest {
        val shown = post(id = 1, postTime = T0)

        val h = harness(rulesReady = false)
        var reads = 0
        h.intake.onConnected { reads++; arrayOf(shown) }
        runCurrent()
        assertEquals("no pipeline collects yet", 0, reads)

        val posts = postsTo(h)
        runCurrent()
        assertEquals("rules are not live yet", 0, reads)

        h.rulesLive.value = true
        runCurrent()
        assertEquals(1, reads)
        assertEquals(listOf(shown), posts.map { it.sbn })
        assertTrue(posts.single().alreadyShowing)

        val dropped = harness(rulesReady = false)
        var droppedReads = 0
        dropped.intake.onConnected { droppedReads++; arrayOf(shown) }
        dropped.intake.onDisconnected()
        postsTo(dropped)
        dropped.rulesLive.value = true
        runCurrent()
        assertEquals("a disconnect before readiness cancels the read", 0, droppedReads)
    }

    @Test
    fun enableSeedsOnlyAddedPackages() = runTest {
        val h = harness()
        val posts = postsTo(h)
        val doordash = post(id = 1, postTime = T0)
        val uber: StatusBarNotification = mock {
            on { packageName } doReturn UBER
            on { key } doReturn "0|$UBER|7|null|0"
            on { postTime } doReturn T0
        }
        var showing = arrayOf(doordash, uber)
        var reads = 0
        h.intake.onConnected { reads++; showing }
        runCurrent()

        assertEquals(listOf(doordash), posts.map { it.sbn })
        verify(uber, never()).notification

        h.packages.value = setOf(DOORDASH)
        runCurrent()
        assertEquals("unchanged settings read nothing", 1, reads)

        // A newer DoorDash version the read would pick up if it covered DoorDash again.
        val doordashUpdated = post(id = 1, postTime = T0 + 5)
        showing = arrayOf(doordashUpdated, uber)
        whenever(uber.notification).thenReturn(content("Uber", "synthetic"))
        h.packages.value = setOf(DOORDASH, UBER)
        runCurrent()

        assertEquals(2, reads)
        assertEquals(listOf(doordash, uber), posts.map { it.sbn })

        h.intake.onDisconnected()
        h.intake.onConnected { reads++; showing }
        runCurrent()

        assertEquals("a reconnect reads again", 3, reads)
        assertEquals(listOf(doordash, uber, doordashUpdated), posts.map { it.sbn })
        assertTrue(posts.all { it.alreadyShowing })
    }

    @Test
    fun disableDuringQueryReadsNothing() = runTest {
        val h = harness()
        val forwarded = forwardedBy(h)
        val shown: StatusBarNotification = mock {
            on { packageName } doReturn DOORDASH
            on { key } doReturn "0|$DOORDASH|1|null|0"
            on { postTime } doReturn T0
        }

        h.intake.onConnected {
            // The platform is turned off while the active set is being read.
            h.packages.value = emptySet()
            arrayOf(shown)
        }
        runCurrent()

        verify(shown, never()).notification
        assertTrue(forwarded.isEmpty())

        // The pipeline itself checks the package before it reads extras.
        h.source.emitAlreadyShowing(shown)
        h.source.emit(shown)
        runCurrent()

        verify(shown, never()).notification
        captures(h, 0)
    }

    @Test
    fun interleavedSnapshotAndUpdates() = runTest {
        val h = harness()
        val posts = postsTo(h)
        val a1 = post(id = 1, postTime = T0)
        val b1 = post(id = 2, postTime = T0)
        val b2 = post(id = 2, postTime = T0 + 2)
        val a3 = post(id = 1, postTime = T0 + 3)
        val a4 = post(id = 1, postTime = T0 + 4)

        h.intake.onPosted(a1)
        h.intake.onPosted(b1)
        h.intake.onConnected { arrayOf(a1, b2) }
        runCurrent()
        h.intake.onPosted(a3)
        h.intake.onDisconnected()
        h.intake.onConnected { arrayOf(b2, a3) }
        runCurrent()
        h.intake.onDisconnected()
        h.intake.onConnected { arrayOf(a4, b2) }
        runCurrent()

        assertEquals(
            listOf(a1 to false, b1 to false, b2 to true, a3 to false, a4 to true),
            posts.map { it.sbn to it.alreadyShowing },
        )
    }

    @Test
    fun removalLogsReasonWithoutContent() = runTest {
        val h = harness()
        val posts = postsTo(h)
        val shown = post(id = 1, postTime = T0, title = SENTINEL_TITLE, text = SENTINEL_BODY, tag = SENTINEL_TAG, ongoing = true)
        val reasons = listOf(
            NotificationListenerService.REASON_APP_CANCEL,
            NotificationListenerService.REASON_CANCEL,
            NotificationListenerService.REASON_CANCEL_ALL,
            NotificationListenerService.REASON_CLICK,
        )

        reasons.forEach { h.intake.onRemoved(shown, it) }
        h.intake.onRemoved(post(id = 9, postTime = T0, pkg = UBER), NotificationListenerService.REASON_CANCEL)

        val removals = log.lines.filter { (_, line) -> "removed" in line }
        assertEquals(reasons.map { "reason=$it" }, removals.map { (_, line) -> line.substringAfterLast(' ') })
        assertTrue(removals.all { (priority, line) -> priority == Log.DEBUG && line.startsWith("Pipeline ") && DOORDASH in line })
        log.lines.forEach { (_, line) ->
            listOf(SENTINEL_TITLE, SENTINEL_BODY, SENTINEL_TAG, shown.key).forEach { secret ->
                assertTrue("'$line' carries notification content", secret !in line)
            }
        }
        assertTrue("a removal feeds nothing to the pipeline", posts.isEmpty())
    }

    private companion object {
        const val T0 = 1_790_726_400_000L
        const val NEW_ORDER_CHANNEL = "dasher-notification-channel-new-order-v2"
        const val SENTINEL_TITLE = "Sentinel Title Qx"
        const val SENTINEL_BODY = "Sentinel body Zq"
        const val SENTINEL_TAG = "sentinel-tag-Wv"
        val DOORDASH = requireNotNull(Platform.DoorDash.packageName)
        val UBER = requireNotNull(Platform.Uber.packageName)
    }
}
