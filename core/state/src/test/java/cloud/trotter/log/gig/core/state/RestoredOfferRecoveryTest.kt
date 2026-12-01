package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.state.StateEvent
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.PoolEntryVia
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * #1076 — an offer card on screen at a crash.
 *
 * The council's rule: a restored card PAST its expiry timed out while the process was dead, so the recovery resolves it
 * at the live boundary as an expiry would have (pooled `via EXPIRY_TIMER` at its own deadline: it fails toward no
 * result, linking only to work at its own store); a card BEFORE its expiry gets its `OFFER_EXPIRY` re-armed at the
 * instant the live arm used. A card a click already decided keeps that decision. One outcome per instance throughout.
 *
 * The phantom accept this closes: without the timeout, the stale card stayed presented, so an accept click arriving
 * after the restore (one buffered while the restore ran is processed before any timer fire) latched onto it, and the
 * next task frame consumed it as an accepted survivor at whatever store the work was.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestoredOfferRecoveryTest {

    private val cardAt = 1_000L
    private val instance = PF.instanceOf(cardAt)
    private val ttlDeadline = cardAt + EffectMap.OFFER_EXPIRY_DEFAULT_MS

    /** Long after the card's 120 s TTL: the process was dead through it. */
    private val restoredPastTtl = 500_000L

    private val otherStore = "Other Store #9"

    private fun dd(state: AppState): PlatformRegion = state.regions.platforms.getValue(PF.platform)

    /** The snapshot as the next process decodes it. */
    private fun roundTrip(state: AppState): AppState =
        StateJson.decodeFromString<AppState>(StateJson.encodeToString(state))

    /** The card on screen (plus [then]), then the process dies. */
    private fun crashedWithCard(vararg then: Observation, countdown: Int? = null): AppState =
        roundTrip(PoolDriver().step(PF.card(cardAt, "hA", countdown = countdown), *then).state)

    // =====================================================================
    // Past its expiry: timed out at the restore
    // =====================================================================

    @Test
    fun `a restored card past its expiry is pooled exactly as its expiry timer would have pooled it`() {
        val restored = crashedWithCard().recoveryHygiene(nowMs = restoredPastTtl)
        val region = dd(restored)

        assertNull("the card is no longer on screen", region.presentedOffer())
        val entry = region.offerPool.single()
        assertEquals(instance, entry.instanceKey)
        assertEquals(PoolEntryVia.EXPIRY_TIMER, entry.via)
        assertEquals("left at its own deadline, when the live timer would have fired", ttlDeadline, entry.leftAt)
        assertFalse(entry.demoted)
        assertEquals("marked as pooled by the restore", restoredPastTtl, entry.restoredAt)
        assertTrue(
            "nothing left to re-arm for it",
            restored.pendingDeadlineTimers().none { it.type == TimeoutType.OFFER_EXPIRY },
        )

        // The live run whose timer did fire leaves the same pool entry.
        val live = PoolDriver().step(PF.card(cardAt, "hA"), PF.expiry(ttlDeadline, "hA", instance))
        assertEquals(live.region.offerPool.single(), entry.copy(restoredAt = null))
        assertNull("a live expiry sets no restore marker", live.region.offerPool.single().restoredAt)
    }

    @Test
    fun `no phantom accept - a click and a task frame elsewhere after the restore do not accept the timed-out card`() {
        val crashed = crashedWithCard()
        val after = arrayOf<Observation>(PF.accept(restoredPastTtl + 100), PF.pickup(restoredPastTtl + 500, store = otherStore))

        // Control: the card left installed as restored (the recovery before #1076) is accepted, store-blind.
        val unscrubbed = PoolDriver(crashed).step(*after)
        assertEquals(
            "control: the stale card is phantom-accepted",
            listOf(AppEventType.OFFER_ACCEPTED),
            unscrubbed.outcomeOf(instance).map { it.type },
        )

        val d = PoolDriver(crashed.recoveryHygiene(nowMs = restoredPastTtl)).step(*after)
        assertTrue("no outcome for the timed-out card", d.outcomeOf(instance).isEmpty())
        assertTrue("the work at another store is a bare job", d.region.activeJob!!.acceptedOffers.isEmpty())

        d.endShift(restoredPastTtl + 100_000)
        assertEquals(
            "its one outcome, at the shift end",
            listOf(AppEventType.OFFER_NOT_TAKEN),
            d.outcomeOf(instance).map { it.type },
        )
    }

    @Test
    fun `a timed-out card still links to work at its own store, as a live expiry does`() {
        val d = PoolDriver(crashedWithCard().recoveryHygiene(nowMs = restoredPastTtl))
            .step(PF.pickup(restoredPastTtl + 500))

        assertEquals(listOf(AppEventType.OFFER_ACCEPTED), d.outcomeOf(instance).map { it.type })
        assertEquals(instance, d.region.activeJob!!.acceptedOffers.single().offerInstanceId)
    }

    @Test
    fun `a card a click decided keeps its decision, and its re-armed timer resolves it`() {
        // A committed decline is a logged decision this pure pass cannot emit, and no click can overturn it (#594).
        val restored = crashedWithCard(PF.decline(2_000L)).recoveryHygiene(nowMs = restoredPastTtl)
        assertNotNull("kept on screen for its timer", dd(restored).presentedOffer())
        val rearm = restored.pendingDeadlineTimers().single { it.type == TimeoutType.OFFER_EXPIRY }
        assertEquals("already past: the engine fires it at the 1 ms floor", ttlDeadline, rearm.deadline)

        val d = PoolDriver(restored).step(
            Observation.Timeout(timestamp = restoredPastTtl + 1, type = rearm.type, targetPlatform = rearm.platform, payload = rearm.payload),
            PF.accept(restoredPastTtl + 100),
            PF.pickup(restoredPastTtl + 500, store = otherStore),
        )
        assertEquals(listOf(AppEventType.OFFER_DECLINED), d.outcomeOf(instance).map { it.type })
        assertTrue(d.region.activeJob!!.acceptedOffers.isEmpty())
    }

    // =====================================================================
    // Before its expiry: re-armed where the live arm put it
    // =====================================================================

    @Test
    fun `a card before its expiry stays on screen and its expiry is re-armed at the live arm's deadline`() {
        for ((countdown, restoreAt) in listOf(40 to 20_000L, null to 60_000L)) {
            val live = PoolDriver().step(PF.card(cardAt, "hA", countdown = countdown))
            val liveArm = live.last.filterIsInstance<AppEffect.ScheduleTimeout>()
                .single { it.type == TimeoutType.OFFER_EXPIRY }
            val expected = countdown?.let { cardAt + it * 1_000L } ?: ttlDeadline
            assertEquals("the live arm carries its deadline (#1076), countdown=$countdown", expected, liveArm.deadlineMs)

            val restored = roundTrip(live.state).recoveryHygiene(nowMs = restoreAt)
            assertEquals(instance, dd(restored).presentedOffer()?.instanceKey)
            val rearm = restored.pendingDeadlineTimers().single { it.type == TimeoutType.OFFER_EXPIRY }
            assertEquals(PF.platform, rearm.platform)
            assertEquals("the same instant the live arm waited for", liveArm.deadlineMs, rearm.deadline)
            assertEquals("and the same identity", liveArm.payload, rearm.payload)

            // Its fire resolves the card as the live one would: pooled by the timer, one outcome at the shift end.
            val d = PoolDriver(restored)
                .step(Observation.Timeout(timestamp = rearm.deadline, type = rearm.type, targetPlatform = rearm.platform, payload = rearm.payload))
            assertNull(d.region.presentedOffer())
            assertEquals(PoolEntryVia.EXPIRY_TIMER, d.region.offerPool.single().via)
            d.endShift(300_000L)
            assertEquals(listOf(AppEventType.OFFER_NOT_TAKEN), d.outcomeOf(instance).map { it.type })
        }
    }

    // =====================================================================
    // Through StateManagerV2: the live boundary
    // =====================================================================

    /** Records what the manager hands the engine, with the recovery flag. */
    private class RecordingEngine : EffectExecutor {
        data class Processed(val effect: AppEffect, val recovering: Boolean)

        val processed = mutableListOf<Processed>()
        override val events: SharedFlow<StateEvent> = MutableSharedFlow(extraBufferCapacity = 16)

        override fun process(effect: AppEffect, recovering: Boolean, correlationVersion: Long) {
            processed += Processed(effect, recovering)
        }

        override fun afterProcessed(action: suspend () -> Unit) = Unit
        override suspend fun awaitProcessed() = Unit

        fun expiryArms() = processed.filter { (it.effect as? AppEffect.ScheduleTimeout)?.type == TimeoutType.OFFER_EXPIRY }
        fun outcomes() = processed.mapNotNull { (it.effect as? AppEffect.LogEvent)?.event }.filter { it.type in PF.OUTCOMES }
    }

    private fun clockAt(ms: Long): Clock = Clock.fixed(Instant.ofEpochMilli(ms), ZoneOffset.UTC)

    @Test
    fun `a restart within the TTL re-arms OFFER_EXPIRY on the live path at the card's deadline`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = RecordingEngine()
        val manager = recoveryManager(
            journalDao = FakeObservationDao(),
            snapshotDao = FakeSnapshotDao(snapshotOf(PoolDriver().step(PF.card(cardAt, "hA")).state)),
            engine = engine,
            dispatcher = dispatcher,
            clock = clockAt(60_000L),
        )
        manager.initialize()
        runCurrent()

        val arm = engine.expiryArms().single()
        assertFalse("on the LIVE path, so it really fires", arm.recovering)
        val effect = arm.effect as AppEffect.ScheduleTimeout
        assertEquals(ttlDeadline, effect.deadlineMs)
        assertEquals(PF.platform, effect.platform)
        assertEquals(ObservationPayload.OfferExpiry("hA", instance), effect.payload)
        assertEquals(instance, dd(manager.state.value).presentedOffer()?.instanceKey)
        manager.close()
    }

    @Test
    fun `a restart past the TTL times the card out before buffered events can accept it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = RecordingEngine()
        val manager = recoveryManager(
            journalDao = FakeObservationDao(),
            snapshotDao = FakeSnapshotDao(snapshotOf(PoolDriver().step(PF.card(cardAt, "hA")).state)),
            engine = engine,
            dispatcher = dispatcher,
            clock = clockAt(restoredPastTtl),
        )
        // Arrive while the restore runs: buffered, and processed before any timer fire could be.
        manager.dispatch(PF.accept(restoredPastTtl + 100))
        manager.dispatch(PF.pickup(restoredPastTtl + 500, store = otherStore))
        manager.initialize()
        runCurrent()

        assertTrue("no expiry to re-arm: the card already timed out", engine.expiryArms().isEmpty())
        assertTrue("and nothing accepted it", engine.outcomes().isEmpty())
        val region = dd(manager.state.value)
        assertEquals(instance, region.offerPool.single().instanceKey)
        assertTrue("the work is a bare job", region.activeJob!!.acceptedOffers.isEmpty())
        manager.close()
    }

    @Test
    fun `a buffered refresh of the timed-out card does not re-present it for a buffered accept to take`() = runTest {
        // Sol r1 S1: presented at 1 000, TTL to 121 000, a refresh of the SAME card buffered at 120 500, then an
        // accept and work at another store, all buffered while a restore at 123 000 runs. The hygiene pools the card
        // first; the refresh, stamped inside the card's lifetime, must not mint it again with a fresh expiry.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = RecordingEngine()
        val manager = recoveryManager(
            journalDao = FakeObservationDao(),
            snapshotDao = FakeSnapshotDao(snapshotOf(PoolDriver().step(PF.card(cardAt, "hA")).state)),
            engine = engine,
            dispatcher = dispatcher,
            clock = clockAt(123_000L),
        )
        manager.dispatch(PF.card(120_500L, "hA"))
        manager.dispatch(PF.accept(122_000L))
        manager.dispatch(PF.pickup(122_500L, store = otherStore))
        manager.initialize()
        runCurrent()

        assertTrue("nothing accepted", engine.outcomes().isEmpty())
        assertTrue(
            "no second presentation of the same card",
            engine.processed.none { (it.effect as? AppEffect.LogEvent)?.event?.type == AppEventType.OFFER_RECEIVED },
        )
        assertTrue("and no expiry armed for one", engine.expiryArms().isEmpty())
        val region = dd(manager.state.value)
        assertNull(region.presentedOffer())
        assertEquals(instance, region.offerPool.single().instanceKey)
        assertTrue("the work is a bare job", region.activeJob!!.acceptedOffers.isEmpty())
        manager.close()
    }

    @Test
    fun `a card frame stamped AFTER the expiry is a real re-presentation`() {
        val d = PoolDriver(crashedWithCard().recoveryHygiene(nowMs = restoredPastTtl))
            .step(PF.card(restoredPastTtl + 100, "hA"))
        assertEquals(PF.instanceOf(restoredPastTtl + 100), d.region.presentedOffer()?.instanceKey)
    }

    @Test
    fun `a re-presentation captured after the deadline survives a LATE live expiry fire`() {
        // Sol r2 S3: deadline 121 000, the expiry fires late at 125 000 (leftAt 125 000), and a genuine same-hash
        // re-presentation captured at 123 000 arrives after the fire. The boundary is the card's deadline, not leftAt.
        val d = PoolDriver().step(PF.card(cardAt, "hA"), PF.expiry(125_000L, "hA", instance), PF.card(123_000L, "hA"))
        assertEquals(125_000L, d.region.offerPool.single().leftAt)
        assertEquals(PF.instanceOf(123_000L), d.region.presentedOffer()?.instanceKey)
    }

    @Test
    fun `a re-presentation after a wall-clock ROLLBACK and a live expiry presents`() {
        // Sol r3: deadline 121 000, the clock rolls back 60 s, the live timer fires stamped 61 000, and the same
        // batch genuinely reopens at 62 000. A live expiry sets no guard, so it presents.
        val d = PoolDriver().step(PF.card(cardAt, "hA"), PF.expiry(61_000L, "hA", instance), PF.card(62_000L, "hA"))
        assertEquals(PF.instanceOf(62_000L), d.region.presentedOffer()?.instanceKey)
    }
}
