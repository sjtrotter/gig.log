package cloud.trotter.log.gig.replay

import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryReceiptRepricePayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.TaskUnassignedPayload
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.settings.GraceConfig
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.IdleSurface
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.test.util.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1312 Level B: a two-order DoorDash job (Panera Bread + Panera - Corporate, 2026-10-09) that the
 * dasher unassigned order by order, then went back to Idle and accepted an H-E-B offer.
 *
 * Field outcome (build 0.230.0+88dee351, encoded by the captured db, so never asserted as an oracle):
 * the first unassign abandoned the one active pickup (both orders had run on it), the second
 * `task:unassigned` confirmation found nothing to abandon and was swallowed, the Idle screen did not
 * close the job, and the H-E-B accept was folded into the dead Panera job as an add-on — its drop then
 * resolved onto a Panera dropoff placeholder.
 *
 * Correct behaviour (hand-authored invariants): the `TaskUnassigned → Idle` edge arms a grace whose
 * wake closes the job as ABANDONED — every still-open task is marked `unassignedAt` (never `completedAt`), one
 * `TASK_UNASSIGNED` per task — and the H-E-B accept mints a fresh job.
 *
 * Fixture `sessions/unassign_two_order_job_2026_10_09/` is the 12:08:35–12:25:48 capture run plus
 * four spliced frames (DoorDashFullDashJourney style — the field device captured none of these):
 *  - 33/34: the U2 unassign survey + confirmation. The second pass was journaled (12:25:20.577 /
 *    12:25:25.161) but FrameGate's identity dedupe skipped its capture, so the U1 envelopes (25/26)
 *    are re-stamped to those instants; the survey's (unparsed) `For` mask names the second order.
 *  - 36: Idle `waiting_for_offer` — the same dash's 12:08:18.557 frame re-stamped to 12:25:30.311
 *    (the journaled Idle frames at 12:25:30/:34/:37 were not captured).
 *  - 39: the H-E-B `pickup_pre_arrival` — the only 10-09 H-E-B pre-arrival (17:54:57.160) re-stamped
 *    to 12:25:48.846, where the journal shows the uncaptured task frame that consumed the accept.
 * No click capture exists for either accept; both are inferred from the task surface (returnFlow
 * non-task). Customer PII is masked to `[redacted]`/`[redacted:xxxx]`; provenance is placeholdered.
 */
class TwoOrderUnassignReplayTest {
    private val session = "snapshots/sessions/unassign_two_order_job_2026_10_09"

    private val u1Confirmation = "26_win_pickup_unassigned_confirmation.json"
    private val u2Confirmation = "34_win_pickup_unassigned_confirmation.json"
    private val idle = "36_win_waiting_for_offer.json"
    private val hebOffer = "37_win_offer_popup.json"
    private val hebPickup = "39_win_pickup_pre_arrival.json"
    private val breadPreArrival = "08_win_pickup_pre_arrival.json"
    private val corporatePreArrival = "17_win_pickup_pre_arrival.json"
    private val corporateArrival = "20_win_pickup_arrival.json"

    private fun dd(step: SessionReplay.ReplayStep): PlatformRegion =
        step.stateAfter.regions.platforms.getValue(Platform.DoorDash)

    private fun run(): List<SessionReplay.ReplayStep> {
        // #1119 S2 (category D): the pickup frames get each card's store back so the offer pool can link them.
        val screens = SessionReplay.restorePickupStores(SessionReplay.loadSession(session)).map { SessionReplay.ScreenInput(it) }
        val clicks = File("src/test/resources/$session").listFiles()!!
            .filter { it.name.contains("_cli_") }.sortedBy { it.name }
            .map { SessionReplay.loadClickFrame("$session/${it.name}") }
        assertEquals("all supplied envelopes participate", 39, screens.size + clicks.size)
        val idleAt = screens.single { it.frame.file == idle }.atMs
        val wake = SessionReplay.graceCommit(idleAt + GraceConfig.DEFAULT.jobAbandonGraceMs)
        return SessionReplay.reduceMixed(screens + clicks + wake).also { println(SessionReplay.trace(it)) }
    }

    /**
     * #1331: the session as the field build saw it. That build predates the #1306 at-store branch of
     * `pickup_wait_survey`, so frames 09/18/30 were UNKNOWN, the "Panera Bread" pickup never stamped an
     * arrival, and the second order's pre-arrival (17) was a same-phase update on that pickup rather than a
     * stacked-pickup transition. Frame 17's store slot is masked to the "Panera C…" key, the Corporate
     * merchant; it is written back so the swap guard sees the merchant name the field build parsed.
     */
    private fun runAsFieldBuild(): List<SessionReplay.ReplayStep> {
        val atStoreCards = setOf("09_win_pickup_wait_survey.json", "18_win_pickup_wait_survey.json", "30_win_pickup_wait_survey.json")
        val screens = SessionReplay.restorePickupStores(SessionReplay.loadSession(session))
            .filterNot { it.file in atStoreCards }
            .map { if (it.file == corporatePreArrival) SessionReplay.withPickupStore(it, "Panera - Corporate") else it }
            .map { SessionReplay.ScreenInput(it) }
        val clicks = File("src/test/resources/$session").listFiles()!!
            .filter { it.name.contains("_cli_") }.sortedBy { it.name }
            .map { SessionReplay.loadClickFrame("$session/${it.name}") }
        return SessionReplay.reduceMixed(screens + clicks).also { println(SessionReplay.trace(it)) }
    }

    /** Every task snapshot a region exposes; later entries are fresher (lineage wins over the job mirror). */
    private fun tasksOf(region: PlatformRegion): List<Task> =
        region.activeJob?.tasks.orEmpty() + listOfNotNull(region.activeTask) + region.recentTasks

    @Test
    fun `both unassign confirmations recognize as task unassigned and the Idle frame as idle`() {
        val frames = SessionReplay.loadSession(session)
        val byFile = frames.zip(SessionReplay.replayRecognition(frames)).associate { (f, o) -> f.file to o }
        listOf(u1Confirmation, u2Confirmation).forEach { file ->
            val obs = byFile.getValue(file)
            assertEquals("$file rule", "doordash.screen.pickup_unassigned_confirmation", obs.ruleId)
            assertEquals("$file flow — recognition is not the #1312 defect", Flow.TaskUnassigned, obs.flow)
        }
        assertEquals("the Idle splice recognizes as Idle", Flow.Idle, byFile.getValue(idle).flow)
        assertEquals("frame 36 is the rule-declared no-orders surface",
            IdleSurface.NO_ORDERS, byFile.getValue(idle).idleSurface)
        assertEquals("the H-E-B splice is a pickup task frame",
            Flow.TaskPickupNavigation, byFile.getValue(hebPickup).flow)
    }

    @Test
    fun `the unassign-then-Idle edge abandons the whole job and the next accept mints a fresh one`() {
        val steps = run()
        fun step(file: String) = steps.single { it.frame?.file == file }
        val events = steps.flatMap { it.events }

        val paneraJobId = dd(steps.first { dd(it).activeJob != null }).activeJob!!.jobId
        val hebOfferAt = step(hebOffer).observation.timestamp
        val paneraTaskIds = steps.filter { it.observation.timestamp < hebOfferAt }
            .flatMap { tasksOf(dd(it)) }.filter { it.jobId == paneraJobId }.mapTo(LinkedHashSet()) { it.taskId }
        val paneraTasks = steps.filter { it.observation.timestamp < hebOfferAt }
            .flatMap { tasksOf(dd(it)) }.filter { it.jobId == paneraJobId }
            .groupBy { it.taskId }.mapValues { (_, v) -> v.last() }
        println("#1312 Panera job $paneraJobId tasks: " + paneraTasks.values.joinToString { t ->
            "${t.taskId.takeLast(4)}:${t.phase}:store=${t.storeName}:started=${t.startedAt}:arrived=${t.arrivedAt}:completed=${t.completedAt}:unassigned=${t.unassignedAt}"
        })

        // #1331: the two Panera orders run on two separate pickup tasks, each on its own hinted slot.
        val u1At = step(u1Confirmation).observation.timestamp
        val activePickups = steps.filter { it.observation.timestamp < u1At }
            .mapNotNull { dd(it).activeTask }.filter { it.jobId == paneraJobId && it.phase == TaskPhase.PICKUP }
        assertEquals("two Panera pickup tasks ran before U1: ${activePickups.map { it.taskId }.distinct()}",
            2, activePickups.map { it.taskId }.distinct().size)
        assertEquals("the Corporate order's arrival lands on the Corporate slot",
            "Panera - Corporate", dd(step(corporateArrival)).activeTask?.expectedStoreHint)
        assertBothVisitsRetained(steps, paneraJobId, u1At)

        // U1 abandons exactly one task: the active (Corporate) pickup.
        val u1Unassigned = step(u1Confirmation).events.filter { it.type == AppEventType.TASK_UNASSIGNED }
        assertEquals("U1 abandons the one active task", 1, u1Unassigned.size)
        val u1TaskId = (u1Unassigned.single().payload as TaskUnassignedPayload).taskId
        val placeholders = paneraTaskIds - u1TaskId
        // The field db (build 88dee351) held 3 placeholders (2 dropoffs + the never-bound pickup); the
        // current reducer may mint more lineage from the same frames — the invariant is that EVERY one
        // of them ends unassigned and none completes, not the literal count.
        assertTrue("at least the two dropoff placeholders + the never-bound pickup placeholder", placeholders.size >= 3)

        // (a) The marked Idle arms the abandon; its grace wake closes the job before the offer.
        assertNotNull("job stays open during grace", dd(step(idle)).activeJob)
        val commitStep = steps.single { it.observation is Observation.Timeout }
        assertNull("TaskUnassigned → Idle → grace wake closes the abandoned job", dd(commitStep).activeJob)
        assertNull("no active task after the abandon commit", dd(commitStep).activeTask)

        // (b) The H-E-B accept mints a FRESH job, not an add-on onto the dead one.
        val fresh = dd(step(hebPickup)).activeJob
        assertNotNull("the H-E-B accept forms a job", fresh)
        assertNotEquals("the H-E-B accept mints a fresh job", paneraJobId, fresh!!.jobId)
        assertEquals("the fresh job carries only the H-E-B offer", 1, fresh.acceptedOffers.size)
        assertTrue("no Panera task is carried into the fresh job",
            fresh.tasks.none { it.taskId in paneraTaskIds })

        // (c) No delivery/pickup-completion event lands on a Panera task.
        val deliveryOnPanera = events.filter { it.type.name.startsWith("DELIVERY_") }.filter {
            when (val p = it.payload) {
                is DeliveryPayload -> p.taskId in paneraTaskIds || p.jobId == paneraJobId
                is DeliveryReceiptRepricePayload -> p.taskId in paneraTaskIds || p.jobId == paneraJobId
                else -> false
            }
        }
        assertTrue("no DELIVERY_* event names a Panera task: ${deliveryOnPanera.map { it.type }}",
            deliveryOnPanera.isEmpty())
        assertFalse("an abandoned pickup is never confirmed (#736)", events.any {
            it.type == AppEventType.PICKUP_CONFIRMED && (it.payload as? PickupPayload)?.taskId in paneraTaskIds
        })

        // (d) Exactly one TASK_UNASSIGNED per task id over the whole run, and every Panera task gets one.
        val unassigned = events.filter { it.type == AppEventType.TASK_UNASSIGNED }
            .map { it.payload as TaskUnassignedPayload }
        val perTask = unassigned.groupingBy { it.taskId }.eachCount()
        assertTrue("one TASK_UNASSIGNED per task id: $perTask", perTask.values.all { it == 1 })
        assertEquals("every Panera task is unassigned exactly once", paneraTaskIds, perTask.keys)
        assertTrue("every TASK_UNASSIGNED names the Panera job", unassigned.all { it.jobId == paneraJobId })

        // (e) The three placeholders end abandoned, never completed.
        val u2At = step(u2Confirmation).observation.timestamp
        val idleAt = step(idle).observation.timestamp
        val lastSeen = LinkedHashMap<String, Task>()
        steps.forEach { s -> tasksOf(dd(s)).filter { it.taskId in placeholders }.forEach { lastSeen[it.taskId] = it } }
        assertEquals("every placeholder is visible in the trace", placeholders, lastSeen.keys)
        lastSeen.values.forEach { t ->
            println("#1312 placeholder ${t.taskId} ${t.phase}: unassignedAt=${t.unassignedAt}, completedAt=${t.completedAt}")
            assertNotNull("${t.taskId} ends unassigned", t.unassignedAt)
            // A dropoff is open until delivered; a pickup until CONFIRMED. The "Panera Bread" slot was displaced by
            // the "Panera - Corporate" relabel and carries a displacement completedAt but no confirmation — the
            // abandon marks it unassigned and leaves completedAt intact (the #736 retro-mark precedent).
            if (t.phase == TaskPhase.DROPOFF) assertNull("${t.taskId} is never delivered", t.completedAt)
            assertNull("${t.taskId} is never confirmed", t.confirmedAt)
            assertTrue("${t.taskId} is marked by the U2 → Idle close, not earlier",
                t.unassignedAt!! in u2At..idleAt)
        }
        unassigned.filter { it.taskId in placeholders }.forEach {
            assertTrue("${it.taskId} TASK_UNASSIGNED is stamped by the close", it.unassignedAt in u2At..idleAt)
        }
    }

    /** #1331: just before [beforeMs], each hinted Panera pickup still holds its own order's store. */
    private fun assertBothVisitsRetained(steps: List<SessionReplay.ReplayStep>, jobId: String, beforeMs: Long) {
        val lastSeen = LinkedHashMap<String, Task>()
        steps.filter { it.observation.timestamp < beforeMs }.forEach { s ->
            tasksOf(dd(s)).filter { it.jobId == jobId && it.phase == TaskPhase.PICKUP && it.expectedStoreHint != null }
                .forEach { lastSeen[it.taskId] = it }
        }
        assertEquals("both hinted pickups keep their own store: ${lastSeen.values.map { it.expectedStoreHint to it.storeName }}",
            setOf("Panera Bread" to "Panera Bread", "Panera - Corporate" to "Panera - Corporate"),
            lastSeen.values.map { it.expectedStoreHint to it.storeName }.toSet())
    }

    @Test
    fun `as the field build saw it, the Corporate order moves onto its own pickup and both visits are kept (#1331)`() {
        val steps = runAsFieldBuild()
        fun step(file: String) = steps.single { it.frame?.file == file }

        val bread = dd(step(breadPreArrival)).activeTask
        assertEquals("the first order binds the Panera Bread slot", "Panera Bread", bread?.expectedStoreHint)
        val jobId = bread!!.jobId

        // Before #1331, frame 17 relabelled the Panera Bread slot "Panera - Corporate" and the Corporate slot
        // was never bound: both orders on one task (the 2026-10-09 field shape). Now the Panera Bread pickup is
        // displaced with its data and the Corporate slot becomes active.
        val atCorporate = dd(step(corporatePreArrival)).activeTask
        assertEquals("the Corporate pre-arrival moves onto the Corporate slot",
            "Panera - Corporate", atCorporate?.expectedStoreHint)
        assertNotEquals("onto a different task than the Panera Bread order", bread.taskId, atCorporate!!.taskId)
        assertEquals("Panera - Corporate", dd(step(corporateArrival)).activeTask?.expectedStoreHint)

        val u1At = step(u1Confirmation).observation.timestamp
        val breadSlotStores = steps.filter { it.observation.timestamp < u1At }
            .flatMap { tasksOf(dd(it)) }.filter { it.jobId == jobId && it.taskId == bread.taskId }
            .mapNotNull { it.storeName }.toSet()
        assertFalse("the Panera Bread slot never carries the Corporate store: $breadSlotStores",
            "Panera - Corporate" in breadSlotStores)
        assertBothVisitsRetained(steps, jobId, u1At)
    }
}
