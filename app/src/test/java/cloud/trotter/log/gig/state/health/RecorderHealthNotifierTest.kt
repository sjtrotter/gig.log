package cloud.trotter.log.gig.state.health

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import cloud.trotter.log.gig.notice.RecorderHealthNotifier
import cloud.trotter.log.gig.restart.AppRelauncher
import cloud.trotter.log.gig.restart.RestartActivity
import cloud.trotter.log.gig.state.effects.EngineHealth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * #917: the recorder alarm. A high-importance channel of its own, one post per incident (a stall that then stops is
 * still one), withdrawn when the backlog drains, a tap that is an explicit, immutable restart, and a failed post that
 * never breaks the health the HUD reads.
 */
@RunWith(RobolectricTestRunner::class)
class RecorderHealthNotifierTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val notificationManager: NotificationManager = mock()
    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private fun monitor(health: MutableStateFlow<EngineHealth>) =
        RecorderHealthMonitor(health, RecorderHealthNotifier(app, notificationManager), AppRelauncher(app))

    @Test
    fun `one high-importance alarm per incident, withdrawn once the backlog drains`() {
        val health = MutableStateFlow(EngineHealth.HEALTHY)
        monitor(health).start(scope)

        health.value = EngineHealth.STALLED
        health.value = EngineHealth.STOPPED
        val posted = argumentCaptor<Notification>()
        verify(notificationManager, times(1)).notify(eq(RecorderHealthNotifier.NOTIFICATION_ID), posted.capture())

        val channel = argumentCaptor<NotificationChannel>()
        verify(notificationManager).createNotificationChannel(channel.capture())
        assertEquals(RecorderHealthNotifier.CHANNEL_ID, channel.firstValue.id)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.firstValue.importance)
        assertEquals(RecorderHealthNotifier.CHANNEL_ID, posted.firstValue.channelId)
        assertEquals(Notification.CATEGORY_ERROR, posted.firstValue.category)

        val tap = shadowOf(posted.firstValue.contentIntent)
        assertEquals("an explicit restart", RestartActivity::class.java.name, tap.savedIntent.component?.className)
        assertTrue("immutable", tap.flags and PendingIntent.FLAG_IMMUTABLE != 0)

        // Start withdraws an earlier process's alarm; recovery withdraws this one.
        verify(notificationManager, times(1)).cancel(RecorderHealthNotifier.NOTIFICATION_ID)
    }

    @Test
    fun `recovery withdraws the alarm and a new incident posts again`() {
        val health = MutableStateFlow(EngineHealth.HEALTHY)
        monitor(health).start(scope)

        health.value = EngineHealth.STALLED
        health.value = EngineHealth.HEALTHY
        verify(notificationManager, times(2)).cancel(RecorderHealthNotifier.NOTIFICATION_ID)
        health.value = EngineHealth.STALLED
        verify(notificationManager, times(2)).notify(eq(RecorderHealthNotifier.NOTIFICATION_ID), any())
    }

    @Test
    fun `a refused post leaves the HUD's health intact`() {
        doThrow(SecurityException("notifications denied"))
            .whenever(notificationManager).notify(any<Int>(), any())
        val health = MutableStateFlow(EngineHealth.HEALTHY)
        val monitor = monitor(health)
        monitor.start(scope)

        health.value = EngineHealth.STALLED
        assertEquals(EngineHealth.STALLED, monitor.health.value)
        health.value = EngineHealth.HEALTHY
        assertEquals("the monitor still follows the engine after the failure", EngineHealth.HEALTHY, monitor.health.value)
        verify(notificationManager, times(2)).cancel(RecorderHealthNotifier.NOTIFICATION_ID)
    }
}
