package cloud.trotter.log.gig.state.odometer

import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.state.OdometerControl
import cloud.trotter.log.gig.core.state.OdometerDemand
import cloud.trotter.log.gig.domain.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** GPS on, paused or off: the part of [OdometerGps] the recorder drives. */
interface GpsSwitch {
    /** A shift is live; collect GPS when [moving]. */
    fun track(moving: Boolean)

    /** No shift is live. */
    fun shutDown()
}

/**
 * The odometer's one control path (#917). [cloud.trotter.log.gig.core.state.StateManagerV2] hands it the
 * [OdometerDemand] of every state it installs; this owner anchors each new session, restores a relaunch's anchors,
 * switches GPS and writes the INFO heartbeat, all on its own ordered worker in the application scope. Nothing here
 * waits on the effect queue, so a stalled or dead effect worker no longer stops the miles being measured.
 *
 * Every demand is queued and applied in order, never conflated, so the latest state always wins and a session that
 * starts and ends between two heartbeats still gets its start and end readings. The worker skips a demand equal to the
 * one it last applied.
 */
@Singleton
class OdometerRecorder internal constructor(
    private val gps: GpsSwitch,
    private val odometer: OdometerRepository,
    private val scope: CoroutineScope,
) : OdometerControl {

    @Inject
    constructor(
        odometer: OdometerRepository,
        gps: OdometerGps,
        @ApplicationScope scope: CoroutineScope,
    ) : this(gps, odometer, scope)

    private sealed interface Work {
        data class Install(val demand: OdometerDemand, val restored: Boolean) : Work
        data object Beat : Work
    }

    private val work = Channel<Work>(Channel.UNLIMITED)

    // Worker-only from here.

    /**
     * The last demand installed without a failure, set only after a successful install, so a failed one is retried by
     * the next identical demand.
     */
    private var applied: OdometerDemand? = null
    private val live = LinkedHashSet<String>()

    /** Sessions handed over in a restored demand and not yet installed: they are restored, never anchored anew. */
    private val restoring = HashSet<String>()
    private var expected = false
    private var heartbeat: Job? = null

    init {
        scope.launch {
            for (item in work) {
                try {
                    when (item) {
                        is Work.Install -> install(item.demand, item.restored)
                        Work.Beat -> live.forEach { reading("beat", it) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Timber.tag(TAG).e(t, "Odometer update failed — isolated, the odometer worker is still running")
                }
            }
        }
    }

    /** Every demand is queued: only the worker, which applies them in order, knows what was applied last. */
    override fun onStateInstalled(demand: OdometerDemand, restored: Boolean) {
        work.trySend(Work.Install(demand, restored))
    }

    private suspend fun install(demand: OdometerDemand, restored: Boolean) {
        if (restored) {
            restoring.addAll(demand.liveSessionIds)
        } else if (demand == applied) {
            return
        }
        odometer.awaitLoaded()
        val started = demand.liveSessionIds.filterNot { it in live }
        val ended = live.filterNot { it in demand.liveSessionIds }
        for (id in started) {
            if (id !in restoring) {
                odometer.anchorSession(id)
            } else if (odometer.restoreSessionAnchor(id) == null) {
                Timber.tag(TAG).w("Odometer anchor missing for restored session %s — its miles cannot be measured", id)
            }
        }
        expected = demand.tracking
        if (demand.liveSessionIds.isEmpty()) gps.shutDown() else gps.track(demand.tracking)
        live.removeAll(ended.toSet())
        live.addAll(started)
        started.forEach { reading(if (it in restoring) "resume" else "start", it) }
        ended.forEach { reading("end", it) }
        restoring.clear()
        scheduleHeartbeat()
        applied = demand
    }

    private fun scheduleHeartbeat() {
        if (live.isEmpty()) {
            heartbeat?.cancel()
            heartbeat = null
        } else if (heartbeat?.isActive != true) {
            heartbeat = scope.launch {
                while (true) {
                    delay(HEARTBEAT_MS)
                    work.send(Work.Beat)
                }
            }
        }
    }

    /**
     * One INFO reading (principle 7: numbers, a state flag and the app-minted session id; never a coordinate). The desk
     * reconstructs a session's miles from it alone: its last `total_m` minus its `anchor_m`. `tracking` is whether GPS
     * is collecting, `expected` whether it should be: `0 0` is a parked pause, `0 1` a failure.
     */
    private fun reading(mark: String, sessionId: String) {
        Timber.tag(TAG).i(
            String.format(
                Locale.ROOT,
                "Odometer %s total_m=%s session=%s anchor_m=%s tracking=%d expected=%d",
                mark,
                odometer.totalMeters().wholeMeters(),
                sessionId,
                odometer.sessionAnchorMeters(sessionId).wholeMeters(),
                if (odometer.trackingRun != null) 1 else 0,
                if (expected) 1 else 0,
            ),
        )
    }

    private fun Double?.wholeMeters(): String = this?.let { Math.round(it).toString() } ?: "missing"

    internal companion object {
        const val TAG = "Odometer"

        /** One heartbeat a minute per live session. */
        const val HEARTBEAT_MS = 60_000L
    }
}
