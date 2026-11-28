package cloud.trotter.log.gig.core.data.settings

import android.content.Context
import android.content.pm.PackageManager
import cloud.trotter.log.gig.domain.di.ApplicationScope
import cloud.trotter.log.gig.domain.di.ReadsUnboundPlatforms
import cloud.trotter.log.gig.core.datastore.settings.PlatformPreferencesDataSource
import cloud.trotter.log.gig.domain.settings.GraceConfig
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.state.Platform
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlatformPreferencesRepository @Inject constructor(
    private val dataSource: PlatformPreferencesDataSource,
    @param:ApplicationContext private val context: Context,
    @ApplicationScope scope: CoroutineScope,
    /** #170 — this build also reads the platforms outside the baseline set (debug only); see [Platform.readable]. */
    @param:ReadsUnboundPlatforms private val readsUnboundPlatforms: Boolean,
) : PlatformPreferences {
    private val packageManager: PackageManager = context.packageManager

    /**
     * THE single materialization of the enabled-platforms preference (#356).
     * Eagerly shared for the app's lifetime so every consumer — listeners,
     * filters, pipelines, UI — reads one always-current value instead of
     * holding a private cache. Defaults to installed apps if nothing saved.
     *
     * Only the platforms this build reads ([Platform.readable]) can be enabled (#170): outside the debug build, a
     * saved wire for a platform outside the baseline set (an older install's Instacart or Walmart Spark) is
     * ignored, so no listener, filter or pipeline reads that app.
     */
    override val enabledPlatforms: StateFlow<Set<Platform>> = dataSource.enabledPlatforms
        .map { saved ->
            if (saved != null) {
                readablePlatforms(saved, readsUnboundPlatforms)
            } else {
                detectInstalledPlatforms()
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, detectInstalledPlatforms())

    /** Package names of the enabled platforms (listener-level event filtering). */
    override val enabledPackages: StateFlow<Set<String>> = enabledPlatforms
        .map { platforms -> platforms.mapNotNull { it.packageName }.toSet() }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            enabledPlatforms.value.mapNotNull { it.packageName }.toSet(),
        )

    /**
     * Per-platform grace/timing overrides (#438 item 6). No persistence store or
     * settings-UI writer exists yet, so this materializes to an empty map today —
     * every platform resolves to its per-platform code default
     * ([GraceConfig.codeDefault]: [GraceConfig.DEFAULT] for most, Uber's wider
     * `acceptGraceMs` per #762 D2). When a dev-settings editor lands it swaps
     * this for a DataStore-backed flow; the read seam is already in place.
     * CONSTRAINT: that swap MUST use `stateIn(scope, SharingStarted.Eagerly, …)`
     * like [enabledPackages] above — the consumer is a synchronous `.value` read
     * with NO collector, so a `WhileSubscribed` flow would freeze it at the
     * initial empty map forever (adversarial-review INFO-3).
     */
    override val graceConfig: StateFlow<Map<Platform, GraceConfig>> =
        MutableStateFlow(emptyMap())

    /** Check which platforms this build reads are installed on device. */
    fun detectInstalledPlatforms(): Set<Platform> =
        Platform.readable(readsUnboundPlatforms)
            .filter { platform ->
                try {
                    packageManager.getPackageInfo(platform.packageName!!, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            }
            .toSet()

    /** Toggle a single platform on or off — one atomic DataStore edit (#364). */
    suspend fun setEnabled(platform: Platform, enabled: Boolean) {
        dataSource.updateEnabledPlatforms { saved ->
            val current = saved ?: detectInstalledPlatforms().map { it.wire }.toSet()
            if (enabled) current + platform.wire else current - platform.wire
        }
    }

    internal companion object {
        /** The readable platforms that [saved] wire names enable; every other wire is ignored (#170). */
        fun readablePlatforms(saved: Set<String>, includeUnbound: Boolean): Set<Platform> {
            val readable = Platform.readable(includeUnbound)
            return saved.mapNotNull { Platform.fromWire(it) }.filter { it in readable }.toSet()
        }
    }
}
