package cloud.trotter.log.gig.core.pipeline.notification.input

import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/** The Android callbacks; [NotificationIntake] decides what reaches the pipeline. */
@AndroidEntryPoint
class NotificationListener : NotificationListenerService() {

    @Inject
    lateinit var intake: NotificationIntake

    @Inject
    lateinit var pipelineStats: PipelineStats

    override fun onListenerConnected() {
        // #731: the connect is the RECOVERY half of a rebind cycle (and fires once at every normal
        // startup), so it stays INFO; the degradation signal is the disconnect WARN below. The
        // count still rides the exportable INFO+ slice for desk analysis of the flap rate.
        val count = pipelineStats.onNotifListenerConnected()
        Timber.tag("Pipeline").i("Notification listener connected (count=%d this process)", count)
        intake.onConnected { activeNotifications }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        intake.onPosted(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        if (sbn == null) return
        intake.onRemoved(sbn, reason)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        intake.onDisconnected()
        // #731: a disconnect opens an offer-miss window until the system rebinds — a genuine
        // degradation, but field-observed at 129-240x/day, which would drown the exportable WARN
        // slice (Principle 7's "must not be drowned" clause; ~1.3k WARNs on the whole 06-19 dash).
        // Edge-gate like the D6 join-miss WARN: the FIRST disconnect per process announces the
        // degradation class at WARN; the rest ride INFO (still exported) with the running count,
        // which is what the desk flap analysis actually consumes.
        val count = pipelineStats.onNotifListenerDisconnected()
        if (count == 1L) {
            Timber.tag("Pipeline").w("Notification listener disconnected (count=%d this process)", count)
        } else {
            Timber.tag("Pipeline").i("Notification listener disconnected (count=%d this process)", count)
        }
    }

    override fun onDestroy() {
        intake.onDisconnected()
        super.onDestroy()
    }
}
