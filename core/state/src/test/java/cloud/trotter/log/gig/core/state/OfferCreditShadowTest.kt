package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.OfferCreditShadow.OfferKind
import cloud.trotter.log.gig.core.state.OfferCreditShadow.Unproven
import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.model.offer.OfferQuoteBasis
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.AcceptedOfferEconomics
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.OfferPayAttribution
import cloud.trotter.log.gig.domain.state.OfferPayFallback
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

/**
 * #1493 — the per-offer crediting shadow ([OfferCreditShadow]). The proof rule (a drop links to an offer only
 * through its own pickup's customer hash, that pickup sole at its store, and one offer quoting that store), the
 * two variants (A: add-ons; B: add-ons plus single-drop originals), the stacked original that never credits
 * early, the P7 line shape, and the retire commit's wiring.
 *
 * The shadow has no state outputs BY CONSTRUCTION: its functions return values and strings, none takes a
 * `DecisionSink` or returns a region, so there is no "with and without" state to compare. The wiring test pins
 * only that the retire commit logs. Synthetic store names, hashes and quotes; no field text.
 */
class OfferCreditShadowTest {

    private val jobId = "job"
    private val storeA = "Zeta Bakery"
    private val storeB = "Omega Grill"
    private val c1 = "custhash-one"
    private val c2 = "custhash-two"
    private val hashA = "offerAAAA-original"
    private val hashB = "offerBBBB-addon"

    private fun offer(
        hash: String,
        pay: Double?,
        stores: List<String>,
        basis: OfferQuoteBasis = OfferQuoteBasis.TOTAL,
        card: Int? = null,
    ) = AcceptedOfferEconomics(
        offerHash = hash, payAmount = pay, storeHints = stores, quoteBasis = basis, cardDropoffCount = card,
        acceptedAt = 10L,
    )

    private fun pickup(id: String, store: String?, customer: String?, confirmed: Boolean = true) = Task(
        taskId = id, jobId = jobId, phase = TaskPhase.PICKUP, expectedStoreHint = store, storeName = store,
        customerNameHash = customer, startedAt = 100L, arrivedAt = 200L, completedAt = if (confirmed) 300L else null,
    )

    private fun drop(id: String, customer: String?, minted: String? = null) = Task(
        taskId = id, jobId = jobId, phase = TaskPhase.DROPOFF, customerNameHash = customer, startedAt = 400L,
        mintedByOfferHash = minted,
    )

    private fun delivered(task: Task, at: Long = 900L) = task.copy(arrivedAt = at - 100L, completedAt = at)

    private fun job(offers: List<AcceptedOfferEconomics>, vararg tasks: Task) = Job(
        jobId = jobId, offerStoreHint = offers.flatMap { it.storeHints },
        parentOfferHash = offers.firstOrNull()?.offerHash, acceptedOffers = offers, tasks = tasks.toList(),
        startedAt = 50L,
    )

    // ---- the fixtures: pickups at two stores, one drop per customer ----

    private val p1 = pickup("p1", storeA, c1)
    private val p2 = pickup("p2", storeB, c2)
    private val d1 = drop("d1", c1, minted = hashA)
    private val d2 = drop("d2", c2, minted = hashB)

    /** An original single-drop offer at A, then an INCREMENTAL add-on whose card lists the whole route (A, B). */
    private val addOnJob = job(
        listOf(
            offer(hashA, 8.0, listOf(storeA), card = 1),
            offer(hashB, 5.0, listOf(storeA, storeB), basis = OfferQuoteBasis.INCREMENTAL),
        ),
        p1, p2, d1, d2,
    )

    // ---- the proof rule ----

    @Test
    fun `a drop links when its customer's pickup is the only one at a store one offer quotes`() {
        val shape = job(listOf(offer(hashA, 8.0, listOf(storeA), card = 1)), p1, d1)

        val link = OfferCreditShadow.link(shape, listOf(p1), delivered(d1))

        assertTrue(link.proven)
        assertEquals(0, link.offerIndex)
        assertEquals(hashA, link.offerHash)
        assertNull(link.unproven)
    }

    @Test
    fun `two pickups at the drop's store leave the link unproven`() {
        val secondAtA = pickup("p2", storeA, c2)
        val shape = job(listOf(offer(hashA, 12.0, listOf(storeA, storeB), card = 2)), p1, secondAtA, d1)

        val link = OfferCreditShadow.link(shape, listOf(p1, secondAtA), delivered(d1))

        assertFalse(link.proven)
        assertEquals(Unproven.SAME_STORE, link.unproven)
    }

    @Test
    fun `two offers quoting the drop's store leave the link unproven`() {
        val shape = job(listOf(offer(hashA, 8.0, listOf(storeA), card = 1), offer(hashB, 5.0, listOf(storeA))), p1, d1)

        assertEquals(Unproven.SAME_STORE, OfferCreditShadow.link(shape, listOf(p1), delivered(d1)).unproven)
    }

    @Test
    fun `two orders of one offer at the drop's store leave the link unproven`() {
        val shape = job(listOf(offer(hashA, 12.0, listOf(storeA, storeA), card = 2)), p1, d1)

        assertEquals(Unproven.SAME_STORE, OfferCreditShadow.link(shape, listOf(p1), delivered(d1)).unproven)
    }

    @Test
    fun `a drop with only the mint stamp is hint-only, never proven`() {
        // The drop's customer matches no pickup; its slot stamp names an offer, which is a hint, not identity.
        val stranger = drop("d1", c2, minted = hashA)
        val shape = job(listOf(offer(hashA, 8.0, listOf(storeA), card = 1)), p1, stranger)

        val link = OfferCreditShadow.link(shape, listOf(p1), delivered(stranger))

        assertFalse(link.proven)
        assertEquals(Unproven.HINT_ONLY, link.unproven)
        assertTrue(
            OfferCreditShadow.retireLines(shape, listOf(p1), delivered(stranger), at = 900L)
                .single().contains("proven=false reason=HINT_ONLY"),
        )
    }

    // ---- the variants ----

    @Test
    fun `an add-on credits under both variants once its own drop is delivered`() {
        val link = OfferCreditShadow.link(addOnJob, listOf(p1, p2), delivered(d2))
        assertEquals(1, link.offerIndex) // the INCREMENTAL card's own store is B; A belongs to the original

        val credit = OfferCreditShadow.completedBy(addOnJob, listOf(p1, p2), delivered(d2)).single()

        assertEquals(1, credit.offerIndex)
        assertEquals(OfferKind.ADD_ON, credit.kind)
        assertEquals(5.0, credit.amount!!, 0.0)
        assertEquals(1, credit.drops)
        assertTrue(credit.variantA)
        assertTrue(credit.variantB)
    }

    @Test
    fun `a single-drop original credits under variant B only`() {
        val recent = listOf(p1, p2, delivered(d2, at = 800L))

        val credit = OfferCreditShadow.completedBy(addOnJob, recent, delivered(d1)).single()

        assertEquals(0, credit.offerIndex)
        assertEquals(OfferKind.SINGLE_DROP_ORIGINAL, credit.kind)
        assertEquals(8.0, credit.amount!!, 0.0)
        assertFalse(credit.variantA)
        assertTrue(credit.variantB)
    }

    @Test
    fun `an offer already complete before the retire is not credited again`() {
        val recent = listOf(p1, p2, delivered(d2, at = 800L))
        // d2 retires a second time (resumed, then retired again): its offer was already complete.
        assertTrue(OfferCreditShadow.completedBy(addOnJob, recent, delivered(d2)).isEmpty())
    }

    @Test
    fun `a stacked original never credits before its last drop, and is in neither variant then`() {
        val stacked = job(listOf(offer(hashA, 12.0, listOf(storeA, storeB), card = 2)), p1, p2, d1, d2)

        // The first drop links (sole pickup at a store only this offer quotes) but credits nothing.
        assertTrue(OfferCreditShadow.link(stacked, listOf(p1, p2), delivered(d1)).proven)
        assertTrue(OfferCreditShadow.completedBy(stacked, listOf(p1, p2), delivered(d1)).isEmpty())

        val afterFirst = listOf(p1, p2, delivered(d1, at = 800L))
        val last = OfferCreditShadow.completedBy(stacked, afterFirst, delivered(d2)).single()
        assertEquals(OfferKind.STACKED_ORIGINAL, last.kind)
        assertFalse(last.variantA)
        assertFalse(last.variantB)
    }

    @Test
    fun `an unconfirmed pickup of the offer holds the credit`() {
        // One customer, two stores, one drop: the second store's items are still in the store until its pickup
        // is confirmed (#759 F1), so the delivered drop alone does not complete the offer.
        val sameCustomerAtB = pickup("p2", storeB, c1, confirmed = false)
        val twoStores = job(listOf(offer(hashA, 9.0, listOf(storeA, storeB), card = 1)), p1, sameCustomerAtB, d1)

        assertTrue(OfferCreditShadow.link(twoStores, listOf(p1, sameCustomerAtB), delivered(d1)).proven)
        assertTrue(OfferCreditShadow.completedBy(twoStores, listOf(p1, sameCustomerAtB), delivered(d1)).isEmpty())

        val confirmed = sameCustomerAtB.copy(completedAt = 350L)
        val credit = OfferCreditShadow.completedBy(twoStores, listOf(p1, confirmed), delivered(d1)).single()
        assertEquals(OfferKind.SINGLE_DROP_ORIGINAL, credit.kind)
    }

    @Test
    fun `a two-store one-customer original credits under B despite its second minted placeholder`() {
        // Production mints one dropoff placeholder per merchant order, so a [A, B] original whose card says 1 drop
        // carries a second, never-delivered placeholder. The card's count governs; the leftover does not hold B back.
        val sameCustomerAtB = pickup("p2", storeB, c1)
        val leftover = drop("d1b", customer = null, minted = hashA)
        val twoStores = job(
            listOf(offer(hashA, 9.0, listOf(storeA, storeB), card = 1)), p1, sameCustomerAtB, d1, leftover,
        )

        val credit = OfferCreditShadow.completedBy(twoStores, listOf(p1, sameCustomerAtB), delivered(d1)).single()
        assertEquals(OfferKind.SINGLE_DROP_ORIGINAL, credit.kind)
        assertTrue(credit.variantB)
    }

    // ---- Sol round 1: same-store add-on, unknown drop count, displacement ----

    @Test
    fun `a same-store INCREMENTAL add-on keeps its own order, so the shared store stays unproven`() {
        // Original [A]; the add-on card lists the whole route [A, A]. One open pickup at A absorbed both orders and
        // recorded both customers. A set subtraction left the add-on no store, proving its customer to the original.
        val bothCustomers = p1.copy(customerNameHash = c2)
        val addOnDrop = drop("d2", c2, minted = hashB)
        val sameStore = job(
            listOf(
                offer(hashA, 8.0, listOf(storeA), card = 1),
                offer(hashB, 5.0, listOf(storeA, storeA), basis = OfferQuoteBasis.INCREMENTAL),
            ),
            p1, d1, addOnDrop,
        )
        val recent = listOf(bothCustomers)

        assertEquals(Unproven.SAME_STORE, OfferCreditShadow.link(sameStore, recent, delivered(addOnDrop)).unproven)
        assertTrue(OfferCreditShadow.completedBy(sameStore, recent, delivered(addOnDrop)).isEmpty())
    }

    @Test
    fun `a +3 stops add-on that minted two drops does not credit at its first`() {
        // [A, B] "+3 stops": B is new (one pickup), so the add-on minted two drops. Only the first is delivered.
        val firstAtB = drop("dB1", c2, minted = hashB)
        val secondAtB = drop("dB2", null, minted = hashB)
        val twoDrops = job(
            listOf(
                offer(hashA, 8.0, listOf(storeA), card = 1),
                offer(hashB, 7.0, listOf(storeA, storeB), basis = OfferQuoteBasis.INCREMENTAL),
            ),
            p1, p2, d1, firstAtB, secondAtB,
        )

        assertTrue(OfferCreditShadow.link(twoDrops, listOf(p1, p2), delivered(firstAtB)).proven)
        assertTrue(OfferCreditShadow.completedBy(twoDrops, listOf(p1, p2), delivered(firstAtB)).isEmpty())
    }

    @Test
    fun `an INCREMENTAL add-on with no minted drop has an unknown drop count`() {
        val unstamped = drop("dX", c2)
        val unknown = job(
            listOf(
                offer(hashA, 8.0, listOf(storeA), card = 1),
                offer(hashB, 5.0, listOf(storeA, storeB), basis = OfferQuoteBasis.INCREMENTAL),
            ),
            p1, p2, d1, unstamped,
        )

        val link = OfferCreditShadow.link(unknown, listOf(p1, p2), delivered(unstamped))

        assertEquals(Unproven.UNKNOWN_DROP_COUNT, link.unproven)
        assertTrue(OfferCreditShadow.completedBy(unknown, listOf(p1, p2), delivered(unstamped)).isEmpty())
    }

    @Test
    fun `a displacement that completes a proven offer logs its credit once`() {
        // The add-on's drop arrived; the next drop's navigation screen displaces it (no retire commit).
        val stepper = PlatformRegionStepper()
        val region = PlatformRegion(
            platform = Platform.DoorDash, mode = Mode.Online, session = Session("s", startedAt = 0L),
            activeJob = addOnJob, activeTask = d2.copy(arrivedAt = 850L), recentTasks = listOf(p1, p2),
        )
        val nextDrop = Observation.Screen(
            timestamp = 1_000L, captureId = null, ruleId = "test.dropoff_nav", metadata = ReplayMetadata.EMPTY,
            flow = Flow.TaskDropoffNavigation, modeHint = Mode.Online,
            parsed = ParsedFields.TaskFields(
                phase = TaskPhase.DROPOFF, subFlow = TaskSubFlow.NAVIGATION,
                customerNameHash = c1, customerAddressHash = "addr-one",
            ),
        )

        val displaced = stepper.updateTaskLifecycle(
            DecisionSink(), region, Flow.TaskDropoffArrived, Flow.TaskDropoffNavigation, nextDrop, TransitionPolicy(),
        )
        assertTrue(displaced.recentTasks.any { it.taskId == "d2" && it.completedAt != null })
        assertTrue(logged.contains(
            "#1493 shadow link: job=job drop=d2 via=displaced proven=true offer=offerBBB delivered=true at=1000",
        ))

        // The next drop's retire commit: offer B is already complete, so it is not credited again.
        val next = requireNotNull(displaced.activeTask).copy(arrivedAt = 1_100L)
        stepper.retireActiveTask(DecisionSink(), displaced.copy(activeTask = next), timestamp = 1_200L)

        val addOnCredits = logged.filter { it.startsWith("#1493 shadow credit: job=job offer=offerBBB") }
        assertEquals(
            listOf(
                "#1493 shadow credit: job=job offer=offerBBB via=displaced kind=ADD_ON amount=500c drops=1 " +
                    "variantA=true variantB=true at=1000",
            ),
            addOnCredits,
        )
    }

    // ---- the lines (P7) ----

    @Test
    fun `lines carry ids, offer-hash prefixes, cents and flags, never a store or a customer hash`() {
        val lines = OfferCreditShadow.retireLines(addOnJob, listOf(p1, p2), delivered(d2), at = 900L) +
            OfferCreditShadow.writeLine(
                "close", addOnJob, listOf(p1, p2, delivered(d2)), delivered(d2),
                OfferPayFallback.Result(
                    share = 5.0, eligibleButUnsplit = false, attributedOfferHash = hashB,
                    arm = OfferPayAttribution.PER_OFFER_STORE,
                ),
                receiptPay = null, at = 950L,
            )

        assertEquals(3, lines.size)
        assertEquals(
            "#1493 shadow link: job=job drop=d2 via=retire proven=true offer=offerBBB delivered=true at=900",
            lines[0],
        )
        assertEquals(
            "#1493 shadow credit: job=job offer=offerBBB via=retire kind=ADD_ON amount=500c drops=1 " +
                "variantA=true variantB=true at=900",
            lines[1],
        )
        assertEquals(
            "#1493 shadow write: site=close job=job drop=d2 link=offerBBB offerShare=500c arm=PER_OFFER_STORE " +
                "paidFrom=offerBBB receipt=- at=950",
            lines[2],
        )
        for (line in lines) {
            assertTrue(line.startsWith(OfferCreditShadow.PREFIX))
            for (secret in listOf(storeA, storeB, c1, c2, "Zeta", "Omega", "custhash")) {
                assertFalse("$secret leaked into: $line", line.contains(secret))
            }
        }
    }

    // ---- the wiring: a retire commit logs the shadow ----

    private val logged = mutableListOf<String>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            if (tag == "StateMachine") logged += message
        }
    }

    @Before fun plant() = Timber.plant(tree)

    @After fun uproot() = Timber.uproot(tree)

    @Test
    fun `a dropoff retire commit logs its link and the offer it completes`() {
        val live = d2.copy(arrivedAt = 850L)
        val region = PlatformRegion(
            platform = Platform.DoorDash, mode = Mode.Online, session = Session("s", startedAt = 0L),
            activeJob = addOnJob, activeTask = live, recentTasks = listOf(p1, p2),
        )

        PlatformRegionStepper().retireActiveTask(DecisionSink(), region, timestamp = 900L)

        val shadow = logged.filter { it.startsWith(OfferCreditShadow.PREFIX) }
        assertEquals(
            listOf(
                "#1493 shadow link: job=job drop=d2 via=retire proven=true offer=offerBBB delivered=true at=900",
                "#1493 shadow credit: job=job offer=offerBBB via=retire kind=ADD_ON amount=500c drops=1 " +
                    "variantA=true variantB=true at=900",
            ),
            shadow,
        )
    }
}
