package cloud.trotter.log.gig.core.pipeline.notification

import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.identity
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.core.pipeline.ObservationClassifier
import cloud.trotter.log.gig.core.pipeline.PipelineEvent
import cloud.trotter.log.gig.core.pipeline.census.SkeletonPublisher
import cloud.trotter.log.gig.core.pipeline.CaptureWriter
import cloud.trotter.log.gig.core.pipeline.PipelineStats
import cloud.trotter.log.gig.core.pipeline.FrameGate
import cloud.trotter.log.gig.core.pipeline.passesContentGates
import cloud.trotter.log.gig.core.pipeline.notification.input.NotificationSource
import cloud.trotter.log.gig.core.pipeline.notification.mapper.toDomain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET

/**
 * Notification pipeline: maps StatusBarNotification → classified observation.
 * Applies the same classify → capture → gate pattern as AccessibilityPipeline.
 */
@Singleton
class NotificationPipeline @Inject constructor(
    private val source: NotificationSource,
    private val filter: NotificationFilter,
    private val classifier: ObservationClassifier,
    private val captureWriter: CaptureWriter,
    private val platformPreferences: PlatformPreferences,
    private val stats: PipelineStats,
    private val skeletonPublisher: SkeletonPublisher,
) {
    companion object {
        const val PIPELINE_ID = "notification"
    }

    /** Identity dedup + content-bearing UNKNOWN suppression (#360). */
    private val frameGate = FrameGate()

    /** A mapped notification and whether it was read from the active set (`NotificationPost.alreadyShowing`). */
    private class Read(val raw: RawNotificationData, val alreadyShowing: Boolean)

    fun output(): Flow<Observation.Notification> = source.events
        // Gate: the package is checked against the current enabled set before anything reads extras.
        .filter { post -> filter.isRelevant(post.sbn.packageName) }
        .mapNotNull { post -> post.sbn.toDomain()?.let { Read(it, post.alreadyShowing) } }
        // Gate: drop everything until rulesets load (#432) — symmetric with
        // the accessibility pipeline.
        .filter {
            val ready = classifier.isReady
            if (!ready) stats.onDroppedAwaitingRules()
            ready
        }
        .map { read ->
            val event = PipelineEvent.Notification(read.raw.postTime, read.raw)
            classifier.classifyFrame(event) to read
        }
        // Gate: drop sensitive/noise observations (pledge: never store or
        // forward) — the shared content gate, symmetric with the
        // accessibility pipeline (#399).
        .filter { (classified, _) ->
            val obs = classified.observation
            val passes = passesContentGates(obs)
            if (!passes) stats.onContentGateDrop(obs.parsed)
            passes
        }
        // Gate: drop observations from disabled platforms (defense-in-depth)
        .filter { (_, read) ->
            val platform = Platform.fromPackage(read.raw.packageName)
            val allowed = platform == Platform.Unknown ||
                platform in platformPreferences.enabledPlatforms.value
            if (!allowed) stats.onDisabledPlatformDrop()
            allowed
        }
        // Dedup + Capture: known notifications dedup by identity, mixed with
        // content hash so two distinct arrivals sharing a parse-less rule's
        // constant identity aren't collapsed into one (#619); UNKNOWN by
        // content hash in a rolling seen-set (#360). `isOngoing` notifications
        // (e.g. `dash_status_ongoing`, the persistent "still dashing" status
        // heartbeat) opt OUT of content-mixing (#619 V3 precaution): it
        // reposts constantly and whether its body churns per repost (e.g. a
        // live counter) is unconfirmed against real captures — mixing there
        // could turn a benign repost into per-repost NOTIFICATION_RECEIVED
        // spam, so it keeps the old pure-identity dedup instead. This does
        // NOT affect UNKNOWN suppression, which always reads `raw.contentHash`
        // directly regardless of `isOngoing`.
        // An already-showing notification neither reads nor moves the gate (#1714): it is never relayed, so it must
        // not suppress the next live post; NotificationIntake reads each version from the active set once.
        .mapNotNull { (classified, read) ->
            val obs = classified.observation
            val raw = read.raw
            if (!read.alreadyShowing &&
                !frameGate.admit(obs, raw.contentHash, mixNotificationContent = !raw.isOngoing)
            ) {
                stats.onDuplicateSuppressed()
                return@mapNotNull null
            }
            // #1036 — post-admission parse-shortfall census, the notification twin of the
            // accessibility pipeline's. A push that reposts on a timer must not be able to
            // multiply one rotted rule into a hundred counts.
            obs.parseShortfalls.forEach { stats.onParseShortfall(it) }
            val captured = captureWriter.captureNotification(obs, raw, classified.redaction)
            skeletonPublisher.publish(captured, raw)
            captured to read.alreadyShowing
        }
        // Gate: don't forward UNKNOWN to state machine
        .filter { (obs, _) ->
            val isUnknown = obs.target == UNKNOWN_TARGET
            if (isUnknown) {
                stats.onUnknownDropped()
                Timber.v("Notification: captured but not forwarding UNKNOWN")
            }
            !isUnknown
        }
        // Gate (#1714): a notification already showing when the listener connected is recognized, never relayed. It
        // can be an old offer push; only a live post may change the lifecycle or fire an effect.
        .mapNotNull { (obs, alreadyShowing) ->
            if (alreadyShowing) {
                Timber.tag("Pipeline").d("Notification already showing: recognized %s, not relayed", obs.target)
                null
            } else {
                obs
            }
        }
        .onEach { stats.onForwarded() }
}
