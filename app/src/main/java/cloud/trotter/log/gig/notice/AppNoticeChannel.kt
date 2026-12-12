package cloud.trotter.log.gig.notice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.ui.main.MainActivity

/**
 * The one "App notices" notification channel (#938, extended by #937 and #991) — one-off, honest
 * disclosures about how gig.log itself is working on this device.
 *
 * A dedicated channel rather than a reused one: a channel name IS the user's mute control, so
 * filing these under "Offer Alerts" or "Odometer Active" would both mislabel them and let an
 * unrelated mute silence a disclosure. And ONE channel for the family rather than one per
 * notice — a settings screen with a channel per diagnostic is noise, and every member has the
 * same "you'd want to know this" character, so they share a mute.
 *
 * The id + copy live here (principle 5) because two notifiers now post on this channel and a
 * second hand-maintained copy of the id would be a divergence bug waiting to fire.
 */
object AppNoticeChannel {

    /** Stable channel id. Do not rename — the user's mute state is keyed on it. */
    const val ID = "app_notice_channel"

    /**
     * Create (or refresh) the channel. Cheap and idempotent by platform contract, and called
     * lazily at post time: a channel the dasher never needs shouldn't clutter their settings.
     */
    fun ensure(context: Context, notificationManager: NotificationManager) {
        notificationManager.createNotificationChannel(
            NotificationChannel(
                ID,
                context.getString(R.string.app_notice_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.app_notice_channel_description)
            },
        )
    }

    /**
     * Post one app notice: ensure the channel, build the standard notice notification, show it.
     *
     * Every member of this family is the same shape — big-text body, tap opens the app, auto-cancel
     * — and by the third member (#991) that shape existed as three near-verbatim copies, one per
     * notifier. It lives here now (principle 5) so a change to how a notice looks or where it
     * navigates cannot land on two of the three.
     *
     * Deliberately NOT wrapped in a try/catch: each notifier owns its own fail-open policy (they
     * are called from a sensing frame, a DataStore coroutine and an effect handler respectively,
     * and each already logs its failure under its own tag). Swallowing here would hide a post
     * failure from all three.
     *
     * @param requestCode distinguishes this notice's [PendingIntent] from its siblings' —
     *   conventionally the issue number that introduced it.
     * @param tag posts under `(tag, notificationId)` so one id can carry one notice per key (#1560:
     *   the recognition notice, one per platform wire). Null posts with the id alone, as every other
     *   notice does.
     * @param actions buttons under the text (#640: the recognition notice's rules actions).
     */
    fun postNotice(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        requestCode: Int,
        title: String,
        text: String,
        tag: String? = null,
        actions: List<NotificationCompat.Action> = emptyList(),
    ) {
        ensure(context, notificationManager)

        val contentIntent = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, ID)
            .setSmallIcon(R.drawable.bag_red_idle)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .apply { actions.forEach(::addAction) }
            .build()

        if (tag == null) {
            notificationManager.notify(notificationId, notification)
        } else {
            notificationManager.notify(tag, notificationId, notification)
        }
    }

    /**
     * Withdraw a notice posted with [tag] (#1560). Not wrapped, for the same reason as [postNotice]:
     * the notifier owns its fail-open policy.
     */
    fun cancelNotice(notificationManager: NotificationManager, tag: String, notificationId: Int) {
        notificationManager.cancel(tag, notificationId)
    }

    /**
     * Notification ids for this channel, in the small-constant range the bubble (1), offer
     * fallback (2) and odometer (101) already occupy; `BubbleManager.offerNotificationId`
     * deliberately folds per-offer ids into the disjoint `[2^30, 2^31)` namespace, so fixed
     * small ids cannot collide.
     */
    object Ids {
        /** #938 — the once-per-install non-English locale notice. */
        const val LOCALE_BOUNDARY = 102

        /**
         * #937 / #1560 — recognition has stopped understanding or reading a platform's screens. One id,
         * one notice per platform: each posts tagged by its platform wire.
         */
        const val RECOGNITION_HEALTH = 103

        // 104 is the weekly-plan recap (`WeeklyPlanChannel.NOTIFICATION_ID`) — a different
        // channel, but the same small-id namespace, so this family continues at 105.

        /** #991 — the speech engine died and re-initialization has not brought it back. */
        const val TTS_ENGINE_HEALTH = 105

        // 106 is the screen-review invitation (`ContributorInvitationNotifier.NOTIFICATION_ID`, #1625) and 107 the
        // screens ready for review (`ContributorReviewNotifier.NOTIFICATION_ID`, #1626), on their own channel.
        // 108 is the recorder alarm (`RecorderHealthNotifier.NOTIFICATION_ID`, #917), on its own high-importance channel.
    }
}
