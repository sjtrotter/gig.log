package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.database.observation.ObservationDao
import cloud.trotter.log.gig.core.database.observation.ObservationEntity
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.evaluation.OfferAction
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cloud.trotter.log.gig.domain.evaluation.OfferQuality
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload

/**
 * #352 — the observation journal's fidelity guarantees:
 * - single-writer appends land in submission order, gap-free (the old
 *   per-insert fire-and-forget launches could reorder);
 * - internal observations (Loopback/UiInput/Timeout) round-trip with their
 *   REAL payloads instead of replaying as stubs — most importantly the
 *   `offer_evaluated` loopback, whose evaluation must land on replay.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObservationJournalTest {

    private class FakeObservationDao : ObservationDao {
        val inserted = mutableListOf<ObservationEntity>()
        override suspend fun insert(entity: ObservationEntity): Long {
            delay(1) // emulate IO latency — single-writer order must still hold
            inserted += entity
            return inserted.size.toLong()
        }

        override suspend fun since(afterVersion: Long): List<ObservationEntity> =
            inserted.filter { it.correlationVersion > afterVersion }
                .sortedBy { it.correlationVersion }

        override suspend fun latest(): ObservationEntity? =
            inserted.maxByOrNull { it.correlationVersion }

        override suspend fun pruneOlderThan(cutoff: Long) {
            inserted.removeAll { it.occurredAt < cutoff }
        }
    }

    private fun screenObs(t: Long) = Observation.Screen(
        timestamp = t, captureId = null, ruleId = "doordash.screen.idle",
        metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = Mode.Online,
        parsed = ParsedFields.None,
    )

    private fun state(cv: Long) = AppState(timestamp = cv, correlationVersion = cv)

    private fun evaluation() = OfferEvaluation(
        action = OfferAction.ACCEPT, score = 74.0, qualityLevel = OfferQuality.GOOD, payAmount = 7.50,
        fuelCostEstimate = 0.5, netPayAmount = 6.50, distanceMiles = 3.2,
        dollarsPerMile = 2.03, dollarsPerHour = 22.0, estimatedTimeMinutes = 18.0,
        itemCount = 3.0, merchantName = "HEB",
    )

    @Test
    fun `the replay tail carries each row's PERSISTED correlation version`() = runTest {
        // #1052 round 3: the version is not derivable from the replay. `StateMachine.step` numbers
        // its result `prev + 1`, which matches the journal only while the journal is gap-free —
        // and this writer LOGS and drops a failed insert, so gaps are real. Recovery reads the
        // row's own version instead, and (since round 2) checkpoints it.
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))

        // cv 6 and 7 never landed — the tail after the cv=5 snapshot is 8 then 9.
        journal.append(screenObs(80L), state(cv = 8))
        journal.append(screenObs(90L), state(cv = 9))
        advanceUntilIdle()

        assertEquals(
            listOf(8L, 9L),
            journal.tailAfter(5).map { it.correlationVersion },
        )
        assertEquals(80L, journal.tailAfter(5).first().observation.timestamp)
    }

    @Test
    fun `appends land in submission order with no gaps`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))

        (1L..20L).forEach { cv -> journal.append(screenObs(t = cv), state(cv)) }
        advanceUntilIdle()

        assertEquals((1L..20L).toList(), dao.inserted.map { it.correlationVersion })
    }

    @Test
    fun `offer_evaluated loopback round-trips and lands its evaluation`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))
        val eval = evaluation()
        val loopback = Observation.Loopback(
            timestamp = 2_000L,
            effect = "offer_evaluated",
            payload = ObservationPayload.EvaluationResult(
                action = eval.action.name,
                offerHash = "offer-A",
                evaluation = eval,
            ),
        )

        journal.append(loopback, state(cv = 1))
        advanceUntilIdle()
        val replayed = journal.tailAfter(0).single().observation as Observation.Loopback

        assertEquals("offer_evaluated", replayed.effect)
        val result = replayed.payload as ObservationPayload.EvaluationResult
        assertEquals("offer-A", result.offerHash)
        assertEquals(eval, result.evaluation)

        // And the replayed loopback LANDS on the owning region's own pending offer — the fidelity
        // gap this issue exists for. #438 B3: offers live on the PlatformRegion, so the eval lands
        // through the platform stepper's offer lifecycle (correlated by offerHash), not R0.
        val region = cloud.trotter.log.gig.domain.state.PlatformRegion(
            platform = cloud.trotter.log.gig.domain.state.Platform.DoorDash,
            pendingOffers = listOf(
                PendingOffer(
                    offerHash = "offer-A",
                    offerFields = ParsedFields.OfferFields(
                        parsedOffer = ParsedOffer(offerHash = "offer-A", payAmount = 7.5),
                    ),
                    presentedAt = 1_000L,
                    returnFlow = Flow.Idle,
                ),
            ),
        )
        val offerFlow = FlowRegion(flow = Flow.OfferPresented)
        val next = PlatformRegionStepper().step(region, offerFlow, offerFlow, replayed, TransitionPolicy())
        assertNotNull(next.presentedOffer()?.evaluation)
    }

    @Test
    fun `UiInput action and Timeout target platform survive the round-trip`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))

        journal.append(Observation.UiInput(timestamp = 1L, action = "accept_offer"), state(1))
        journal.append(
            Observation.Timeout(
                timestamp = 2L, type = TimeoutType.SESSION_PAUSED_SAFETY,
                targetPlatform = Platform.DoorDash,
            ),
            state(2),
        )
        advanceUntilIdle()
        val tail = journal.tailAfter(0)

        val ui = tail[0].observation as Observation.UiInput
        assertEquals("accept_offer", ui.action)

        val timeout = tail[1].observation as Observation.Timeout
        assertEquals(TimeoutType.SESSION_PAUSED_SAFETY, timeout.type)
        assertEquals(Platform.DoorDash, timeout.targetPlatform)
        assertEquals(Platform.DoorDash, timeout.platform) // routing (#342) preserved
    }

    @Test
    fun `UiInput offer identity survives the round-trip (#438 item 8a)`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))

        journal.append(
            Observation.UiInput(
                timestamp = 1L, action = "accept_offer",
                targetPlatform = Platform.Uber, offerHash = "offer-U",
            ),
            state(1),
        )
        advanceUntilIdle()
        val ui = journal.tailAfter(0).single().observation as Observation.UiInput

        assertEquals("accept_offer", ui.action)
        assertEquals(Platform.Uber, ui.targetPlatform)
        assertEquals(Platform.Uber, ui.platform) // derived override honours the stamp
        assertEquals("offer-U", ui.offerHash)
    }

    @Test
    fun `Loopback target platform survives the round-trip (#438 item 8a)`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))

        journal.append(
            Observation.Loopback(
                timestamp = 1L, effect = "offer_evaluated",
                targetPlatform = Platform.DoorDash,
                payload = ObservationPayload.EvaluationResult(action = "ACCEPT", offerHash = "offer-A"),
            ),
            state(1),
        )
        advanceUntilIdle()
        val loop = journal.tailAfter(0).single().observation as Observation.Loopback

        assertEquals(Platform.DoorDash, loop.targetPlatform)
        assertEquals(Platform.DoorDash, loop.platform)
    }

    @Test
    fun `an OLD journal row without the new identity fields still decodes (#438 item 8a)`() = runTest {
        // Additive-JSON contract: a UiInput row persisted before B2 carries only `action` in its
        // payloadJson. The new offerHash/targetPlatform keys must decode to null defaults, not throw.
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        dao.inserted += ObservationEntity(
            occurredAt = 7L, sessionId = null, pipelineId = "internal.ui", ruleId = null,
            platform = Platform.Unknown.name, flow = null, modeHint = null, parsedJson = "{}",
            captureId = null, metadataJson = "{}", correlationVersion = 1L,
            payloadJson = """{"action":"accept_offer"}""",
        )

        val ui = journal.tailAfter(0).single().observation as Observation.UiInput
        assertEquals("accept_offer", ui.action)
        assertEquals(null, ui.targetPlatform)
        assertEquals(null, ui.offerHash)
        assertEquals(Platform.Unknown, ui.platform) // no stamp, no ruleId → Unknown (today's fallback)
    }

    @Test
    fun `an end-shift UiInput's session and end time survive the round-trip (#1533)`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))

        journal.append(
            Observation.UiInput(
                timestamp = 9_000L, action = Observation.UiInput.ACTION_END_SHIFT,
                targetPlatform = Platform.DoorDash, sessionId = "session-A", endAt = 4_000L,
            ),
            state(1),
        )
        advanceUntilIdle()
        val ui = journal.tailAfter(0).single().observation as Observation.UiInput

        assertEquals(Observation.UiInput.ACTION_END_SHIFT, ui.action)
        assertEquals(Platform.DoorDash, ui.targetPlatform)
        assertEquals("session-A", ui.sessionId)
        assertEquals(4_000L, ui.endAt)
    }

    @Test
    fun `an old UiInput row decodes with no session or end time (#1533)`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        dao.inserted += ObservationEntity(
            occurredAt = 7L, sessionId = null, pipelineId = "internal.ui", ruleId = null,
            platform = Platform.DoorDash.name, flow = null, modeHint = null, parsedJson = "{}",
            captureId = null, metadataJson = "{}", correlationVersion = 1L,
            payloadJson = """{"action":"accept_offer","targetPlatform":"doordash"}""",
        )
        val ui = journal.tailAfter(0).single().observation as Observation.UiInput
        assertNull(ui.sessionId)
        assertNull(ui.endAt)
    }

    @Test
    fun `a Screen's offerSurface survives the round-trip (#1104)`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))
        val obs = Observation.Screen(
            timestamp = 7L, captureId = null, ruleId = "doordash.screen.offer_popup_confirm_decline",
            metadata = ReplayMetadata.EMPTY, flow = Flow.OfferPresented, modeHint = Mode.Online,
            parsed = ParsedFields.None,
            offerSurface = cloud.trotter.log.gig.domain.state.OfferSurface.DECLINE_CONFIRM,
        )
        journal.append(obs, state(7))
        advanceUntilIdle()
        val replayed = journal.tailAfter(0).single().observation as Observation.Screen
        assertEquals(cloud.trotter.log.gig.domain.state.OfferSurface.DECLINE_CONFIRM, replayed.offerSurface)
    }

    @Test
    fun `a Screen's idleSurface survives the round-trip and old rows decode null`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        val obs = Observation.Screen(
            timestamp = 8L, captureId = null, ruleId = "test.screen.idle",
            metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = Mode.Online,
            parsed = ParsedFields.None,
            idleSurface = cloud.trotter.log.gig.domain.state.IdleSurface.NO_ORDERS,
        )
        with(journal) {
            val row = obs.toEntity(state(8))
            assertEquals(obs.idleSurface, (row.toObservation() as Observation.Screen).idleSurface)
            assertNull((row.copy(payloadJson = null).toObservation() as Observation.Screen).idleSurface)
            assertNull((row.copy(payloadJson = "{}").toObservation() as Observation.Screen).idleSurface)
        }
    }

    @Test
    fun `a Screen's acquiredAt survives the round-trip and old rows decode null (#1056)`() = runTest {
        val journal = ObservationJournal(FakeObservationDao())
        val obs = Observation.Screen(
            timestamp = 9L, captureId = null, ruleId = "test.screen.idle",
            metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = Mode.Online,
            parsed = ParsedFields.None,
            acquiredAt = 5L,
        )
        with(journal) {
            val row = obs.toEntity(state(9))
            assertEquals(5L, (row.toObservation() as Observation.Screen).acquiredAt)
            assertNull((row.copy(payloadJson = null).toObservation() as Observation.Screen).acquiredAt)
        }
    }

    @Test
    fun `onlineOdometerWitnessRoundTrips - a screen's odometer total survives, and a missing reading stays missing (#1708)`() =
        runTest {
            val journal = ObservationJournal(FakeObservationDao())
            fun screen(miles: Double?) = Observation.Screen(
                timestamp = 10L, captureId = null, ruleId = "uber.screen.awaiting_offer",
                metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = Mode.Online,
                parsed = ParsedFields.None, odometerMiles = miles,
            )
            with(journal) {
                val read = screen(110.25).toEntity(state(10)).toObservation() as Observation.Screen
                assertEquals("the timestamp", 10L, read.timestamp)
                assertEquals("the number, exactly", 110.25, read.odometerMiles!!, 0.0)
                assertNull("an explicit missing reading", (screen(null).toEntity(state(10)).toObservation() as Observation.Screen).odometerMiles)
                assertNull(
                    "a row written before #1708 replays with no reading",
                    (screen(110.25).toEntity(state(10)).copy(payloadJson = """{"acquiredAt":4}""").toObservation() as Observation.Screen)
                        .odometerMiles,
                )
            }
        }

    @Test
    fun `flow observations round-trip their parsed fields`() = runTest {
        val dao = FakeObservationDao()
        val journal = ObservationJournal(dao)
        journal.start(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), StandardTestDispatcher(testScheduler))
        val parsed = ParsedFields.OfferFields(
            parsedOffer = ParsedOffer(offerHash = "h9", payAmount = 11.25, distanceMiles = 4.0),
        )
        val obs = Observation.Screen(
            timestamp = 5L, captureId = null, ruleId = "doordash.screen.offer_popup",
            metadata = ReplayMetadata.EMPTY, flow = Flow.OfferPresented, modeHint = Mode.Online,
            parsed = parsed,
        )

        journal.append(obs, state(5))
        advanceUntilIdle()
        val replayed = journal.tailAfter(0).single().observation as Observation.Screen

        assertEquals(parsed, replayed.parsed)
        assertEquals(Flow.OfferPresented, replayed.flow)
        assertTrue(replayed.platform == Platform.DoorDash)
    }
}
