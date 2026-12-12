package cloud.trotter.log.gig.domain.location

import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * #1729: the phone's address lookup (Android's `Geocoder`, `:core:location`). The only caller is the store-leg
 * lookup, and only with the store distance lookup switch on.
 */
interface StoreGeocoder {
    /** False when the phone has no geocoder; the lookup then never runs. */
    val available: Boolean

    /**
     * Up to [StoreLeg.MAX_RESULTS] results for [address] inside [box], or null when the lookup failed (an error, or
     * no answer within the adapter's own bound) or [allowed] said no. [allowed] is the authoritative switch: the
     * adapter reads it immediately before the request leaves the phone, on whatever thread finally sends it, so a
     * request queued behind another is dropped if the switch closed meanwhile. Never throws, and never logs the
     * address or the provider's text.
     */
    suspend fun lookup(address: String, box: SearchBox, allowed: () -> Boolean): List<GeocodeCandidate>?
}

/**
 * #1729: the drive to the store, as the side-effect engine's store-leg evaluation asks for it. Implemented by
 * `StoreLegRepository` (`:core:data`); [OFF] stands in where no lookup is wired (tests, a build without one).
 */
interface StoreLegLookup {
    /** The authoritative switch: closed means no request is dispatched, and every wait ends the moment it closes. */
    val enabled: StateFlow<Boolean>

    /** False when the phone has no geocoder. */
    val available: Boolean

    /**
     * The leg for [address] from where the phone is, within [budgetMs] for the fix and the lookup together. A lookup
     * still running at the budget keeps running and only fills the cache ([StoreLegOutcome.TIMEOUT]).
     */
    suspend fun leg(address: PickupAddress, budgetMs: Long): StoreLegResult

    /** Starts a lookup for [address] whose answer only fills the cache (a late address, #1729 A1). Never waits. */
    fun warm(address: PickupAddress)

    /**
     * #1773: the leg for [address] from the cache alone, behind the same gates, fix rule and cache rules as [leg]. It
     * sends no request and waits for no fix: nothing cached is [StoreLegOutcome.NOT_CACHED].
     */
    suspend fun cachedLeg(address: PickupAddress): StoreLegResult

    companion object {
        /** A lookup that is never on: every store-leg offer evaluates on its parsed miles. */
        val OFF: StoreLegLookup = object : StoreLegLookup {
            override val enabled: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
            override val available: Boolean = false
            override suspend fun leg(address: PickupAddress, budgetMs: Long) = StoreLegResult(StoreLegOutcome.OFF)
            override fun warm(address: PickupAddress) = Unit
            override suspend fun cachedLeg(address: PickupAddress) = StoreLegResult(StoreLegOutcome.OFF)
        }
    }
}
