package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.core.state.model.DecisionSink
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Job
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingModeResume
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.Task

/**
 * The mode arms of [PlatformRegionStepper]: the committed mode change and the session it starts or
 * graces ([applyModeTransition]), the provisional resume and the post-end hint gates that arm it
 * (#605/#1311), the lifecycle heal on an Offline-to-Online edge, and the pause-safety timeout.
 *
 * Moved out of the stepper unchanged (#1679); `stepCore` still decides when each one runs.
 */
internal fun PlatformRegionStepper.applyModeTransition(
    prev: PlatformRegion,
    newMode: Mode,
    obs: Observation,
    policy: TransitionPolicy,
    startedAt: Long = obs.timestamp,
    startEvidenceAt: Long? = null,
): PlatformRegion {
    var region = prev.copy(
        mode = newMode,
        lastObservedAt = obs.timestamp,
    )

    // Session lifecycle on mode transitions. An authoritative `session:ended`
    // is committed mode-independently in updateLifecycle (covers both the
    // before-idle and after-idle orderings), so it isn't special-cased here.
    when {
        prev.mode != Mode.Online && newMode == Mode.Online -> {
            val pend = region.pendingDestructive
            if (pend?.kind == DestructiveKind.SESSION_END && !pend.authoritative &&
                region.session != null
            ) {
                // Grace active + the same session is still present → a genuine
                // resume (a transient offline flash). A real new-dash start
                // would already have committed the end in step() (startingSession).
                // An AUTHORITATIVE pending (armed by the dash summary, #431, or by a
                // stale shift's offline screen, #1698) is
                // deliberately NOT cancelled here: a post-summary online flash
                // must not resurrect a really-ended session. Only a task-flow
                // observation cancels it (updateTaskLifecycle).
                region = region.copy(
                    pendingDestructive = null,
                    // #1347: a grace armed out of a pause ends that pause here.
                    lastResumedAt = if (pend.fromPause) startedAt else region.lastResumedAt,
                )
            } else if (region.session == null) {
                // No session — start a fresh one.
                // #1029: a running-total read parked before this dash existed
                // describes the previous one — never settle it against this session.
                region = SessionPaySettleGate.sessionBoundary(region.copy(
                    session = Session(
                        sessionId = mintId("session", region, obs, timestamp = startedAt),
                        startedAt = startedAt,
                    ),
                    mintCounter = region.mintCounter + 1,
                    // #1698: the new shift measures from its own evidence (a timer start's qualifying screen).
                    lastOnlineEvidenceAt = startEvidenceAt,
                    lastResumedAt = null, // #1347: a new shift's start anchors its wait
                ))
            }
            // #1347: a pause ending is a wait edge. `startedAt` is the graced resume's first hint.
            if (prev.mode == Mode.Paused && prev.session != null) {
                region = region.copy(lastResumedAt = startedAt)
            }
        }
        prev.mode != Mode.Offline && newMode == Mode.Offline -> {
            // Offline — arm a provisional dash-end, keeping the session alive until it's
            // confirmed or cancelled (one armer with the end-shift tap, #1668; it absorbs a
            // standing retire, #1078). Authoritative after a stale silence (#1698).
            region = StaleShiftEnd.armAtOfflineEdge(prev, region, obs, policy)
            // #1347: carry the pause across the grace, so a resume inside it still ends the pause.
            val end = region.pendingDestructive
            if (prev.mode == Mode.Paused && end?.kind == DestructiveKind.SESSION_END) {
                region = region.copy(pendingDestructive = end.copy(fromPause = true))
            }
        }
    }

    // #1054 round 4: the pause-safety DEADLINE rides the same edge both ways — stamped from
    // the platform's reported countdown plus this platform's buffer, cleared on the way out —
    // and `EffectMap.diffPauseSafetyTimer` turns each into the arm/cancel that used to be
    // hand-built at three sites in `diffMode`. Here for the same reason the park's re-base is:
    // this is the single site that moves `mode`.
    if (prev.mode != Mode.Paused && newMode == Mode.Paused) {
        val remaining = ((obs as? Observation.FlowObservation)?.parsed
            as? ParsedFields.PausedFields)?.remainingMillis ?: 0L
        val (withId, safety) = region.pauseSafetyWindow(
            deadline = obs.timestamp + remaining + policy.pauseTimeoutBufferMs(region.platform),
        )
        region = withId.copy(pauseSafety = safety)
    }
    // Both resume origins resolve on a committed mode change, including authoritative flows
    // that bypass the grace (#1311). A pending must never outlive that transition.
    if (prev.mode != newMode) {
        region = region.copy(
            pauseSafety = if (prev.mode == Mode.Paused) null else region.pauseSafety,
            pendingModeResume = null,
        )
    }

    region = SessionPaySettleGate.modeChanged(region, prev.mode, obs.timestamp, policy)

    return region
}

/** One armer for Paused resumes (#605) and post-end hint-only starts (#1311). */
internal fun PlatformRegionStepper.armModeResume(
    region: PlatformRegion,
    obs: Observation,
    policy: TransitionPolicy,
): PlatformRegion {
    val existing = region.pendingModeResume
    val idleFields = if (region.mode == Mode.Offline) {
        ((obs as? Observation.FlowObservation)?.parsed as? ParsedFields.IdleFields)
            ?: existing?.idleFields
    } else null
    val since = existing?.since ?: obs.timestamp
    val deadline = since + policy.pauseResumeGraceMs(region.platform)
    val evidenceAt = if (region.mode == Mode.Offline) {
        listOfNotNull(existing?.evidenceAt, StaleShiftEnd.onlineEvidenceAt(obs, policy)).maxOrNull()
    } else null
    // #1054: keep both the original since and wake identity while the deadline stands.
    val (withId, resume) = region.modeResumeWindow(existing) { wakeId ->
        PendingModeResume(
            since = since, deadline = deadline, wakeId = wakeId, idleFields = idleFields, evidenceAt = evidenceAt,
        )
    }
    return withId.copy(lastObservedAt = obs.timestamp, pendingModeResume = resume)
}

/** Commit either resume origin; a new session starts at the first hint, not the wake (#1311). */
internal fun PlatformRegionStepper.commitModeResume(
    sink: DecisionSink,
    region: PlatformRegion,
    obs: Observation,
    policy: TransitionPolicy,
): PlatformRegion {
    val pending = region.pendingModeResume
    val resumed = applyModeTransition(
        region, Mode.Online, obs, policy,
        startedAt = pending?.since ?: obs.timestamp,
        startEvidenceAt = pending?.evidenceAt,
    )
    return pending?.idleFields?.let {
        updateSessionFields(sink, resumed, obs, Flow.Idle, policy, it)
    } ?: resumed
}

/**
 * When the app comes Online from Offline (e.g., launched mid-pickup),
 * synthesize missing lifecycle entities so the state is consistent.
 */
internal fun PlatformRegionStepper.healActiveLifecycle(region: PlatformRegion, obs: Observation): PlatformRegion {
    val flowObs = obs as? Observation.FlowObservation ?: return region
    val flow = flowObs.flow ?: return region

    // If we're healing into an active task flow but have no active job/task,
    // synthesize them with recovered=true
    // #1119 S2: with offers waiting in the pool, the job lifecycle's work edge decides (link, tie, hold, bare).
    if (flow.isTaskFlow() && region.activeJob == null && region.offerPool.isEmpty()) {
        val taskPhase = flow.toTaskPhase() ?: return region
        val parsed = flowObs.parsed
        val storeName = (parsed as? ParsedFields.TaskFields)?.storeName

        val jobId = mintId("job", region, obs)
        val taskId = mintId("task", region, obs, offset = 1)

        return region.copy(
            activeJob = Job(
                jobId = jobId,
                offerStoreHint = listOfNotNull(storeName),
                parentOfferHash = null, // unknown — healed
                startedAt = obs.timestamp,
            ),
            activeTask = Task(
                taskId = taskId,
                jobId = jobId,
                phase = taskPhase,
                storeName = storeName,
                startedAt = obs.timestamp,
                recovered = true,
            ),
            mintCounter = region.mintCounter + 2,
        )
    }

    return region
}

internal fun PlatformRegionStepper.handleTimeout(
    prev: PlatformRegion,
    obs: Observation.Timeout,
    policy: TransitionPolicy,
): PlatformRegion {
    return when (obs.type) {
        TimeoutType.SESSION_PAUSED_SAFETY -> {
            // Pause timer expired — transition to offline via applyModeTransition
            // so it gets grace treatment.
            //
            // #1054 round 4: identity-gated like the graces. The deadline is state now, so a
            // re-pause arms a new one while an old coroutine may still be in flight — and a
            // stale fire carries the PREVIOUS pause's deadline, so it must not end this one.
            // A payload-less fire is honoured only by the legacy rule in [safetyFireIsAuthoritative]
            // (no net in state, or landing at/after the reconstructed one — see #1083 for the
            // rollback residual); otherwise it matches nothing and the pause waits.
            if (prev.mode == Mode.Paused && safetyFireIsAuthoritative(prev, obs)) {
                applyModeTransition(prev, Mode.Offline, obs, policy)
            } else prev
        }
        else -> prev // Automation timeouts handled by EffectMap
    }
}

private fun postEndAnchor(region: PlatformRegion): Long? =
    listOfNotNull(
        region.lastSessionEndedAt,
        region.pendingDestructive?.takeIf {
            it.kind == DestructiveKind.SESSION_END && it.authoritative
        }?.since,
    ).maxOrNull()

internal fun PlatformRegionStepper.withinPostEndWindow(
    region: PlatformRegion,
    obs: Observation,
    policy: TransitionPolicy,
): Boolean = postEndAnchor(region)?.let {
    obs.timestamp - it <= policy.postEndHintGraceWindowMs(region.platform)
} == true

internal fun isHintOnly(flowObs: Observation.FlowObservation, policy: TransitionPolicy): Boolean =
    policy.resolveMode(flowObs.flow, null) == null
