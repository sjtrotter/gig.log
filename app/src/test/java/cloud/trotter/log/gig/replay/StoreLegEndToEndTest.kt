package cloud.trotter.log.gig.replay

import android.util.Log
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.location.OdometerRepository
import cloud.trotter.log.gig.core.data.location.StoreLegRepository
import cloud.trotter.log.gig.core.data.location.StoreLegSwitch
import cloud.trotter.log.gig.core.data.settings.DevSettingsRepository
import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.core.database.effects.EffectsFiredDao
import cloud.trotter.log.gig.core.pipeline.census.SkeletonBuilder
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.CrossPlatformRegionStepper
import cloud.trotter.log.gig.core.state.EffectMap
import cloud.trotter.log.gig.core.state.FlowRegionStepper
import cloud.trotter.log.gig.core.state.MetadataProvider
import cloud.trotter.log.gig.core.state.PlatformRegionStepper
import cloud.trotter.log.gig.core.state.StateMachine
import cloud.trotter.log.gig.core.state.TransitionPolicy
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.evaluation.EvaluationConfig
import cloud.trotter.log.gig.domain.evaluation.OfferEvaluator
import cloud.trotter.log.gig.domain.location.GeocodeCandidate
import cloud.trotter.log.gig.domain.location.SearchBox
import cloud.trotter.log.gig.domain.location.StoreGeocoder
import cloud.trotter.log.gig.domain.location.StoreLeg
import cloud.trotter.log.gig.domain.location.StoreLegFix
import cloud.trotter.log.gig.domain.model.event.AppEventCodec
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.location.Coordinates
import cloud.trotter.log.gig.domain.offer.story.AddOnSpeech
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationIdentity
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.ScreenReadmission
import cloud.trotter.log.gig.domain.pipeline.identity
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.time.ElapsedRealtime
import cloud.trotter.log.gig.state.effects.OdometerEffectHandler
import cloud.trotter.log.gig.state.effects.OfferDistance
import cloud.trotter.log.gig.state.effects.PermissionTierChecker
import cloud.trotter.log.gig.state.effects.ScreenShotHandler
import cloud.trotter.log.gig.state.effects.SideEffectEngine
import cloud.trotter.log.gig.state.effects.StoreLegEvaluations
import cloud.trotter.log.gig.state.effects.TipEffectHandler
import cloud.trotter.log.gig.state.effects.TtsEffectHandler
import cloud.trotter.log.gig.state.effects.UiInteractionHandler
import cloud.trotter.log.gig.test.util.SessionReplay
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import cloud.trotter.log.gig.ui.bubble.BubbleManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import timber.log.Timber
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * #1729 — one Instacart batch visit end to end: the first frame (no address) and the settled frame (the map pin's
 * address) through the production rules, the frame gate's identity dedup, the real state machine, and the real
 * side-effect engine with the store distance lookup on a fake geocoder; the loopback lands back in the machine.
 *
 * Exactly one received row, one spoken read, one chat line and one heads-up, no cancel, and the evaluation's miles are
 * the batch's plus the drive to the store. Then the sentinels: the address and the phone's coordinates are in no state
 * snapshot, journal row, event payload, capture envelope, census skeleton or log line above DEBUG.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreLegEndToEndTest {

    private val here = Coordinates(32.7512, -97.3311, accuracyMeters = 8.0, monotonicMs = 0L)
    private val store = GeocodeCandidate(32.7712, -97.3311, "300", "Sample Street")
    private val secrets = listOf("Sample St", "300 Sample", "32.7512", "32.7712", "97.3311")

    private class FakeGeocoder(var failure: Throwable? = null, val answer: List<GeocodeCandidate>) : StoreGeocoder {
        override val available = true
        val sent = mutableListOf<String>()
        override suspend fun lookup(address: String, box: SearchBox, allowed: () -> Boolean): List<GeocodeCandidate>? {
            if (!allowed()) return null
            sent += address
            failure?.let { throw it }
            return answer
        }
    }

    private class Lines : Timber.Tree() {
        val lines = mutableListOf<Triple<Int, String?, String>>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += Triple(priority, tag, message + (t?.let { " ${it.javaClass.name}: ${it.message}" } ?: ""))
        }
    }

    private val lines = Lines().also { Timber.plant(it) }

    @After fun uproot() = Timber.uproot(lines)

    private fun screen(folder: String, hash: String, atMs: Long): SessionReplay.ReplayFrame {
        val name = File("src/test/resources/snapshots/$folder").list().orEmpty().single { it.endsWith("__$hash.json") }
        return SessionReplay.loadScreenFrame("snapshots/$folder/$name", atMs)
    }

    private val frames = listOf(
        screen("online", "f09216", T0),
        screen("online", "0c64a6", T0 + 30_000),
        screen("batch_offer", BATCH_FIRST, T0 + 40_000),
        screen("batch_offer", BATCH_SETTLED, T0 + 40_246),
        screen("batch_offer", BATCH_SETTLED, T0 + 40_500),
    )

    private class Run(val state: AppState, val effects: List<AppEffect>, val loops: List<Observation.Loopback>, val dropped: Int)

    private fun TestScope.visit(geocoder: FakeGeocoder): Run {
        val odometer = mock<OdometerRepository> {
            on { latestSensorFix } doReturn MutableStateFlow<StoreLegFix?>(StoreLegFix(here, trackingRun = 1L))
            on { trackingRun } doReturn 1L
        }
        val switch = mock<StoreLegSwitch> { on { enabled } doReturn MutableStateFlow(true) }
        val elapsed = ElapsedRealtime { testScheduler.currentTime }
        val lookup = StoreLegRepository(geocoder, odometer, switch, elapsed, backgroundScope)
        val engine = SideEffectEngine(
            appEventRepo = mock<AppEventRepo>(),
            odometerEffectHandler = mock<OdometerEffectHandler>(),
            tipEffectHandler = mock<TipEffectHandler>(),
            bubbleManager = mock<BubbleManager>(),
            offerEvaluator = OfferEvaluator(),
            strategyRepository = mock<StrategyRepository> {
                on { evaluationConfig } doReturn MutableStateFlow<EvaluationConfig?>(EvaluationConfig())
            },
            screenShotHandler = mock<ScreenShotHandler>(),
            uiInteractionHandler = mock<UiInteractionHandler>(),
            effectsFiredDao = mock<EffectsFiredDao> { on { hasBeenFired(any()) } doReturn false },
            devSettingsRepository = mock<DevSettingsRepository> { on { addOnSpeech } doReturn MutableStateFlow(AddOnSpeech.JOB_TOTALS) },
            ttsEffectHandler = mock<TtsEffectHandler>(),
            permissionTierChecker = mock<PermissionTierChecker> { on { isGranted(any()) } doReturn true },
            capabilityGrants = mock<RuleCapabilityGrants> { on { isActionGranted(anyOrNull(), any()) } doReturn true },
            metadataProvider = MetadataProvider { "{}" },
            screenReadmission = ScreenReadmission { _, _ -> },
            defaultDispatcher = StandardTestDispatcher(testScheduler),
            clock = Clock.fixed(Instant.ofEpochMilli(T0 + 41_000), ZoneOffset.UTC),
            offerDistance = OfferDistance(StoreLegEvaluations(lookup, elapsed)),
        )
        val loops = mutableListOf<Observation.Loopback>()
        backgroundScope.launch { engine.events.collect { (it as? Observation.Loopback)?.let(loops::add) } }
        runCurrent()

        val machine = StateMachine(
            flowStepper = FlowRegionStepper(),
            platformStepper = PlatformRegionStepper(),
            crossPlatformStepper = CrossPlatformRegionStepper(),
            transitionPolicy = TransitionPolicy(),
            effectMap = EffectMap(),
        )
        var state = AppState()
        val effects = mutableListOf<AppEffect>()
        fun feed(obs: Observation) {
            val transition = machine.step(state, obs)
            state = transition.newState
            effects += transition.effects
            transition.effects.filterIsInstance<AppEffect.EvaluateOffer>().forEach { engine.process(it) }
        }

        // The frame gate's dedup: a frame whose identity equals the last admitted one is dropped (FrameGate.admit).
        var last: ObservationIdentity? = null
        var dropped = 0
        for (obs in SessionReplay.replayRecognition(frames)) {
            val identity = obs.identity()
            if (identity != null && identity == last) {
                if (obs.ruleId == BATCH_RULE) dropped++
                continue
            }
            last = identity
            feed(obs)
            runCurrent()
        }
        advanceUntilIdle()
        val answered = loops.toList()
        answered.forEach { feed(it) }
        engine.close()
        return Run(state, effects, answered, dropped)
    }

    @Test
    fun `one batch visit is received, evaluated with the store leg, spoken and posted once`() = runTest {
        val geocoder = FakeGeocoder(answer = listOf(store))
        val run = visit(geocoder)

        assertEquals("of the batch frames, only the repeated settled frame is dropped", 1, run.dropped)
        val effects = run.effects
        assertEquals(1, effects.count { it is AppEffect.LogEvent && it.event.type == AppEventType.OFFER_RECEIVED })
        assertEquals(1, effects.count { it is AppEffect.SpeakOffer })
        assertEquals(1, effects.count { it is AppEffect.PostOfferChat })
        assertEquals(1, effects.count { it is AppEffect.PostOfferNotification && !it.refreshOnly })
        assertTrue("no heads-up is withdrawn", effects.none { it is AppEffect.CancelOfferNotification })
        assertEquals("one evaluation request and one address hand-over",
            listOf(false, true), effects.filterIsInstance<AppEffect.EvaluateOffer>().map { it.addressRefresh })

        assertEquals("one request leaves the phone, the store's address", listOf("300 Sample St"), geocoder.sent)
        val loop = run.loops.single()
        val result = loop.payload as ObservationPayload.EvaluationResult
        val leg = StoreLeg.legMiles(here, Coordinates(store.latitude, store.longitude))!!
        assertTrue("vacuity: a real leg", leg > 0.0)
        assertEquals(Math.round((3.4 + leg) * 10.0) / 10.0, result.evaluation!!.distanceMiles, 1e-9)
        val offer = run.state.regions.platforms.getValue(Platform.Instacart).presentedOffer()!!
        assertEquals("pinned to the presentation that asked", offer.instanceKey, result.instanceKey)
        assertEquals(result.evaluation, offer.evaluation)
        assertEquals("the event keeps the platform's own miles", 3.4, offer.offerFields.parsedOffer.distanceMiles!!, 0.0)
        val spoken = effects.filterIsInstance<AppEffect.SpeakOffer>().single()
        assertEquals("the voice reads the total", result.evaluation!!.distanceMiles, spoken.pending.evaluation!!.distanceMiles, 0.0)

        assertNoSecrets(run)
    }

    @Test
    fun `a geocoder that fails with the address in its message evaluates on the batch miles and leaks nothing`() = runTest {
        val geocoder = FakeGeocoder(
            failure = IllegalStateException("no result for 300 Sample St near 32.7512,-97.3311"),
            answer = emptyList(),
        )
        val run = visit(geocoder)
        val result = run.loops.single().payload as ObservationPayload.EvaluationResult
        assertEquals(3.4, result.evaluation!!.distanceMiles, 0.0)
        assertEquals(1, run.effects.count { it is AppEffect.SpeakOffer })
        assertNoSecrets(run)
    }

    private fun assertNoSecrets(run: Run) {
        val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val surfaces = buildList {
            add("snapshot" to json.encodeToString(AppState.serializer(), run.state))
            run.effects.filterIsInstance<AppEffect.LogEvent>().forEach { e ->
                e.event.payload?.let { add("event ${e.event.type}" to AppEventCodec.encodePayload(it)) }
            }
            for (obs in SessionReplay.replayRecognition(frames)) {
                add("journal" to json.encodeToString(ParsedFields.serializer(), obs.parsed))
            }
            val rule = TestRulesetFactory.screenRuleset.ruleById(BATCH_RULE)!!
            for (frame in frames.filter { it.file.contains(BATCH_FIRST) || it.file.contains(BATCH_SETTLED) }) {
                val masked = rule.redact.apply(frame.node)
                add("capture" to masked.toString())
                val skeleton = SkeletonBuilder.outcome(masked, null, ReplayMetadata.EMPTY, Platform.Instacart, LocalDate.of(2026, 12, 5))
                add("census" to skeleton.toString())
                val raw = SkeletonBuilder.outcome(frame.node, null, ReplayMetadata.EMPTY, Platform.Instacart, LocalDate.of(2026, 12, 5))
                add("census (unmasked tree)" to ((raw as? SkeletonBuilder.Outcome.Built)?.json ?: raw.toString()))
            }
            run.loops.forEach { add("loopback" to it.toString()) }
            lines.lines.filter { it.first > Log.DEBUG }.forEach { add("log ${it.second}" to it.third) }
        }
        assertTrue("vacuity: the snapshot and the events were checked", surfaces.size > 5)
        for ((where, text) in surfaces) {
            for (secret in secrets) assertFalse("'$secret' in the $where: $text", text.contains(secret))
        }
        assertTrue("store-leg lines are DEBUG only", lines.lines.filter { it.second == "StoreLeg" }.all { it.first == Log.DEBUG })
        assertTrue("vacuity: one store-leg line", lines.lines.any { it.second == "StoreLeg" && it.third.startsWith("outcome=") })
    }

    private companion object {
        const val T0 = 1_795_000_000_000L
        const val BATCH_FIRST = "108b17"
        const val BATCH_SETTLED = "e9fe03"
        const val BATCH_RULE = "instacart.screen.batch_offer"
    }
}
