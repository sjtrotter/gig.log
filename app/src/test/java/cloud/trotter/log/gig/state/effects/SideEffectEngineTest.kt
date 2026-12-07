package cloud.trotter.log.gig.state.effects

import cloud.trotter.log.gig.domain.model.chat.ChatLineKind
import cloud.trotter.log.gig.domain.offer.story.*
import cloud.trotter.log.gig.core.data.settings.DevSettingsRepository
import android.util.Log
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.core.database.effects.EffectsFiredDao
import cloud.trotter.log.gig.core.database.effects.EffectsFiredEntity
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.LiveAppState
import cloud.trotter.log.gig.core.state.MetadataProvider
import cloud.trotter.log.gig.domain.action.ActionTrigger
import cloud.trotter.log.gig.domain.action.OfferTapBinding
import cloud.trotter.log.gig.domain.action.OfferTapRefusal
import cloud.trotter.log.gig.domain.action.RuleAction
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.config.EvidenceCategory
import cloud.trotter.log.gig.domain.config.EvidenceConfig
import cloud.trotter.log.gig.domain.config.OfferAutomationConfig
import cloud.trotter.log.gig.domain.evaluation.ArrivalCorrection
import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.state.AcceptedOfferEconomics
import cloud.trotter.log.gig.domain.model.state.StateEvent
import cloud.trotter.log.gig.domain.evaluation.LearnedShopRate
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluation
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.model.cards.FlowCardSnapshot
import cloud.trotter.log.gig.domain.model.event.AppEvent
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.state.TimeoutEvent
import cloud.trotter.log.gig.domain.pipeline.EffectVerb
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.RequestedEffect
import cloud.trotter.log.gig.domain.pipeline.ScreenReadmission
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.model.accessibility.BoundingBox
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.PendingOffer
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.test.util.RecordingTree
import cloud.trotter.log.gig.ui.bubble.BubbleManager
import timber.log.Timber
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.kotlin.wheneverBlocking

/**
 * Behavior tests for the SideEffectEngine execution edge:
 * - #341: crash isolation, recovery suppression of external effects, timer lifecycle.
 * - #351: strict in-order execution via the serialized worker, and the
 *   "execute, then markFired" idempotency ordering (with the real
 *   correlationVersion stamped).
 *
 * The engine owns its execution scope, built from the injected default
 * dispatcher — tests pass the scheduler's dispatcher, so time is virtual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SideEffectEngineTest {

    /** Backs the evidence gate (#426). Default: everything allowed — individual tests stub denial. */
    private val evidenceConfig = MutableStateFlow(
        EvidenceConfig(
            masterEnabled = true,
            saveOffers = true,
            saveDeliverySummaries = true,
            saveSessionSummaries = true,
        ),
    )

    private val appEventRepo: AppEventRepo = mock()
    private val odometerEffectHandler: OdometerEffectHandler = mock()
    private val tipEffectHandler: TipEffectHandler = mock()
    private val bubbleManager: BubbleManager = mock()
    private val offerEvaluator: OfferEvaluator = mock()
    /** Backs the eval-config read (#436). Non-null so EvaluateOffer never suspends in tests. */
    private val evaluationConfig =
        MutableStateFlow<EvaluationConfig?>(EvaluationConfig())

    private val strategyRepository: StrategyRepository = mock {
        on { this.evidenceConfig } doReturn this@SideEffectEngineTest.evidenceConfig
        on { this.evaluationConfig } doReturn this@SideEffectEngineTest.evaluationConfig
        // #731: recordShopRate now returns the post-fold learned pace — stub it so RecordShopRate
        // effects don't NPE on the (non-nullable) LearnedShopRate result.
        on { recordShopRate(any(), any(), any()) } doReturn LearnedShopRate(0.8, 5)
    }
    private val screenShotHandler: ScreenShotHandler = mock()
    private val uiInteractionHandler: UiInteractionHandler = mock()
    /** Live-path dedupe (#436) consults this for every keyed effect — default "not fired". */
    private val effectsFiredDao: EffectsFiredDao = mock {
        on { hasBeenFired(any()) } doReturn false
    }
    private val ttsEffectHandler: TtsEffectHandler = mock()

    /** #1056: every platform the engine asked the frame gate to re-admit, in order. */
    private val readmitted = mutableListOf<Pair<Platform, Long>>()
    private val screenReadmission = ScreenReadmission { platform, after -> readmitted += platform to after }
    private val addOnSpeech = MutableStateFlow(AddOnSpeech.JOB_TOTALS)

    /** Default: every tier granted — individual tests stub denial. */
    private val permissionTierChecker: PermissionTierChecker = mock {
        on { isGranted(any()) } doReturn true
    }

    /** Default: every capability granted — individual tests stub denial. */
    private val capabilityGrants: RuleCapabilityGrants = mock {
        on { isActionGranted(anyOrNull(), any()) } doReturn true
    }

    /** #1239: what the engine reads as the current state at dispatch. Default: no offer anywhere. */
    private var liveAppState = AppState()

    private fun buildEngine(defaultDispatcher: CoroutineDispatcher) = SideEffectEngine(
        appEventRepo = appEventRepo,
        odometerEffectHandler = odometerEffectHandler,
        tipEffectHandler = tipEffectHandler,
        bubbleManager = bubbleManager,
        offerEvaluator = offerEvaluator,
        strategyRepository = strategyRepository,
        screenShotHandler = screenShotHandler,
        uiInteractionHandler = uiInteractionHandler,
        effectsFiredDao = effectsFiredDao,
        devSettingsRepository = mock<DevSettingsRepository> {
            on { addOnSpeech } doReturn this@SideEffectEngineTest.addOnSpeech
        },
        ttsEffectHandler = ttsEffectHandler,
        permissionTierChecker = permissionTierChecker,
        capabilityGrants = capabilityGrants,
        metadataProvider = MetadataProvider { "{}" },
        screenReadmission = screenReadmission,
        defaultDispatcher = defaultDispatcher,
        liveState = LiveAppState { liveAppState },
    )

    private fun logEvent(type: AppEventType, occurredAt: Long) = AppEffect.LogEvent(
        AppEvent(
            type = type,
            occurredAt = occurredAt,
            sessionId = "sess-1",
        )
    )

    // =========================================================================
    // #341 — crash isolation
    // =========================================================================

    @Test
    fun `a throwing handler is isolated and the engine keeps processing`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val eval: OfferEvaluation = mock()
        doThrow(RuntimeException("boom")).whenever(ttsEffectHandler).speakOffer(any())

        engine.process(AppEffect.SpeakOffer(OfferFixtures.pending(e = eval), Platform.DoorDash, null))
        runCurrent()

        // Worker is still alive: the next effect executes normally.
        engine.process(AppEffect.SpeakOffer(OfferFixtures.pending(e = eval), Platform.DoorDash, null))
        runCurrent()
        verify(ttsEffectHandler, times(2)).speakOffer(any())
    }

    // =========================================================================
    // #909 — an Error (not just an Exception) must isolate to its own queue item
    // =========================================================================

    @Test
    fun `an effect that throws an Error is isolated and the queue keeps draining (#909)`() =
        runTest {
            // THE regression test for the worst bug this project has had. An ICU-invalid Regex in
            // EvidenceFilename's `val` initializer surfaced as an ExceptionInInitializerError — an
            // Error, not an Exception — which slipped past the worker's `catch (e: Exception)` and
            // killed the SINGLE queue-drain worker. process() kept trySend-ing into an UNLIMITED
            // channel with no consumer, so every later effect (including AppEffect.LogEvent, the
            // ONLY writer of app_events) was silently swallowed for the rest of the process: 91.7%
            // of the 2026-07-28 evening's earnings never recorded, with the app looking healthy.
            //
            // Mutation check: narrow the worker's catch back to `Exception` and this goes RED at
            // the LogEvent assertion below (the engine is dead, so nothing after the poison runs).
            val engine = buildEngine(StandardTestDispatcher(testScheduler))
            val eval: OfferEvaluation = mock()
            doThrow(ExceptionInInitializerError()).whenever(ttsEffectHandler).speakOffer(any())

            engine.process(AppEffect.SpeakOffer(OfferFixtures.pending(e = eval), Platform.DoorDash, null))
            runCurrent()

            // The very next effect — and the durable event write in particular — still lands.
            engine.process(AppEffect.UpdateBubble("after the poison"))
            engine.process(logEvent(AppEventType.DELIVERY_COMPLETED, occurredAt = 1_000L))
            runCurrent()

            verify(bubbleManager).postMessage(eq("after the poison"), any(), any(), anyOrNull(), any())
            verifyBlocking(appEventRepo) { insertAndMark(any(), any(), anyOrNull(), any()) }
        }

    @Test
    fun `a LinkageError from a future effect handler cannot silence the engine (#909)`() = runTest {
        // Generalizes the above past the specific #859 regression: ANY class-init/linkage failure
        // introduced by a future effect handler must cost that one effect, never the engine.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        doThrow(LinkageError("boom")).whenever(odometerEffectHandler).startUp()

        engine.process(AppEffect.StartOdometer)
        runCurrent()
        engine.process(AppEffect.StopOdometer)
        runCurrent()

        verify(odometerEffectHandler, times(1)).startUp()
        verify(odometerEffectHandler, times(1)).shutDown()
    }

    @Test
    fun `the real EvidenceFilename regex runs on the engine's capture path (#909)`() = runTest {
        // EvidenceFilename.sanitizePrefix is called from captureEvidence, so its `val` initializer
        // runs on the drain worker. This exercises that exact seam end-to-end with the production
        // object (no mock), which is what class-initialized the bad Regex in the field. The ICU/JVM
        // divergence itself is not executable here — IcuRegexGuardTest is the guard for that.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(
            AppEffect.CaptureScreenshot("Offer - {storeName}", category = EvidenceCategory.OFFER),
        )
        runCurrent()

        val captor = argumentCaptor<AppEffect.CaptureScreenshot>()
        verify(screenShotHandler).capture(any(), captor.capture(), any())
        assertEquals("Offer", captor.firstValue.filenamePrefix)
    }

    // =========================================================================
    // #341/#425 — recovery suppression: PerformRuleAction must never replay a tap
    // =========================================================================

    /** The dasher's own Accept press; [trigger] AUTOMATION is the #1457 refusal case. */
    private fun acceptActionEffect(trigger: ActionTrigger = ActionTrigger.USER) =
        AppEffect.PerformRuleAction(
            action = RuleAction.ACCEPT_OFFER,
            platform = Platform.DoorDash,
            targetRef = NodeRef(
                viewIdSuffix = "com.doordash.driverapp:id/accept_button",
                text = null,
                classNameHint = "android.widget.Button",
                boundsInScreen = BoundingBox(0, 100, 200, 150),
                pathFingerprint = "View[0]/Button[1]",
            ),
            sourceRuleId = "doordash.screen.offer_popup",
            trigger = trigger,
        )

    /** An app-initiated tap: the collapsed receipt's pay-details chevron, an action with an automatic trigger. */
    private fun expandActionEffect(trigger: ActionTrigger = ActionTrigger.AUTOMATION) =
        AppEffect.PerformRuleAction(
            action = RuleAction.EXPAND_EARNINGS,
            platform = Platform.DoorDash,
            targetRef = NodeRef(
                viewIdSuffix = null,
                text = null,
                classNameHint = "android.view.View",
                boundsInScreen = BoundingBox(0, 300, 200, 350),
                pathFingerprint = "View[0]/View[3]",
            ),
            sourceRuleId = "doordash.screen.delivery_summary_collapsed",
            trigger = trigger,
        )

    @Test
    fun `PerformRuleAction is suppressed during recovery and executes live`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val effect = expandActionEffect()

        engine.process(effect, recovering = true)
        runCurrent()
        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())

        engine.process(effect, recovering = false)
        runCurrent()
        verify(uiInteractionHandler, times(1)).performVerifiedClick(
            eq(effect.targetRef),
            eq(Platform.DoorDash.packageName),
            eq(RuleAction.EXPAND_EARNINGS.verification),
            any(),
            eq(false), // AUTOMATION trigger → no retry (#618 F2: retry is USER-taps only)
        )
    }

    @Test
    fun `PerformRuleAction is throttled per action and platform`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        // #1102: the throttle window starts on a tap that LANDED — stub the handler to land it.
        whenever(uiInteractionHandler.performVerifiedClick(any(), any(), any(), any(), any()))
            .thenReturn(true)

        engine.process(expandActionEffect())
        runCurrent()
        engine.process(expandActionEffect())
        runCurrent()

        // Second fire inside RULE_ACTION_THROTTLE_MS is swallowed — an
        // app-owned bound on automated taps (#425).
        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
    }

    @Test
    fun `a tap that failed resolution does not start the throttle window — the re-armed retry fires (#1102)`() = runTest {
        // The fielded receipt shape: the first SETTLE_UI re-resolves a bind whose bounds were frozen
        // mid-slide and finds nothing; the settled frame is admitted ~600 ms later and re-arms a
        // fresh tap. Before #1102 that retry was throttled as "within 1000ms of the last fire".
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever(uiInteractionHandler.performVerifiedClick(any(), any(), any(), any(), any()))
            .thenReturn(false, true)

        engine.process(expandActionEffect())
        runCurrent()
        engine.process(expandActionEffect())
        runCurrent()

        verify(uiInteractionHandler, times(2)).performVerifiedClick(any(), any(), any(), any(), any())
    }

    @Test
    fun `a USER tap that failed keeps its throttle stamp — a queued duplicate cannot restart the retry (#1102 review)`() = runTest {
        // The #602 bounded retry can spend ~1.5 s on a USER tap; if a failure rolled the window
        // back, a queued duplicate would immediately begin another retry that could land on a
        // REPLACEMENT offer's button. The rollback is AUTOMATION-only.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever(uiInteractionHandler.performVerifiedClick(any(), any(), any(), any(), any()))
            .thenReturn(false)

        engine.process(acceptActionEffect(trigger = ActionTrigger.USER))
        runCurrent()
        engine.process(acceptActionEffect(trigger = ActionTrigger.USER))
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
    }

    @Test
    fun `a tap that LANDED still throttles the next one (#1102 widens nothing)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever(uiInteractionHandler.performVerifiedClick(any(), any(), any(), any(), any()))
            .thenReturn(true)

        engine.process(expandActionEffect())
        runCurrent()
        engine.process(expandActionEffect())
        runCurrent()
        engine.process(expandActionEffect())
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
    }

    // =========================================================================
    // #577 — quick-decline: the setting is the consent (engine-edge gate)
    // =========================================================================

    /** The offer on screen while the confirm sheet is up; the confirm tap is armed for it. */
    private val armedOffer = OfferFixtures.pending()

    private fun confirmDeclineEffect(offer: OfferTapBinding? = OfferTapBinding.of(armedOffer)) = AppEffect.PerformRuleAction(
        action = RuleAction.CONFIRM_DECLINE,
        platform = Platform.DoorDash,
        targetRef = NodeRef(
            viewIdSuffix = "com.doordash.driverapp:id/textView_prism_button_title",
            text = null, classNameHint = "android.widget.TextView",
            boundsInScreen = BoundingBox(0, 100, 200, 150), pathFingerprint = "fp",
        ),
        sourceRuleId = "doordash.screen.offer_popup_confirm_decline",
        trigger = ActionTrigger.AUTOMATION,
        offer = offer,
    )

    /** The live state with [offer] as DoorDash's presented offer. */
    private fun presenting(offer: PendingOffer) = AppState(
        regions = Regions(
            platforms = mapOf(
                Platform.DoorDash to PlatformRegion(platform = Platform.DoorDash, pendingOffers = listOf(offer)),
            ),
        ),
    )

    @Test
    fun `CONFIRM_DECLINE fires when quick declines is ON (#577)`() = runTest {
        liveAppState = presenting(armedOffer)
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever { strategyRepository.automationConfig }
            .thenReturn(flowOf(OfferAutomationConfig(quickDeclinesEnabled = true)))
        engine.process(confirmDeclineEffect())
        runCurrent()
        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
    }

    @Test
    fun `CONFIRM_DECLINE is denied when quick declines is OFF (#577)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever { strategyRepository.automationConfig }
            .thenReturn(flowOf(OfferAutomationConfig(quickDeclinesEnabled = false)))
        engine.process(confirmDeclineEffect())
        runCurrent()
        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
    }

    // =========================================================================
    // #1239 — an automated offer tap is for the offer it was armed for
    // =========================================================================

    private fun quickDeclinesOn() {
        whenever { strategyRepository.automationConfig }
            .thenReturn(flowOf(OfferAutomationConfig(quickDeclinesEnabled = true)))
    }

    private fun refusalWarns(tree: RecordingTree) =
        tree.records.filter { it.priority == Log.WARN && it.message.contains("not the live presented offer") }

    @Test
    fun `an automated offer tap is refused after the card refreshed to another offer`() = runTest {
        quickDeclinesOn()
        val refreshed = OfferFixtures.pending(OfferFixtures.offer().copy(offerHash = "refreshed", payAmount = 13.0))
        liveAppState = presenting(refreshed)
        val tree = RecordingTree().also { Timber.plant(it) }
        try {
            val engine = buildEngine(StandardTestDispatcher(testScheduler))
            engine.process(confirmDeclineEffect())
            runCurrent()

            verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
            assertEquals(1L, engine.offerTapRefusals)
            assertTrue(refusalWarns(tree).single().message.contains(OfferTapRefusal.OFFER_HASH.name))
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `an automated offer tap is refused when the presentation key differs`() = runTest {
        quickDeclinesOn()
        val other = armedOffer.copy(
            offerFields = armedOffer.offerFields.copy(
                parsedOffer = armedOffer.offerFields.parsedOffer.copy(presentationKey = "another-presentation"),
            ),
        )
        liveAppState = presenting(other)
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(confirmDeclineEffect())
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(1L, engine.offerTapRefusals)
    }

    @Test
    fun `an automated offer tap with no offer binding is refused`() = runTest {
        quickDeclinesOn()
        liveAppState = presenting(armedOffer)
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(confirmDeclineEffect(offer = null))
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(1L, engine.offerTapRefusals)
    }

    @Test
    fun `an automated offer tap is refused once the offer left the screen`() = runTest {
        quickDeclinesOn()
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(confirmDeclineEffect())
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(1L, engine.offerTapRefusals)
    }

    @Test
    fun `an automated offer tap is refused when the card refreshes during the settings read`() = runTest {
        val refreshed = OfferFixtures.pending(OfferFixtures.offer().copy(offerHash = "refreshed", payAmount = 13.0))
        liveAppState = presenting(armedOffer)
        whenever { strategyRepository.automationConfig }.thenReturn(
            flow {
                liveAppState = presenting(refreshed)
                emit(OfferAutomationConfig(quickDeclinesEnabled = true))
            },
        )
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(confirmDeclineEffect())
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(1L, engine.offerTapRefusals)
    }

    @Test
    fun `an automated offer tap whose offer is still presented fires`() = runTest {
        quickDeclinesOn()
        liveAppState = presenting(armedOffer)
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(confirmDeclineEffect())
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(0L, engine.offerTapRefusals)
    }

    @Test
    fun `a dasher's offer tap is not gated on its offer binding`() = runTest {
        // No offer on screen in the live state, and the press carries no binding: a USER tap still fires.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(acceptActionEffect(trigger = ActionTrigger.USER))
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(0L, engine.offerTapRefusals)
    }

    @Test
    fun `the automated expand tap acts on no offer and is not gated on one`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(expandActionEffect())
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
        assertEquals(0L, engine.offerTapRefusals)
    }

    // =========================================================================
    // #417 — consent gate at the PerformRuleAction seam
    // =========================================================================

    @Test
    fun `an AUTOMATION fire without a granted capability is denied`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever { capabilityGrants.isActionGranted(anyOrNull(), any()) }
            .thenReturn(false)

        engine.process(expandActionEffect())
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
    }

    @Test
    fun `an AUTOMATION fire with a granted capability fires`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(expandActionEffect())
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
        verifyBlocking(capabilityGrants) {
            isActionGranted(eq("doordash.screen.delivery_summary_collapsed"), eq(RuleAction.EXPAND_EARNINGS))
        }
    }

    @Test
    fun `an AUTOMATION fire of an action with no automatic trigger is refused even when granted (#1457)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        // The mock grants every capability: the refusal must come from the action flag alone.
        assertFalse(RuleAction.ACCEPT_OFFER.hasAutomaticTrigger)

        engine.process(acceptActionEffect(trigger = ActionTrigger.AUTOMATION))
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
        verifyBlocking(capabilityGrants, never()) { isActionGranted(anyOrNull(), any()) }
    }

    @Test
    fun `a USER fire is its own consent — the grant store is not consulted`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever { capabilityGrants.isActionGranted(anyOrNull(), any()) }
            .thenReturn(false)

        engine.process(acceptActionEffect(trigger = ActionTrigger.USER))
        runCurrent()

        verify(uiInteractionHandler, times(1)).performVerifiedClick(any(), any(), any(), any(), any())
        verifyBlocking(capabilityGrants, never()) { isActionGranted(anyOrNull(), any()) }
    }

    @Test
    fun `a denied ACCESSIBILITY tier blocks even a USER fire`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever(permissionTierChecker.isGranted(any())).thenReturn(false)

        engine.process(acceptActionEffect(trigger = ActionTrigger.USER))
        runCurrent()

        verify(uiInteractionHandler, never()).performVerifiedClick(any(), any(), any(), any(), any())
    }

    @Test
    fun `rule-verb dispatch consults the real tier checker`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        // Distinct dedupeKeys: the engine throttles RequestEffect per effectKey
        // on the wall clock, and a denied fire still consumes the slot.
        // Category present + evidence fully allowed (defaults), so the TIER is
        // the only gate under test here.
        fun screenshot(key: String) = AppEffect.RequestEffect(
            RequestedEffect(
                verb = EffectVerb.SCREENSHOT,
                ruleId = "doordash.screen.offer_popup",
                args = mapOf("category" to "offer"),
                dedupeKey = key,
            ),
        )

        whenever(permissionTierChecker.isGranted(any())).thenReturn(false)
        engine.process(screenshot("denied"))
        runCurrent()
        verify(screenShotHandler, never()).capture(any(), any(), any())

        whenever(permissionTierChecker.isGranted(any())).thenReturn(true)
        engine.process(screenshot("granted"))
        runCurrent()
        verify(screenShotHandler, times(1)).capture(any(), any(), any())
    }

    // =========================================================================
    // #426 — evidence gate on screenshots
    // =========================================================================

    private fun dashSummaryShot() = AppEffect.CaptureScreenshot(
        filenamePrefix = "DashSummary - 87.50",
        category = EvidenceCategory.SESSION_SUMMARY,
    )

    @Test
    fun `queued capture rechecks live master and the original category`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        engine.process(dashSummaryShot())
        runCurrent()

        val stillAllowed = argumentCaptor<() -> Boolean>()
        verify(screenShotHandler).capture(any(), any(), stillAllowed.capture())
        val check = stillAllowed.firstValue
        assertTrue(check())

        evidenceConfig.value = evidenceConfig.value.copy(masterEnabled = false)
        assertFalse(check())
        evidenceConfig.value = evidenceConfig.value.copy(masterEnabled = true, saveOffers = false)
        assertTrue(check())
        evidenceConfig.value = evidenceConfig.value.copy(saveSessionSummaries = false)
        assertFalse(check())
    }

    @Test
    fun `master off suppresses an EffectMap-emitted screenshot`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        evidenceConfig.value = EvidenceConfig(masterEnabled = false)

        engine.process(dashSummaryShot())
        runCurrent()

        verify(screenShotHandler, never()).capture(any(), any(), any())
    }

    @Test
    fun `a disabled category suppresses its screenshot while others fire`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        evidenceConfig.value = EvidenceConfig(
            masterEnabled = true,
            saveOffers = true,
            saveSessionSummaries = false,
        )

        engine.process(dashSummaryShot())
        runCurrent()
        verify(screenShotHandler, never()).capture(any(), any(), any())

        engine.process(
            AppEffect.CaptureScreenshot("Offer - Chipotle", category = EvidenceCategory.OFFER),
        )
        runCurrent()
        verify(screenShotHandler, times(1)).capture(any(), any(), any())
    }

    @Test
    fun `an uncategorized screenshot never fires - fail closed`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        // Everything enabled — the missing category alone must deny it.
        engine.process(AppEffect.CaptureScreenshot("Mystery", category = null))
        runCurrent()

        verify(screenShotHandler, never()).capture(any(), any(), any())
    }

    @Test
    fun `a rule-declared screenshot is gated by its category arg`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        evidenceConfig.value = EvidenceConfig(masterEnabled = true, saveOffers = false)

        engine.process(
            AppEffect.RequestEffect(
                RequestedEffect(
                    verb = EffectVerb.SCREENSHOT,
                    ruleId = "doordash.screen.offer_popup",
                    args = mapOf("prefix" to "Offer - Chipotle", "category" to "offer"),
                    dedupeKey = "offer-gated",
                ),
            ),
        )
        runCurrent()
        verify(screenShotHandler, never()).capture(any(), any(), any())

        evidenceConfig.value = EvidenceConfig(masterEnabled = true, saveOffers = true)
        engine.process(
            AppEffect.RequestEffect(
                RequestedEffect(
                    verb = EffectVerb.SCREENSHOT,
                    ruleId = "doordash.screen.offer_popup",
                    args = mapOf("prefix" to "Offer - Chipotle", "category" to "offer"),
                    dedupeKey = "offer-allowed",
                ),
            ),
        )
        runCurrent()
        verify(screenShotHandler, times(1)).capture(any(), any(), any())
    }

    // =========================================================================
    // #859 — a rule-declared cadence governs its own repeats; filenames stay honest
    // =========================================================================

    private fun throttledShot(key: String, prefix: String = "Offer - Chipotle") =
        AppEffect.RequestEffect(
            RequestedEffect(
                verb = EffectVerb.SCREENSHOT,
                ruleId = "uber.screen.offer",
                args = mapOf("prefix" to prefix, "category" to "offer"),
                dedupeKey = key,
                throttleMs = 60_000L,
            ),
        )

    @Test
    fun `a rule effect declaring a cadence is not swallowed by the durable 48h row`() = runTest {
        // The whole point of a PRESENTATION-stable dedupe key (offer-ss-{presentationHash}):
        // the same key legitimately recurs on the NEXT offer from that store. The durable
        // effects_fired row would suppress it for 48h — the rule declared 60s.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val effect = throttledShot("offer-ss-1234")
        whenever { effectsFiredDao.hasBeenFired(effect.effectKey) }.thenReturn(true)

        engine.process(effect)
        runCurrent()

        verify(screenShotHandler, times(1)).capture(any(), any(), any())
        // …and it writes no durable row either — the declared window is the ONE gate.
        verifyBlocking(effectsFiredDao, never()) { markFired(any()) }
    }

    @Test
    fun `a rule effect with no declared cadence keeps the durable idempotency`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val effect = AppEffect.RequestEffect(
            RequestedEffect(
                verb = EffectVerb.SCREENSHOT,
                ruleId = "uber.screen.offer",
                args = mapOf("prefix" to "Offer - Chipotle", "category" to "offer"),
                dedupeKey = "offer-ss-nocadence",
            ),
        )
        whenever { effectsFiredDao.hasBeenFired(effect.effectKey) }.thenReturn(true)

        engine.process(effect)
        runCurrent()

        verify(screenShotHandler, never()).capture(any(), any(), any())
    }

    @Test
    fun `a re-quoted presentation resolves to one key and captures once`() = runTest {
        // Three frames of ONE Uber offer re-quoting itself: {presentationHash} makes them
        // one key, and the declared window collapses them to a single capture.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        repeat(3) {
            engine.process(throttledShot("offer-ss-presA"))
            runCurrent()
        }

        verify(screenShotHandler, times(1)).capture(any(), any(), any())
    }

    @Test
    fun `an unresolvable filename token never reaches the screenshot handler`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(throttledShot("offer-ss-presB", prefix = "Offer - {storeName}"))
        runCurrent()

        val captor = argumentCaptor<AppEffect.CaptureScreenshot>()
        verify(screenShotHandler).capture(any(), captor.capture(), any())
        assertEquals("Offer", captor.firstValue.filenamePrefix)
    }

    // =========================================================================
    // #436 — engine latency + dedupe pack
    // =========================================================================

    /** Real evaluation — the summary formatter and persona mapping read its fields. */
    private fun testEvaluation() = OfferEvaluation(
        action = cloud.trotter.log.gig.domain.evaluation.OfferAction.ACCEPT,
        score = 74.0,
        qualityLevel = cloud.trotter.log.gig.domain.evaluation.OfferQuality.GOOD,
        payAmount = 7.50,
        fuelCostEstimate = 0.50,
        netPayAmount = 7.00,
        distanceMiles = 3.2,
        dollarsPerMile = 2.19,
        dollarsPerHour = 22.0,
        estimatedTimeMinutes = 19.0,
        itemCount = 1.0,
        merchantName = "Chipotle",
    )

    private fun testPendingOffer() = cloud.trotter.log.gig.domain.state.PendingOffer(
        offerHash = "hash-9",
        offerFields = cloud.trotter.log.gig.domain.state.ParsedFields.OfferFields(
            parsedOffer = cloud.trotter.log.gig.domain.model.offer.ParsedOffer("hash-9", payAmount = 7.50, distanceMiles = 3.2)),
        presentedAt = 0L, evaluation = testEvaluation(),
        returnFlow = cloud.trotter.log.gig.domain.state.Flow.TaskPickupNavigation,
        sourceRuleId = "doordash.screen.offer",
    )

    @Test
    fun `notification uses the pending offer and current nullable config after the delay`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val pending = testPendingOffer()
        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), pending,
            offerHash = "hash-9", platform = Platform.DoorDash))
        runCurrent()
        evaluationConfig.value = null
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()
        verify(bubbleManager).postOfferNotification(any(), any(), any(), eq(false), eq(pending), eq(null), anyOrNull(), any(), any())
    }

    @Test fun `voice and notification receive the same selected add on policy`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val pending = OfferFixtures.pending(OfferFixtures.addon())
        val job = OfferFixtures.job()
        addOnSpeech.value = AddOnSpeech.DELTAS_ONLY
        engine.process(AppEffect.SpeakOffer(pending, pending.platform, job))
        runCurrent()
        val spoken = argumentCaptor<OfferStory>()
        verify(ttsEffectHandler).speakOffer(spoken.capture())
        assertEquals(StoryBasis.ADD_ON_DELTA, spoken.firstValue.basis)
        assertEquals(7.0, spoken.firstValue.fact(FactKind.PAY)!!.value!!, 0.0)
        engine.process(AppEffect.PostOfferNotification(pending.evaluation!!, testOfferCard(), pending,
            pending.offerHash, pending.platform, job = job))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()
        verify(bubbleManager).postOfferNotification(any(), any(), eq(pending.platform), eq(false),
            eq(pending), eq(evaluationConfig.value), eq(job), eq(false), eq(AddOnSpeech.DELTAS_ONLY))
    }

    private fun testOfferCard() = FlowCardSnapshot.Offer(
        phaseStartedAt = 0L,
        offerHash = "hash-9",
        payAmount = 7.50,
        netPayAmount = 7.0,
        distanceMiles = 3.2,
        dollarsPerMile = 2.19,
        dollarsPerHour = 22.0,
        evaluationScore = 74.0,
        evaluationAction = "ACCEPT",
    )

    @Test
    fun `a resolved offer cancels the pending notification post`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash))
        runCurrent()
        engine.process(AppEffect.CancelOfferNotification(offerHash = "hash-9"))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()

        verify(bubbleManager, never()).postOfferNotification(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), any(), any())
    }

    @Test
    fun `a refresh inside the settle window inherits the pending FRESH post's obligations (#1104)`() = runTest {
        // Evaluation lands (fresh post pending), the deadline moves 200 ms later (refresh-only).
        // The coalesced post must still be the FIRST post — summary + alert — not a silent refresh.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash))
        runCurrent()
        advanceTimeBy(200)
        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash, refreshOnly = true))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()
        verify(bubbleManager, times(1)).postOfferNotification(any(), any(), any(), eq(false), any(), anyOrNull(), anyOrNull(), any(), any())
        verify(bubbleManager, never()).postOfferNotification(any(), any(), any(), eq(true), any(), anyOrNull(), anyOrNull(), any(), any())
    }

    @Test
    fun `a refresh after the fresh post landed stays a silent refresh (#1104)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()
        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash, refreshOnly = true))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()
        verify(bubbleManager, times(1)).postOfferNotification(any(), any(), any(), eq(false), any(), anyOrNull(), anyOrNull(), any(), any())
        verify(bubbleManager, times(1)).postOfferNotification(any(), any(), any(), eq(true), any(), anyOrNull(), anyOrNull(), any(), any())
    }

    private fun offerChat(pending: cloud.trotter.log.gig.domain.state.PendingOffer = testPendingOffer()) =
        AppEffect.PostOfferChat(pending, Platform.DoorDash, job = null, sessionId = "sess-1")

    @Test
    fun `PostOfferChat writes the presentation's chat row once, immediately`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val pending = testPendingOffer()
        addOnSpeech.value = AddOnSpeech.DELTAS_ONLY
        engine.process(offerChat(pending))
        runCurrent()
        // No settle delay: the row is written before the heads-up's debounce would have elapsed.
        verify(bubbleManager, times(1)).postOfferChat(eq(pending), eq(Platform.DoorDash), eq(null), eq("sess-1"),
            eq(evaluationConfig.value), eq(AddOnSpeech.DELTAS_ONLY))
    }

    @Test
    fun `PostOfferChat is suppressed during crash-recovery replay`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        engine.process(offerChat(), recovering = true)
        runCurrent()
        verify(bubbleManager, never()).postOfferChat(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `heads-up posts never write a chat row (fresh, re-quote, refresh)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        for ((refreshOnly, requote) in listOf(false to false, false to true, true to false)) {
            engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(),
                offerHash = "hash-9", platform = Platform.DoorDash, refreshOnly = refreshOnly, requote = requote))
            runCurrent()
            advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
            runCurrent()
        }
        verify(bubbleManager, times(3)).postOfferNotification(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), any(), any())
        verify(bubbleManager, never()).postOfferChat(any(), any(), anyOrNull(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an unresolved offer notification still posts after the settle delay`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()

        verify(bubbleManager, times(1)).postOfferNotification(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), any(), any())
    }

    @Test
    fun `a resolved offer dismisses an already-posted heads-up (#457)`() = runTest {
        // The offer heads-up is now a SEPARATE notification (own id), not the self-replacing bubble,
        // so once it has posted, resolution must explicitly dismiss it.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        engine.process(AppEffect.PostOfferNotification(testEvaluation(), testOfferCard(), testPendingOffer(), offerHash = "hash-9", platform = Platform.DoorDash))
        runCurrent()
        advanceTimeBy(SideEffectEngine.OFFER_NOTIFICATION_DELAY_MS + 100)
        runCurrent()
        verify(bubbleManager, times(1)).postOfferNotification(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), any(), any())

        engine.process(AppEffect.CancelOfferNotification(offerHash = "hash-9"))
        runCurrent()
        verify(bubbleManager, times(1)).cancelOfferNotification("hash-9")
    }

    @Test
    fun `EvaluateOffer stamps the offer's platform onto the eval loopback (#438 item 8a)`() = runTest {
        // Pre-B3 the evaluation still lands in R0 — this asserts the STAMPING (identity carried on
        // the loopback), not the region landing. Without the stamp an Unknown-platform loopback
        // steps no region post-#682, silently killing the offer's notification/TTS.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever(offerEvaluator.evaluate(any(), any())).thenReturn(testEvaluation())
        val collected = mutableListOf<cloud.trotter.log.gig.domain.model.state.StateEvent>()
        val job = launch { engine.events.collect { collected += it } }
        runCurrent()

        engine.process(
            AppEffect.EvaluateOffer(
                cloud.trotter.log.gig.domain.model.offer.ParsedOffer(offerHash = "hash-U", payAmount = 7.5),
                offerHash = "hash-U",
                platform = Platform.Uber,
            ),
        )
        runCurrent()
        job.cancel()

        val loop = collected.filterIsInstance<cloud.trotter.log.gig.domain.pipeline.Observation.Loopback>().single()
        assertEquals(Platform.Uber, loop.targetPlatform)
        assertEquals(Platform.Uber, loop.platform)
    }

    @Test
    fun `a whole-trip offer evaluates in the queue turn on its parsed miles and lands unpinned (#1729)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        whenever(offerEvaluator.evaluate(any(), any())).thenReturn(testEvaluation())
        val collected = mutableListOf<cloud.trotter.log.gig.domain.model.state.StateEvent>()
        val job = launch { engine.events.collect { collected += it } }
        runCurrent()

        val parsed = cloud.trotter.log.gig.domain.model.offer.ParsedOffer(offerHash = "hash-D", payAmount = 7.5, distanceMiles = 3.1)
        engine.process(AppEffect.EvaluateOffer(parsed, "hash-D", Platform.DoorDash, instanceKey = "doordash:1"))
        runCurrent()

        verify(offerEvaluator).evaluate(eq(parsed), any())
        val result = collected.filterIsInstance<Observation.Loopback>().single().payload as ObservationPayload.EvaluationResult
        assertEquals("hash-D", result.offerHash)
        assertNull("a result computed in the queue turn lands exactly as before", result.instanceKey)

        // A store-leg address hand-over is never evaluated on its own; with no lookup wired it is dropped.
        val leg = cloud.trotter.log.gig.domain.model.offer.PickupLeg(
            cloud.trotter.log.gig.domain.model.offer.PickupAddress.parse("300 Sample St"),
        )
        engine.process(AppEffect.EvaluateOffer(parsed, "hash-D", Platform.DoorDash, leg, "doordash:1", addressRefresh = true))
        runCurrent()
        job.cancel()
        assertEquals(1, collected.filterIsInstance<Observation.Loopback>().size)
        verify(offerEvaluator, times(1)).evaluate(any(), any())
    }

    @Test
    fun `keyed effects dedupe on the live path - not just during recovery`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val effect = AppEffect.StartSession("sess-7", "DoorDash")
        whenever { effectsFiredDao.hasBeenFired(effect.effectKey) }
            .thenReturn(true)

        engine.process(effect, recovering = false)
        runCurrent()

        verify(bubbleManager, never()).startSession(any(), any())
        verifyBlocking(effectsFiredDao, never()) { markFired(any()) }
    }

    @Test
    fun `two identical keyed pickup bubbles post the fly-away exactly once (#566 end-to-end)`() = runTest {
        // The double fly-away: two EffectMap sites emit the byte-identical per-task bubble on
        // consecutive frames. With a dedupeScope (taskId) the bubble now carries an effectKey, so the
        // engine's effects_fired gate collapses the second. Stateful: not-fired on the first call,
        // fired on the second (as markFired would have recorded between them).
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val bubble = AppEffect.UpdateBubble("Pickup: Petsmart", dedupeScope = "task-1")
        assertNotNull("the per-task bubble must be keyed for this to work", bubble.effectKey)
        whenever { effectsFiredDao.hasBeenFired(bubble.effectKey!!) }.thenReturn(false, true)

        engine.process(bubble, recovering = false)
        runCurrent()
        engine.process(bubble, recovering = false)
        runCurrent()

        verify(bubbleManager, times(1)).postMessage(eq("Pickup: Petsmart"), any(), any(), anyOrNull(), any())
        verifyBlocking(effectsFiredDao, times(1)) { markFired(any()) }
    }

    @Test
    fun `an unkeyed one-shot bubble posts every time (#566 does not over-dedup)`() = runTest {
        // Offer/session/etc. bubbles have no dedupeScope → null key → the gate never suppresses them.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val bubble = AppEffect.UpdateBubble("Offer Accepted")
        assertNull("a one-shot bubble must stay unkeyed", bubble.effectKey)

        engine.process(bubble, recovering = false)
        runCurrent()
        engine.process(bubble, recovering = false)
        runCurrent()

        verify(bubbleManager, times(2)).postMessage(eq("Offer Accepted"), any(), any(), anyOrNull(), any())
    }

    @Test
    fun `the bubble effect's originating session reaches BubbleManager (#867)`() = runTest {
        // #867: the chat save used to read the ACTIVE session at save time, so a multi-app frame
        // flip could file one platform's message into the other's chat. The engine is a pass-through
        // for the provenance the effect carries — nothing here may re-derive it.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(
            AppEffect.UpdateBubble("Offer Declined", sessionId = "uber-sess", kind = ChatLineKind.OFFER_OUTCOME),
            recovering = false,
        )
        engine.process(AppEffect.UpdateBubble("Welcome"), recovering = false)
        runCurrent()

        // #1351: the producer's kind travels with the line too, so the log never matches its text.
        verify(bubbleManager).postMessage(
            eq("Offer Declined"), any(), any(), eq("uber-sess"), eq(ChatLineKind.OFFER_OUTCOME),
        )
        // A genuinely session-less effect still hands null down (BubbleManager falls back).
        verify(bubbleManager).postMessage(eq("Welcome"), any(), any(), eq(null), eq(ChatLineKind.NOTE))
    }

    @Test
    fun `the session lifecycle effects hand their own session to BubbleManager (#867)`() = runTest {
        // Start/end chat copy is filed to the session the EFFECT names. The end is the load-bearing
        // one: a grace-lapsed end executes when the active session is another platform's (or none).
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.StartSession("uber-sess", "Uber"), recovering = false)
        engine.process(AppEffect.EndSession("Uber", sessionId = "uber-sess"), recovering = false)
        runCurrent()

        verify(bubbleManager).startSession(eq("uber-sess"), eq("Uber"))
        verify(bubbleManager).endSession(eq("Uber"), eq("uber-sess"))
    }

    @Test
    fun `a gate-denied rule effect is not marked fired`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        // Distinct dedupeKeys: a denied fire still consumes the wall-clock
        // throttle slot, so the granted attempt must not share its key.
        fun offerShot(key: String) = AppEffect.RequestEffect(
            RequestedEffect(
                verb = EffectVerb.SCREENSHOT,
                ruleId = "doordash.screen.offer_popup",
                args = mapOf("category" to "offer"),
                dedupeKey = key,
            ),
        )

        evidenceConfig.value = EvidenceConfig(masterEnabled = false)
        engine.process(offerShot("denied"))
        runCurrent()
        verify(screenShotHandler, never()).capture(any(), any(), any())
        // Denied ≠ fired (#436): marking it would skip the effect forever
        // (live-path dedupe) once the user enables the Evidence setting.
        verifyBlocking(effectsFiredDao, never()) { markFired(any()) }

        evidenceConfig.value = EvidenceConfig(masterEnabled = true, saveOffers = true)
        engine.process(offerShot("granted"))
        runCurrent()
        verify(screenShotHandler, times(1)).capture(any(), any(), any())
        verifyBlocking(effectsFiredDao, times(1)) { markFired(any()) }
    }

    // =========================================================================
    // #351 — strict ordering + execute-then-mark
    // =========================================================================

    @Test
    fun `effects execute strictly in process order`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.UpdateBubble("first"))
        engine.process(AppEffect.UpdateBubble("second"))
        engine.process(AppEffect.UpdateBubble("third"))
        runCurrent()

        inOrder(bubbleManager) {
            verify(bubbleManager).postMessage(eq("first"), any(), any(), anyOrNull(), any())
            verify(bubbleManager).postMessage(eq("second"), any(), any(), anyOrNull(), any())
            verify(bubbleManager).postMessage(eq("third"), any(), any(), anyOrNull(), any())
        }
    }

    @Test
    fun `LogEvent inserts and marks atomically through the repo with the real cv`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val effect = logEvent(AppEventType.OFFER_RECEIVED, occurredAt = 1_000L)

        engine.process(effect, correlationVersion = 42L)
        runCurrent()

        // Entity assembly + idempotency mark are the repo transaction's job (#354) —
        // the engine passes the domain event, edge metadata, key, and the real cv.
        verifyBlocking(appEventRepo) {
            insertAndMark(eq(effect.event), eq("{}"), eq(effect.effectKey), eq(42L))
        }
        // The generic markFired tail must NOT double-mark a LogEvent.
        verifyBlocking(effectsFiredDao, never()) { markFired(any()) }
    }

    @Test
    fun `a keyed non-LogEvent effect completes its durable work before markFired, with the real cv`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val effect = AppEffect.StartSession("sess-9", "DoorDash")

        engine.process(effect, correlationVersion = 7L)
        runCurrent()

        val ordered = inOrder(bubbleManager, effectsFiredDao)
        ordered.verify(bubbleManager).startSession("sess-9", "DoorDash")
        runBlocking { ordered.verify(effectsFiredDao).markFired(any()) }
        val captor = argumentCaptor<EffectsFiredEntity>()
        verifyBlocking(effectsFiredDao) { markFired(captor.capture()) }
        assertEquals(effect.effectKey, captor.firstValue.effectKey)
        assertEquals(7L, captor.firstValue.correlationVersion)
    }

    @Test
    fun `a scheduled timer does not block subsequent effects`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.ScheduleTimeout(durationMs = 10_000, type = TimeoutType.SETTLE_UI))
        engine.process(AppEffect.UpdateBubble("after-timer"))
        runCurrent() // no time advanced — the timer is still pending

        verify(bubbleManager).postMessage(eq("after-timer"), any(), any(), anyOrNull(), any())
    }

    // =========================================================================
    // #341 — timer lifecycle (through the queue)
    // =========================================================================

    @Test
    fun `an expired timer cannot untrack a replacement of the same type`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        engine.process(AppEffect.ScheduleTimeout(durationMs = 10, type = TimeoutType.SETTLE_UI))
        advanceTimeBy(11)
        runCurrent()
        assertEquals(1, fired.size)

        engine.process(AppEffect.ScheduleTimeout(durationMs = 100, type = TimeoutType.SETTLE_UI))
        runCurrent()
        engine.process(AppEffect.CancelTimeout(TimeoutType.SETTLE_UI))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, fired.size) // replacement was cancelled, not orphaned
    }

    @Test
    fun `two platforms' timers of the same type coexist and each fires`() = runTest {
        // #438 item 1: the registry is keyed by (type, platform), so two paused
        // platforms each hold their own SESSION_PAUSED_SAFETY timer — before this,
        // the second schedule cancelled the first (shared type key).
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 10, type = TimeoutType.SESSION_PAUSED_SAFETY,
                platform = Platform.DoorDash,
            ),
        )
        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 10, type = TimeoutType.SESSION_PAUSED_SAFETY,
                platform = Platform.Uber,
            ),
        )
        runCurrent()
        advanceTimeBy(11)
        runCurrent()

        assertEquals(2, fired.size)
        assertEquals(
            setOf(Platform.DoorDash, Platform.Uber),
            fired.map { it.platform }.toSet(),
        )
    }

    @Test
    fun `cancelling one platform's timer leaves the other platform's timer armed`() = runTest {
        // #438 item 1: platform A's resume CancelTimeout must not kill platform B's
        // pause-safety timer of the same type.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 100, type = TimeoutType.SESSION_PAUSED_SAFETY,
                platform = Platform.DoorDash,
            ),
        )
        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 100, type = TimeoutType.SESSION_PAUSED_SAFETY,
                platform = Platform.Uber,
            ),
        )
        runCurrent()
        // Cancel only DoorDash's timer.
        engine.process(
            AppEffect.CancelTimeout(TimeoutType.SESSION_PAUSED_SAFETY, Platform.DoorDash),
        )
        runCurrent()
        advanceTimeBy(200)
        runCurrent()

        // Only Uber's timer survived and fired.
        assertEquals(1, fired.size)
        assertEquals(Platform.Uber, fired.single().platform)
    }

    @Test
    fun `a NON-region timer still arms during recovery (loopback, not external)`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        // `SETTLE_UI` is deliberately NOT in `REGION_TIMERS`, so a recovering-mode arm still runs.
        // (The production replay never emits one — the journal stores no screen targets — but the
        // engine does not rely on that.) Since #1076 the arm carries its deadline: one already past
        // fires at the 1 ms floor, not after the stale 10 s duration.
        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 10_000,
                type = TimeoutType.SETTLE_UI,
                deadlineMs = System.currentTimeMillis() - 1L,
            ),
            recovering = true,
        )
        runCurrent()
        advanceTimeBy(5)
        runCurrent()
        assertEquals(1, fired.size)
    }

    // =========================================================================
    // #1054 round 5 — a REGION timer is never armed or cancelled by the replay
    // =========================================================================

    @Test
    fun `a region timer armed during recovery is SKIPPED`() = runTest {
        // A replayed arm is scheduled against a REPLAYED frame's timestamp, so it is already
        // overdue against the real clock and fires at the 1 ms floor, mid-recovery, before the
        // hygiene has decided anything. It logs a `Timer Expired` WARN into the shareable log for a
        // pending that may be about to be dropped, and its fire is not merely inert — an
        // `obs.timestamp > deadline` arm can still COMMIT. The recovery reconcile is the sole
        // authoritative armer, so the engine drops these on the floor.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        for (type in TimeoutType.REGION_TIMERS) {
            engine.process(
                AppEffect.ScheduleTimeout(durationMs = 10, type = type, platform = Platform.DoorDash),
                recovering = true,
            )
        }
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("nothing was armed, so nothing fires", 0, fired.size)
    }

    @Test
    fun `the SAME region timer arms normally on the live path`() = runTest {
        // The control: the skip is conditioned on `recovering`, nothing else.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 10, type = TimeoutType.GRACE_COMMIT, platform = Platform.DoorDash,
            ),
        )
        advanceTimeBy(11)
        runCurrent()

        assertEquals(1, fired.size)
        assertEquals(TimeoutType.GRACE_COMMIT, fired.single().type)
    }

    // =========================================================================
    // #1054 round 2 — an absolute deadline is resolved at SCHEDULING time
    // =========================================================================

    @Test
    fun `a ScheduleTimeout carrying an absolute deadline in the past fires immediately`() = runTest {
        // The engine is a QUEUE. A duration computed when the effect was emitted can start its wait
        // arbitrarily later — for the crash-recovery re-arm, behind the whole tail replay's effects
        // — and then run its FULL length late. REPLACE-by-key prevents a duplicate timer, not a
        // stale duration. So the re-arm carries the absolute instant and the engine computes the
        // remainder immediately before it waits. Here `durationMs` is a deliberately wrong 10 s
        // estimate: the deadline has already passed, so the timer must floor at 1 ms.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        engine.process(
            AppEffect.ScheduleTimeout(
                durationMs = 10_000,
                type = TimeoutType.GRACE_COMMIT,
                platform = Platform.DoorDash,
                deadlineMs = System.currentTimeMillis() - 1L,
            ),
        )
        runCurrent()
        advanceTimeBy(5)
        runCurrent()

        assertEquals("the past deadline wins over the stale 10 s estimate", 1, fired.size)
        assertEquals(TimeoutType.GRACE_COMMIT, fired.single().type)
    }

    @Test
    fun `a ScheduleTimeout with no deadline keeps its plain duration`() = runTest {
        // The steppers' diffs carry no wall clock and set no deadline (Principle 1) — their
        // durations are derived from `obs.timestamp` on the very step that emits them, so nothing
        // about their behaviour may change.
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        engine.process(
            AppEffect.ScheduleTimeout(durationMs = 10_000, type = TimeoutType.GRACE_COMMIT),
        )
        runCurrent()
        advanceTimeBy(5)
        runCurrent()
        assertEquals("nothing fires early", 0, fired.size)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("and the plain duration is honoured in full", 1, fired.size)
    }

    @Test
    fun `a future absolute deadline waits out its remainder, not its estimate`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val fired = mutableListOf<TimeoutEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            engine.events.collect { if (it is TimeoutEvent) fired.add(it) }
        }
        runCurrent()

        // The remainder is computed from the REAL clock while the `delay` runs on `runTest`'s
        // VIRTUAL one, so the two margins have to be far enough apart that no plausible real-time
        // drift between `System.currentTimeMillis()` here and the same call inside the coroutine
        // can cross either boundary. A minute out with 30 s / 31 s probes leaves ~30 s of slack on
        // each side; the 2 s / 500 ms shape this replaced was a latent flake on a loaded host.
        engine.process(
            AppEffect.ScheduleTimeout(
                // A wildly wrong estimate is what proves the deadline is the authority: 1 ms would
                // fire at once, and the deadline is a minute out.
                durationMs = 1L,
                type = TimeoutType.MODE_RESUME_COMMIT,
                platform = Platform.DoorDash,
                deadlineMs = System.currentTimeMillis() + 60_000L,
            ),
        )
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("the 1 ms estimate is ignored — the deadline is still ahead", 0, fired.size)

        advanceTimeBy(31_000)
        runCurrent()
        assertEquals("and it fires once the remainder is out", 1, fired.size)
    }

    // =========================================================================
    // #551 P7 — RecordShopRate: rate math is INFO-safe, the store name stays on DEBUG
    // =========================================================================

    @Test
    fun `RecordShopRate keeps the store name out of INFO+ but on the DEBUG firehose`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val tree = RecordingTree()
        Timber.plant(tree)
        try {
            engine.process(
                AppEffect.RecordShopRate(
                    platform = Platform.DoorDash,
                    itemsShopped = 24,
                    shopDurationMs = 18 * 60_000L,
                    storeName = "H-E-B",
                    jobId = "job-1",
                    taskId = "task-1",
                ),
            )
            runCurrent()

            // The shareable INFO stream carries the pace math but never the merchant name.
            tree.assertNoInfoPlusContains("H-E-B")
            tree.assertLevelContains(Log.INFO, "24 items")
            // #588: the platform wire is a registry token (PII-safe) and rides the INFO milestone.
            tree.assertLevelContains(Log.INFO, "doordash")
            // #731: the post-fold learned pace (stubbed above) rides the same INFO line — counts/
            // rates only, PII-safe by construction.
            tree.assertLevelContains(Log.INFO, "learned 0.80/min (n=5)")
            // The DEBUG firehose still names the store.
            tree.assertLevelContains(Log.DEBUG, "H-E-B")
        } finally {
            Timber.uproot(tree)
        }
    }
    @Test
    fun `EvaluateArrival uses the effects platform pace and emits one correlated loopback`() = runTest {
        val config = EvaluationConfig(shopRates = mapOf(
            Platform.DoorDash to LearnedShopRate(0.5, 10),
            Platform.Uber to LearnedShopRate(2.0, 10),
        ))
        evaluationConfig.value = config
        val accepted = AcceptedOfferEconomics(
            "arrival-offer", netPay = 30.0, estMinutes = 100.0, handlingMinutes = 80.0,
            isShop = true, acceptedAt = 100L,
        )
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val collected = mutableListOf<StateEvent>()
        backgroundScope.launch { engine.events.collect { collected += it } }
        runCurrent()
        engine.process(AppEffect.EvaluateArrival(Platform.Uber, "arrival-job", "pickup", accepted, 30, requestedAt = 1_000L))
        runCurrent()
        val loopback = collected.single() as Observation.Loopback
        assertEquals(Observation.Loopback.EFFECT_ARRIVAL_ESTIMATED, loopback.effect)
        assertEquals(Platform.Uber, loopback.targetPlatform)
        val payload = loopback.payload as ObservationPayload.ArrivalEstimated
        assertEquals("arrival-job", payload.jobId)
        assertEquals(35.0, payload.estimate.correctedEstMinutes, 0.000001)
        assertEquals(
            ArrivalCorrection.compute(accepted, "pickup", 30, config.forPlatform(Platform.Uber).userEconomy, payload.estimate.computedAt),
            payload.estimate,
        )
    }

    @Test
    fun `EvaluateArrival does not emit for pre Phase 2 economics`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val collected = mutableListOf<StateEvent>()
        backgroundScope.launch { engine.events.collect { collected += it } }
        runCurrent()
        engine.process(AppEffect.EvaluateArrival(
            Platform.Uber, "job", "pickup",
            AcceptedOfferEconomics("old", estMinutes = 100.0, isShop = true, acceptedAt = 100L), 30, requestedAt = 1_000L
        ))
        runCurrent()
        assertEquals(emptyList<StateEvent>(), collected)
    }

    @Test
    fun `EvaluateArrival follows EvaluateOffer recovery gating`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))
        val collected = mutableListOf<StateEvent>()
        backgroundScope.launch { engine.events.collect { collected += it } }
        runCurrent()
        engine.process(AppEffect.EvaluateArrival(
            Platform.Uber, "job", "pickup",
            AcceptedOfferEconomics("offer", estMinutes = 100.0, handlingMinutes = 80.0, isShop = true, acceptedAt = 100L), 30, requestedAt = 1_000L
        ), recovering = true)
        runCurrent()
        assertEquals(Observation.Loopback.EFFECT_ARRIVAL_ESTIMATED, (collected.single() as Observation.Loopback).effect)
    }


    // =========================================================================
    // #1056 — a confirmed resume re-admits the platform's screen
    // =========================================================================

    @Test
    fun `ReadmitScreen reaches the frame gate for its platform`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.ReadmitScreen(Platform.DoorDash, after = 19_001L))
        runCurrent()

        assertEquals(listOf(Platform.DoorDash to 19_001L), readmitted)
    }

    @Test
    fun `ReadmitScreen is skipped on a recovery replay - the restarted gate is empty`() = runTest {
        val engine = buildEngine(StandardTestDispatcher(testScheduler))

        engine.process(AppEffect.ReadmitScreen(Platform.DoorDash, after = 19_001L), recovering = true)
        runCurrent()

        assertTrue(readmitted.isEmpty())
    }
}
