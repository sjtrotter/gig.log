package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.domain.model.chat.ChatLineKind
import cloud.trotter.log.gig.domain.model.chat.ChatPersona
import cloud.trotter.log.gig.domain.model.event.AppEventType
import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionPausedPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartPayload
import cloud.trotter.log.gig.domain.model.event.payload.SessionStartSource
import cloud.trotter.log.gig.domain.model.event.payload.SessionStopPayload
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.pipeline.TransitionTrigger
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.state.PendingWake
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.wake
import timber.log.Timber

/**
 * #240 — the mode/session lifecycle effect diffs, extracted from [EffectMap] (past the #237
 * ceiling once the #438 B-series grew it to ~1450 lines). `internal` extensions on [EffectMap]
 * (mirroring the [OfferEffects]/[JobAcceptFlow] precedent) so they keep direct access to
 * [EffectMap.logEffect], [EffectMap.triggerOverrideEffects], and [EffectMap.graceConfig] — all
 * widened `private` → `internal` for this split, same as the earlier extractions. Pure move: no
 * behavior change. [diffGraceTimer], [diffModeResumeTimer], [diffSessionPaySettleTimer] and
 * [diffPauseSafetyTimer] — all four now one-liners over the shared [diffDeadlineTimer] body (#1029
 * D4, #1054 round 4) — house here (not a
 * separate file) because all three are grace/settle TIMER arming for the mode/session
 * lifecycle above them — [diffGraceTimer]
 * generically watches [cloud.trotter.log.gig.domain.state.PlatformRegion.pendingDestructive]
 * (session-end AND task-retire share the one mechanism), but it is called immediately after
 * [diffMode] in [EffectMap.diffPlatformRegion] and is small enough that a fourth file would be
 * more indirection than the ~90 combined lines warrant.
 * Graced `DASH_START` uses the session's `startedAt` as `occurredAt` (#732/#1311); sequenceId orders
 * append operations even when this domain timestamp lags the committing observation.
 * Earnings nullability now says never-parsed (#1041); the early-offline `takeIf` still preserves
 * #1030's summary-vs-early-offline rule, where even a parsed zero is not a report.
 */
internal fun EffectMap.diffMode(
    prev: PlatformRegion,
    next: PlatformRegion,
    obs: Observation,
): List<AppEffect> {
    val prevSession = prev.session
    val nextSession = next.session
    val sessionId = nextSession?.sessionId ?: prevSession?.sessionId
    // Finalize when the session actually ENDS (goes null, or is replaced by a
    // different sessionId) — NOT on the bare offline mode-flip. A graced
    // (maybe-transient) offline keeps the session alive, so a summary that
    // arrives after the idle/offline screen still attributes to it; a real
    // end (summary either ordering, grace expiry, or a fresh dash replacing
    // the old one) identifies the ended session.
    val endedSession = prevSession?.takeIf {
        nextSession == null || nextSession.sessionId != it.sessionId
    }
    val startedSession = nextSession?.takeIf { it.sessionId != prevSession?.sessionId }
    if (prev.mode == next.mode && endedSession == null && startedSession == null) return emptyList()

    return buildList {
        if (endedSession != null) {
            val endedSessionId = endedSession.sessionId
            val manualEnd = ManualShiftEnd.isCommand(obs)
            // A rule-defined MODE_TO_OFFLINE override (only on an actual mode
            // flip to offline) replaces the default finalize, as before.
            val offlineOverride =
                if (!manualEnd && prev.mode != Mode.Offline && next.mode == Mode.Offline) {
                    triggerOverrideEffects(obs, TransitionTrigger.MODE_TO_OFFLINE)
                } else {
                    null
                }
            if (manualEnd) {
                // #1533 D2: the dasher's end wins over a pending summary or early-offline end. The
                // reducer's clamped instant is lastSessionEndedAt; a manual end is never a platform report.
                add(
                    logEffect(
                        endedSessionId,
                        AppEventType.DASH_STOP,
                        obs.timestamp,
                        SessionStopPayload(
                            sessionId = endedSessionId,
                            endedAt = next.lastSessionEndedAt ?: obs.timestamp,
                            source = SessionEndSource.MANUAL,
                            totalEarnings = null,
                            platform = prev.platform.name,
                        ),
                    ),
                )
                add(
                    AppEffect.UpdateBubble(
                        "Shift ended by hand.", ChatPersona.Dispatcher, sessionId = endedSessionId,
                        kind = ChatLineKind.SESSION_SUMMARY,
                    )
                )
                add(AppEffect.EndSession(prev.platform.name, sessionId = endedSessionId))
            } else if (offlineOverride != null) {
                addAll(offlineOverride)
            } else {
                // Summary fields: from the committing observation when it IS
                // the summary, else from the grace pending that stashed them
                // at arm time (#431) — deferred commits (GRACE_COMMIT timer,
                // lazy expiry) keep full payload fidelity. endedAt = when the
                // destructive signal appeared, not when we got around to
                // believing it.
                val pend = prev.pendingDestructive
                    ?.takeIf { it.kind == DestructiveKind.SESSION_END }
                val endParsed = ((obs as? Observation.FlowObservation)?.parsed
                    as? ParsedFields.SessionEndedFields)
                    ?: pend?.endFields
                val endedAt = pend?.since ?: obs.timestamp
                if (endParsed != null) {
                    // #1030: a MISSED total is null now, so the bubble states the end without
                    // quoting a figure rather than rendering a fabricated "$0.00".
                    val earnings = endParsed.totalEarnings?.let { Formats.money(it) }
                    add(
                        logEffect(
                            endedSessionId,
                            AppEventType.DASH_STOP,
                            obs.timestamp,
                            SessionStopPayload(
                                sessionId = endedSessionId,
                                endedAt = endedAt,
                                source = SessionEndSource.SUMMARY_SCREEN,
                                totalEarnings = endParsed.totalEarnings,
                                sessionDurationMillis = endParsed.sessionDurationMillis,
                                offersAccepted = endParsed.offersAccepted,
                                offersTotal = endParsed.offersTotal,
                                weeklyEarnings = endParsed.weeklyEarnings,
                                platform = prev.platform.name, // #314 capture-gap: harden the log
                            ),
                        ),
                    )
                    // #438 B5: StopOdometer now emits from diffCrossPlatform on the
                    // activeSessionCount 1→0 crossing (this session end is that crossing when
                    // it's the last live session), so one platform ending can't kill GPS under
                    // another still-live dash.
                    add(
                        AppEffect.UpdateBubble(
                            earnings?.let { "Shift ended. Earned $it" } ?: "Shift ended.",
                            ChatPersona.Dispatcher,
                            sessionId = endedSessionId,
                            kind = ChatLineKind.SESSION_SUMMARY,
                        )
                    )
                    // #606: no CaptureScreenshot here — the dash_summary
                    // rule effect (doordash.json) already owns the
                    // DashSummary screenshot (deduped + throttled, fires
                    // on recognition). This commit-side add had a null
                    // effectKey, bypassing both effects_fired and the
                    // throttle, so a session end double-fired the shot
                    // ~2.5s apart (the AUTHORITATIVE_GRACE_MS window).
                } else {
                    add(
                        logEffect(
                            endedSessionId,
                            AppEventType.DASH_STOP,
                            obs.timestamp,
                            SessionStopPayload(
                                sessionId = endedSessionId,
                                endedAt = endedAt,
                                source = SessionEndSource.EARLY_OFFLINE,
                                // #1041: the nullable type now says never-parsed. The takeIf keeps
                                // #1030's summary-vs-early-offline rule: even a parsed zero on this
                                // path is not a report. Owner: `RecordFolds.reportedEarningsOf`.
                                totalEarnings = endedSession.runningEarnings?.takeIf { it > 0.0 },
                                platform = prev.platform.name, // #314 capture-gap: harden the log
                            ),
                        ),
                    )
                    // #438 B5: StopOdometer arbitrated at the cross-platform tier (see above).
                }
                add(AppEffect.EndSession(prev.platform.name, sessionId = endedSessionId))
            }
        }

        // Session identities can change even when both modes are Online. Finish A before starting B.
        // Keep rule overrides scoped to their actual mode edge, as before.
        val onlineOverride = if (prev.mode != Mode.Online && next.mode == Mode.Online) {
            triggerOverrideEffects(obs, TransitionTrigger.MODE_TO_ONLINE)
        } else {
            null
        }
        if (startedSession != null && onlineOverride == null) {
            val payload = SessionStartPayload(
                sessionId = startedSession.sessionId,
                platform = next.platform.name,
                startedAt = startedSession.startedAt,
                // #715: this used to branch on `lastTransitionKind == Unexpected` to
                // distinguish a crash-recovery start from a normal one, but that kind
                // was unreachable (no ruleset ever declared `outcomes`) — the branch
                // always evaluated to INTERACTION. Struck along with the rest of the
                // dormant Expected/Unexpected classification machinery.
                source = SessionStartSource.INTERACTION,
                startScreen = "WaitingForOffer",
            )
            add(logEffect(startedSession.sessionId, AppEventType.DASH_START, startedSession.startedAt, payload))
            // #438 B5: StartOdometer now emits from diffCrossPlatform on the
            // activeSessionCount 0→1 crossing, so a SECOND concurrent session starting
            // does NOT re-fire Start (which would zero the first's accrued miles). The
            // per-session anchor rides StartSession (odometerRepository.startSessionTracking).
            add(AppEffect.StartSession(startedSession.sessionId, next.platform.name))
        }

        when {
            // Mode-only resume: offline/paused → online
            prev.mode != Mode.Online && next.mode == Mode.Online -> {
                val sameSession = nextSession != null && prevSession?.sessionId == nextSession.sessionId
                if (onlineOverride != null) {
                    addAll(onlineOverride)
                } else if (nextSession != null && sameSession) {
                    // Grace resume — same session, no start effects needed
                    Timber.d("Session grace resume: ${nextSession.sessionId}")
                    add(AppEffect.UpdateBubble("Shift resumed", sessionId = nextSession.sessionId))
                }
                // #1056: a surviving session's park is re-based unconfirmed on this edge, and the
                // unchanged screen behind a timer-confirmed resume is never admitted again on its own.
                // Outside the override: a rule may replace the chat line, not the settle gate's evidence.
                // A fresh session needs none, since its start clears every park.
                // `after` is the instant `SessionPaySettleGate.modeChanged` re-bases the park to.
                if (sameSession) add(AppEffect.ReadmitScreen(next.platform, after = obs.timestamp))

                // #1054 round 4: the SESSION_PAUSED_SAFETY cancel is no longer hand-built here —
                // `PlatformRegion.pauseSafety` clears on the way out of Paused and
                // [diffPauseSafetyTimer] emits the cancel off that, like every other region timer.
                // Only the rule-declared override remains a per-site decision.
                if (prev.mode == Mode.Paused) {
                    triggerOverrideEffects(obs, TransitionTrigger.RESUME_FROM_PAUSE)?.let(::addAll)
                }
            }

            // Going offline. Session finalize (and any MODE_TO_OFFLINE
            // override) is handled by the `endedSession` block above, which
            // defers while a grace window keeps the session alive. Only the
            // pause-safety-timer cancel remains here.
            prev.mode != Mode.Offline && next.mode == Mode.Offline -> {
                // #1054 round 4: as above — the cancel rides `pauseSafety` clearing.
                if (prev.mode == Mode.Paused) {
                    triggerOverrideEffects(obs, TransitionTrigger.RESUME_FROM_PAUSE)?.let(::addAll)
                }
            }

            // Pause: online → paused
            prev.mode == Mode.Online && next.mode == Mode.Paused -> {
                val modeOverride = triggerOverrideEffects(obs, TransitionTrigger.MODE_TO_PAUSED)
                if (modeOverride != null) {
                    addAll(modeOverride)
                } else {
                    val flowObs = obs as? Observation.FlowObservation
                    val pausedFields = flowObs?.parsed as? ParsedFields.PausedFields

                    val pausePayload = SessionPausedPayload(
                        sessionId = sessionId,
                        pausedAt = obs.timestamp,
                        remainingText = pausedFields?.remainingText,
                        remainingMillis = pausedFields?.remainingMillis,
                        platform = next.platform.name, // #314 capture-gap: harden the log
                    )
                    add(logEffect(sessionId, AppEventType.DASH_PAUSED, obs.timestamp, pausePayload))
                    // #1054 round 4: the timer itself is armed by [diffPauseSafetyTimer] off
                    // `PlatformRegion.pauseSafety`, which the stepper set on this same
                    // transition. It used to be hand-built here, which is exactly why it could
                    // not survive a restore: the deadline existed only inside the engine's timer
                    // map, so a process death left a paused dash with nothing to end it.
                    add(AppEffect.UpdateBubble("Shift paused", sessionId = sessionId))
                }
            }
        }
    }
}

/**
 * Schedule/cancel the wake-up timer for a [PendingDestructive] grace
 * window (#431). Before this, grace commits were only LAZY — they waited
 * for the next observation, so a session could stay alive in state for
 * hours after going offline with the app backgrounded. The timer routes
 * back to this region (platform-scoped, #342); the stepper's lazy expiry
 * performs the actual commit when the timeout observation arrives.
 * A commit (pending → null with the destructive applied) also lands in
 * the cancel branch — harmless, the timer has already fired or no-ops.
 *
 * #1054: this timer is not merely punctual either. The case it was built for — offline with the
 * app backgrounded — is exactly the case where no ordinary frame is coming to re-drive the lazy
 * expiry, so a fire the expiry failed to recognise stranded the session-end for hours. Its arm
 * carries a [ObservationPayload.GraceWake] identity so that can no longer happen.
 */
internal fun EffectMap.diffGraceTimer(
    prev: PlatformRegion,
    next: PlatformRegion,
    obs: Observation,
): List<AppEffect> = diffDeadlineTimer(
    prev = prev.pendingDestructive?.wake,
    next = next.pendingDestructive?.wake,
    type = TimeoutType.GRACE_COMMIT,
    platform = next.platform,
    obs = obs,
)

/**
 * The ONE arm/cancel shape every region timer shares (#1029 D4, widened to the pause-safety net by
 * #1054 round 4). Each deadline-bearing pending on [PlatformRegion] expresses its wake identically —
 * schedule when the pending's GENERATION changes, cancel when the pending clears — so the diffs
 * below differ only in which field they read and which [TimeoutType] they key. Keeping one body
 * means a fix cannot land on three of four.
 *
 * Arming on the id rather than on the deadline (#1054 round 5) subsumes "the deadline moved", since
 * a moved deadline mints a new id by construction, and it also covers the case a deadline
 * comparison cannot see: a REPLACEMENT pending that happens to carry the same deadline as the one
 * it replaced. Under round 4 that emitted nothing, leaving the superseded arm live to commit the
 * replacement.
 *
 * A commit lands in the cancel branch too — harmless, the timer has already fired or no-ops.
 *
 * **Every arm carries its own identity** ([ObservationPayload.GraceWake] with the deadline it was
 * armed for) **and that deadline as an absolute instant** ([AppEffect.ScheduleTimeout.deadlineMs]).
 * The two do different jobs and both are load-bearing:
 *
 * - The **payload** is what the lazy expiry matches on. A fire carrying the pending's CURRENT
 *   generation lapses it whenever it arrives, so the expiry never has to reason about the fire's
 *   own wall-clock stamp — which is armed as `deadline - obs.timestamp` and lands ON the deadline
 *   ordinarily, BEFORE it after an NTP step-back. And a fire from a REPLACED pending carries the
 *   OLD generation, so it is inert by construction. That is why there is no early-wake re-arm
 *   branch here any more: nothing needs re-arming, because nothing gets lost.
 * - The **`deadlineMs`** is what the engine waits on. A stepper deadline IS a wall-clock instant
 *   (`obs.timestamp` is stamped from `System.currentTimeMillis()` at capture), so handing it over
 *   makes a tail-REPLAYED arm land on time instead of a full window late — the timer is armed
 *   against a replayed frame's timestamp, but waited out against the real clock. (The
 *   `OFFER_EXPIRY` and `SETTLE_UI` arms carry it too since #1076; neither is replayed: the offer's is
 *   re-armed by recovery, and a settle arm cannot be rebuilt from the journal.)
 */
internal fun EffectMap.diffDeadlineTimer(
    prev: PendingWake?,
    next: PendingWake?,
    type: TimeoutType,
    platform: Platform,
    obs: Observation,
): List<AppEffect> {
    fun schedule(wake: PendingWake) = listOf(
        AppEffect.ScheduleTimeout(
            durationMs = (wake.deadline - obs.timestamp).coerceAtLeast(1L),
            type = type,
            platform = platform,
            payload = ObservationPayload.GraceWake(wake.wakeId.value),
            deadlineMs = wake.deadline,
        ),
    )
    return when {
        next != null && prev?.wakeId != next.wakeId -> schedule(next)
        prev != null && next == null -> listOf(AppEffect.CancelTimeout(type, platform))
        else -> emptyList()
    }
}

/**
 * Schedule/cancel the pause-safety net (#1054 round 4) — the
 * [PlatformRegion.pauseSafety] mirror of the other three.
 *
 * This timer used to be hand-built at the Online→Paused site in [diffMode], with its two cancels
 * hand-built at the exits, and its deadline living ONLY inside `SideEffectEngine`'s in-memory timer
 * map. That is precisely why a paused dash could not survive a process death: nothing in state
 * described the countdown, so nothing could re-arm it, and a pocketed phone whose platform countdown
 * ended left the session live indefinitely — the next morning's dash then RESUMED it. Moving the
 * deadline into the region makes the net a first-class pending like the graces, re-armable by
 * `AppState.pendingDeadlineTimers()`, and collapses three hand-built sites into this one diff.
 */
internal fun EffectMap.diffPauseSafetyTimer(
    prev: PlatformRegion,
    next: PlatformRegion,
    obs: Observation,
): List<AppEffect> = diffDeadlineTimer(
    prev = prev.pauseSafety,
    next = next.pauseSafety,
    type = TimeoutType.SESSION_PAUSED_SAFETY,
    platform = next.platform,
    obs = obs,
)

/** Schedule the separate resume wake for Paused resumes or Offline starts; cancel on Paused/Offline
 * evidence (including a contradicting frame at lapse) or a committed resume (#605/#1311). */
internal fun EffectMap.diffModeResumeTimer(
    prev: PlatformRegion,
    next: PlatformRegion,
    obs: Observation,
): List<AppEffect> = diffDeadlineTimer(
    prev = prev.pendingModeResume?.wake,
    next = next.pendingModeResume?.wake,
    type = TimeoutType.MODE_RESUME_COMMIT,
    platform = next.platform,
    obs = obs,
)

/**
 * Schedule/cancel the wake-up timer for a parked dash running-total read (#1029) — the
 * [PlatformRegion.pendingSessionPay] mirror of [diffModeResumeTimer]. A SEPARATE
 * [TimeoutType.SESSION_PAY_SETTLE] for the same reason that one is separate: the park shares the
 * platform region with the destructive and resume graces, so a reused type's (type, platform)
 * timer key (#438 item 1) would cross-cancel a live one.
 *
 * This timer is LOAD-BEARING, not merely punctual — it is the only observation a settled park will
 * ever get (see [PlatformRegion.pendingSessionPay]), which is why the early-wake re-arm was built
 * here first (#1029 S5). #1054 round 4 deleted that branch outright: an arm now carries the deadline
 * it was armed for, so its fire is recognised whenever it lands and a superseded one is inert.
 *
 * Arm (or a re-arm with a new deadline — a different read replaced the park) schedules; the park
 * clearing (wheel at rest, a superseding direct write, leaving the read's surface, session
 * start/end, or the commit itself) cancels.
 */
internal fun EffectMap.diffSessionPaySettleTimer(
    prev: PlatformRegion,
    next: PlatformRegion,
    obs: Observation,
): List<AppEffect> = diffDeadlineTimer(
    prev = prev.pendingSessionPay?.wake,
    next = next.pendingSessionPay?.wake,
    type = TimeoutType.SESSION_PAY_SETTLE,
    platform = next.platform,
    obs = obs,
)
