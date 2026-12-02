package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.domain.census.HealthSink
import cloud.trotter.log.gig.domain.di.ApplicationScope
import cloud.trotter.log.gig.domain.di.IoDispatcher
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ParseShortfall
import cloud.trotter.log.gig.domain.pipeline.RecognitionHealthReporter
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncident
import cloud.trotter.log.gig.domain.pipeline.RecognitionIncidents
import cloud.trotter.log.gig.domain.pipeline.RecognitionNoticeStore
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one recognition incident owner per platform (#937, #1560 A2): one platform update posts one
 * notice, whether its screens stopped being recognized or its rules stopped reading them.
 *
 * The decisions are pure and live elsewhere: [RecognitionHealth] (the UNKNOWN rate), [ParseRotTracker]
 * (a rule that matches but reads nothing) and [RecognitionIncidentBook] (the incident per platform and
 * the notice cadence). This class owns the edges: the package→platform resolution, the lock, the open
 * incidents as a [StateFlow] for Home, the last-notice persistence, the log lines, and one ordered
 * coroutine on the IO dispatcher that persists and calls the reporter.
 *
 * **In memory, except one value.** Incidents live in memory: a restart starts clean. Only the last
 * notice time per platform wire persists ([RecognitionNoticeStore]), so the one-notice-a-day limit
 * survives a restart. It loads once at construction (bounded by [LOAD_TIMEOUT_MS]) and no notice is
 * taken before the load; after the load, a notice the previous process left in the shade for a platform
 * with no open incident is withdrawn. Before a notice posts its time is written (bounded by
 * [SAVE_TIMEOUT_MS]), so a force-stop between the two cannot buy a second notice; a failed or slow
 * write never stops the post.
 *
 * **Ordering.** Every reporter action is enqueued under the same lock as the decision that produced it,
 * and the startup closes are enqueued under the lock before notices are enabled; one consumer drains the
 * queue in order. So a close never overtakes a notice queued before it and never cancels one queued after.
 *
 * **The UNKNOWN cause is process-scoped.** It joins the platform's incident on [RecognitionHealth]'s
 * once-per-process trip and leaves only with the process. It does not recover by rate: past
 * `UnknownSuppressor`'s burst cap (200 distinct UNKNOWN frames, re-armed after a 30-minute gap) no
 * UNKNOWN frame reaches this monitor, so a rate would read a live break as healthy.
 *
 * **Only a platform with rules can raise the UNKNOWN cause (#1715).** A platform whose classifying
 * generation has no screen rule that can recognize a frame (none, or only sensitive and noise rules)
 * admits nothing but UNKNOWN frames by design, so its rate says nothing about broken rules. Two windows
 * run side by side: [censusHealth] samples every admitted frame and feeds only the census trip count
 * ([HealthSink.onTrip]), which this change leaves as it was; [incidentHealth] samples only frames whose
 * generation recognizes the platform and alone raises the cause, its WARN and so the notice and the Home
 * card. The two windows see the same frames, and so trip on the same frame, only while every admission of
 * the platform is ruled: 49 unruled UNKNOWN frames then 1 ruled one fill and trip the census window while
 * the incident window holds one sample. A platform whose rules arrive in a later generation starts its
 * incident window empty, so the UNKNOWN run from before the rules cannot trip it.
 *
 * What is guaranteed is narrow: an unruled frame adds no sample to the incident window, so it can never
 * trip a NEW UNKNOWN cause. It is skipped, not a reset: ruled samples taken before the platform's rules
 * left a generation still count when they return. And an incident already open keeps its course on any
 * frame: an unruled frame still steps the parse-rot tracker, and a notice held back by the daily limit
 * can become due, and post, on an unruled frame. The rules question fails open: a frame with no
 * classifying generation, or a failed read, counts as ruled, because a missed real notice is the silent
 * failure this alarm exists to catch and a spurious one is only the noise #1715 removes.
 *
 * **Fail-open, absolutely.** This is called from inside the sensing flow, one call per admitted
 * frame. Every path is wrapped in `catch (Throwable)` (only `CancellationException` rethrown —
 * the #909 rule), because a health diagnostic that can kill the pipeline would be the very
 * failure it exists to detect. The sensing call only updates memory and enqueues; it never writes to
 * disk and never calls the reporter. Nothing here changes what a frame classifies as or whether it is
 * forwarded, and a ruleset reload never clears an incident (only healthy parses do).
 *
 * **Platform-agnostic (principle 8).** Frames are keyed by `Platform.wire` via the registry;
 * there is no platform literal here and nothing is tuned to whichever platform we field-test
 * most. A frame whose package resolves to `Unknown` is ignored — an unattributable frame has no
 * recognition contract to be measured against.
 */
@Singleton
class RecognitionHealthMonitor @Inject constructor(
    private val reporter: RecognitionHealthReporter,
    private val sink: HealthSink,
    private val store: RecognitionNoticeStore,
    @ApplicationScope scope: CoroutineScope,
    @IoDispatcher io: CoroutineDispatcher,
    /** #1573: told of every confirmed rot visit with the platform's open rules, so a held matched skeleton can go. */
    private val confirmations: RotVisitConfirmations = RotVisitConfirmations.NONE,
) : RecognitionIncidents {

    /** One reporter action, performed in enqueue order by the IO consumer. Events are rare: one per incident edge. */
    private sealed interface Action {
        data class Post(val incident: RecognitionIncident, val lastNoticeAt: Map<String, Long>) : Action
        data class Close(val platformWire: String) : Action
    }

    /** What one frame decided; logged outside the lock. */
    private class FrameOutcome(
        /** The census window's trip (every admitted frame); recorded on the sink, never a notice. */
        val censusTrip: RecognitionHealth.Alarm?,
        /** The incident window's trip (ruled frames only); the UNKNOWN cause and its WARN. */
        val alarm: RecognitionHealth.Alarm?,
        val edges: List<RotEdge>,
        /** The parse-sample attempts the frame completed (#1571); handed to the sink outside the lock. */
        val attempts: List<ParseAttempt>,
        /** The closed incident's `openedAt`, when this frame closed it. */
        val closedOpenedAt: Long?,
        val notice: RecognitionIncident?,
    )

    private val lock = Any()
    private val censusHealth = RecognitionHealth()
    private val incidentHealth = RecognitionHealth()
    private val rot = ParseRotTracker()
    private val book = RecognitionIncidentBook()
    private var loaded = false

    private val _open = MutableStateFlow<List<RecognitionIncident>>(emptyList())
    override val open: StateFlow<List<RecognitionIncident>> = _open.asStateFlow()

    private val actions = Channel<Action>(Channel.UNLIMITED)
    private val saveWarned = AtomicBoolean(false)

    init {
        scope.launch(io) {
            val persisted: Map<String, Long> = try {
                withTimeoutOrNull(LOAD_TIMEOUT_MS) { store.load() }
                    ?: emptyMap<String, Long>().also { warnLoad("timeout") }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                warnLoad(t.javaClass.simpleName)
                emptyMap()
            }

            synchronized(lock) {
                book.seedLastNoticeAt(persisted)
                // A notice the previous process left in the shade, for a platform with no open incident. Every
                // registered platform, not only the persisted ones: a notice that posted after a failed save left no
                // trace in the store. Cancelling a notice that is not there is a no-op.
                val wires = Platform.entries.filter { it != Platform.Unknown }.map { it.wire } + persisted.keys
                for (wire in wires.toSet()) {
                    if (!book.hasIncident(wire)) actions.trySend(Action.Close(wire))
                }
                loaded = true
            }

            for (action in actions) perform(action)
        }
    }

    /**
     * Record one frame that survived `FrameGate` admission.
     *
     * @param packageName the window's real package (the frame's own attribution).
     * @param obs the admitted screen (any flow observation of a screen event), with its recognition and version stamps.
     * @param generation the generation that classified [obs]; null when not known, which counts as ruled (fail-open).
     */
    fun onScreenAdmitted(packageName: String?, obs: Observation.FlowObservation, generation: RuleGeneration? = null) {
        val unknown = obs.target == UNKNOWN_TARGET
        try {
            val platform = Platform.fromPackage(packageName)
            if (platform == Platform.Unknown) return
            val wire = platform.wire

            try {
                sink.onScreen(obs.timestamp, wire, obs.metadata.platformAppVersion, obs.ruleId?.takeUnless { unknown })
            } catch (t: Throwable) {
                Timber.tag(TAG).w("Health ledger record failed — sensing unaffected")
            }

            val screen = obs as? Observation.Screen
            val shortfalls = screen?.parseShortfalls.orEmpty()
            val ruled = isRuled(generation, wire)
            val frame = synchronized(lock) {
                decide(
                    wire, ruled, obs.timestamp, obs.metadata.platformAppVersion, unknown,
                    obs.ruleId.takeUnless { unknown }, screen?.matchedShape.takeUnless { unknown }, shortfalls,
                )
            }

            for (attempt in frame.attempts) {
                try {
                    sink.onParseAttempt(
                        attempt.timestamp, attempt.platformWire, attempt.platformAppVersion, attempt.ruleId,
                        attempt.shortfall,
                    )
                } catch (t: Throwable) {
                    Timber.tag(TAG).w("Health ledger record failed — sensing unaffected")
                }
                // #1573: a confirmed rot visit may release the matched skeleton held from it. The open rules are read
                // after this frame's decision, so a visit that tripped the rule (never held) finds nothing to release.
                if (attempt.shortfall) {
                    try {
                        confirmations.onConfirmed(attempt.platformWire, attempt.ruleId, attempt.timestamp, openRotRules(attempt.platformWire))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Timber.tag(TAG).w("Matched skeleton release failed — sensing unaffected (#1573)")
                    }
                }
            }

            frame.censusTrip?.let { trip ->
                try {
                    sink.onTrip(obs.timestamp, wire, obs.metadata.platformAppVersion)
                } catch (t: Throwable) {
                    Timber.tag(TAG).w("Health ledger record failed — sensing unaffected")
                }
                // #1715: the same share on a platform the frame's rules cannot recognize is expected, not a break.
                if (frame.alarm == null && !ruled) {
                    Timber.tag(TAG).d(
                        "Recognition health: %d%% of the last %d %s frames classified UNKNOWN; the platform has no " +
                            "screen rules, so no incident (#1715)",
                        trip.unknownPercent,
                        RecognitionHealth.WINDOW_SIZE,
                        trip.platformWire,
                    )
                }
            }

            frame.alarm?.let { alarm ->
                // WARN, not ERROR: a defended invariant fired and the app is degraded, but nothing
                // is lost or crashed (principle 7). PII-free by construction — a platform wire and
                // a percentage, no screen text.
                Timber.tag(TAG).w(
                    "Recognition health: %d%% of the last %d %s frames classified UNKNOWN — " +
                        "anchors may be broken by a platform app update (#937)",
                    alarm.unknownPercent,
                    RecognitionHealth.WINDOW_SIZE,
                    alarm.platformWire,
                )
            }

            try {
                logFrame(wire, obs.timestamp, frame)
            } catch (t: Throwable) {
                Timber.tag(TAG).w("Recognition incident log failed — sensing unaffected (#1560)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Recognition health check failed — sensing unaffected (#937)")
        }
    }

    /**
     * Whether [generation] can recognize a screen of [platformWire] (#1715). Fails open: no generation (a caller
     * that does not know it, or [RuleGeneration.EMPTY], which no admitted frame carries) or a failed read is ruled.
     */
    private fun isRuled(generation: RuleGeneration?, platformWire: String): Boolean = try {
        generation == null || generation === RuleGeneration.EMPTY ||
            platformWire in generation.screens.recognizingPlatforms
    } catch (t: Throwable) {
        true
    }

    /** The platform's rules in an open parse-rot incident. */
    private fun openRotRules(platformWire: String): Set<String> =
        _open.value.firstOrNull { it.platformWire == platformWire }?.parseRot?.mapTo(HashSet()) { it.ruleId }.orEmpty()

    /** Called under [lock]. Applies the frame's edges to the book and enqueues what they decided. */
    private fun decide(
        wire: String,
        ruled: Boolean,
        timestamp: Long,
        platformAppVersion: String?,
        unknown: Boolean,
        winnerRuleId: String?,
        winnerShape: String?,
        shortfalls: List<ParseShortfall>,
    ): FrameOutcome {
        val censusTrip = censusHealth.record(wire, unknown)
        val alarm = if (ruled) incidentHealth.record(wire, unknown) else null
        val step = rot.step(wire, timestamp, platformAppVersion, winnerRuleId, winnerShape, shortfalls)
        val edges = step.edges
        val openedBefore = if (edges.any { it is RotEdge.Cleared }) {
            book.open().firstOrNull { it.platformWire == wire }?.openedAt
        } else {
            null
        }

        // Trips first, then clears (L8), and only then closure.
        var changed = alarm?.let { book.unknownTripped(wire, timestamp) } ?: false
        for (edge in edges) {
            if (edge is RotEdge.Tripped) changed = book.rotTripped(wire, edge.cause) || changed
        }
        for (edge in edges) {
            if (edge is RotEdge.Cleared) changed = book.rotCleared(wire, edge.ruleId) || changed
        }
        val closed = book.closedSinceLastTake()

        val notice = if (loaded) book.takeDueNotice(wire, timestamp) else null
        if (changed || notice != null || closed.isNotEmpty()) _open.value = book.open()

        // Enqueued under the lock that decided them, in decision order (M2).
        closed.forEach { actions.trySend(Action.Close(it)) }
        notice?.let { actions.trySend(Action.Post(it, book.lastNoticeAt())) }

        return FrameOutcome(censusTrip, alarm, edges, step.attempts, openedBefore?.takeIf { closed.isNotEmpty() }, notice)
    }

    /** The #1560 log lines: our own identifiers, counts and minutes only (principle 7). */
    private fun logFrame(wire: String, timestamp: Long, frame: FrameOutcome) {
        for (edge in frame.edges) {
            when (edge) {
                is RotEdge.Tripped -> Timber.tag(TAG).w(
                    "Parse rot on %s: rule %s, %d visits with %s null — incident open (#1560)",
                    wire,
                    edge.cause.ruleId,
                    ParseRotTracker.TRIP_OCCURRENCES,
                    edge.cause.nullFields.joinToString(", "),
                )
                is RotEdge.Cleared -> Timber.tag(TAG).i(
                    "Parse rot cleared on %s: rule %s parsed %d times (#1560)",
                    wire,
                    edge.ruleId,
                    ParseRotTracker.CLEAR_HEALTHY,
                )
            }
        }
        frame.closedOpenedAt?.let { openedAt ->
            Timber.tag(TAG).i(
                "Recognition incident closed on %s after %d min (#1560)",
                wire,
                (timestamp - openedAt).coerceAtLeast(0L) / 60_000L,
            )
        }
        frame.notice?.let { incident ->
            val causes = (if (incident.screensUnrecognized) 1 else 0) + incident.parseRot.size
            Timber.tag(TAG).i("Recognition notice posted on %s: %d cause(s) (#1560)", wire, causes)
        }
    }

    /** IO consumer only: persist, then report. Each step fails open. */
    private suspend fun perform(action: Action) {
        when (action) {
            is Action.Post -> {
                // The write comes first so a force-stop between the two cannot buy a second notice after
                // a restart; a failed or slow write never stops the post.
                try {
                    withTimeoutOrNull(SAVE_TIMEOUT_MS) { store.save(action.lastNoticeAt) } ?: warnSave("timeout")
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    warnSave(t.javaClass.simpleName)
                }
                report { reporter.onIncidentNotice(action.incident) }
            }
            is Action.Close -> report { reporter.onIncidentClosed(action.platformWire) }
        }
    }

    private inline fun report(call: () -> Unit) {
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Deliberately broad and NOT rethrown (#909): a notice the OS refuses costs a log line.
            Timber.tag(TAG).e(t, "Recognition notice could not be delivered (#1560)")
        }
    }

    private fun warnLoad(reason: String) {
        Timber.tag(TAG).w("Recognition notice store load failed (%s) — notices fail open (#1560)", reason)
    }

    private fun warnSave(reason: String) {
        if (saveWarned.compareAndSet(false, true)) {
            Timber.tag(TAG).w("Recognition notice store save failed (%s) — the notice posts anyway (#1560)", reason)
        }
    }

    internal companion object {
        private const val TAG = "RecognitionHealth"

        /** Bound on the startup load of the last notice times; a timeout fails open. */
        const val LOAD_TIMEOUT_MS = 10_000L

        /** Bound on writing a notice's time before it posts; a timeout posts anyway. */
        const val SAVE_TIMEOUT_MS = 2_000L
    }
}
