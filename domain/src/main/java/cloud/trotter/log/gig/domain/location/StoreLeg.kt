package cloud.trotter.log.gig.domain.location

import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * #1729: the drive to the store for an offer whose rule declares `distanceBasis: "delivery_leg"`. Pure, no clock, no
 * Android type: the one owner of the search area sent to the geocoder, the candidate match, the road factor and the
 * measure. The edge (`StoreLegRepository`, `StoreLegEvaluations`) owns every side effect.
 *
 * Privacy (principle 6): the geocoder receives the store's street address and [searchBox], whose bounds depend only on
 * the fix rounded to [CENTRE_STEP_DEG] (about 7 miles). The exact fix never leaves the phone: it picks among the
 * results and measures the leg here. No value of this file is ever logged.
 */
object StoreLeg {
    /** Straight line to road miles. Geometry, not a platform value; learned per platform later, like the shop pace. */
    const val ROAD_FACTOR = 1.3

    /** The search area's half height in degrees of latitude: 0.7 degrees tall, about 48 miles. */
    const val BOX_HALF_SIDE_DEG = 0.35

    /** The fix is rounded to this step before it shapes the search area. */
    const val CENTRE_STEP_DEG = 0.1

    /** Floor on the cosine that widens the longitude half side, so the box stays finite near the poles. */
    const val MIN_COS = 0.2

    /** Results asked of the geocoder. */
    const val MAX_RESULTS = 5

    /** A leg longer than this is not a store the dasher would drive to for one batch: no leg. */
    const val MAX_LEG_MILES = 25.0

    /** Two matching results further apart than this are two places: the match is ambiguous and nothing is used. */
    const val SAME_PLACE_MILES = 0.1

    /** A fix less accurate than this is never used to measure. */
    const val MAX_FIX_ACCURACY_METERS = 100.0

    /** While the odometer is paused or stopped, a fix older than this is not where the phone is. */
    const val PAUSED_FIX_MAX_AGE_MS = 15 * 60_000L

    /**
     * How long an evaluation waits for the frame that shows the store's address. An engine budget for every rule
     * that declares `delivery_leg` (the settle time of the platform's map pin, fielded at 250-400 ms), not a
     * platform value.
     */
    const val ADDRESS_WAIT_MS = 1_200L

    /** How long an evaluation waits for a fix and the lookup together. A later answer only fills the cache. */
    const val LOOKUP_BUDGET_MS = 2_500L

    /**
     * The evaluation's own guard past [LOOKUP_BUDGET_MS]. The lookup owns the deadline and returns a typed outcome
     * (`NO_FIX`, `TIMEOUT`); this margin only catches a lookup that ignores its budget, so it never masks one.
     */
    const val LOOKUP_GUARD_MS = 500L

    /** How long "no acceptable result" is remembered for one address in one search cell. */
    const val NEGATIVE_TTL_MS = 6 * 60 * 60_000L

    /** Store positions kept in memory, least recently used dropped first. */
    const val CACHE_SIZE = 64

    private const val METERS_TO_MILES = 0.000621371

    /** The rounded cell a fix falls in: the only location-shaped value the search area depends on. */
    data class Cell(val latTenths: Long, val lngTenths: Long) {
        val latitude: Double get() = latTenths / 10.0
        val longitude: Double get() = lngTenths / 10.0
    }

    fun cellOf(fix: Coordinates): Cell =
        Cell((fix.latitude * 10.0).roundToLong(), (fix.longitude * 10.0).roundToLong())

    /**
     * The search area for [fix]: a box around the rounded [cellOf] centre, half height [BOX_HALF_SIDE_DEG], longitude
     * half side widened by the ROUNDED latitude's cosine (so the bounds of two fixes in one cell are identical), clamped
     * to legal latitudes and longitudes.
     */
    fun searchBox(fix: Coordinates): SearchBox {
        val cell = cellOf(fix)
        val lat = cell.latitude
        val lng = cell.longitude
        val halfLng = BOX_HALF_SIDE_DEG / max(MIN_COS, cos(Math.toRadians(lat)))
        return SearchBox(
            lowerLeftLat = (lat - BOX_HALF_SIDE_DEG).coerceIn(-90.0, 90.0),
            lowerLeftLng = (lng - halfLng).coerceIn(-180.0, 180.0),
            upperRightLat = (lat + BOX_HALF_SIDE_DEG).coerceIn(-90.0, 90.0),
            upperRightLng = (lng + halfLng).coerceIn(-180.0, 180.0),
        )
    }

    /**
     * The store among [candidates]: inside [box] (the geocoder treats bounds as a hint), the same house number as
     * [address], and the same street once [normalizeStreet] has dropped directionals and unified suffixes. Two or more
     * survivors further than [SAME_PLACE_MILES] apart are ambiguous (no store); otherwise the one nearest [fix].
     */
    fun pick(candidates: List<GeocodeCandidate>, address: PickupAddress, box: SearchBox, fix: Coordinates): Pick {
        val inBox = candidates.filter { box.contains(it.latitude, it.longitude) }
        val house = inBox.filter { it.houseNumber?.trim().equals(address.houseNumber, ignoreCase = true) }
        val wanted = normalizeStreet(address.street)
        val street = house.filter { wanted.isNotEmpty() && normalizeStreet(it.street) == wanted }
        val points = street.map { Coordinates(it.latitude, it.longitude) }
        val spread = points.any { a -> points.any { b -> miles(a, b) > SAME_PLACE_MILES } }
        val store = if (spread) null else points.minByOrNull { miles(fix, it) }
        return Pick(store, results = candidates.size, inBox = inBox.size, houseMatch = house.size, streetMatch = street.size)
    }

    /** The drive from [fix] to [store]: straight line times [ROAD_FACTOR], to 0.1 mi; null past [MAX_LEG_MILES]. */
    fun legMiles(fix: Coordinates, store: Coordinates): Double? =
        tenths(miles(fix, store) * ROAD_FACTOR).takeIf { it <= MAX_LEG_MILES }

    /** [offer] with [legMiles] added to its parsed miles; unchanged when it parsed no positive distance. */
    fun withLeg(offer: ParsedOffer, legMiles: Double): ParsedOffer {
        val parsed = offer.distanceMiles?.takeIf { it > 0.0 } ?: return offer
        return offer.copy(distanceMiles = tenths(parsed + legMiles))
    }

    /**
     * [fix]'s position when it can measure: accurate to [MAX_FIX_ACCURACY_METERS], and either taken during the
     * odometer's CURRENT tracking run ([currentRun], null when it is not tracking; any age: its location request moves
     * only after 5 m, so an old fix of this run means the phone has not moved) or at most [PAUSED_FIX_MAX_AGE_MS] old by
     * the monotonic clock. A fix from an earlier run is not proof the phone stayed put, so it gets the age limit too.
     */
    fun usableFix(fix: StoreLegFix?, currentRun: Long?, nowMonotonicMs: Long): Coordinates? {
        if (fix == null) return null
        val position = fix.coordinates
        if (!position.latitude.isFinite() || !position.longitude.isFinite()) return null
        val accuracy = position.accuracyMeters ?: return null
        if (accuracy > MAX_FIX_ACCURACY_METERS) return null
        if (currentRun != null && fix.trackingRun == currentRun) return position
        val at = position.monotonicMs ?: return null
        return position.takeIf { nowMonotonicMs - at in 0..PAUSED_FIX_MAX_AGE_MS }
    }

    /**
     * A street name in one form: lowercase, the part before a comma, punctuation dropped, directionals dropped, common
     * suffixes unified ("N Sample Street" and "Sample St." are both "sample st").
     */
    fun normalizeStreet(raw: String?): String =
        (raw ?: "").lowercase(Locale.ROOT).substringBefore(',')
            .replace(NON_ALPHANUMERIC, " ")
            .split(' ')
            .filter { it.isNotEmpty() && it !in DIRECTIONALS }
            .joinToString(" ") { SUFFIXES[it] ?: it }

    private fun miles(a: Coordinates, b: Coordinates): Double = a.distanceTo(b) * METERS_TO_MILES

    private fun tenths(value: Double): Double = (value * 10.0).roundToLong() / 10.0

    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

    private val DIRECTIONALS = setOf(
        "n", "s", "e", "w", "ne", "nw", "se", "sw",
        "north", "south", "east", "west", "northeast", "northwest", "southeast", "southwest",
    )

    private val SUFFIXES: Map<String, String> = mapOf(
        "street" to "st", "road" to "rd", "avenue" to "ave", "av" to "ave", "boulevard" to "blvd", "drive" to "dr",
        "lane" to "ln", "parkway" to "pkwy", "highway" to "hwy", "court" to "ct", "place" to "pl", "circle" to "cir",
        "trail" to "trl", "freeway" to "fwy",
    )

    /** What [pick] found: the store, or null, and the counts the diagnostic line carries. Never a coordinate in a log. */
    data class Pick(
        val store: Coordinates?,
        val results: Int,
        val inBox: Int,
        val houseMatch: Int,
        val streetMatch: Int,
    )
}

/**
 * #1729: the odometer's newest accurate raw fix and the tracking run it was taken in (a number that grows each time
 * tracking starts). In memory only, never logged.
 */
data class StoreLegFix(val coordinates: Coordinates, val trackingRun: Long)

/** The area the geocoder searches, in degrees. Depends only on the rounded fix ([StoreLeg.searchBox]). */
data class SearchBox(
    val lowerLeftLat: Double,
    val lowerLeftLng: Double,
    val upperRightLat: Double,
    val upperRightLng: Double,
) {
    fun contains(latitude: Double, longitude: Double): Boolean =
        latitude in lowerLeftLat..upperRightLat && longitude in lowerLeftLng..upperRightLng
}

/** One geocoder result: its position, house number and street (Android's `subThoroughfare` and `thoroughfare`). */
data class GeocodeCandidate(
    val latitude: Double,
    val longitude: Double,
    val houseNumber: String?,
    val street: String?,
)

/** Every way a store-leg evaluation can end. Each is a DEBUG outcome; every one but [LEG] and [CACHED] uses the parsed miles. */
enum class StoreLegOutcome {
    /** A fresh lookup found the store. */
    LEG,

    /** The store's position came from the in-memory cache: no request. */
    CACHED,

    /** The switch is off. */
    OFF,

    /** The phone has no geocoder. */
    NO_GEOCODER,

    /** No frame of the visit showed the store's address within [StoreLeg.ADDRESS_WAIT_MS]. */
    NO_ADDRESS,

    /** The frame showed more than one address, so none was sent. */
    AMBIGUOUS_ADDRESS,

    /** The address arrived after the evaluation; it only warmed the cache. */
    LATE_ADDRESS,

    /** No usable fix within the lookup budget. */
    NO_FIX,

    /** The geocoder answered, and no result was the store (or two were, far apart, or the leg was too long). */
    NO_MATCH,

    /** The geocoder failed (an error or no answer at all); not cached, the next presentation retries. */
    FAILED,

    /** The lookup outran [StoreLeg.LOOKUP_BUDGET_MS]; its answer, when it comes, only fills the cache. */
    TIMEOUT,

    /** A cache-only read (the retry after a crash restore, #1773) found nothing cached; no request was sent. */
    NOT_CACHED,
}

/**
 * The answer for one evaluation: the outcome, the leg when there is one, and the counts the one DEBUG line carries
 * (results, in the box, house number match, street match, the fix's age and accuracy). Never an address or a
 * coordinate.
 */
data class StoreLegResult(
    val outcome: StoreLegOutcome,
    val legMiles: Double? = null,
    val results: Int? = null,
    val inBox: Int? = null,
    val houseMatch: Int? = null,
    val streetMatch: Int? = null,
    val fixAgeMs: Long? = null,
    val fixAccuracyMeters: Double? = null,
)
