package cloud.trotter.log.gig.notice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.restart.AppRelauncher
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #917: the recorder alarm. gig.log has stopped saving what it reads (the effect engine stalled or stopped), so the
 * dasher is told at once: a high-importance channel of its own, since the app notices channel is default importance
 * and shares its mute with unrelated notices. Tapping it restarts the app ([AppRelauncher]); auto-cancel removes it
 * on that tap, so a second tap cannot restart the fresh process.
 *
 * Fail-open: a refused or failed post is logged and the HUD still shows the alarm. Fixed copy, no PII.
 */
@Singleton
class RecorderHealthNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val notificationManager: NotificationManager,
) {

    fun post() {
        try {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.recorder_alarm_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = context.getString(R.string.recorder_alarm_channel_description) },
            )
            val text = context.getString(R.string.recorder_alarm_text)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.bag_red_idle)
                .setContentTitle(context.getString(R.string.recorder_alarm_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setContentIntent(AppRelauncher.restartPendingIntent(context))
                .setAutoCancel(true)
                .build()
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Recorder alarm could not be posted; the HUD still shows it")
        }
    }

    fun clear() {
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Recorder alarm could not be withdrawn")
        }
    }

    companion object {
        /** Stable channel id; the dasher's mute is keyed on it. */
        const val CHANNEL_ID = "recorder_alarm_channel"

        /** After the app notices family (102-107, see [AppNoticeChannel.Ids]). */
        const val NOTIFICATION_ID = 108

        private const val TAG = "Effects"
    }
}
