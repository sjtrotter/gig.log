package cloud.trotter.log.gig.restart

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #917: the one way gig.log restarts its own process, shared by the HUD's Restart app and the recorder alarm. Both
 * open [RestartActivity], which ends the main process and opens the app in a fresh one; nothing on the phone is
 * cleared, so recovery restores the shift from the saved state. Independent of the effect queue.
 */
@Singleton
class AppRelauncher @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val requested = AtomicBoolean()

    /** Open [RestartActivity] once per process. @return false for a repeat tap, which does nothing. */
    fun relaunch(): Boolean {
        if (!requested.compareAndSet(false, true)) return false
        Timber.tag(TAG).i("Restart requested")
        context.startActivity(restartIntent(context))
        return true
    }

    companion object {
        private const val TAG = "Restart"
        private const val REQUEST_CODE = 917

        /** The explicit intent to [RestartActivity]. */
        fun restartIntent(context: Context): Intent =
            Intent(context, RestartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** The alarm notification's tap: explicit and immutable. */
        fun restartPendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            restartIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
