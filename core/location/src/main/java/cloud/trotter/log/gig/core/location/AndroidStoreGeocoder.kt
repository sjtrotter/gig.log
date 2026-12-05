package cloud.trotter.log.gig.core.location

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import cloud.trotter.log.gig.domain.location.GeocodeCandidate
import cloud.trotter.log.gig.domain.location.SearchBox
import cloud.trotter.log.gig.domain.location.StoreGeocoder
import cloud.trotter.log.gig.domain.location.StoreLeg
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * #1729: the store distance lookup's address lookup, Android's [Geocoder] (served by Google Play services on a Pixel),
 * bounded to the [SearchBox] around the rounded fix. Called only by `StoreLegRepository`, only with the switch on.
 *
 * - API 33+: the listener overload. `onError` exists only from API 34, so on API 33 a failure never calls back and
 *   the outer [TIMEOUT_MS] is what ends the wait.
 * - API 30-32: the deprecated blocking overload on one dedicated thread, awaited from a scope of its own: a blocking
 *   call cannot be cancelled, so the caller stops waiting at [TIMEOUT_MS] and a late answer is dropped.
 *
 * Fails to null, never throws. Logs at DEBUG only, under `StoreLeg`, and only an exception's class name: never the
 * address, a coordinate, or the provider's text (its message can echo the query).
 */
@Singleton
class AndroidStoreGeocoder @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : StoreGeocoder {

    private val geocoder: Geocoder by lazy { Geocoder(context, Locale.US) }

    /** API 30-32 only: one thread, so blocking lookups queue instead of piling up. */
    private val blockingScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())
    }

    override val available: Boolean get() = Geocoder.isPresent()

    override suspend fun lookup(address: String, box: SearchBox): List<GeocodeCandidate>? = try {
        withTimeoutOrNull(TIMEOUT_MS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine<List<GeocodeCandidate>?> { cont ->
                    geocoder.getFromLocationName(
                        address, StoreLeg.MAX_RESULTS,
                        box.lowerLeftLat, box.lowerLeftLng, box.upperRightLat, box.upperRightLng,
                        object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses.map { it.toCandidate() })
                            }

                            override fun onError(errorMessage: String?) {
                                // API 34+. The message is the provider's text: never logged.
                                if (cont.isActive) cont.resume(null)
                            }
                        },
                    )
                }
            } else {
                block(address, box)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // IOException (no network, no service), IllegalArgumentException (a bound out of range) and anything else.
        Timber.tag(TAG).d("geocoder failed: %s", e.javaClass.simpleName)
        null
    }

    @Suppress("DEPRECATION") // the only overload below API 33; the listener path covers 33+
    private suspend fun block(address: String, box: SearchBox): List<GeocodeCandidate>? =
        blockingScope.async {
            geocoder.getFromLocationName(
                address, StoreLeg.MAX_RESULTS,
                box.lowerLeftLat, box.lowerLeftLng, box.upperRightLat, box.upperRightLng,
            )?.map { it.toCandidate() }
        }.await()

    private fun Address.toCandidate() = GeocodeCandidate(
        latitude = latitude,
        longitude = longitude,
        houseNumber = subThoroughfare,
        street = thoroughfare,
    )

    private companion object {
        const val TAG = "StoreLeg"

        /** The adapter's own bound; an evaluation stops waiting much sooner ([StoreLeg.LOOKUP_BUDGET_MS]). */
        const val TIMEOUT_MS = 8_000L
    }
}
