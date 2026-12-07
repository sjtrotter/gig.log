package cloud.trotter.log.gig.state.effects

import cloud.trotter.log.gig.domain.offer.story.OfferStories
import cloud.trotter.log.gig.core.data.settings.DevSettingsRepository
import cloud.trotter.log.gig.core.data.event.AppEventRepo
import cloud.trotter.log.gig.core.data.strategy.StrategyRepository
import cloud.trotter.log.gig.core.database.effects.EffectsFiredDao
import cloud.trotter.log.gig.core.database.effects.EffectsFiredEntity
import cloud.trotter.log.gig.domain.capability.RuleCapabilityGrants
import cloud.trotter.log.gig.domain.config.EvidenceCategory
import cloud.trotter.log.gig.domain.model.chat.ChatPersona
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.model.state.StateEvent
import cloud.trotter.log.gig.domain.model.state.TimeoutEvent
import cloud.trotter.log.gig.domain.pipeline.EffectVerb
import cloud.trotter.log.gig.domain.pipeline.RequestedEffect
import cloud.trotter.log.gig.domain.pipeline.ScreenReadmission
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.EffectExecutor
import cloud.trotter.log.gig.core.state.LiveAppState
import cloud.trotter.log.gig.core.state.MetadataProvider
import cloud.trotter.log.gig.domain.evaluation.ArrivalCorrection
import cloud.trotter.log.gig.domain.di.DefaultDispatcher
import cloud.trotter.log.gig.ui.bubble.BubbleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Clock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload

@Singleton
class SideEffectEngine @Inject constructor(
    private val appEventRepo: AppEventRepo,
    private val odometerEffectHandler: OdometerEffectHandler,
    private val tipEffectHandler: TipEffectHandler,
    private val bubbleManager: BubbleManager,
    private val offerEvaluator: cloud.trotter.log.gig.domain.evaluation.OfferEvaluator,
    private val strategyRepository: StrategyRepository,
    private val screenShotHandler: ScreenShotHandler,
    uiInteractionHandler: UiInteractionHandler,
    private val effectsFiredDao: EffectsFiredDao,
    private val devSettingsRepository: DevSettingsRepository,
    private val ttsEffectHandler: TtsEffectHandler,
    private val permissionTierChecker: PermissionTierChecker,
    capabilityGrants: RuleCapabilityGrants,
    private val metadataProvider: MetadataProvider,
    /** #1056: the accessibility pipeline's frame gate, reached only through this one call. */
    private val screenReadmission: ScreenReadmission,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    /**
     * Every instant this engine reads (#1271 seam): throttle stamps, loopback/timeout timestamps,
     * the absolute-deadline remainder, `effects_fired` marks and the retention cutoff. Production
     * binds the system clock — exactly the `System.currentTimeMillis()` these read before; the
     * end-to-end harness binds a virtual one so a timer's fire time and its delay agree.
     */
    private val clock: Clock = Clock.systemUTC(),
    /** #1729: the first step of every offer evaluation; tests that wire no lookup get parsed miles. */
    private val offerDistance: OfferDistance = OfferDistance.PARSED_MILES_ONLY,
    /** #1239: the state at dispatch. The default has no offer, so it refuses every automated offer tap. */
    liveState: LiveAppState = LiveAppState { AppState() },
) : EffectExecutor {

    // 1. OUTPUT STREAM: Events going BACK to the StateMachine (The Loopback)
    private val _events = MutableSharedFlow<StateEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: SharedFlow<StateEvent> = _events.asSharedFlow()

    /**
     * Composite timer key (#438 item 1): the registry is keyed by (type, platform), not
     * type alone. Two paused platforms each hold their own SESSION_PAUSED_SAFETY timer,
     * and platform A's resume-cancel no longer untracks/kills platform B's timer of the
     * same type. Null platform = a non-platform-scoped timer of this type.
     */
    private data class TimerKey(val type: TimeoutType, val platform: Platform?)

    // Internal tracker for Timers (Replaces TimeoutHandler), keyed by (type, platform).
    private val activeTimers = ConcurrentHashMap<TimerKey, Job>()

    private val throttle = ActionThrottle()

    private val ruleActionTaps = RuleActionTaps(
        permissionTierChecker, capabilityGrants, strategyRepository, uiInteractionHandler, liveState, clock, throttle,
    )

    /** #1239: automated offer taps refused this process because their offer was not the live presented one. */
    val offerTapRefusals: Long get() = ruleActionTaps.offerTapRefusals

    // Offer notifications waiting out their post delay, keyed by offerHash so
    // an offer-resolved CancelOfferNotification can abort the post (#436).
    private val pendingOfferNotifications = ConcurrentHashMap<String, PendingOfferPost>()

    /**
     * #1104: a delayed offer post still in its settle window. `fresh` = it owes the FIRST post's
     * obligations (the one alert); a refresh-only post that supersedes a pending fresh one inherits
     * them, or a deadline moving inside the 750 ms window would cancel the fresh post and the offer
     * would surface with no alert at all (Astra #1104 r6). The chat row is not a post's obligation:
     * it is [AppEffect.PostOfferChat]'s, emitted once per presentation.
     */
    private class PendingOfferPost(val job: Job, val fresh: Boolean)

    companion object {
        /** Default throttle between repeated firings of the same action. */
        const val DEFAULT_ACTION_THROTTLE_MS = 500L

        /**
         * Delay before posting the offer notification, so it lands AFTER the offer screenshot's
         * settle + capture and never covers the captured frame.
         */
        const val OFFER_NOTIFICATION_DELAY_MS = ScreenShotHandler.SETTLE_MS + 250L

        /** Keep effects_fired idempotency rows for 48h (#364). */
        private const val EFFECTS_RETENTION_MS = 48 * 60 * 60 * 1000L
    }

    /**
     * Entry point: The StateManager pushes an effect here.
     * We execute it in the provided scope.
     *
     * @param recovering When true (crash-recovery replay):
     *   - External effects (UI, sound, clicks) are suppressed.
     *   - Keyed effects are checked against `effects_fired` for idempotency.
     *   - Loopback timers replay deterministically; an offer evaluation does not run (#1773, `OfferDistance`).
     */
    /**
     * Backstop for the **detached** coroutines this engine spawns (timers, delayed notification
     * posts, the startup prune): an uncaught failure must never reach the default handler and kill
     * the process (#341). Each of those is its own child of a [SupervisorJob], so a crash there
     * genuinely IS isolated — it costs that one timer/post, nothing else.
     *
     * It is **no longer the queue-drain worker's safety net** (#909). Before, the worker's per-item
     * `catch (e: Exception)` let an `Error` (an `ExceptionInInitializerError` from a bad `Regex`
     * initializer) through; the worker died, this handler logged "crashed (isolated)" — which was a
     * lie, since there was no consumer left — and every subsequent effect, including the only
     * writer of `app_events`, was silently swallowed by an UNLIMITED channel for the rest of the
     * process lifetime. The worker now catches `Throwable` per item AND supervises its own loop, so
     * reaching this handler from the drain path means something escaped both — a real last resort.
     */
    private val effectExceptionHandler = CoroutineExceptionHandler { _, t ->
        Timber.tag("Effects").e(
            t,
            "SideEffectEngine: a detached effect coroutine crashed (isolated — timers/delayed " +
                "posts; the drain worker supervises itself, see #909)",
        )
    }

    /**
     * Engine-owned execution context (#351). One serialized worker drains [queue], so
     * effects run strictly in [process] order — within a transition's effect list and
     * across transitions — and "execute, then markFired" holds (see [execute]'s tail).
     * Long-running waits (timers, delayed notifications) detach onto this scope and
     * never block the queue.
     */
    private val engineScope =
        CoroutineScope(defaultDispatcher + SupervisorJob() + effectExceptionHandler)

    /** The serialized drain (#351/#909) and its barriers (#1271 scenario 4) — [SerializedEffectQueue]. */
    private val queue = SerializedEffectQueue(engineScope, ::execute)

    init {
        // Startup prune (#364): effects_fired gained a row per logged event and
        // grew unbounded — pruneOlderThan had zero callers. 48h retention
        // comfortably exceeds the 24h snapshot window recovery replays over.
        engineScope.launch {
            effectsFiredDao.pruneOlderThan(clock.millis() - EFFECTS_RETENTION_MS)
        }
    }

    /**
     * Stop this engine (#1271): close the queue and cancel the drain worker, every armed timer and
     * every delayed post. The process-lifetime singleton never calls it; a test that builds an
     * engine per case does, so no timer or worker outlives the case.
     */
    fun close() {
        queue.close()
        engineScope.cancel()
    }

    override fun process(effect: AppEffect, recovering: Boolean, correlationVersion: Long) =
        queue.enqueue(effect, recovering, correlationVersion)

    override fun afterProcessed(action: suspend () -> Unit) = queue.afterProcessed(action)

    override suspend fun awaitProcessed() = queue.awaitProcessed()

    private suspend fun execute(effect: AppEffect, recovering: Boolean, correlationVersion: Long) {
        // Idempotency: skip keyed effects already fired. Consulted on the LIVE
        // path too (#436) — a non-crash restart used to re-fire keyed external
        // effects on re-observation because the check was recovery-only. The
        // table is pruned at 48h, so a key is "already fired" only within that
        // window (matching the snapshot horizon recovery replays over).
        //
        // …EXCEPT for a rule effect that declares its own repeat cadence (#859): a
        // `throttleMs` in the ruleset says "at most once per N ms", and the durable row is
        // strictly stronger ("at most once per 48h"), so it silently subsumed the
        // declaration — making `throttleMs` unreachable as a gate and any *stable* dedupe
        // key destructive (`offer-ss-{presentationHash}` would capture one offer per store
        // per 48h; the 2026-07-25 pull had 161 Uber offers across 92 merchants, so ~43% of
        // the evidence would silently vanish). A declared cadence therefore opts the effect
        // out of the durable row entirely and into its own window, enforced by the
        // wall-clock throttle in [AppEffect.RequestEffect]'s branch below — ONE declared
        // value, one gate. Residual: the throttle map is in-memory, so a process restart
        // re-arms it and the surface on screen can be re-captured once.
        val key = effect.effectKey?.takeUnless { effect.declaresOwnCadence() }
        if (key != null && effectsFiredDao.hasBeenFired(key)) {
            Timber.tag("Effects").d("Skipping already-fired effect: %s", key)
            return
        }

        // Suppress external effects during recovery
        if (recovering && isExternalEffect(effect)) {
            Timber.tag("Effects").d("Suppressing external effect during recovery: %s", effect::class.simpleName)
            return
        }

        // #1054 round 5: a REGION timer is never armed or cancelled by the replay — the recovery's
        // own reconcile is its sole authoritative armer.
        //
        // A replayed arm is scheduled against a REPLAYED frame's timestamp, so it is already
        // overdue against the real clock and fires at the 1 ms floor, during recovery, before the
        // hygiene has decided anything. Two ways that hurt, both observed: it logs a
        // `Timer Expired` WARN into the shareable log for a pending the hygiene is about to drop
        // (principle 7 reserves that stream for a defended invariant firing), and its fire is NOT
        // merely inert on arrival — identity mismatch stops the wake path, but `graceLapsed`'s
        // `obs.timestamp > deadline` arm would still COMMIT a grace whose re-based deadline the
        // replayed stamp happens to exceed. Round 4 tried to cancel these after the fact, which
        // cannot work: by the time the reconcile runs the coroutine has already fired.
        //
        // `OFFER_EXPIRY` is in the set since #1076: the recovery re-arms a restored offer's expiry
        // at the card's own deadline. `SETTLE_UI` is not, and is not recovered at all: a deferred tap
        // lives only in its timer's payload, and the journal stores no screen targets, so the replay
        // never re-emits one. A tap pending at the crash is lost; the dasher taps it by hand.
        val regionTimerType = when (effect) {
            is AppEffect.ScheduleTimeout -> effect.type
            is AppEffect.CancelTimeout -> effect.type
            else -> null
        }
        if (recovering && regionTimerType in TimeoutType.REGION_TIMERS) {
            Timber.tag("Effects").d("Skipping region timer during recovery: %s", regionTimerType)
            return
        }
        when (effect) {
            // --- FIRE & FORGET (UI / IO) ---
            is AppEffect.LogEvent -> {
                // Inline in the worker (#351) so rows land in EffectMap emission
                // order. Entity assembly (payload encoding) + the device-state
                // metadata snapshot happen here at the edge (#354/#119), and the
                // event insert + its idempotency mark commit in ONE transaction —
                // the last crash seam between "did" and "recorded as did" closes.
                appEventRepo.insertAndMark(
                    event = effect.event,
                    metadataJson = metadataProvider.createMetadata(),
                    effectKey = effect.effectKey,
                    correlationVersion = correlationVersion,
                )
                return // marked inside the transaction — skip the markFired tail
            }

            is AppEffect.UpdateBubble -> {
                // #867: the effect's OWN originating session, not the active-at-save-time one.
                bubbleManager.postMessage(effect.text, effect.persona, effect.expand, effect.sessionId, effect.kind)
            }

            is AppEffect.CaptureScreenshot -> captureEvidence(effect)

            // The ONLY path that taps a third-party app (#425): its gates and the tap are [RuleActionTaps].
            is AppEffect.PerformRuleAction -> if (!ruleActionTaps.perform(effect)) return

            is AppEffect.RequestEffect -> {
                val effectKey = effect.effectKey
                val now = clock.millis()
                val window = effect.effect.throttleMs ?: DEFAULT_ACTION_THROTTLE_MS
                val lastFired = throttle[effectKey] ?: 0L
                if (lastFired + window > now) {
                    Timber.tag("Effects").v("Throttled effect: %s", effectKey)
                    return
                }
                throttle.stamp(effectKey, now)
                // A DENIED effect (tier or evidence gate) must not be marked
                // fired (#436): once gates are real (#417/#426), marking a
                // denial would make the effect "already fired" after the user
                // grants it — skipped on recovery and, now, on the live path.
                if (!dispatchRuleEffect(effect.effect)) return
            }

            // The presentation's one chat row: immediate, never behind the heads-up's hash-keyed
            // debounce, so a re-quote that cancels the old hash's pending post cannot lose it.
            is AppEffect.PostOfferChat -> bubbleManager.postOfferChat(
                effect.pending, effect.platform, effect.job, effect.sessionId,
                config = strategyRepository.evaluationConfig.value,
                addOnSpeech = devSettingsRepository.addOnSpeech.value,
            )

            is AppEffect.SpeakOffer -> ttsEffectHandler.speakOffer(OfferStories.build(effect.pending, effect.job,
                strategyRepository.evaluationConfig.value, effect.platform).forPresentation(devSettingsRepository.addOnSpeech.value))

            is AppEffect.StartSession -> {
                bubbleManager.startSession(effect.sessionId, effect.platformName)
                // #438 B5: anchor THIS session's odometer miles (per-session anchor). External
                // effect → suppressed on recovery, which is correct: the anchor persisted across
                // the crash, so recovery reconciliation re-establishes tracking without re-anchoring.
                odometerEffectHandler.onSessionStarted(effect.sessionId)
            }
            is AppEffect.EndSession -> bubbleManager.endSession(effect.platformName, effect.sessionId)
            is AppEffect.ReadmitScreen -> screenReadmission.readmit(effect.platform, effect.after)
            is AppEffect.StartOdometer -> odometerEffectHandler.startUp()
            is AppEffect.StopOdometer -> odometerEffectHandler.shutDown()
            is AppEffect.PauseOdometer -> odometerEffectHandler.pause()
            is AppEffect.ResumeOdometer -> odometerEffectHandler.resume()

            is AppEffect.RecordShopRate -> {
                // #556/#588: learn the dasher's shopping pace for THIS platform.
                val minutes = effect.shopDurationMs / 60_000.0
                val learned = strategyRepository.recordShopRate(effect.platform, effect.itemsShopped, minutes)
                val perMin = if (minutes > 0) effect.itemsShopped / minutes else 0.0
                // #551 P7: rate math + the platform wire are shareable INFO milestones (the wire is a
                // registry token, not PII); the merchant name (raw third-party UI text) stays DEBUG-only.
                // #731: the learned running mean lives only in the strategy DataStore, invisible to a
                // post-dash data pull — surface it here so the relearn trajectory is desk-visible.
                // A never-learned mean renders "?" (an out-of-band sample folds nothing) — never a
                // fake 0.00; Locale.ROOT keeps the desk grep stable on comma-decimal locales.
                val learnedStr =
                    learned.itemsPerMin?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "?"
                Timber.tag("ShopRate").i(
                    "recorded %d items / %.1f min = %.2f/min [%s] → learned %s/min (n=%d)",
                    effect.itemsShopped, minutes, perMin, effect.platform.wire,
                    learnedStr, learned.sampleCount,
                )
                // The INFO line above owns the rate math (one format string, not a drifting twin);
                // DEBUG adds only the merchant name, which is PII-tier.
                Timber.tag("ShopRate").d("recorded shop store=%s", effect.storeName ?: "?")
            }

            is AppEffect.RecordItemsPerUnitRatio -> {
                // #823 Phase 1: learn the dasher's items:units ratio for THIS platform from a
                // units-denominated shop's ground truth (items actually shopped vs the offer's units).
                val learned = strategyRepository.recordItemsPerUnitRatio(
                    effect.platform, effect.offerUnitCount, effect.itemsShopped,
                )
                val sampleRatio =
                    if (effect.offerUnitCount > 0) effect.itemsShopped.toDouble() / effect.offerUnitCount else 0.0
                // #551 P7: ratio + counts + platform wire are shareable INFO milestones (all numeric /
                // registry tokens, no raw store/customer text). A never-learned mean renders "?"
                // (an out-of-band sample folds nothing); Locale.ROOT keeps the desk grep stable.
                val learnedStr =
                    learned.ratio?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "?"
                Timber.tag("ShopRate").i(
                    "items:units %d items / %d units = %.2f [%s] → learned %s (n=%d)",
                    effect.itemsShopped, effect.offerUnitCount, sampleRatio, effect.platform.wire,
                    learnedStr, learned.sampleCount,
                )
            }

            is AppEffect.ProcessTipNotification -> tipEffectHandler.process(engineScope, effect)

            // --- LOOPBACKS (Produces Events) ---

            is AppEffect.EvaluateArrival -> {
                Timber.tag("Effects").d("EvaluateArrival job=%s observed=%d", effect.jobId, effect.observedItems)
                val config = strategyRepository.evaluationConfig.filterNotNull().first()
                val economy = config.forPlatform(effect.platform).userEconomy
                val estimate = ArrivalCorrection.compute(
                    effect.accepted, effect.taskId, effect.observedItems, economy, clock.millis(),
                )
                if (estimate != null) {
                    _events.emit(
                        Observation.Loopback(
                            timestamp = clock.millis(),
                            effect = Observation.Loopback.EFFECT_ARRIVAL_ESTIMATED,
                            targetPlatform = effect.platform,
                            payload = ObservationPayload.ArrivalEstimated(effect.jobId, estimate, requestedAt = effect.requestedAt),
                        ),
                    )
                }
            }

            // #1729: ONE pipeline for every offer. The trip distance resolves by the basis its rule declared (parsed
            // miles now, or after the store leg's bounded wait), then [emitEvaluation] runs the unchanged evaluator.
            is AppEffect.EvaluateOffer -> offerDistance.resolve(engineScope, effect, recovering) { trip -> emitEvaluation(effect, trip) }

            is AppEffect.PostOfferNotification -> {
                // The bubble can't auto-expand from the background (#110 field test), so surface the
                // evaluation as a heads-up notification with Accept/Decline actions. Delayed so it
                // lands AFTER the offer screenshot's settle + capture (clean frame). Formatting is
                // BubbleManager's job at the UI edge (#436) — no Android text types here.
                // Detached: the delay must not block the queue (#351). Tracked
                // by offerHash with a self-removing completion handler (the
                // #406 timer pattern) so an offer resolved inside the delay
                // window cancels the post instead of surfacing an actionable
                // Accept/Decline for an offer that's already gone (#436).
                val hashKey = effect.offerHash ?: "no-hash"
                val superseded = pendingOfferNotifications[hashKey]
                superseded?.job?.cancel()
                // #1104: a refresh that coalesces a still-pending FRESH post takes over its obligations.
                val fresh = !effect.refreshOnly || (superseded?.fresh == true)
                val job = engineScope.launch(start = CoroutineStart.LAZY) {
                    delay(OFFER_NOTIFICATION_DELAY_MS)
                    bubbleManager.postOfferNotification(
                        effect.offer, effect.evaluation, effect.platform,
                        refreshOnly = !fresh, pending = effect.pending, job = effect.job,
                        config = strategyRepository.evaluationConfig.value,
                        requote = effect.requote, addOnSpeech = devSettingsRepository.addOnSpeech.value,
                    )
                }
                val pending = PendingOfferPost(job, fresh)
                job.invokeOnCompletion { pendingOfferNotifications.remove(hashKey, pending) }
                pendingOfferNotifications[hashKey] = pending
                job.start()
            }

            is AppEffect.CancelOfferNotification -> {
                // Abort a still-pending (delayed) post — untracking is via the job's self-removing
                // completion handler.
                pendingOfferNotifications[effect.offerHash ?: "no-hash"]?.job?.cancel()
                // #457: the offer heads-up is now a SEPARATE notification (its own id), not the
                // self-replacing bubble — so if it already posted, dismiss it explicitly when the
                // offer resolves (accept/decline/timeout) so an Accept/Decline banner can't outlive
                // the offer. #438 B4: pass the resolved offer's hash through so we dismiss ONLY that
                // offer's banner (concurrent/replacement offers each keep their own).
                bubbleManager.cancelOfferNotification(effect.offerHash)
            }

            // --- TIMING LOGIC (Pure Coroutines) ---

            is AppEffect.ScheduleTimeout ->
                scheduleTimer(
                    effect.type, effect.durationMs, effect.platform, effect.payload, effect.deadlineMs,
                )

            is AppEffect.CancelTimeout -> {
                // Untracking happens via the job's self-removing completion handler.
                // Keyed by (type, platform) so a resume cancels only THIS platform's timer.
                activeTimers[TimerKey(effect.type, effect.platform)]?.cancel()
            }
        }

        // "Execute, then mark" (#351): the effect's durable work above completed in this
        // worker before the idempotency record is written, so recovery can neither skip
        // an unfinished effect nor double-run a finished one beyond this single seam.
        // (LogEvent never reaches here — its insert+mark commit atomically, #354.)
        if (key != null) {
            effectsFiredDao.markFired(
                EffectsFiredEntity(
                    effectKey = key,
                    firedAt = clock.millis(),
                    correlationVersion = correlationVersion,
                )
            )
        }
    }

    /**
     * The evaluate-and-emit every offer ends in (#1729): the config read after the first load (#436; an offer arriving
     * before it WAITS for real economics), the offer's own platform's economy (#588), the unchanged evaluator, then the
     * loopback stamped with the offer's platform (#438 8a: an Unknown-platform loopback steps no region) and its hash.
     */
    private suspend fun emitEvaluation(effect: AppEffect.EvaluateOffer, trip: ResolvedTrip) {
        val config = strategyRepository.evaluationConfig.filterNotNull().first()
        val result = offerEvaluator.evaluate(trip.offer, config.forPlatform(effect.platform))
        _events.emit(
            Observation.Loopback(
                timestamp = clock.millis(), effect = Observation.Loopback.EFFECT_OFFER_EVALUATED, targetPlatform = effect.platform,
                payload = ObservationPayload.EvaluationResult(result.action.name, effect.offerHash, result, trip.instanceKey),
            ),
        )
    }

    // =========================================================================
    // Rule-driven effect dispatch (all 14 verbs)
    // =========================================================================

    /**
     * Dispatch a [RequestedEffect] to the appropriate handler based on its verb.
     * Permission tier is checked before execution — denied verbs are logged and skipped.
     *
     * @return false when a gate (tier or evidence) DENIED the effect — the
     *   caller must then skip the `markFired` tail (#436): a denial recorded
     *   as fired would be skipped forever once the user grants the gate.
     */
    private suspend fun dispatchRuleEffect(e: RequestedEffect): Boolean {
        if (!permissionTierChecker.isGranted(e.verb.tier)) {
            Timber.tag("Effects").w("Denied effect %s — permission tier %s not granted", e.verb, e.verb.tier)
            return false
        }
        when (e.verb) {
            // --- Observation-driven verbs ---
            EffectVerb.SCREENSHOT -> return screenshotFromArgs(e.args)
            EffectVerb.BUBBLE -> bubbleFromArgs(e.args)
            EffectVerb.LOG -> logFromArgs(e.args)
            // Deliberate no-ops (#359): offer evaluation + speech fire from
            // EffectMap's eval-landing diff, never from rule verbs.
            EffectVerb.EVALUATE_OFFER, EffectVerb.SPEAK ->
                Timber.tag("Effects").d("Rule verb %s is EffectMap-driven — no-op at the engine", e.verb)

            // --- Lifecycle verbs ---
            EffectVerb.SESSION_START -> sessionStartFromArgs(e.args)
            EffectVerb.SESSION_END -> sessionEndFromArgs(e.args)
            // #438 B5 (vet L6): the odometer is arbitrated at the cross-platform tier
            // (EffectMap.diffCrossPlatform). RETIRED as rule verbs — a rule must not be able to
            // command the odometer directly (a future ruleset could otherwise zero a live session,
            // bypassing the arbiter). No shipped rule declares these; the branches are inert no-ops.
            EffectVerb.ODOMETER_START, EffectVerb.ODOMETER_STOP,
            EffectVerb.ODOMETER_PAUSE, EffectVerb.ODOMETER_RESUME ->
                Timber.tag("Effects").w("Rule verb %s is retired — the odometer is cross-platform arbitrated (#438 B5)", e.verb)
            EffectVerb.SCHEDULE_TIMEOUT -> scheduleTimeoutFromArgs(
                e.args,
                Platform.fromRuleId(e.ruleId).takeIf { it != Platform.Unknown },
            )
            EffectVerb.CANCEL_TIMEOUT -> cancelTimeoutFromArgs(
                e.args,
                Platform.fromRuleId(e.ruleId).takeIf { it != Platform.Unknown },
            )
        }
        return true
    }

    /** @return false when the evidence gate suppressed the capture (#436). */
    private fun screenshotFromArgs(args: Map<String, String>): Boolean {
        val prefix = args["prefix"] ?: "Rule"
        return captureEvidence(
            AppEffect.CaptureScreenshot(
                filenamePrefix = prefix,
                // Rule-declared (#426): the rule names its consent bucket via
                // the `category` arg; unknown or missing maps to null → denied.
                category = EvidenceCategory.fromWire(args["category"]),
            ),
        )
    }

    /**
     * THE evidence gate (#426): every screenshot — EffectMap-emitted or
     * rule-declared — passes through here, and fires only when the user's
     * `EvidenceConfig` allows its category (master toggle AND category
     * toggle; uncategorized → never). The config's startup default is
     * master-off, so the gate also fails closed before DataStore loads.
     *
     * @return false when suppressed — a suppression is a denial, never a fire (#436).
     */
    private fun captureEvidence(effect: AppEffect.CaptureScreenshot): Boolean {
        val config = strategyRepository.evidenceConfig.value
        if (!config.allows(effect.category)) {
            // #772: filenamePrefix can carry template-expanded rule data (uber.json5's
            // "Offer - {storeName}") — raw merchant text stays off the INFO+ stream.
            Timber.tag("Effects").i(
                "Evidence capture suppressed (category=%s) — EvidenceConfig denies it",
                effect.category,
            )
            Timber.tag("Effects").d("Suppressed capture prefix: %s", effect.filenamePrefix)
            return false
        }
        // #859: the gate is also where the filename is made honest. A rule-declared prefix is
        // a template ("Offer - {storeName}") and a field that parsed null does not
        // interpolate, so the raw token used to reach the gallery verbatim (331 files named
        // `Offer - {storeName}.png` on the device). Sanitizing HERE — the one choke point
        // every capture passes, rule-declared or EffectMap-emitted — keeps it to one policy
        // for one property, with no per-rule knowledge.
        screenShotHandler.capture(
            engineScope,
            effect.copy(filenamePrefix = EvidenceFilename.sanitizePrefix(effect.filenamePrefix)),
            stillAllowed = { strategyRepository.evidenceConfig.value.allows(effect.category) },
        )
        return true
    }

    private fun bubbleFromArgs(args: Map<String, String>) {
        val text = args["text"] ?: return
        // Persona parsing is the SSOT ChatPersona.fromWire (#audit-2); the bubble
        // verb's schema can't carry a Merchant/Customer name, so none is supplied.
        val persona = ChatPersona.fromWire(args["persona"])
        // #867: no explicit session — a rule-declared bubble's args carry no session provenance
        // (RequestEffect is rule data, not a region diff), so it falls back to the active session.
        bubbleManager.postMessage(text, persona)
    }

    private fun logFromArgs(args: Map<String, String>) {
        val type = args["type"] ?: "RULE_EFFECT"
        val payload = args["payload"]
        // #551 P7: a rule LOG payload is a rule-authored diagnostic that can template raw
        // third-party UI text ({rawText}, {storeName} — e.g. "TIP_RECEIVED: {rawText}"), so it is
        // a DEBUG firehose step, never the shareable INFO stream.
        Timber.tag("Effects").d("Rule LOG [%s]: %s", type, payload ?: "(no payload)")
    }

    private fun sessionStartFromArgs(args: Map<String, String>) {
        val platformName = args["platformName"] ?: "Unknown"
        val sessionId = "session-${clock.millis()}"
        bubbleManager.startSession(sessionId, platformName)
    }

    private fun sessionEndFromArgs(args: Map<String, String>) {
        val platformName = args["platformName"]
        bubbleManager.endSession(platformName)
    }

    private fun scheduleTimeoutFromArgs(
        args: Map<String, String>,
        platform: Platform?,
    ) {
        val typeWire = args["type"] ?: return
        val type = try {
            TimeoutType.valueOf(typeWire)
        } catch (_: IllegalArgumentException) {
            Timber.tag("Effects").w("Unknown timeout type: %s", typeWire)
            return
        }
        val durationMs = args["durationMs"]?.toLongOrNull() ?: return
        scheduleTimer(type, durationMs, platform, payload = null)
    }

    /**
     * THE timer pattern (#406): LAZY start so the map entry exists before the
     * body can run; the completion handler removes only ITSELF (two-arg
     * remove), so an expiring timer can never untrack a replacement of the
     * same (type, platform) key (#341). Detached onto the engine scope — never
     * blocks the queue (#351). Previously hand-rolled twice in this file.
     *
     * Keyed by (type, platform) (#438 item 1): a schedule replaces only the
     * same platform's timer of that type, so two platforms' timers of the same
     * type coexist.
     *
     * [deadlineMs], when set, is an ABSOLUTE wall-clock instant and wins over [durationMs]
     * (#1054 round 2). The remainder is recomputed INSIDE the coroutine, immediately before the
     * delay — which is scheduling time, not enqueue time. That distinction is load-bearing for the
     * crash-recovery re-arm: `process` enqueues into an UNLIMITED channel drained by one worker in
     * order, so a timer emitted behind a recovery burst can start well after its duration was
     * computed and then run the FULL length late. REPLACE-by-key prevents a duplicate timer, not a
     * stale duration. A past deadline floors at 1 ms.
     */
    private fun scheduleTimer(
        type: TimeoutType,
        durationMs: Long,
        platform: Platform?,
        payload: ObservationPayload?,
        deadlineMs: Long? = null,
    ) {
        val key = TimerKey(type, platform)
        activeTimers[key]?.cancel()
        val job = engineScope.launch(start = CoroutineStart.LAZY) {
            // Evaluated here, inside the coroutine: this is the moment the wait actually starts.
            delay(deadlineMs?.let { (it - clock.millis()).coerceAtLeast(1L) } ?: durationMs)
            // #692 P7: level is per-type, not one blanket WARN under the catch-all `App` tag.
            // GRACE_COMMIT/MODE_RESUME_COMMIT/SESSION_PAUSED_SAFETY are all "a grace timer waking
            // a commit" verbatim — the taxonomy's defended-invariant WARN bucket (a graced
            // destructive commit, a graced mode resume, and the paused-too-long safety net all
            // fire because an expected screen-driven transition never showed up). SETTLE_UI and
            // OFFER_EXPIRY are routine steps of their OWN normal lifecycle, not invariants firing:
            // SETTLE_UI expired ~8x in one field dash as its ordinary debounce-settle path, and
            // OFFER_EXPIRY's common case is an offer overlay vanishing without a confirming frame
            // (expected — most offers resolve via an explicit screen/click well before this
            // fallback fires). SESSION_PAY_SETTLE (#1029) is likewise routine — it is the ORDINARY
            // commit path for a settled running-total read, which FrameGate identity dedup
            // guarantees no further frame will land, so it fires on every figure change. The accept-latched no-op branch (a defended invariant in its own
            // right) lives downstream in OfferLifecycle/EffectMap and isn't distinguishable at
            // this call site, so it isn't logged here.
            when (type) {
                TimeoutType.GRACE_COMMIT,
                TimeoutType.MODE_RESUME_COMMIT,
                TimeoutType.SESSION_PAUSED_SAFETY,
                -> Timber.tag("Effects").w("Timer Expired: %s", type)

                TimeoutType.SETTLE_UI,
                TimeoutType.OFFER_EXPIRY,
                TimeoutType.SESSION_PAY_SETTLE,
                // #1119 S2: a store-less hold's cap is a routine end, not a defended invariant.
                TimeoutType.STORELESS_HOLD,
                -> Timber.tag("Effects").d("Timer Expired: %s", type)
            }
            _events.emit(
                TimeoutEvent(
                    timestamp = clock.millis(),
                    type = type,
                    platform = platform,
                    payload = payload,
                )
            )
        }
        job.invokeOnCompletion { activeTimers.remove(key, job) }
        activeTimers[key] = job
        job.start()
    }

    private fun cancelTimeoutFromArgs(args: Map<String, String>, platform: Platform?) {
        val typeWire = args["type"] ?: return
        val type = try {
            TimeoutType.valueOf(typeWire)
        } catch (_: IllegalArgumentException) {
            Timber.tag("Effects").w("Unknown timeout type: %s", typeWire)
            return
        }
        // Untracking happens via the job's self-removing completion handler.
        // Keyed by (type, platform) to mirror the rule-driven schedule (#438 item 1).
        activeTimers[TimerKey(type, platform)]?.cancel()
    }

    /**
     * True when the effect carries a ruleset-declared repeat cadence (#859).
     *
     * Only a rule-originated [AppEffect.RequestEffect] can: `throttleMs` is ruleset data, and
     * declaring it is the rule author saying "this may fire again after N ms". App-emitted
     * effects (bubbles, sessions, captures from [EffectMap]) declare nothing and keep the
     * durable 48h idempotency unchanged. Generic over every verb and platform — the engine
     * reads the declaration, it never asks which rule or which platform wrote it.
     */
    private fun AppEffect.declaresOwnCadence(): Boolean =
        this is AppEffect.RequestEffect && effect.throttleMs != null

    private fun isExternalEffect(effect: AppEffect): Boolean = when (effect) {
        is AppEffect.UpdateBubble,
        is AppEffect.CaptureScreenshot,
        is AppEffect.PerformRuleAction,
        is AppEffect.RequestEffect,
        is AppEffect.StartOdometer,
        is AppEffect.StopOdometer,
        is AppEffect.PauseOdometer,
        is AppEffect.ResumeOdometer,
        is AppEffect.RecordShopRate,
        is AppEffect.RecordItemsPerUnitRatio,
        is AppEffect.StartSession,
        is AppEffect.EndSession,
        is AppEffect.ProcessTipNotification,
        is AppEffect.SpeakOffer,
        is AppEffect.PostOfferChat,
        is AppEffect.PostOfferNotification,
        // #1056: a restarted process has an empty frame gate, so a replayed resume has nothing to re-admit.
        is AppEffect.ReadmitScreen,
        -> true
        else -> false
    }
}