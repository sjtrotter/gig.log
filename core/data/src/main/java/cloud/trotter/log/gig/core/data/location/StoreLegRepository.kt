package cloud.trotter.log.gig.core.data.location

import cloud.trotter.log.gig.domain.di.ApplicationScope
import cloud.trotter.log.gig.domain.location.SearchBox
import cloud.trotter.log.gig.domain.location.StoreGeocoder
import cloud.trotter.log.gig.domain.location.StoreLeg
import cloud.trotter.log.gig.domain.location.StoreLegFix
import cloud.trotter.log.gig.domain.location.StoreLegLookup
import cloud.trotter.log.gig.domain.location.StoreLegOutcome
import cloud.trotter.log.gig.domain.location.StoreLegResult
import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import cloud.trotter.log.gig.domain.time.ElapsedRealtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #1729: the drive to the store, for the side-effect engine's store-leg evaluation ([StoreLegLookup]).
 *
 * - **Gate:** [StoreLegSwitch.enabled], checked first and again immediately before a geocoder dispatch, inside the
 *   dispatched job. Off sends nothing.
 * - **Fix:** the odometer's own newest accurate fix ([OdometerRepository.latestSensorFix], judged by
 *   [StoreLeg.usableFix]: any age when taken in the current tracking run, else at most 15 minutes old); no location
 *   request of its own. With none usable, it waits for the odometer's next one inside the same budget.
 * - **Lookup:** [StoreGeocoder] with the store's address and [StoreLeg.searchBox] (rounded fix). The exact fix stays
 *   here: it picks among the results and measures the leg ([StoreLeg.pick], [StoreLeg.legMiles]).
 * - **Cache, in memory only:** a store's position by address ([StoreLeg.CACHE_SIZE], least recently used out), used
 *   only while it lies inside the current search box; "no acceptable result" by address and rounded cell for
 *   [StoreLeg.NEGATIVE_TTL_MS]; a failure is not cached. Lookups for the same address and cell share one request,
 *   which runs to its end on the app scope, so a lookup past the caller's budget still fills the cache.
 * - **Cache read (#1773):** [cachedLeg] answers from that cache alone, behind the same gate and fix rule, for the retry
 *   after a crash restore: no request and no wait for a fix.
 *
 * Logs nothing but an exception's class name at DEBUG (`StoreLeg`): the evaluation logs its one line.
 */
@Singleton
class StoreLegRepository @Inject constructor(
    private val geocoder: StoreGeocoder,
    private val odometer: OdometerRepository,
    private val switch: StoreLegSwitch,
    private val elapsedRealtime: ElapsedRealtime,
    @param:ApplicationScope private val scope: CoroutineScope,
) : StoreLegLookup {

    override val enabled: StateFlow<Boolean> get() = switch.enabled

    override val available: Boolean get() = geocoder.available

    private data class LookupKey(val address: String, val cell: StoreLeg.Cell)

    /** One geocoder answer, judged ([StoreLeg.pick]). */
    private sealed interface Answer {
        data class Judged(val pick: StoreLeg.Pick) : Answer
        data object Failed : Answer
        data object Off : Answer
    }

    private val lock = Mutex()
    private val positives = object : LinkedHashMap<String, Coordinates>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Coordinates>?): Boolean =
            size > StoreLeg.CACHE_SIZE
    }
    private val negatives = object : LinkedHashMap<LookupKey, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LookupKey, Long>?): Boolean =
            size > StoreLeg.CACHE_SIZE
    }
    private val inflight = HashMap<LookupKey, Deferred<Answer>>()

    override suspend fun leg(address: PickupAddress, budgetMs: Long): StoreLegResult {
        val start = now()
        gateClosed()?.let { return it }
        val fix = usableFix()
            ?: withTimeoutOrNull(budgetMs) { odometer.latestSensorFix.mapNotNull { usableFix(it) }.first() }
            ?: return StoreLegResult(StoreLegOutcome.NO_FIX)
        val base = noMatchAt(fix)
        val box = StoreLeg.searchBox(fix)
        val key = LookupKey(address.cacheKey, StoreLeg.cellOf(fix))
        lock.withLock { cacheAnswer(key, box, fix, base) }?.let { return it }
        if (!switch.enabled.value) return StoreLegResult(StoreLegOutcome.OFF)
        val answer = withTimeoutOrNull((budgetMs - (now() - start)).coerceAtLeast(0L)) {
            dispatch(address, key, box, fix).await()
        } ?: return base.copy(outcome = StoreLegOutcome.TIMEOUT)
        return when (answer) {
            Answer.Off -> StoreLegResult(StoreLegOutcome.OFF)
            Answer.Failed -> base.copy(outcome = StoreLegOutcome.FAILED)
            is Answer.Judged -> {
                val judged = base.copy(
                    results = answer.pick.results, inBox = answer.pick.inBox,
                    houseMatch = answer.pick.houseMatch, streetMatch = answer.pick.streetMatch,
                )
                val store = answer.pick.store ?: return judged
                measured(judged.copy(outcome = StoreLegOutcome.LEG), fix, store)
            }
        }
    }

    override suspend fun cachedLeg(address: PickupAddress): StoreLegResult {
        gateClosed()?.let { return it }
        val fix = usableFix() ?: return StoreLegResult(StoreLegOutcome.NO_FIX)
        val base = noMatchAt(fix)
        val key = LookupKey(address.cacheKey, StoreLeg.cellOf(fix))
        return lock.withLock { cacheAnswer(key, StoreLeg.searchBox(fix), fix, base) }
            ?: base.copy(outcome = StoreLegOutcome.NOT_CACHED)
    }

    override fun warm(address: PickupAddress) {
        scope.launch {
            try {
                leg(address, StoreLeg.LOOKUP_BUDGET_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.tag(TAG).d("cache warm failed: %s", t.javaClass.simpleName)
            }
        }
    }

    /** The switch's and the geocoder's answer when either is off, else null. */
    private fun gateClosed(): StoreLegResult? = when {
        !switch.enabled.value -> StoreLegResult(StoreLegOutcome.OFF)
        !geocoder.available -> StoreLegResult(StoreLegOutcome.NO_GEOCODER)
        else -> null
    }

    private fun noMatchAt(fix: Coordinates) = StoreLegResult(
        StoreLegOutcome.NO_MATCH,
        fixAgeMs = fix.monotonicMs?.let { now() - it },
        fixAccuracyMeters = fix.accuracyMeters,
    )

    /**
     * The cache's answer for [key] at [fix], under [lock]: the cached store while it lies inside [box] (measured), or
     * [base] while a "not found" for this cell is fresh; null when the cache knows nothing.
     */
    private fun cacheAnswer(key: LookupKey, box: SearchBox, fix: Coordinates, base: StoreLegResult): StoreLegResult? {
        positives[key.address]?.takeIf { box.contains(it.latitude, it.longitude) }?.let { store ->
            return measured(base.copy(outcome = StoreLegOutcome.CACHED), fix, store)
        }
        val notFoundUntil = negatives[key] ?: return null
        if (now() < notFoundUntil) return base
        negatives.remove(key)
        return null
    }

    /** [result] with the leg from [fix] to [store]; a leg past [StoreLeg.MAX_LEG_MILES] is no match. */
    private fun measured(result: StoreLegResult, fix: Coordinates, store: Coordinates): StoreLegResult {
        val miles = StoreLeg.legMiles(fix, store) ?: return result.copy(outcome = StoreLegOutcome.NO_MATCH)
        return result.copy(legMiles = miles)
    }

    /** The one request for [key], shared by every caller until it ends; it runs on the app scope to its end. */
    private suspend fun dispatch(address: PickupAddress, key: LookupKey, box: SearchBox, fix: Coordinates): Deferred<Answer> =
        lock.withLock {
            inflight[key] ?: scope.async {
                val answer = ask(address, box, fix)
                lock.withLock {
                    when (answer) {
                        is Answer.Judged -> {
                            val store = answer.pick.store
                            if (store != null) positives[key.address] = store
                            else negatives[key] = now() + StoreLeg.NEGATIVE_TTL_MS
                        }
                        Answer.Failed, Answer.Off -> Unit
                    }
                    inflight.remove(key)
                }
                answer
            }.also { inflight[key] = it }
        }

    private suspend fun ask(address: PickupAddress, box: SearchBox, fix: Coordinates): Answer = try {
        // The gate, immediately before the request leaves the phone.
        if (!switch.enabled.value) {
            Answer.Off
        } else {
            geocoder.lookup(address.value, box) { switch.enabled.value }
                ?.let { Answer.Judged(StoreLeg.pick(it, address, box, fix)) }
                ?: if (switch.enabled.value) Answer.Failed else Answer.Off
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Timber.tag(TAG).d("geocoder lookup failed: %s", t.javaClass.simpleName)
        Answer.Failed
    }

    private fun usableFix(fix: StoreLegFix? = odometer.latestSensorFix.value): Coordinates? =
        StoreLeg.usableFix(fix, odometer.trackingRun, now())

    private fun now(): Long = elapsedRealtime.millis()

    private companion object {
        const val TAG = "StoreLeg"
    }
}
