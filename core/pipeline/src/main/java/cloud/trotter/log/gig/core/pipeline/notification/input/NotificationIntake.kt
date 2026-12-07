package cloud.trotter.log.gig.core.pipeline.notification.input

import android.service.notification.StatusBarNotification
import cloud.trotter.census.contract.sha256OrNull
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.domain.di.ApplicationScope
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What [NotificationListener] hands the notification pipeline: live posts, the notifications already showing when
 * the listener connects or a platform is enabled, and removals.
 *
 * A notification already showing is classified (capture, census, recognition log) but never relayed to the state
 * machine ([NotificationPost.alreadyShowing]): it can be an old offer push, and only a live post may create an
 * offer, speak or tap. Removals are logged at DEBUG and feed nothing.
 *
 * Each version (notification key and post time) is read from the active set at most once: a version already relayed
 * live or read on an earlier connect is skipped, so a listener that rebinds many times a day does not reclassify
 * what it has seen. A live post is always relayed, even when the active set read its version first.
 */
@Singleton
class NotificationIntake @Inject constructor(
    private val source: NotificationSource,
    private val classifier: ObservationClassifier,
    private val platformPreferences: PlatformPreferences,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private class Stamp(val packageName: String, val postTime: Long)

    /** Notification key → the version last handed to the pipeline. Guarded by itself. */
    private val stamps = HashMap<String, Stamp>()

    /** The current connection's read of the active set; cancelled on disconnect. Main thread only. */
    private var connection: Job? = null

    fun onPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in platformPreferences.enabledPackages.value) return
        Timber.tag("Pipeline").d(
            "📬 Notification from %s: clearable=%s ongoing=%s channel=%s",
            sbn.packageName, sbn.isClearable, sbn.isOngoing, sbn.notification.channelId,
        )
        if (source.hasSubscriber && classifier.isReady) synchronized(stamps) { claim(sbn) }
        source.emit(sbn)
    }

    /**
     * Once the pipeline collects and rules are live, reads [activeNotifications] for every enabled platform, then
     * again for each platform enabled later. Disabling a platform reads nothing.
     */
    fun onConnected(activeNotifications: () -> Array<StatusBarNotification>?) {
        connection?.cancel()
        connection = scope.launch {
            source.awaitSubscriber()
            classifier.awaitReady()
            var read = emptySet<String>()
            platformPreferences.enabledPackages.collect { enabled ->
                synchronized(stamps) { stamps.values.removeAll { it.packageName !in enabled } }
                val added = enabled - read
                read = enabled
                if (added.isNotEmpty()) readActive(added, activeNotifications)
            }
        }
    }

    fun onDisconnected() {
        connection?.cancel()
        connection = null
    }

    /** Logs the removal of an enabled platform's notification; reads no extras and changes nothing downstream. */
    fun onRemoved(sbn: StatusBarNotification, reason: Int) {
        synchronized(stamps) { stamps.remove(sbn.key) }
        if (sbn.packageName !in platformPreferences.enabledPackages.value) return
        Timber.tag("Pipeline").d(
            "Notification removed from %s: key=%s clearable=%s ongoing=%s channel=%s reason=%d",
            sbn.packageName, sha256OrNull(sbn.key)?.take(KEY_HASH_CHARS) ?: "-",
            sbn.isClearable, sbn.isOngoing, sbn.notification.channelId, reason,
        )
    }

    private fun readActive(packages: Set<String>, activeNotifications: () -> Array<StatusBarNotification>?) {
        val showing = try {
            activeNotifications().orEmpty().filter { it.packageName in packages }
        } catch (e: Exception) {
            Timber.tag("Pipeline").w("Active notifications not read: %s", e.javaClass.simpleName)
            return
        }
        val unseen = synchronized(stamps) {
            val keys = showing.mapTo(HashSet()) { it.key }
            stamps.entries.removeAll { (key, stamp) -> stamp.packageName in packages && key !in keys }
            showing.filter { claim(it) }
        }
        Timber.tag("Pipeline").d(
            "Active notifications of %s: %d showing, %d not seen before",
            packages.sorted(), showing.size, unseen.size,
        )
        unseen.forEach { sbn ->
            if (sbn.packageName !in platformPreferences.enabledPackages.value) return@forEach
            Timber.tag("Pipeline").d(
                "📬 Notification already showing from %s: clearable=%s ongoing=%s channel=%s",
                sbn.packageName, sbn.isClearable, sbn.isOngoing, sbn.notification.channelId,
            )
            source.emitAlreadyShowing(sbn)
        }
    }

    /** Stamps [sbn]'s version; false when that version was already stamped. Caller holds [stamps]. */
    private fun claim(sbn: StatusBarNotification): Boolean =
        stamps.put(sbn.key, Stamp(sbn.packageName, sbn.postTime))?.postTime != sbn.postTime

    private companion object {
        const val KEY_HASH_CHARS = 8
    }
}
