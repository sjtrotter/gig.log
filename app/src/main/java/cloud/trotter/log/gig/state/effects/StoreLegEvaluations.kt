package cloud.trotter.log.gig.state.effects

import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.domain.location.StoreLeg
import cloud.trotter.log.gig.domain.location.StoreLegLookup
import cloud.trotter.log.gig.domain.location.StoreLegOutcome
import cloud.trotter.log.gig.domain.location.StoreLegResult
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import cloud.trotter.log.gig.domain.model.offer.PickupLeg
import cloud.trotter.log.gig.domain.time.ElapsedRealtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #1729: the `delivery_leg` arm of [OfferDistance]: the trip of an offer whose rule says its miles leave out the drive
 * to the store. ONE evaluation per presentation, delayed at the edge, never corrected afterwards:
 *
 * 1. A request record per `(offerHash, instanceKey)` is registered synchronously, before its job launches, so the
 *    address-bearing frame's effect (processed later in the engine's serial queue) always finds it.
 * 2. The job waits up to [StoreLeg.ADDRESS_WAIT_MS] for the address. The hand-over is
 *    [CompletableDeferred.complete], atomic: the timeout side completes it with null, so exactly one side wins.
 * 3. With an address it asks [StoreLegLookup] (fix, cache, geocoder), which owns the [StoreLeg.LOOKUP_BUDGET_MS]
 *    deadline and returns why it gave up; this side's guard is [StoreLeg.LOOKUP_GUARD_MS] longer.
 * 4. It evaluates once, on the parsed miles plus the leg, or on the parsed miles when anything is missing, and the
 *    result names its presentation so it lands only there.
 *
 * An address that arrives after the evaluation, or a lookup past its budget, only fills the cache: the next batch from
 * that store gets the leg at once. After a crash restore the leg is gone (it is transient) and no request is waiting;
 * the restored offer's first card frame asks for one retry ([AppEffect.EvaluateOffer.recoveryRetry], #1773). It takes
 * the same address wait, then reads the leg from the cache only ([StoreLegLookup.cachedLeg]): no request is sent, and
 * on a cold start, whose cache is empty, it evaluates on the parsed miles. Turning the switch off ends every wait at
 * once (the evaluation proceeds on the parsed miles). A failure of any kind is caught here, so none reaches the
 * engine's ERROR handler.
 *
 * Logs ONE DEBUG line per evaluation under `StoreLeg`: the outcome, miles and counts, never an address, a coordinate
 * or provider text.
 */
@Singleton
class StoreLegEvaluations @Inject constructor(
    private val lookup: StoreLegLookup,
    private val elapsedRealtime: ElapsedRealtime,
) {
    private data class Key(val offerHash: String, val instanceKey: String?)

    private class Request {
        /** The store's address, or null once the wait is over without one. Completed exactly once. */
        val address = CompletableDeferred<PickupAddress?>()

        @Volatile
        var job: Job? = null
    }

    private val requests = ConcurrentHashMap<Key, Request>()

    /** Evaluations waiting right now (for tests). */
    val waiting: Int get() = requests.size

    /**
     * Resolves [effect]'s trip and calls [evaluate] once, now (switch off, no geocoder) or after the bounded wait. An
     * address hand-over ([AppEffect.EvaluateOffer.addressRefresh]) never evaluates: it completes the waiting request,
     * or only fills the cache when none is waiting, and is dropped when the lookup is off.
     */
    suspend fun resolve(
        scope: CoroutineScope,
        effect: AppEffect.EvaluateOffer,
        leg: PickupLeg,
        evaluate: suspend (ResolvedTrip) -> Unit,
    ) {
        val key = Key(effect.offerHash, effect.instanceKey)
        if (effect.addressRefresh) {
            handOver(key, leg, effect.parsedOffer)
            return
        }
        if (!lookup.enabled.value || !lookup.available) {
            val outcome = if (lookup.enabled.value) StoreLegOutcome.NO_GEOCODER else StoreLegOutcome.OFF
            log(StoreLegResult(outcome), effect.parsedOffer, effect.parsedOffer, waitedMs = 0L)
            evaluate(ResolvedTrip(effect.parsedOffer, instanceKey = null))
            return
        }
        val request = Request()
        leg.address?.let { request.address.complete(it) }
        requests.put(key, request)?.job?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) { evaluate(trip(request, effect, leg)) }
        // Registered before the job starts, so a shutdown before it ever runs still removes the record.
        job.invokeOnCompletion { requests.remove(key, request) }
        request.job = job
        job.start()
    }

    private fun handOver(key: Key, leg: PickupLeg, parsed: ParsedOffer) {
        val address = leg.address ?: return
        if (!lookup.enabled.value || !lookup.available) return
        if (requests[key]?.address?.complete(address) == true) return
        lookup.warm(address)
        log(StoreLegResult(StoreLegOutcome.LATE_ADDRESS), parsed, parsed, waitedMs = 0L)
    }

    private suspend fun trip(request: Request, effect: AppEffect.EvaluateOffer, leg: PickupLeg): ResolvedTrip {
        val start = elapsedRealtime.millis()
        val parsed = effect.parsedOffer
        val result = try {
            resolveLeg(request, leg, cacheOnly = effect.recoveryRetry)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.tag(TAG).d("store leg failed: %s", t.javaClass.simpleName)
            StoreLegResult(StoreLegOutcome.FAILED)
        }
        val total = result.legMiles?.let { StoreLeg.withLeg(parsed, it) } ?: parsed
        log(result, parsed, total, waitedMs = elapsedRealtime.millis() - start)
        return ResolvedTrip(total, effect.instanceKey)
    }

    private suspend fun resolveLeg(request: Request, leg: PickupLeg, cacheOnly: Boolean): StoreLegResult {
        val waited = unlessOff { withTimeoutOrNull(StoreLeg.ADDRESS_WAIT_MS) { request.address.await() } }
        val address = when (waited) {
            is Gate.Off -> {
                request.address.complete(null)
                return StoreLegResult(StoreLegOutcome.OFF)
            }
            // The wait ran out: close it. If an address won the race at the boundary, it is used.
            is Gate.Done -> waited.value ?: if (request.address.complete(null)) null else request.address.await()
        } ?: return StoreLegResult(if (leg.ambiguous) StoreLegOutcome.AMBIGUOUS_ADDRESS else StoreLegOutcome.NO_ADDRESS)
        if (cacheOnly) return lookup.cachedLeg(address)
        // The lookup owns the deadline and says why it gave up (NO_FIX, TIMEOUT); this guard is strictly longer, so it
        // only catches a lookup that ignores its budget.
        return when (val looked = unlessOff {
            withTimeoutOrNull(StoreLeg.LOOKUP_BUDGET_MS + StoreLeg.LOOKUP_GUARD_MS) {
                lookup.leg(address, StoreLeg.LOOKUP_BUDGET_MS)
            }
        }) {
            is Gate.Off -> StoreLegResult(StoreLegOutcome.OFF)
            is Gate.Done -> looked.value ?: StoreLegResult(StoreLegOutcome.TIMEOUT)
        }
    }

    private sealed interface Gate<out T> {
        data class Done<V>(val value: V) : Gate<V>
        data object Off : Gate<Nothing>
    }

    /** [block]'s value, or [Gate.Off] the moment the switch closes, whichever comes first. */
    private suspend fun <T> unlessOff(block: suspend () -> T): Gate<T> {
        val done: Flow<Gate<T>> = flow { emit(Gate.Done(block())) }
        val off: Flow<Gate<T>> = lookup.enabled.filter { !it }.map { Gate.Off }
        return merge(done, off).first()
    }

    /** The one DEBUG line per evaluation: counts and miles only. */
    private fun log(result: StoreLegResult, parsed: ParsedOffer, total: ParsedOffer, waitedMs: Long) {
        Timber.tag(TAG).d(
            "outcome=%s batch=%s leg=%s total=%s results=%s inBox=%s houseMatch=%s streetMatch=%s fixAgeS=%s fixAccM=%s waitedMs=%d",
            result.outcome.name, miles(parsed.distanceMiles), miles(result.legMiles), miles(total.distanceMiles),
            result.results ?: "-", result.inBox ?: "-", result.houseMatch ?: "-", result.streetMatch ?: "-",
            result.fixAgeMs?.let { it / 1000L } ?: "-",
            result.fixAccuracyMeters?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "-",
            waitedMs,
        )
    }

    private fun miles(value: Double?): String = value?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "-"

    companion object {
        private const val TAG = "StoreLeg"

        /** Never on: every delivery-leg offer evaluates on its parsed miles at once. */
        val OFF = StoreLegEvaluations(StoreLegLookup.OFF) { 0L }
    }
}
