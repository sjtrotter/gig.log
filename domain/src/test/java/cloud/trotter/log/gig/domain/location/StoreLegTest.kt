package cloud.trotter.log.gig.domain.location

import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.evaluation.evaluatedMiles
import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.offer.PickupAddress
import cloud.trotter.log.gig.domain.model.order.OrderType
import cloud.trotter.log.gig.domain.model.order.ParsedOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

/**
 * #1729 — the store leg's pure owner: the search area sent off the phone (rounded fix only), the candidate match,
 * the road-factor measure, and the one place the leg joins the offer before the unchanged evaluator.
 */
class StoreLegTest {

    private val address = PickupAddress.parse("300 Sample St")!!

    private fun fix(lat: Double, lng: Double, accuracy: Double? = 10.0, monotonic: Long? = 1_000L) =
        Coordinates(lat, lng, accuracyMeters = accuracy, monotonicMs = monotonic)

    private fun candidate(lat: Double, lng: Double, house: String? = "300", street: String? = "Sample Street") =
        GeocodeCandidate(lat, lng, house, street)

    // ── The search area ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `two fixes in one rounded cell send identical bounds`() {
        val a = StoreLeg.searchBox(fix(32.7612, -97.3311))
        val b = StoreLeg.searchBox(fix(32.7889, -97.3488))
        assertEquals("the bounds depend on the rounded fix only", a, b)
    }

    @Test
    fun `the box reaches every point near the true fix, even from a cell's edge`() {
        for (lat in listOf(0.049, 12.349, 32.75, 45.049, 59.951)) {
            for (lng in listOf(-97.349, 10.051)) {
                val box = StoreLeg.searchBox(fix(lat, lng))
                val reach = 0.29
                val lngReach = reach / cos(Math.toRadians(lat))
                for ((dLat, dLng) in listOf(reach to 0.0, -reach to 0.0, 0.0 to lngReach, 0.0 to -lngReach)) {
                    assertTrue("($lat,$lng)+($dLat,$dLng) outside $box", box.contains(lat + dLat, lng + dLng))
                }
            }
        }
    }

    @Test
    fun `the longitude half side widens with latitude and stays legal`() {
        val equator = StoreLeg.searchBox(fix(0.0, 0.0))
        val north = StoreLeg.searchBox(fix(60.0, 0.0))
        assertTrue(north.upperRightLng - north.lowerLeftLng > equator.upperRightLng - equator.lowerLeftLng)
        val pole = StoreLeg.searchBox(fix(89.97, 179.96))
        assertEquals(90.0, pole.upperRightLat, 0.0)
        assertEquals(180.0, pole.upperRightLng, 0.0)
        assertTrue(pole.lowerLeftLng >= -180.0)
    }

    // ── The match ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the store is the in-box result with the house number and street, nearest the fix`() {
        val here = fix(32.75, -97.33)
        val box = StoreLeg.searchBox(here)
        val pick = StoreLeg.pick(
            listOf(
                candidate(32.76, -97.32, street = "N Sample St."),
                candidate(32.7601, -97.3201),
                candidate(40.0, -80.0),
                candidate(32.70, -97.30, house = "310"),
            ),
            address, box, here,
        )
        assertEquals(Coordinates(32.76, -97.32), pick.store)
        assertEquals(4, pick.results)
        assertEquals(3, pick.inBox)
        assertEquals(2, pick.houseMatch)
        assertEquals(2, pick.streetMatch)
    }

    @Test
    fun `the same house number on another street is no store`() {
        val here = fix(32.75, -97.33)
        val pick = StoreLeg.pick(listOf(candidate(32.76, -97.32, street = "Other Street")), address, StoreLeg.searchBox(here), here)
        assertNull(pick.store)
        assertEquals(1, pick.houseMatch)
        assertEquals(0, pick.streetMatch)
    }

    @Test
    fun `an abbreviation and a directional still match`() {
        assertEquals(StoreLeg.normalizeStreet("Sample St"), StoreLeg.normalizeStreet("North Sample Street"))
        assertEquals(StoreLeg.normalizeStreet("Sample Blvd."), StoreLeg.normalizeStreet("Sample Boulevard"))
        assertEquals("sample pkwy", StoreLeg.normalizeStreet("Sample Parkway, Springfield"))
    }

    @Test
    fun `two matches far apart are ambiguous, and no store`() {
        val here = fix(32.75, -97.33)
        val pick = StoreLeg.pick(listOf(candidate(32.76, -97.32), candidate(32.90, -97.20)), address, StoreLeg.searchBox(here), here)
        assertNull(pick.store)
        assertEquals(2, pick.streetMatch)
    }

    // ── The measure ────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the leg is the straight line times the road factor, to a tenth of a mile`() {
        val here = Coordinates(32.75, -97.33)
        val store = Coordinates(32.77, -97.33)
        val straightMiles = here.distanceTo(store) * 0.000621371
        assertEquals(Math.round(straightMiles * StoreLeg.ROAD_FACTOR * 10.0) / 10.0, StoreLeg.legMiles(here, store)!!, 1e-9)
        assertNull("a leg past the cap is no leg", StoreLeg.legMiles(here, Coordinates(33.5, -97.33)))
    }

    @Test
    fun `the leg adds to a positive parsed distance and leaves none alone`() {
        val offer = ParsedOffer(offerHash = "h", payAmount = 12.05, distanceMiles = 3.4)
        assertEquals(5.6, StoreLeg.withLeg(offer, 2.2).distanceMiles!!, 1e-9)
        assertEquals("only the miles move", offer.copy(distanceMiles = 5.6), StoreLeg.withLeg(offer, 2.2))
        val none = offer.copy(distanceMiles = null)
        assertSame(none, StoreLeg.withLeg(none, 2.2))
        val zero = offer.copy(distanceMiles = 0.0)
        assertSame(zero, StoreLeg.withLeg(zero, 2.2))
    }

    @Test
    fun `a fix of the current tracking run measures at any age, any other only while fresh, never when inaccurate`() {
        val old = fix(32.75, -97.33, monotonic = 0L)
        val thisRun = StoreLegFix(old, trackingRun = 2L)
        val longAgo = 10 * 60 * 60_000L
        assertEquals("this run: any age", old, StoreLeg.usableFix(thisRun, currentRun = 2L, nowMonotonicMs = longAgo))
        assertNull("an earlier run, past the limit: not where the phone is now",
            StoreLeg.usableFix(thisRun, currentRun = 3L, nowMonotonicMs = StoreLeg.PAUSED_FIX_MAX_AGE_MS + 1))
        assertEquals("an earlier run, within the limit", old,
            StoreLeg.usableFix(thisRun, currentRun = 3L, nowMonotonicMs = StoreLeg.PAUSED_FIX_MAX_AGE_MS))
        assertNull("not tracking, past the limit", StoreLeg.usableFix(thisRun, currentRun = null, nowMonotonicMs = StoreLeg.PAUSED_FIX_MAX_AGE_MS + 1))
        assertEquals("not tracking, within the limit", old, StoreLeg.usableFix(thisRun, currentRun = null, nowMonotonicMs = 60_000L))
        assertNull(StoreLeg.usableFix(StoreLegFix(fix(32.75, -97.33, accuracy = 150.0), 2L), currentRun = 2L, nowMonotonicMs = 0L))
        assertNull(StoreLeg.usableFix(StoreLegFix(fix(32.75, -97.33, accuracy = null), 2L), currentRun = 2L, nowMonotonicMs = 0L))
        assertNull(StoreLeg.usableFix(null, currentRun = 2L, nowMonotonicMs = 0L))
    }

    // ── The evaluation (developer answer: time, $/mi and $/hr all move with the leg) ──────────────

    @Test
    fun `estimated time, dollars per mile and dollars per hour all move with the leg`() {
        val offer = ParsedOffer(
            offerHash = "h", payAmount = 22.37, distanceMiles = 13.7, itemCount = 7,
            orders = listOf(ParsedOrder(0, OrderType.SHOP_FOR_ITEMS, "", 7, false, emptySet())),
        )
        val config = EvaluationConfig()
        val batch = OfferEvaluator().evaluate(offer, config)
        val total = OfferEvaluator().evaluate(StoreLeg.withLeg(offer, 2.0), config)
        assertEquals(15.7, total.distanceMiles, 1e-9)
        assertTrue("time grows with the drive", total.estimatedTimeMinutes > batch.estimatedTimeMinutes)
        assertTrue("\$/mi falls", total.dollarsPerMile < batch.dollarsPerMile)
        assertTrue("\$/hr falls", total.dollarsPerHour < batch.dollarsPerHour)
        assertTrue("cost grows", total.fuelCostEstimate > batch.fuelCostEstimate)
    }

    @Test
    fun `records show the evaluated miles only when they differ by a store leg`() {
        val offer = ParsedOffer(offerHash = "h", payAmount = 10.0, distanceMiles = 3.4)
        val config = EvaluationConfig()
        val wholeTrip = OfferEvaluator().evaluate(offer, config)
        assertEquals("whole trip: the parsed miles, as before", 3.4, offer.evaluatedMiles(wholeTrip)!!, 0.0)
        val withLeg = OfferEvaluator().evaluate(StoreLeg.withLeg(offer, 1.2), config)
        assertEquals(4.6, offer.evaluatedMiles(withLeg)!!, 1e-9)
        assertEquals("no evaluation: the parsed miles", 3.4, offer.evaluatedMiles(null)!!, 0.0)
        val noMiles = offer.copy(distanceMiles = null)
        assertNull(noMiles.evaluatedMiles(OfferEvaluator().evaluate(noMiles, config)))
        val incremental = offer.copy(quoteBasis = OfferQuoteBasis.INCREMENTAL)
        assertEquals(3.4, incremental.evaluatedMiles(OfferEvaluator().evaluate(incremental, config))!!, 0.0)
    }
}
