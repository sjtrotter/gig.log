package cloud.trotter.log.gig.core.data.location

import cloud.trotter.log.gig.core.datastore.settings.AppPreferencesDataSource
import cloud.trotter.log.gig.core.datastore.settings.SimplePrefs
import cloud.trotter.log.gig.domain.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #1729: "Store distance lookup" as the lookup reads it, the `FuelFeedSwitch` posture. [enabled] is authoritative and
 * fails closed:
 *
 * - Off until the stored flag is read once at start; a choice made before that read wins over it.
 * - [set] with `false` closes [enabled] before anything suspends, then saves, so a lookup about to dispatch (it
 *   re-checks immediately before) sees it closed, and every wait on it ends at once.
 * - [set] with `true` opens only once the stored value says on and no later choice came in meanwhile.
 * - The stored flag turning off any other way (a settings clear, a wipe) closes it too; nothing but [set] and the
 *   first read ever opens it.
 *
 * Screens read the stored flag ([stored]); only the lookup reads [enabled].
 */
@Singleton
class StoreLegSwitch @Inject constructor(
    private val store: AppPreferencesDataSource,
    @ApplicationScope scope: CoroutineScope,
) {
    private val _enabled = MutableStateFlow(false)

    /** Off until the stored flag is read (fail closed). */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** The stored flag, for the settings screen. */
    val stored: Flow<Boolean> = store.read(SimplePrefs.storeLegLookup)

    /** Counts choices; a save opens the switch only while it is still the latest one. */
    private val choices = AtomicLong(0)
    private val writes = Mutex()
    private val latest = Any()

    init {
        scope.launch {
            val storedOn = try {
                stored.first()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.tag(TAG).d("store distance lookup setting unreadable (%s); it stays off", t.javaClass.simpleName)
                false
            }
            writes.withLock { if (storedOn) openIfLatest(0L) }
            // Only a stored "off" while open closes it, confirmed against the store's current value: an unrelated write
            // re-emits the flag, and a stale "off" delivered after a turn-on saved must not undo it.
            stored.collect { on -> if (!on && _enabled.value && !stored.first()) close() }
        }
    }

    /** Turns the switch off in memory at once, without saving. Never suspends. */
    fun closeNow() {
        close()
    }

    /** Saves [on]. Turning off closes [enabled] before the save; turning on opens it after the save lands. */
    suspend fun set(on: Boolean) {
        val choice = if (on) choices.incrementAndGet() else close()
        writes.withLock {
            store.write(SimplePrefs.storeLegLookup, on)
            if (on && store.read(SimplePrefs.storeLegLookup).first()) openIfLatest(choice)
        }
    }

    private fun close(): Long = synchronized(latest) {
        _enabled.value = false
        choices.incrementAndGet()
    }

    private fun openIfLatest(choice: Long) {
        synchronized(latest) {
            if (choices.get() == choice) _enabled.value = true
        }
    }

    private companion object {
        const val TAG = "StoreLeg"
    }
}
