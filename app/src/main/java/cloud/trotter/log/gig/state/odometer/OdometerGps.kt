package cloud.trotter.log.gig.state.odometer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.domain.pipeline.PermissionTier
import cloud.trotter.log.gig.state.effects.PermissionTierChecker
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The odometer's Android edge (#917): GPS collection and its ongoing notification.
 * Only [OdometerRecorder] calls it, from its one ordered worker. Every call is idempotent: the repository's start
 * and stop no-op when already in that state, and the notification is re-posted under one id.
 */
@Singleton
class OdometerGps @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val odometerRepository: OdometerRepository,
    private val notificationManager: NotificationManager,
    private val permissionTierChecker: PermissionTierChecker,
) : GpsSwitch {

    private val channelId = "LocationServiceChannel" // Keeping ID for compatibility

    init {
        createNotificationChannel()
    }

    /**
     * A shift is live: show the notification, and collect GPS when [moving] (off while every live shift is parked).
     * Location permission is read at each start, since the dasher can revoke it at any moment; without it GPS stays
     * off and the heartbeat reports the mismatch.
     */
    override fun track(moving: Boolean) {
        showNotification()
        if (!moving) {
            odometerRepository.stopTracking()
            return
        }
        if (!permissionTierChecker.isGranted(PermissionTier.LOCATION)) {
            Timber.tag(TAG).w("GPS not started — location permission not granted")
            odometerRepository.stopTracking()
            return
        }
        odometerRepository.startTracking()
    }

    /** No shift is live: GPS off first, then the notification, so a notification failure cannot keep GPS on. */
    override fun shutDown() {
        odometerRepository.stopTracking()
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Mileage notification could not be removed")
        }
    }

    private fun showNotification() {
        try {
            notificationManager.notify(NOTIFICATION_ID, createNotification())
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Mileage notification could not be posted")
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(context, channelId)
            .setContentTitle("Tracking miles")
            .setContentText("")
            .setSmallIcon(R.drawable.ic_location)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            channelId,
            "Mileage tracking",
            NotificationManager.IMPORTANCE_LOW
        )
        notificationManager.createNotificationChannel(channel)
    }

    companion object {
        /** The ongoing mileage notification's id. */
        const val NOTIFICATION_ID = 101

        /** Principle 7: this handler's stable Timber tag — never the catch-all `App` (#764). */
        private const val TAG = "Odometer"
    }
}
