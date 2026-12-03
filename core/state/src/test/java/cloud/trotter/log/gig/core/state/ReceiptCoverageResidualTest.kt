package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.JobReceiptAnchors
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.ReceiptCoverage
import cloud.trotter.log.gig.domain.state.ReceiptScope
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1084 — the receipt-coverage residuals of #1073 (PR #1075): three regression tests round 17 of that review deleted,
 * restored against today's types, and the #1081 characterization widened from one exit to every exit.
 *
 * Fixtures come from [RS]; [ReceiptFold] applies the engine's `effects_fired` dedup, so a completion minted twice
 * keeps its FIRST payload, as `app_events` would.
 */
class ReceiptCoverageResidualTest {

    private fun sessionEnded(at: Long) = Observation.Screen(
        timestamp = at, captureId = "cap-$at", ruleId = "doordash.screen.dash_summary",
        metadata = ReplayMetadata.EMPTY, flow = Flow.SessionEnded, modeHint = Mode.Offline,
        parsed = ParsedFields.SessionEndedFields(totalEarnings = 40.0),
    )

    private fun graceCommit(at: Long) = RS.timeout(at, TimeoutType.GRACE_COMMIT)

    /** A live job with no accepted offer, so no fresh read can prove anything. */
    private fun bareJob(vararg tasks: Task) = Job(
        "J1", offerStoreHint = emptyList(), parentOfferHash = null, startedAt = 200L, tasks = tasks.toList(),
    )

    // ---- #1073 round 14: the uncovered-drop WARN ------------------------------------------------------------------

    @Test
    fun `an uncovered, estimate-suppressed drop is stated once at the close`() {
        // T1 delivered and anchoring a cached receipt that describes T1 alone (a pre-#1598 coverage, honoured as
        // written); T2 delivered later with no receipt of its own; T3 active and never arrived when the dash ends.
        // T2 folds `PayBasis.NONE` (no share, no receipt, the estimate receipt-suppressed), and one ids-only WARN is
        // the only trace of it.
        val t1 = RS.drop("t1", completedAt = 10_000L, arrivedAt = null)
        val t2 = RS.drop("t2", store = "Store B #2", completedAt = 15_000L, arrivedAt = null)
        val t3 = RS.drop("t3", store = "Store C #3", arrivedAt = null)
        val region = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("S1", startedAt = 100L),
            activeJob = bareJob(t1, t2, t3),
            activeTask = t3,
            recentTasks = listOf(t1, t2),
            lastActedFlow = Flow.TaskDropoffArrived,
            lastAnnouncedPostTaskTaskId = "t1",
            lastPostTaskFields = RS.expanded(RS.pay(10.00, 10.00)),
            lastPostTaskCoverage = ReceiptCoverage(setOf("t1")),
            jobReceiptAnchors = JobReceiptAnchors(jobId = "J1", firstEnteredAt = 10_000L, exitedPostTask = true),
        )

        val warned = mutableListOf<String>()
        val tree = object : timber.log.Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority >= 5 /* Log.WARN */) warned += message
            }
        }
        timber.log.Timber.plant(tree)
        val fold = try {
            ReceiptFold(region).step(sessionEnded(16_000L)).step(graceCommit(18_501L))
        } finally {
            timber.log.Timber.uproot(tree)
        }

        assertNull("the dash is over", fold.region.session)
        val t2Row = fold.completions().single { it.taskId == "t2" }
        assertNull("t2 takes no share", t2Row.dropRealizedPay)
        assertNull("…and no receipt", t2Row.totalPay)
        assertNull("…and no estimate", t2Row.offerPayShare)
        assertEquals(
            "one line, for the one uncovered drop: $warned",
            1,
            warned.count { it.contains("#1073 close-out") && it.contains("t2") },
        )
        assertTrue("t1 is described, so it is not reported: $warned", warned.none { it.contains("#1073 close-out") && it.contains("t1") })
    }

    // ---- #1073 round 14: a collapsed receipt that expands after the first dash-end frame -----------------------------

    @Test
    fun `a COLLAPSED receipt that expands after the first dash-end frame still re-prices at the teardown`() {
        // The fielded 08-23 shape taken to its limit: the receipt is collapsed when the dash-summary frame arrives,
        // so that frame (a PostTask exit) mints the completion off the collapsed total. The receipt then returns
        // expanded and the summary follows again. #1598: the summary ended the first receipt episode, so the
        // expansion is a new read, and it is proven on its own because the single-offer job is still live.
        val pay = RS.pay(9.70, 7.00)
        val fold = ReceiptFold(RS.live())
            .step(RS.postTask(RS.collapsed(16.70), 10_000L))
            .step(sessionEnded(11_000L))
            .step(RS.postTask(RS.expanded(pay), 12_000L))
        assertEquals(
            "the expansion is read while the job is live, so it is proven",
            ReceiptScope.PROVEN_SINGLE,
            fold.region.lastPostTaskCoverage!!.scope,
        )
        fold.step(sessionEnded(13_000L)).step(graceCommit(15_501L))

        assertNull("the dash is over", fold.region.session)
        val first = fold.completions().single { it.taskId == "t1" }
        assertNull("the persisted completion is the first one, off the collapsed receipt", first.parsedPay)
        assertEquals(16.70, first.totalPay!!, 0.0001)
        val repriced = fold.reprices()
        assertEquals("the teardown decided from the receipt it dropped", 1, repriced.size)
        assertEquals("t1", repriced.single().taskId)
        assertEquals(16.70, repriced.single().dropRealizedPay, 0.0001)
        assertEquals(pay, repriced.single().parsedPay)
    }

    // ---- #1073 round 15: a coverage-less cached receipt keeps the offer estimate ------------------------------------

    @Test
    fun `a coverage-less cached receipt does not suppress the offer estimate`() {
        // A pre-round-13 snapshot decodes with a cached pay-bearing receipt and NO coverage (#1084 item 3). Share and
        // attach are both withheld (fail-null); the #691 estimate stands, because a receipt that names nobody is not
        // evidence about anyone.
        val region = RS.live(
            active = RS.drop("t1", arrivedAt = 9_000L),
            offers = listOf(RS.offer(payAmount = 12.00)),
        ).copy(
            lastActedFlow = Flow.PostTask,
            lastAnnouncedPostTaskTaskId = "t1",
            lastPostTaskFields = RS.expanded(RS.pay(10.00, 10.00)), // pay-bearing…
            lastPostTaskCoverage = null, // …but it describes nobody
        )

        val minted = ReceiptFold(region).step(RS.screen(Flow.Idle, 11_000L)).completions()
        val payload = minted.singleOrNull { it.taskId == "t1" }
        assertNotNull("the delivered drop still completes", payload)
        assertNull("with no share off a receipt that does not describe it", payload!!.dropRealizedPay)
        assertNull("…and no receipt attached", payload.totalPay)
        assertEquals("…and the offer estimate is NOT suppressed", 12.00, payload.offerPayShare!!, 0.0001)
        assertEquals(ReceiptScope.UNPROVEN, payload.receiptScope)
    }

    // ---- #1081 characterization, every exit ------------------------------------------------------------------------

    @Test
    fun `characterization (#1081) — a false PostTask frame completes an un-arrived drop on every exit`() {
        // NOT a defence — a RECORD. Rounds 14–16 of #1073 tried three ways to tell a genuine receipt from a false
        // `post:task` frame and each was refuted by a concrete sequence (arrival evidence, a foreign announce id,
        // refusing an exit that resumes the same task). The class is tracked as #1081. This pins today's behaviour on
        // each exit the receipt subject's KDoc names — the same task's navigation, an offer overlay, idle and a dash
        // end — so the fix has a red line to turn green on every one of them.
        val d1 = RS.drop("d1", completedAt = 10_000L, arrivedAt = null)
        val d3 = RS.drop("d3", store = "Store C #3", arrivedAt = null)
        val region = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("S1", startedAt = 100L),
            activeJob = bareJob(d1, d3),
            activeTask = d3, // en route, never arrived
            recentTasks = listOf(d1),
            lastActedFlow = Flow.TaskDropoffNavigation,
            jobReceiptAnchors = JobReceiptAnchors(jobId = "J1", firstEnteredAt = 10_000L),
        )
        val falseFrame = RS.postTask(RS.expanded(RS.pay(10.00, 10.00)), 13_000L)
        val exits: Map<String, Observation> = linkedMapOf(
            "same-task navigation" to RS.screen(Flow.TaskDropoffNavigation, 14_000L),
            "offer overlay" to RS.offerScreen(14_000L, "hash-B"),
            "idle" to RS.screen(Flow.Idle, 14_000L),
            "dash end" to sessionEnded(14_000L),
        )

        exits.forEach { (name, exit) ->
            val fold = ReceiptFold(region).step(falseFrame)
            assertEquals("$name: the frame is taken at face value", "d3", fold.region.lastAnnouncedPostTaskTaskId)
            fold.step(exit)
            assertTrue(
                "#1081 ($name): the exit after a false frame completes the un-arrived drop — today's behaviour",
                fold.completions().any { it.taskId == "d3" },
            )
        }
    }
}
