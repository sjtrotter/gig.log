package cloud.trotter.log.gig.state.odometer

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.datastore.odometer.OdometerLocalDataSource
import cloud.trotter.log.gig.core.location.LocationDataSource
import cloud.trotter.log.gig.core.state.OdometerDemand
import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.test.util.ReplayEdges
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent

/**
 * #917: an [OdometerRecorder] over the REAL [OdometerRepository] (fix policy, anchors, persistence on memory
 * preferences) with the Android edge replaced by [FakeGps] and the GPS by fixes the test emits. No effect engine
 * exists here at all: the recorder has no path through one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OdometerTestRig(
    private val test: TestScope,
    val store: ReplayEdges.MemoryPreferences = ReplayEdges.MemoryPreferences(),
    /** Held closed, the persisted total is still loading. */
    loadGate: CompletableDeferred<Unit>? = null,
) {
    private val fixes = MutableSharedFlow<Coordinates>(extraBufferCapacity = 256)
    private val location = object : LocationDataSource {
        override val locationUpdates: Flow<Coordinates> = fixes
    }
    private val source: DataStore<Preferences> = if (loadGate == null) store else object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            loadGate.await()
            emitAll(store.data)
        }

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            store.updateData(transform)
    }

    val repo = OdometerRepository(OdometerLocalDataSource(source), location, StandardTestDispatcher(test.testScheduler))
    val gps = FakeGps(repo)
    val recorder = OdometerRecorder(gps, repo, test.backgroundScope)

    /** Hand the recorder [ids] as the state manager would, then run what is due. */
    fun install(vararg ids: String, tracking: Boolean = ids.isNotEmpty(), restored: Boolean = false) {
        recorder.onStateInstalled(OdometerDemand(ids.toList(), tracking), restored)
        test.runCurrent()
    }

    /** One accurate fix [metersNorth] of the origin at [atMs] (monotonic and wall clock). */
    suspend fun fix(metersNorth: Double, atMs: Long) {
        fixes.emit(
            Coordinates(
                latitude = LATITUDE + Math.toDegrees(metersNorth / 6_371_000.0),
                longitude = LONGITUDE,
                accuracyMeters = 5.0,
                timestampMs = atMs,
                monotonicMs = atMs,
            ),
        )
        test.runCurrent()
    }

    fun stop() = repo.stopTracking()

    /** The Android edge minus Android: switches the repository's GPS collection and records each call. */
    class FakeGps(private val repo: OdometerRepository) : GpsSwitch {
        val calls = mutableListOf<String>()

        /** True: a start is refused, as with the location permission revoked. */
        var refuseStart = false

        /** True: the next [track] throws, as a failed GPS or notification call would. */
        var failNextTrack = false

        override fun track(moving: Boolean) {
            calls += "track $moving"
            if (failNextTrack) {
                failNextTrack = false
                error("GPS refused")
            }
            if (moving && !refuseStart) repo.startTracking() else repo.stopTracking()
        }

        override fun shutDown() {
            calls += "shutDown"
            repo.stopTracking()
        }
    }

    companion object {
        /** Distinctive origin digits, so a test can prove no coordinate reached a log line. */
        const val LATITUDE = 32.776651
        const val LONGITUDE = -96.796989
    }
}
