package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.NodeRef
import cloud.trotter.log.gig.domain.pipeline.ParseShortfall
import cloud.trotter.log.gig.domain.pipeline.RequestedEffect
import cloud.trotter.log.gig.domain.pipeline.TransitionTrigger
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.core.pipeline.rules.DedupeTokens
import cloud.trotter.log.gig.core.pipeline.rules.JsonRuleInterpreter
import cloud.trotter.log.gig.core.pipeline.rules.ParsedFieldsFactory
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.core.pipeline.rules.ScreenRedactionSource
import cloud.trotter.log.gig.core.pipeline.rules.TransformRegistry
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.pipeline.NO_ID_FALLBACK

/**
 * Single classification entry point for all pipeline events.
 *
 * Dispatches to the appropriate compiled ruleset (screen, click, notification)
 * based on event type. Caches the last classified screen target PER PLATFORM so
 * that click observations are enriched with THEIR platform's screen context.
 *
 * Replaces the former `ScreenClassifier`, `ClickClassifier`, and
 * `NotificationClassifier` classes.
 */
@Singleton
class ObservationClassifier @Inject constructor(
    private val interpreter: JsonRuleInterpreter,
    private val metadataProvider: ReplayMetadataProvider,
    private val appVersions: PlatformAppVersions,
    /**
     * The instant a screen/click is classified at (#1271). Production binds the system clock, which is
     * exactly what `System.currentTimeMillis()` read here before; the end-to-end harness binds a virtual
     * one so the observation timestamp AND every time transform (parseDeadline/parseTime) see the
     * replayed instant. Only the millis are read — the transform zone stays the device default.
     */
    private val clock: Clock = Clock.systemUTC(),
) {

    /**
     * Live replay metadata stamped with the OBSERVED app's `versionName` (#937).
     *
     * Classification is the one point that always runs and always knows the frame's package —
     * the capture stage is skipped wholesale on a disabled bus (release `NoOpCaptureBus`), so
     * stamping there would leave release builds' log line unstamped. Stamping the observation
     * carries the value into the envelope for free, since `CaptureWriter` serializes
     * `obs.metadata`.
     *
     * Fail-open: an unresolvable package leaves the base metadata untouched, and a resolver that
     * breaks its own never-throws contract costs the stamp, not the frame. Classification runs
     * inside the sensing flow, where an escaping throwable takes the whole upstream down until
     * supervision resubscribes (#430) — a diagnostic must never be able to buy that (#909).
     */
    private fun metadataFor(packageName: String?): ReplayMetadata {
        val base = metadataProvider.current()
        val version = try {
            packageName?.takeIf { it.isNotEmpty() }?.let { appVersions.versionName(it) }
        } catch (t: Throwable) {
            Timber.tag("Classifier").w(t, "Platform app version stamp failed — unstamped (#937)")
            null
        }
        return if (version == null) base else base.copy(platformAppVersion = version)
    }

    /**
     * Last classified screen target, keyed by platform wire (#438 item 2). A single
     * global `lastScreenTarget` let an Uber screen gate a DoorDash click rule's
     * `screenIs` while both platforms dashed concurrently — latent under the
     * single-platform alpha, wrong the moment two run at once.
     *
     * Honest keying: only a frame whose package resolves to a real platform (a
     * non-null wire) WRITES here — a null/Unknown-platform frame can't clobber a
     * real platform's entry. On the read side a click whose platform is Unknown
     * gets NO screen context (`screenContextFor` returns null): we won't gate a
     * click rule with cross-frame screen context we can't attribute to a platform.
     */
    private val lastScreenContexts = ConcurrentHashMap<String, ScreenContext>()

    /** What a platform's last recognized screen leaves behind for that platform's clicks. */
    private sealed interface ScreenContext {
        /**
         * A non-sensitive screen classification, the rule that produced it and the generation
         * that rule came from, cached as ONE value (principle 5): they are written and read
         * together, and parallel maps could drift into a click carrying one screen's target with
         * another screen's redact block. The click envelope masks with [rules], the screen's own
         * generation, whatever went live since (#1568).
         */
        data class Admitted(val target: String, val ruleId: String?, val rules: RuleGeneration) : ScreenContext

        /**
         * #1693: the platform's last recognized screen was SENSITIVE. A tap on it must not be
         * classified as if it landed on the screen the dasher opened it from, so the platform's
         * clicks read NO context (a `screenIs` rule cannot match, the capture inherits no screen
         * redact) until the next screen the content gate admits replaces this marker (noise does not). Clicks still flow:
         * context-free click rules classify as before.
         */
        data object Blocked : ScreenContext
    }

    /** THIS platform's last admitted screen context; null when unattributable, unseen or [ScreenContext.Blocked]. */
    private fun screenContextFor(platformWire: String?): ScreenContext.Admitted? =
        platformWire?.let { lastScreenContexts[it] as? ScreenContext.Admitted }

    /** True once rulesets are published — pipelines drop frames until then (#432). */
    val isReady: Boolean get() = interpreter.isLoaded

    /** Suspends until rulesets are published ([isReady]). */
    suspend fun awaitReady() {
        interpreter.loaded.first { it }
    }


    // Typed entry points (#361): each event subtype returns its observation
    // subtype, so pipelines never downcast classify results.
    fun classify(event: PipelineEvent.Screen): Observation.Screen = classifyFrame(event).observation

    fun classify(event: PipelineEvent.Click): Observation.Click = classifyFrame(event).observation

    fun classify(event: PipelineEvent.Notification): Observation.Notification = classifyFrame(event).observation

    fun classify(event: PipelineEvent): Observation.FlowObservation = classifyFrame(event).observation

    /**
     * The observation plus the redaction source its capture must use (#1568): the generation
     * that classified a screen or notification, or for a click the generation that classified
     * the screen it landed on. The pipelines capture with it, so a generation swap between
     * classification and capture cannot mask a frame with another generation's rules.
     */
    fun classifyFrame(event: PipelineEvent.Screen): Classified<Observation.Screen> =
        prepared(event) { wire, now -> classifyScreen(event, wire, now) }

    fun classifyFrame(event: PipelineEvent.Click): Classified<Observation.Click> =
        prepared(event) { wire, now -> classifyClick(event, wire, now) }

    fun classifyFrame(event: PipelineEvent.Notification): Classified<Observation.Notification> =
        prepared(event) { wire, _ -> classifyNotification(event, wire) }

    fun classifyFrame(event: PipelineEvent): Classified<Observation.FlowObservation> = when (event) {
        is PipelineEvent.Screen -> classifyFrame(event)
        is PipelineEvent.Click -> classifyFrame(event)
        is PipelineEvent.Notification -> classifyFrame(event)
    }

    /**
     * Shared classification context. One coherent instant per classification
     * (#343): time transforms (parseTime/parseDeadline) and the resulting
     * observation timestamp see the same "now" — the notification's postTime,
     * or the moment this screen/click is classified.
     */
    private inline fun <T> prepared(event: PipelineEvent, crossinline block: (String?, Long) -> T): T {
        val platformWire = when (event) {
            is PipelineEvent.Screen -> Platform.fromPackage(event.packageName).wire
            is PipelineEvent.Click -> Platform.fromPackage(event.packageName).wire
            is PipelineEvent.Notification -> Platform.fromPackage(event.raw.packageName).wire
        }.takeIf { it != Platform.Unknown.wire }

        val eventNow = when (event) {
            is PipelineEvent.Notification -> event.raw.postTime
            else -> clock.millis()
        }
        return TransformRegistry.withClock(eventNow) { block(platformWire, eventNow) }
    }

    // ── Screen ──────────────────────────────────────────────────────────

    private fun classifyScreen(
        event: PipelineEvent.Screen,
        platformWire: String?,
        now: Long,
    ): Classified<Observation.Screen> {
        val generation = interpreter.generation
        if (generation == null) {
            // Fail-closed invariant fired (rulesets not loaded) — a real WARN (#551 P7).
            Timber.tag("Classifier").w("no screen ruleset loaded")
            return Classified(
                makeScreenObservation(
                    now, metadataFor(event.packageName), UNKNOWN_TARGET, null, null, ParsedFields.None, null,
                ),
                RuleGeneration.EMPTY,
            )
        }
        val ruleset = generation.screens

        // #1036 — the shortfalls this classification observes ride the observation to the
        // pipeline's post-admission block, the one place they may be counted (review R3: a frame
        // the gates or the dedup reject must never enter the census). The classifier CARRIES the
        // evidence; it does not report it, and nothing here reads it back.
        val shortfalls = mutableListOf<ParseShortfall>()
        val result = ruleset.matchFirst(event.tree, platformWire) { shortfalls += it }
        if (result == null) {
            // #551 P7: per-frame trace → VERBOSE (firehose only), never the shareable INFO stream.
            Timber.tag("Classifier").v("SCREEN: UNKNOWN")
            // An UNKNOWN frame can still carry shortfalls: a branch that matched, parsed nothing
            // and was then discarded by its own `Skip` validator leaves no other trace at all.
            return Classified(
                makeScreenObservation(
                    now, metadataFor(event.packageName), UNKNOWN_TARGET, null, null, ParsedFields.None, null,
                    parseShortfalls = shortfalls.toList(),
                ),
                generation,
            )
        }

        Timber.tag("Classifier").v("SCREEN: ${result.intent}")
        if (result.effects.isNotEmpty()) {
            Timber.tag("Classifier").d("SCREEN: ${result.intent} has ${result.effects.size} effect(s)")
        }

        val parsed = ParsedFieldsFactory.create(result.shape, result.fields)
        val obs = makeScreenObservation(
            now = now,
            metadata = metadataFor(event.packageName),
            screenName = result.intent,
            flow = result.flow,
            modeHint = result.modeHint,
            offerSurface = result.offerSurface,
            idleSurface = result.idleSurface,
            parsed = parsed,
            ruleId = result.ruleId,
            // Reserved tokens ({parsedHash}) resolve HERE — after the factory,
            // against the typed parse's identity (#427).
            effects = DedupeTokens.resolve(result.effects, parsed),
            targets = result.targets,
            transitionOverrides = result.transitionOverrides,
            parseShortfalls = shortfalls.toList(),
            matchedShape = result.shape,
        )

        // Cache this screen for click enrichment, keyed by THIS frame's platform (#438 item 2). An
        // Unknown/null-platform frame (null wire) is skipped so it can't clobber a real platform's
        // screen context. #1693: a sensitive screen BLOCKS the platform's context rather than leaving
        // the previous screen's in place, so a tap on it never classifies against that screen; only a
        // frame the content gate admits writes a context, so a noise frame (a spinner over the sheet)
        // leaves whatever was there, the block included.
        if (platformWire != null) {
            when {
                obs.parsed is ParsedFields.SensitiveFields ->
                    if (lastScreenContexts.put(platformWire, ScreenContext.Blocked) !is ScreenContext.Blocked) {
                        Timber.tag("Classifier").d("Screen context blocked: sensitive screen (platform=%s)", platformWire)
                    }
                passesContentGates(obs.parsed) ->
                    obs.target?.let { lastScreenContexts[platformWire] = ScreenContext.Admitted(it, obs.ruleId, generation) }
            }
        }

        return Classified(obs, generation)
    }

    private fun makeScreenObservation(
        now: Long,
        metadata: ReplayMetadata,
        screenName: String,
        flow: Flow?,
        modeHint: Mode?,
        parsed: ParsedFields,
        ruleId: String?,
        offerSurface: cloud.trotter.log.gig.domain.state.OfferSurface? = null,
        idleSurface: cloud.trotter.log.gig.domain.state.IdleSurface? = null,
        effects: List<RequestedEffect> = emptyList(),
        targets: Map<String, NodeRef> = emptyMap(),
        transitionOverrides: Map<TransitionTrigger, List<RequestedEffect>> = emptyMap(),
        parseShortfalls: List<ParseShortfall> = emptyList(),
        matchedShape: String? = null,
    ) = Observation.Screen(
        timestamp = now,
        captureId = null,
        ruleId = ruleId,
        metadata = metadata,
        flow = flow,
        modeHint = modeHint,
        offerSurface = offerSurface,
        idleSurface = idleSurface,
        parsed = parsed,
        target = screenName,
        effects = effects,
        targets = targets,
        transitionOverrides = transitionOverrides,
        parseShortfalls = parseShortfalls,
        matchedShape = matchedShape,
    )

    // ── Click ───────────────────────────────────────────────────────────

    private fun classifyClick(
        event: PipelineEvent.Click,
        platformWire: String?,
        now: Long,
    ): Classified<Observation.Click> {
        // Gate this click against ITS OWN platform's last screen (#438 item 2).
        val screenContext = screenContextFor(platformWire)
        val screenTarget = screenContext?.target
        val screenRules = screenContext?.rules ?: RuleGeneration.EMPTY
        // #1634: ONE generation read per click. Its click rules classify the tap, and it rides along as the click's
        // generation, so click evidence classifies the tap's own window with the same rules and names that generation.
        val generation = interpreter.generation
        val ruleset = generation?.clicks
        if (ruleset != null) {
            val result = ruleset.matchFirst(event.node, platformWire, screenTarget)
            if (result != null) {
                val parsed = ParsedFields.ClickFields(intent = result.intent)
                return Classified(Observation.Click(
                    timestamp = now,
                    captureId = null,
                    ruleId = result.ruleId,
                    metadata = metadataFor(event.packageName),
                    flow = result.flow,
                    modeHint = result.modeHint,
                    parsed = parsed,
                    target = result.intent,
                    effects = DedupeTokens.resolve(result.effects, parsed),
                    transitionOverrides = result.transitionOverrides,
                    screenTarget = screenTarget,
                    screenRuleId = screenContext?.ruleId,
                ), screenRules, generation)
            }
        }

        // Unknown click — preserve node details for future classification
        val nodeId = event.node.viewIdResourceName
            ?.takeIf { it.isNotBlank() && it != NO_ID_FALLBACK }
        val nodeText = event.node.text?.takeIf { it.isNotBlank() }
        // #1131: raw node text and IDs must never enter the diagnostic firehose.
        Timber.tag("Classifier").d("UNKNOWN click")
        return Classified(Observation.Click(
            timestamp = now,
            captureId = null,
            ruleId = null,
            metadata = metadataFor(event.packageName),
            flow = null,
            modeHint = null,
            parsed = ParsedFields.ClickFields(
                intent = "unknown",
                nodeId = nodeId,
                nodeText = nodeText,
            ),
            target = UNKNOWN_TARGET,
            screenTarget = screenTarget,
            screenRuleId = screenContext?.ruleId,
        ), screenRules, generation)
    }

    // ── Notification ────────────────────────────────────────────────────

    private fun classifyNotification(
        event: PipelineEvent.Notification,
        platformWire: String?,
    ): Classified<Observation.Notification> {
        val generation = interpreter.generation ?: RuleGeneration.EMPTY
        val ruleset = generation.notifications
        val shortfalls = mutableListOf<ParseShortfall>()
        // #1036 — the second parse-bearing path: a push rule's anchors are the platform's own
        // WORDING, which rots the same way a view id does.
        val result = ruleset.matchFirst(event.raw, platformWire) { shortfalls += it }
        if (result != null) {
            val parsed = ParsedFieldsFactory.create(
                result.shape ?: "notification", result.fields,
            )
            return Classified(Observation.Notification(
                timestamp = event.raw.postTime,
                captureId = null,
                ruleId = result.ruleId,
                metadata = metadataFor(event.raw.packageName),
                flow = result.flow,
                modeHint = result.modeHint,
                parsed = parsed,
                target = result.intent,
                effects = DedupeTokens.resolve(result.effects, parsed),
                transitionOverrides = result.transitionOverrides,
                parseShortfalls = shortfalls.toList(),
            ), generation)
        }

        // Unknown notification — preserve raw text for future analysis
        val rawText = event.raw.toFullString()
        // #1001: text-less ongoing-dash pushes log ~1 Hz at DEBUG (13.8% of a dash log). Per-frame
        // noise is VERBOSE under CLAUDE.md logging principle 7; text-bearing UNKNOWNs stay DEBUG.
        if (rawText.isBlank()) {
            Timber.tag("Classifier").v("UNKNOWN notification — (no text)")
        } else {
            // #1131: keep the diagnostic without persisting notification payloads.
            Timber.tag("Classifier").d("UNKNOWN notification")
        }
        return Classified(Observation.Notification(
            timestamp = event.raw.postTime,
            captureId = null,
            ruleId = null,
            metadata = metadataFor(event.raw.packageName),
            flow = null,
            modeHint = null,
            parsed = ParsedFields.NotificationFields(
                intent = "unknown",
                rawText = rawText,
            ),
            target = UNKNOWN_TARGET,
            // As on the screen path: a `Skip`ped all-null branch is the only trace of its own rot.
            parseShortfalls = shortfalls.toList(),
        ), generation)
    }
}

/** An observation and the redaction source its capture must use ([ObservationClassifier.classifyFrame]). */
data class Classified<out O : Observation.FlowObservation>(
    val observation: O,
    val redaction: ScreenRedactionSource,
    /**
     * #1634: for a click, the generation whose click rules classified it (null when none was loaded); null for every
     * other kind. Separate from [redaction], which stays the cached screen's generation for the click capture.
     */
    val clickGeneration: RuleGeneration? = null,
)
