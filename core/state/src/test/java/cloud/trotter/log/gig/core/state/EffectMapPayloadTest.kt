package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.StepDecisions
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.evaluation.OfferAction
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.DeliveryPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferPayload
import cloud.trotter.log.gig.domain.model.event.payload.OfferReceivedPayload
import cloud.trotter.log.gig.domain.model.event.payload.PickupPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionPausedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.model.offer.ParsedOffer
import cloud.trotter.log.gig.domain.model.pay.ParsedPay
import cloud.trotter.log.gig.domain.model.pay.ParsedPayItem
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.CrossPlatformRegion
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.FlowRegion
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.PendingDestructive
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.ReceiptCoverage
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase
import cloud.trotter.log.gig.domain.state.TaskSubFlow
import cloud.trotter.log.gig.domain.state.mintWakeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cloud.trotter.log.gig.domain.evaluation.OfferQuality

/**
 * Verifies that EffectMap.diff() emits rich JSON payloads at every
 * phase-boundary AppEvent. The flow-card stack (#257) folds these events
 * into per-phase snapshots without joining other entities, so each payload
 * must carry the full state of the phase as it closed.
 */
class EffectMapPayloadTest {

    private val effectMap = EffectMap()

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun appState(
        flow: FlowRegion = FlowRegion(),
        platforms: Map<Platform, PlatformRegion> = emptyMap(),
    ) = AppState(
        regions = Regions(
            flow = flow,
            platforms = platforms,
            crossPlatform = CrossPlatformRegion(),
        ),
    )

    private fun screenObs(
        flow: Flow? = null,
        modeHint: Mode? = null,
        parsed: ParsedFields = ParsedFields.None,
        timestamp: Long = 1000L,
    ) = Observation.Screen(
        timestamp = timestamp,
        captureId = null,
        ruleId = "test.rule",
        metadata = ReplayMetadata.EMPTY,
        flow = flow,
        modeHint = modeHint,
        parsed = parsed,
    )

    private fun parsedOffer(hash: String = "offer-1", pay: Double = 7.50, miles: Double = 4.2) =
        ParsedOffer(
            offerHash = hash,
            payAmount = pay,
            distanceMiles = miles,
            itemCount = 1,
        )

    private fun evaluation(score: Double = 75.0, netPay: Double = 6.50) = OfferEvaluation(
        action = OfferAction.ACCEPT,
        score = score,
        qualityLevel = OfferQuality.GOOD,
        payAmount = 7.50,
        fuelCostEstimate = 0.5,
        nonFuelCostEstimate = 0.5,
        totalOperatingCost = 1.0,
        operatingCostPerMile = 0.24,
        netPayAmount = netPay,
        distanceMiles = 4.2,
        dollarsPerMile = 1.55,
        dollarsPerHour = 22.0,
        estimatedTimeMinutes = 18.0,
        itemCount = 1.0,
        merchantName = "Wendy's",
    )

    private fun pendingOffer(
        hash: String = "offer-1",
        presentedAt: Long = 900L,
    ) = PendingOffer(
        offerHash = hash,
        offerFields = ParsedFields.OfferFields(parsedOffer = parsedOffer(hash)),
        presentedAt = presentedAt,
        evaluation = evaluation(),
        returnFlow = Flow.Idle,
        lastClickIntent = null,
    )

    private fun task(
        taskId: String = "task-1",
        jobId: String = "job-1",
        phase: TaskPhase = TaskPhase.PICKUP,
        storeName: String? = "Wendy's",
        startedAt: Long = 1000L,
        arrivedAt: Long? = null,
        deadlineMillis: Long? = null,
    ) = Task(
        taskId = taskId,
        jobId = jobId,
        phase = phase,
        storeName = storeName,
        startedAt = startedAt,
        arrivedAt = arrivedAt,
        deadlineMillis = deadlineMillis,
    )

    private fun logEvents(
        prev: AppState,
        next: AppState,
        obs: Observation,
        type: AppEventType,
    ): List<AppEffect.LogEvent> = effectMap.diff(prev, next, obs)
        .filterIsInstance<AppEffect.LogEvent>()
        .filter { it.event.type == type }

    /**
     * #1119 S2: an offer outcome is a stepper decision, so the outcome payloads are read off a real step: [obs] fold
     * through the stepper from [start] (R0 on the offer), and each step's decisions reach the diff.
     */
    private fun stepLogs(start: PlatformRegion, type: AppEventType, vararg obs: Observation): List<AppEffect.LogEvent> {
        val stepper = PlatformRegionStepper()
        var region = start
        var flow = FlowRegion(flow = Flow.OfferPresented, activePlatform = Platform.DoorDash)
        val out = mutableListOf<AppEffect.LogEvent>()
        for (o in obs) {
            val f = (o as? Observation.FlowObservation)?.flow
            val nextFlow = if (f != null) flow.copy(flow = f) else flow
            val step = stepper.stepWithDecisions(region, flow, nextFlow, o, TransitionPolicy())
            out += effectMap.diff(
                appState(flow, mapOf(Platform.DoorDash to region)), appState(nextFlow, mapOf(Platform.DoorDash to step.region)),
                o, StepDecisions(mapOf(Platform.DoorDash to step.decisions)),
            ).filterIsInstance<AppEffect.LogEvent>().filter { it.event.type == type }
            region = step.region
            flow = nextFlow
        }
        return out
    }

    // =========================================================================
    // Tests — Offer payloads
    // =========================================================================

    @Test
    fun `OFFER_RECEIVED emitted on offer arrival with typed payload`() {
        val region = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("dash-7", startedAt = 500L),
        )
        val prev = appState(
            flow = FlowRegion(flow = Flow.Idle, activePlatform = Platform.DoorDash),
            platforms = mapOf(Platform.DoorDash to region),
        )
        val newOffer = pendingOffer(hash = "new-1", presentedAt = 1234L)
        val next = appState(
            flow = FlowRegion(flow = Flow.OfferPresented, activePlatform = Platform.DoorDash),
            // #438 B3: the offer is owned by the region now.
            platforms = mapOf(Platform.DoorDash to region.copy(pendingOffers = listOf(newOffer))),
        )
        val obs = screenObs(flow = Flow.OfferPresented, timestamp = 1234L)

        val logs = logEvents(prev, next, obs, AppEventType.OFFER_RECEIVED)
        assertEquals(1, logs.size)

        // Regression: aggregateId must match sessionId so the bubble HUD's
        // getEventsForSession(dashId) query sees it.
        assertEquals("dash-7", logs[0].event.sessionId)

        val payload = (logs[0].event.payload as OfferReceivedPayload)
        assertEquals("new-1", payload.offerHash)
        assertEquals(1234L, payload.presentedAt)
        assertEquals("DoorDash", payload.platform)
        assertEquals(7.50, payload.parsedOffer.payAmount!!, 0.001)
        assertEquals(4.2, payload.parsedOffer.distanceMiles!!, 0.001)
    }

    @Test
    fun `OFFER_ACCEPTED carries rich payload AND correct aggregateId (sessionId)`() {
        val offer = pendingOffer(hash = "abc", presentedAt = 900L)
        val region = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("dash-42", startedAt = 500L),
        )
        val click = Observation.Click(
            timestamp = 1400L,
            captureId = null,
            ruleId = "test.click",
            metadata = ReplayMetadata.EMPTY,
            flow = null,
            modeHint = null,
            parsed = ParsedFields.ClickFields(intent = "accept_offer"),
        )

        // #1119 S2: the accept click latches; the outcome is decided at the leave.
        val logs = stepLogs(region.copy(pendingOffers = listOf(offer)), AppEventType.OFFER_ACCEPTED,
            click, screenObs(flow = Flow.Idle, timestamp = 1500L))
        assertEquals(1, logs.size)

        // Regression: AppEventDao.getEventsForSession(dashId) filters by
        // aggregateId. Offer events with null aggregateId are invisible
        // to the bubble HUD's flow-card stack (#257).
        assertEquals("dash-42", logs[0].event.sessionId)

        val payload = (logs[0].event.payload as OfferPayload)
        assertEquals("abc", payload.offerHash)
        assertEquals(7.50, payload.parsedOffer.payAmount!!, 0.001)
        assertEquals(4.2, payload.parsedOffer.distanceMiles!!, 0.001)
        assertNotNull(payload.evaluation)
        assertEquals(75.0, payload.evaluation!!.score, 0.001)
        assertEquals(AppEventType.OFFER_ACCEPTED, payload.outcome)
        assertEquals(900L, payload.presentedAt)
        assertEquals(1500L, payload.decidedAt)
    }

    @Test
    fun `OFFER_DECLINED carries rich payload`() {
        val offer = pendingOffer(hash = "xyz")
        val region = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Online, session = Session("s-decl", startedAt = 500L))
        val click = Observation.Click(
            timestamp = 1600L,
            captureId = null,
            ruleId = "test.click",
            metadata = ReplayMetadata.EMPTY,
            flow = null,
            modeHint = null,
            parsed = ParsedFields.ClickFields(intent = "decline_offer"),
        )

        val logs = stepLogs(region.copy(pendingOffers = listOf(offer)), AppEventType.OFFER_DECLINED,
            click, screenObs(flow = Flow.Idle, timestamp = 1650L))
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as OfferPayload)
        assertEquals("xyz", payload.offerHash)
        assertEquals(AppEventType.OFFER_DECLINED, payload.outcome)
    }

    @Test
    fun `OFFER_NOT_TAKEN carries rich payload at the shift end (#1119 S2 - was OFFER_TIMEOUT at the leave)`() {
        val offer = pendingOffer(hash = "to1")
        val region = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Online, session = Session("s-to", startedAt = 500L))
        // No click — the offer waits in the pool; the shift end records it.
        val end = Observation.UiInput(timestamp = 1800L, action = Observation.UiInput.ACTION_END_SHIFT,
            targetPlatform = Platform.DoorDash, sessionId = "s-to")
        val logs = stepLogs(region.copy(pendingOffers = listOf(offer)), AppEventType.OFFER_NOT_TAKEN,
            screenObs(flow = Flow.Idle, timestamp = 1700L), end)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as OfferPayload)
        assertEquals("to1", payload.offerHash)
        assertEquals(AppEventType.OFFER_NOT_TAKEN, payload.outcome)
        assertEquals(1700L, payload.decidedAt)
        assertNotNull(payload.evaluation)
        assertEquals("s-to", logs[0].event.sessionId)
    }

    // =========================================================================
    // Tests — Pickup payloads
    // =========================================================================

    @Test
    fun `PICKUP_NAV_STARTED carries jobId taskId storeName phaseStartedAt`() {
        val region = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 500L),
        )
        val prev = appState(
            flow = FlowRegion(flow = Flow.OfferPresented),
            platforms = mapOf(Platform.DoorDash to region),
        )
        val next = appState(
            flow = FlowRegion(flow = Flow.TaskPickupNavigation),
            platforms = mapOf(
                Platform.DoorDash to region.copy(
                    activeTask = task(
                        taskId = "T1",
                        jobId = "J1",
                        storeName = "Wendy's",
                        startedAt = 1100L,
                        deadlineMillis = 5000L,
                    ),
                ),
            ),
        )
        val obs = screenObs(flow = Flow.TaskPickupNavigation, timestamp = 1100L)

        val logs = logEvents(prev, next, obs, AppEventType.PICKUP_NAV_STARTED)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as PickupPayload)
        assertEquals("T1", payload.taskId)
        assertEquals("J1", payload.jobId)
        assertEquals("Wendy's", payload.storeName)
        assertEquals(1100L, payload.phaseStartedAt)
        assertEquals(5000L, payload.deadlineMillis)
        assertNull(payload.arrivedAt)
        assertNull(payload.confirmedAt)
    }

    @Test
    fun `PICKUP_ARRIVED carries arrivedAt + storeName`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 500L),
            activeTask = task(taskId = "T2", jobId = "J2", arrivedAt = null),
        )
        val regionNext = regionPrev.copy(
            activeTask = task(taskId = "T2", jobId = "J2", arrivedAt = 1800L),
        )
        val prev = appState(
            flow = FlowRegion(flow = Flow.TaskPickupNavigation),
            platforms = mapOf(Platform.DoorDash to regionPrev),
        )
        val next = appState(
            flow = FlowRegion(flow = Flow.TaskPickupArrived),
            platforms = mapOf(Platform.DoorDash to regionNext),
        )
        val obs = screenObs(flow = Flow.TaskPickupArrived, timestamp = 1800L)

        val logs = logEvents(prev, next, obs, AppEventType.PICKUP_ARRIVED)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as PickupPayload)
        assertEquals("T2", payload.taskId)
        assertEquals("Wendy's", payload.storeName)
        assertEquals(1800L, payload.arrivedAt)
    }

    @Test
    fun `PICKUP_CONFIRMED + DELIVERY_NAV_STARTED both carry rich payloads`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 500L),
            activeTask = task(
                taskId = "T3",
                jobId = "J3",
                phase = TaskPhase.PICKUP,
                arrivedAt = 1800L,
            ),
        )
        val regionNext = regionPrev.copy(
            activeTask = task(
                taskId = "T4",
                jobId = "J3",
                phase = TaskPhase.DROPOFF,
                storeName = null,
                arrivedAt = null,
                startedAt = 2000L,
            ).copy(customerNameHash = "cust-abc"),
            // #526 sweep design: the displaced pickup is confirmed from the job's lineage in
            // recentTasks (the stepper displaces it there in the same step), not from prev.activeTask.
            recentTasks = listOf(
                task(taskId = "T3", jobId = "J3", phase = TaskPhase.PICKUP, arrivedAt = 1800L).copy(completedAt = 2000L),
            ),
        )
        val prev = appState(
            flow = FlowRegion(flow = Flow.TaskPickupArrived),
            platforms = mapOf(Platform.DoorDash to regionPrev),
        )
        val next = appState(
            flow = FlowRegion(flow = Flow.TaskDropoffNavigation),
            platforms = mapOf(Platform.DoorDash to regionNext),
        )
        val obs = screenObs(flow = Flow.TaskDropoffNavigation, timestamp = 2000L)

        val effects = effectMap.diff(prev, next, obs).filterIsInstance<AppEffect.LogEvent>()
        val confirmed = effects.firstOrNull { it.event.type == AppEventType.PICKUP_CONFIRMED }
        val delivery = effects.firstOrNull { it.event.type == AppEventType.DELIVERY_NAV_STARTED }

        assertNotNull("PICKUP_CONFIRMED missing", confirmed)
        assertNotNull("DELIVERY_NAV_STARTED missing", delivery)

        val pickupPayload = (confirmed!!.event.payload as PickupPayload)
        assertEquals("T3", pickupPayload.taskId)
        assertEquals(2000L, pickupPayload.confirmedAt)

        val deliveryPayload = (delivery!!.event.payload as DeliveryPayload)
        assertEquals("T4", deliveryPayload.taskId)
        assertEquals("cust-abc", deliveryPayload.customerHash)
        assertEquals(2000L, deliveryPayload.phaseStartedAt)
    }

    // =========================================================================
    // Tests — Delivery payloads
    // =========================================================================

    @Test
    fun `DELIVERY_ARRIVED carries dropoff task details`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 500L),
            activeTask = task(
                taskId = "T5",
                jobId = "J5",
                phase = TaskPhase.DROPOFF,
                arrivedAt = null,
            ).copy(customerNameHash = "cust-xyz"),
        )
        val regionNext = regionPrev.copy(
            activeTask = regionPrev.activeTask?.copy(arrivedAt = 2500L),
        )
        val prev = appState(
            flow = FlowRegion(flow = Flow.TaskDropoffNavigation),
            platforms = mapOf(Platform.DoorDash to regionPrev),
        )
        val next = appState(
            flow = FlowRegion(flow = Flow.TaskDropoffArrived),
            platforms = mapOf(Platform.DoorDash to regionNext),
        )
        val obs = screenObs(flow = Flow.TaskDropoffArrived, timestamp = 2500L)

        val logs = logEvents(prev, next, obs, AppEventType.DELIVERY_ARRIVED)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as DeliveryPayload)
        assertEquals("T5", payload.taskId)
        assertEquals("cust-xyz", payload.customerHash)
        assertEquals(2500L, payload.arrivedAt)
    }

    @Test
    fun `DELIVERY_COMPLETED carries totalPay parsedPay sessionEarnings`() {
        val parsedPay = ParsedPay(
            appPayComponents = listOf(ParsedPayItem("Base Pay", 4.50)),
            customerTips = listOf(ParsedPayItem("Wendy's", 3.00)),
        )
        val postFields = ParsedFields.PostTaskFields(
            totalPay = 7.50,
            parsedPay = parsedPay,
            sessionEarnings = 47.50,
        )
        val completedTask = task(
            taskId = "T6",
            jobId = "J6",
            phase = TaskPhase.DROPOFF,
            arrivedAt = 2500L,
            // #653: identity-bearing so the PostTask-exit firewall admits it; #1073 round 15: a task
            // sitting in `recentTasks` has been retired, so it carries its completion instant.
        ).copy(customerNameHash = "cust-t6", completedAt = 3_000L)
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 500L, runningEarnings = 47.50),
            // #596: a real receipt exit has the job still active going in (scoped completion path);
            // the amdt-2 unscoped-fallback gate suppresses a job-less exit (nothing to complete).
            activeJob = Job("J6", offerStoreHint = emptyList(), parentOfferHash = null, startedAt = 400L),
            recentTasks = listOf(completedTask),
            lastPostTaskFields = postFields,
            // #1073 round 14: hand-built region — it never saw a receipt FRAME, so stamp the
            // coverage one would have computed (the receipt attach is coverage-gated now).
            lastAnnouncedPostTaskTaskId = "T6",
            lastPostTaskCoverage = ReceiptCoverage(setOf("T6")),
        )
        val regionNext = regionPrev.copy()
        val prev = appState(
            flow = FlowRegion(flow = Flow.PostTask),
            platforms = mapOf(Platform.DoorDash to regionPrev),
        )
        val next = appState(
            flow = FlowRegion(flow = Flow.Idle),
            platforms = mapOf(Platform.DoorDash to regionNext),
        )
        val obs = screenObs(flow = Flow.Idle, timestamp = 3000L)

        val logs = logEvents(prev, next, obs, AppEventType.DELIVERY_COMPLETED)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as DeliveryPayload)
        assertEquals("T6", payload.taskId)
        assertEquals(7.50, payload.totalPay!!, 0.001)
        assertNotNull(payload.parsedPay)
        assertEquals(7.50, payload.parsedPay!!.total, 0.001)
        assertEquals(47.50, payload.sessionEarningsAtCompletion!!, 0.001)
        assertEquals(3000L, payload.completedAt)
        // #518: idempotency scoped to the completed task (not obs.timestamp) so a re-entered
        // PostTask receipt can't re-fire the same delivery via effects_fired.
        assertEquals("log:DELIVERY_COMPLETED:T6", logs[0].effectKey)
    }

    @Test
    fun `PostTask-exit does NOT mint a completion for an identity-less phantom drop (#653 firewall parity)`() {
        // Same receipted PostTask exit as above, but the completing DROPOFF task carries NO customer
        // identity (name AND address hash both null) — the #498/#517/#518 phantom shape. The #596
        // close-out path already refuses such a task; #653 adds the parity firewall to this
        // PostTask-exit mint so a phantom can't land a full-receipt completion here either (which the
        // read-model fold would then double-count against the siblings' apportioned shares).
        val postFields = ParsedFields.PostTaskFields(
            totalPay = 7.50,
            parsedPay = ParsedPay(
                appPayComponents = listOf(ParsedPayItem("Base Pay", 4.50)),
                customerTips = listOf(ParsedPayItem("Wendy's", 3.00)),
            ),
            sessionEarnings = 47.50,
        )
        val phantom = task(
            taskId = "T7",
            jobId = "J7",
            phase = TaskPhase.DROPOFF,
            arrivedAt = 2500L,
        ) // identity-less: customerNameHash + customerAddressHash both null (helper default)
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 500L, runningEarnings = 47.50),
            activeJob = Job("J7", offerStoreHint = emptyList(), parentOfferHash = null, startedAt = 400L),
            recentTasks = listOf(phantom),
            lastPostTaskFields = postFields,
        )
        val prev = appState(
            flow = FlowRegion(flow = Flow.PostTask),
            platforms = mapOf(Platform.DoorDash to regionPrev),
        )
        val next = appState(
            flow = FlowRegion(flow = Flow.Idle),
            platforms = mapOf(Platform.DoorDash to regionPrev.copy()),
        )
        val obs = screenObs(flow = Flow.Idle, timestamp = 3000L)

        val logs = logEvents(prev, next, obs, AppEventType.DELIVERY_COMPLETED)
        assertEquals("identity-less phantom does not mint a completion", 0, logs.size)
    }

    // =========================================================================
    // Tests — Session payloads
    // =========================================================================

    @Test
    fun `DASH_START carries sessionId platform source startScreen and logical start time`() {
        val regionPrev = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline)
        val regionNext = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session(sessionId = "s-new", startedAt = 1000L),
        )
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val obs = screenObs(modeHint = Mode.Online, timestamp = 9000L)

        val logs = logEvents(prev, next, obs, AppEventType.DASH_START)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as SessionStartPayload)
        assertEquals("s-new", payload.sessionId)
        assertEquals("DoorDash", payload.platform)
        assertEquals(1000L, payload.startedAt)
        assertEquals(1000L, logs.single().event.occurredAt)
        assertTrue(payload.source == "interaction" || payload.source == "recovery")
    }

    @Test
    fun `DASH_STOP with summary screen carries totalEarnings and source=summary_screen`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 1000L, runningEarnings = 50.0),
        )
        val regionNext = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline)
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val summaryFields = ParsedFields.SessionEndedFields(
            totalEarnings = 50.0,
            sessionDurationMillis = 4 * 60 * 60 * 1000L,
            offersAccepted = 5,
            offersTotal = 8,
        )
        val obs = screenObs(
            flow = Flow.SessionEnded,
            modeHint = Mode.Offline,
            parsed = summaryFields,
            timestamp = 6000L,
        )

        val logs = logEvents(prev, next, obs, AppEventType.DASH_STOP)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as SessionStopPayload)
        assertEquals("summary_screen", payload.source)
        assertEquals(50.0, payload.totalEarnings!!, 0.001)
        assertEquals(5, payload.offersAccepted)
        assertEquals(8, payload.offersTotal)
        assertEquals(6000L, payload.endedAt)
        assertEquals("DoorDash", payload.platform) // #314 capture-gap stamp
    }

    @Test
    fun `DASH_STOP without summary screen carries source=early_offline`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 1000L, runningEarnings = 30.0),
        )
        val regionNext = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline)
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val obs = screenObs(modeHint = Mode.Offline, timestamp = 5500L)

        val logs = logEvents(prev, next, obs, AppEventType.DASH_STOP)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as SessionStopPayload)
        assertEquals("early_offline", payload.source)
        assertEquals(30.0, payload.totalEarnings!!, 0.001)
        assertEquals("DoorDash", payload.platform) // #314 capture-gap stamp
    }

    /**
     * #1030: an early-offline stop with NOTHING parsed must stamp `totalEarnings = null`, not the
     * old `Session.runningEarnings` default of `0.0` — a hard `0.0` reads downstream as an authoritative
     * "the platform reported $0" and zeroes the window's gross.
     */
    @Test
    fun `DASH_STOP early_offline with no parsed earnings stamps null, not a fake zero (#1030)`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            // The fielded shape: the money parses never fired, so runningEarnings is null (#1041).
            session = Session("s1", startedAt = 1000L, runningEarnings = null),
        )
        val regionNext = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline)
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val obs = screenObs(modeHint = Mode.Offline, timestamp = 5500L)

        val logs = logEvents(prev, next, obs, AppEventType.DASH_STOP)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as SessionStopPayload)
        assertEquals("early_offline", payload.source)
        assertNull("nothing was parsed — the honest stamp is absent, not \$0", payload.totalEarnings)
    }

    /**
     * #1030 F1: the summary branch's fidelity depends on the parse. A summary screen whose
     * `totalEarnings` did NOT parse arrives with a null field (the factory no longer coerces it to
     * `0.0`), and the payload must carry that null through — otherwise the fold's summary-screen
     * carve-out would trust a fabricated `$0` as a measurement.
     */
    @Test
    fun `DASH_STOP summary_screen with an unparsed total stamps null (#1030)`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 1000L, runningEarnings = null),
        )
        val regionNext = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline)
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        // A recognized summary frame whose money field missed — duration/offers still parsed.
        val summaryFields = ParsedFields.SessionEndedFields(
            totalEarnings = null,
            sessionDurationMillis = 4 * 60 * 60 * 1000L,
            offersAccepted = 5,
            offersTotal = 8,
        )
        val obs = screenObs(
            flow = Flow.SessionEnded,
            modeHint = Mode.Offline,
            parsed = summaryFields,
            timestamp = 6000L,
        )

        val logs = logEvents(prev, next, obs, AppEventType.DASH_STOP)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as SessionStopPayload)
        assertEquals("summary_screen", payload.source)
        assertNull("a missed money parse is absent, never a fabricated \$0", payload.totalEarnings)
        assertEquals("the fields that DID parse still ride", 5, payload.offersAccepted)
    }

    @Test
    fun `offline while session is graced does NOT finalize (deferred for the summary)`() {
        // idle_map offline: the stepper preserves the session under a grace
        // deadline (next.session still present). EffectMap must NOT finalize here —
        // the dash summary commonly shows AFTER this idle/offline screen.
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 1000L, runningEarnings = 30.0),
        )
        val regionNext = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Offline,
            session = Session("s1", startedAt = 1000L, runningEarnings = 30.0),
            pendingDestructive = PendingDestructive(DestructiveKind.SESSION_END, since = 1_000L, deadline = 15_000L, wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second),
        )
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val obs = screenObs(flow = Flow.Idle, modeHint = Mode.Offline, timestamp = 5000L)

        val effects = effectMap.diff(prev, next, obs)
        assertTrue(
            "no DASH_STOP while graced",
            effects.none { it is AppEffect.LogEvent && it.event.type == AppEventType.DASH_STOP },
        )
        assertTrue("no EndSession while graced", effects.none { it is AppEffect.EndSession })
    }

    @Test
    fun `summary AFTER the idle screen (offline to offline) still finalizes with summary_screen`() {
        // Already Offline under grace; the dash_summary now arrives and the stepper
        // ends the session (next.session == null). The rich summary must attribute
        // to the just-ended dash even though the mode didn't change.
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Offline,
            session = Session("s1", startedAt = 1000L, runningEarnings = 50.0),
            pendingDestructive = PendingDestructive(DestructiveKind.SESSION_END, since = 1_000L, deadline = 15_000L, wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second),
        )
        val regionNext = PlatformRegion(platform = Platform.DoorDash, mode = Mode.Offline)
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val summaryFields = ParsedFields.SessionEndedFields(
            totalEarnings = 50.0,
            sessionDurationMillis = 4 * 60 * 60 * 1000L,
            offersAccepted = 5,
            offersTotal = 8,
        )
        val obs = screenObs(
            flow = Flow.SessionEnded,
            modeHint = Mode.Offline,
            parsed = summaryFields,
            timestamp = 6000L,
        )

        val logs = logEvents(prev, next, obs, AppEventType.DASH_STOP)
        assertEquals(1, logs.size)
        val payload = (logs[0].event.payload as SessionStopPayload)
        assertEquals("summary_screen", payload.source)
        assertEquals(50.0, payload.totalEarnings!!, 0.001)
        assertEquals(5, payload.offersAccepted)
    }

    @Test
    fun `DASH_PAUSED carries sessionId pausedAt remainingMillis`() {
        val regionPrev = PlatformRegion(
            platform = Platform.DoorDash,
            mode = Mode.Online,
            session = Session("s1", startedAt = 1000L),
        )
        val regionNext = regionPrev.copy(mode = Mode.Paused)
        val prev = appState(platforms = mapOf(Platform.DoorDash to regionPrev))
        val next = appState(platforms = mapOf(Platform.DoorDash to regionNext))
        val pausedFields = ParsedFields.PausedFields(
            remainingText = "29:42",
            remainingMillis = 29 * 60 * 1000L,
        )
        val obs = screenObs(
            modeHint = Mode.Paused,
            parsed = pausedFields,
            timestamp = 4000L,
        )

        val logs = logEvents(prev, next, obs, AppEventType.DASH_PAUSED)
        assertEquals(1, logs.size)

        val payload = (logs[0].event.payload as SessionPausedPayload)
        assertEquals("s1", payload.sessionId)
        assertEquals(4000L, payload.pausedAt)
        assertEquals(29 * 60 * 1000L, payload.remainingMillis)
        assertEquals("29:42", payload.remainingText)
        assertEquals("DoorDash", payload.platform) // #314 capture-gap stamp
    }
}
