package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.di.DefaultDispatcher
import cloud.trotter.log.gig.domain.di.IoDispatcher
import cloud.trotter.log.gig.domain.model.state.StateEvent
import cloud.trotter.log.gig.domain.model.state.TimeoutEvent
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.core.pipeline.PipelineV2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class StateManagerV2 @Inject constructor(
    private val pipeline: PipelineV2,
    private val engine: EffectExecutor,
    private val stateMachine: StateMachine,
    private val journal: ObservationJournal,
    private val snapshots: SnapshotStore,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    /**
     * The live boundary's clock (#1271 seam): the journal-prune cutoff and the recovery hygiene's
     * `nowMs`. Production binds the system clock — exactly the `System.currentTimeMillis()` these
     * read before; the end-to-end harness binds a virtual one.
     */
    private val clock: Clock = Clock.systemUTC(),
) {

    private val scope = CoroutineScope(defaultDispatcher + SupervisorJob())

    /**
     * Cancel this manager's coroutines — the event loop, the journal writer, snapshot writes (#1271).
     * The process-lifetime singleton never calls it; a test that builds a manager per case does, so
     * nothing it launched outlives the case.
     */
    fun close() {
        scope.cancel()
    }

    // UI input stream (clicks, debug buttons)
    private val uiInputChannel = Channel<StateEvent>(Channel.UNLIMITED)

    private val _state = MutableStateFlow(AppState())
    val state = _state.asStateFlow()

    /**
     * #438 B5 (item 9): armed by [restoreState] when a snapshot restore recovered a NON-fresh
     * state; consumed on the first LIVE observation to reconcile the odometer. Odometer effects are
     * recovery-suppressed externals ([SideEffectEngine] `isExternalEffect`), so after a crash GPS is
     * dead — and a level-*crossing* Resume won't re-fire (the level is already "moving" at restore →
     * no crossing → GPS stays dead until a full pause→resume cycle, losing IRS miles for the whole
     * post-crash leg). The reconciliation re-establishes tracking for a still-live session directly,
     * at the edge (never inside a pure reducer).
     */
    private var recoveryReconcilePending = false

    /**
     * #1052 round 4: the recovery checkpoint that has not landed yet — the CLEANED recovered state
     * — and every LIVE observation retries it until it does.
     *
     * [checkpointRecovery] writes the park-hygiene-cleaned state as the next replay base, retries
     * once, and then reports at ERROR — but reporting is not repairing. Two failed inserts leave
     * the PRE-hygiene snapshot on disk as the replay base while the journal keeps growing, so the
     * next restart replays the pre-crash park over a tail that now contains a frame past its
     * deadline and commits a mid-spin figure: exactly the hole round 2 opened the checkpoint to
     * close, reopened by a transient DB failure at the one moment it matters.
     *
     * The retry costs nothing and is bounded by its own success. The journal and the snapshot live
     * in the SAME database, so a journal append that persists is direct evidence that the
     * checkpoint can land too; retrying it on the live path is therefore not hope, it is following
     * the write that just worked. Cleared on the first successful write, and simply left standing
     * on a failure — one DEBUG line per attempt at most, never an ERROR per frame.
     *
     * **The retry re-writes the recovered state at ITS OWN version** (#1271 scenario 4), not the
     * live observation's: snapshot rows REPLACE by version, so it overwrites exactly the pre-hygiene
     * row, and the live journal after it replays on top at the next restart. It is written
     * synchronously, because the stale row is what a crash would restore; and it may be, because
     * every effect that state covers was drained before [finishRestore] built it — so this write,
     * unlike a snapshot of the live step, can never get ahead of its effects.
     */
    private var pendingRecoveryCheckpoint: AppState? = null

    fun initialize() {
        Timber.tag("StateMachine").i("Initializing V2 State Machine (multi-region)...")
        journal.start(scope, ioDispatcher)
        scope.launch {
            // Collect BEFORE restoring (#352): the pipeline flows are hot and don't
            // replay, so events arriving during recovery used to be silently lost.
            // They buffer here and process — in arrival order — once restore is done.
            val buffer = Channel<StateEvent>(Channel.UNLIMITED)
            // #1054 round 4: launching the collector is not the same as it being SUBSCRIBED.
            // `SideEffectEngine._events` is a `MutableSharedFlow(replay = 0)`, so anything emitted
            // before the merge actually subscribes goes to zero collectors and is DROPPED —
            // silently, with no log line and invisible to a recording executor. The recovery
            // re-arm is exactly the emitter at risk: a grace whose window already elapsed fires at
            // the 1 ms floor, and if `restoreState` does not happen to suspend long enough on the
            // DAOs the fire races the subscription and the grace is stranded again, which is the
            // whole bug this issue exists to close. So wait for it.
            // The engine's flow is the one at risk: `rearmRecoveredTimers` emits into it and a
            // fire can come straight back. `onSubscription` runs once THIS collector is registered
            // with that `SharedFlow` — the real guarantee, since a launched coroutine is not yet a
            // subscribed one — and awaiting it costs nothing: the merge subscribes on its first
            // dispatch.
            val collectorReady = CompletableDeferred<Unit>()
            scope.launch {
                merge(
                    pipeline.events,
                    engine.events.onSubscription { collectorReady.complete(Unit) },
                    uiInputChannel.receiveAsFlow(),
                ).collect { buffer.send(it) }
            }
            collectorReady.await()

            restoreState()

            for (stateEvent in buffer) {
                Timber.tag("StateMachine").d("PROCESSING: %s", stateEvent::class.simpleName)
                processEvent(stateEvent)
            }
        }
    }

    fun dispatch(stateEvent: StateEvent) {
        uiInputChannel.trySend(stateEvent)
    }

    private suspend fun processEvent(stateEvent: StateEvent) {
        val obs = toObservation(stateEvent) ?: return

        val currentState = _state.value

        // #438 B5: on the FIRST live observation after a crash recovery, re-establish the odometer
        // for a still-live session (recovery suppressed the Start/Resume that normally would run).
        // Emitted at the edge, keyed off the restored (pre-step) state, BEFORE the obs steps — the
        // effects are idempotent (startTracking/stopTracking no-op if already in that state), so any
        // crossing the incoming obs itself produces is harmless on top.
        if (recoveryReconcilePending) {
            recoveryReconcilePending = false
            reconcileOdometerAfterRecovery(currentState)
        }

        val transition = stateMachine.step(currentState, obs)

        // Update state. `correlationVersion` increments unconditionally in
        // StateMachine.step (#439) — newState is NEVER structurally equal to
        // currentState, so the old `!=` guard here was always true; removed.
        _state.value = transition.newState

        // #1052 round 4: a recovery checkpoint that never landed is retried on every live
        // observation until it does — the recovered state at its own version, synchronously (see
        // [pendingRecoveryCheckpoint]), and BEFORE this observation is journalled: a live row that
        // reached disk while the pre-hygiene snapshot still stood would replay over it (the stale
        // park committed by a frame past its deadline). Cheap by construction: null on every
        // normal recovery and whenever nothing was recovered at all.
        pendingRecoveryCheckpoint?.let { recovered ->
            val landed = snapshots.checkpoint(recovered)
            if (landed) pendingRecoveryCheckpoint = null
            Timber.tag("StateMachine").d(
                "Recovery checkpoint retry at cv=%d: %s",
                recovered.correlationVersion,
                if (landed) "landed" else "still pending",
            )
        }

        // Persist observation to the append-only log (ordered single writer, #352)
        journal.append(obs, transition.newState)


        // Low-cadence journal pruning (#364): the observation log grew
        // unbounded — pruneOlderThan had zero callers. Retention comfortably
        // exceeds snapshot retention, so replay-since-snapshot stays intact.
        if (transition.newState.correlationVersion % JOURNAL_PRUNE_EVERY == 0L) {
            scope.launch(ioDispatcher) {
                journal.pruneOlderThan(clock.millis() - JOURNAL_RETENTION_MS)
            }
        }

        // Emit effects — the engine serializes execution in this order (#351).
        transition.effects.forEach { effect ->
            engine.process(effect, correlationVersion = transition.newState.correlationVersion)
        }

        // Periodic + major-transition snapshots queue BEHIND the effects just emitted (#1271
        // scenario 4): recovery replays only the journal after the latest snapshot, so a snapshot
        // of this step that landed before this step's `LogEvent`s ran would make them unreachable
        // to a process death in between. `EffectExecutor.afterProcessed` states the rule.
        val newState = transition.newState
        if (snapshots.shouldSnapshot(currentState, newState)) {
            engine.afterProcessed { snapshots.snapshot(newState) }
        }
    }

    /**
     * #438 B5: reconcile the odometer to the [restored] state after a crash. If any session is live
     * (`activeSessionCount > 0`), re-emit [AppEffect.StartOdometer] (re-establishes GPS tracking +
     * the ongoing notification; the per-session anchor persisted across the crash, so no reset), and
     * — if EVERY live region is parked ([OdometerArbiter.allLiveStationary]) — a [AppEffect.PauseOdometer]
     * so GPS matches the restored "stationary at a drop" level. A moving restore leaves GPS running.
     * Emitted on the LIVE path (`recovering = false`), so it actually fires (recovery suppresses it).
     */
    private fun reconcileOdometerAfterRecovery(restored: AppState) {
        val effects = OdometerArbiter.recoveryReconciliation(restored)
        if (effects.isEmpty()) return
        Timber.tag("StateMachine").i("Recovery odometer reconciliation: %s", effects.map { it::class.simpleName })
        effects.forEach { engine.process(it, correlationVersion = restored.correlationVersion) }
    }

    companion object {
        /** Prune the observation journal every N accepted observations. */
        private const val JOURNAL_PRUNE_EVERY = 500L

        /** Keep observations for 48h — 2× snapshot retention (#364). */
        private const val JOURNAL_RETENTION_MS = 48 * 60 * 60 * 1000L
    }

    // ── Crash Recovery ──────────────────────────────────────────────────

    private suspend fun restoreState() {
        try {
            val restored = snapshots.restoreLatest()
            if (restored == null) {
                // #1119 S2: an old journal with no usable snapshot (none written, or one that no longer decodes)
                // must not be replayed by a later restart either: start fresh ABOVE it and make that durable.
                val journalled = journal.latestVersion()
                if (journalled != null) {
                    Timber.tag("StateMachine").i("No usable snapshot — starting fresh above the journal at cv=%d", journalled)
                    finishRestore(AppState(correlationVersion = journalled, stateSchema = AppState.STATE_SCHEMA))
                    return
                }
                Timber.tag("StateMachine").i("No usable snapshot — starting fresh")
                _state.value = AppState()
                return
            }

            // Both exits below end in `recoveryHygiene(nowMs)` → [finishRestore]: stale EVIDENCE —
            // the #1029 parked running-total read and the #605 graced resume — is dropped, while the
            // destructive grace (a decision in flight) is kept, re-based to serve its REMAINING
            // window live, and re-armed alongside the pause-safety net.
            // `AppState.recoveryHygiene` states the rule and why each pending falls where it does;
            // [finishRestore] states why the checkpoint/reconcile/install order is what it is.
            //
            // What belongs HERE is only WHERE the hygiene runs: at the LIVE boundary, on the FINAL
            // state, never on the snapshot the tail replays from (#1052). The tail is a faithful
            // replay of what already happened, so it must run against the snapshot exactly as
            // recorded — a park whose commit timer is IN the tail committed live and must commit
            // again, and scrubbing the base would replay a different history. Scrubbing the final
            // state instead also covers a pending a TAIL frame re-created; its `ScheduleTimeout` is
            // never executed (round 5 — `SideEffectEngine` skips a region timer while recovering),
            // so the replay leaves no coroutine behind for the hygiene to have to chase.
            // Fail-null beats fail-wrong (#745).
            val base = restored.state

            // #1119 S2: a snapshot written by another reducer generation is not replayed: its journal tail would run
            // old observations through new offer rules (a card that already logged its outcome live could log a
            // second). Start fresh ABOVE every journalled row, so the next restart neither re-detects nor replays them.
            // Cost: a live shift's in-memory state (open job, pending graces) is dropped; install between shifts.
            if (base.stateSchema != AppState.STATE_SCHEMA) {
                val cv = maxOf(restored.correlationVersion, journal.latestVersion() ?: 0L)
                Timber.tag("StateMachine").i(
                    "Snapshot written by state schema %d (current %d) — starting fresh at cv=%d, tail not replayed (#1119)",
                    base.stateSchema, AppState.STATE_SCHEMA, cv,
                )
                finishRestore(AppState(correlationVersion = cv, stateSchema = AppState.STATE_SCHEMA))
                return
            }

            // Tail-replay observations after the snapshot, in cv order (#352)
            val tail = journal.tailAfter(restored.correlationVersion)
            if (tail.isEmpty()) {
                Timber.tag("StateMachine").i("Restored from snapshot at cv=%d, no tail", restored.correlationVersion)
                finishRestore(base)
                return
            }

            Timber.tag("StateMachine").i(
                "Replaying %d observations after snapshot cv=%d",
                tail.size, restored.correlationVersion,
            )

            val finalState = tail.fold(base) { acc, row ->
                val transition = stateMachine.step(acc, row.observation)
                // #1052 round 3: stamp the row's TRUE correlation version. `StateMachine.step`
                // numbers its result `prev + 1`, which matches the journal only while the journal
                // is gap-free — and `ObservationJournal.append` logs and DROPS a failed insert, so
                // gaps are real. The undercount used to be merely cosmetic; since the recovery
                // checkpoint (round 2) it becomes the next replay BASE, so a gapped recovery would
                // persist a boundary BEHIND rows it had already consumed and the next restart
                // would re-apply them — a receipt's pay accumulating twice. Effects are processed
                // with the same true version so their idempotency keys match what ran live.
                val stamped = transition.newState.copy(
                    correlationVersion = row.correlationVersion,
                )
                // Process effects in recovery mode (external suppressed, keyed deduped)
                transition.effects.forEach { effect ->
                    engine.process(
                        effect,
                        recovering = true,
                        correlationVersion = row.correlationVersion,
                    )
                }
                stamped
            }

            finishRestore(finalState)
            Timber.tag("StateMachine").i("Recovery complete — state at cv=%d", finalState.correlationVersion)
        } catch (e: CancellationException) {
            // The manager (or the engine queue it awaits) is shutting down: that is not a failed
            // recovery, and installing a fresh state would journal a new history over the old one.
            throw e
        } catch (e: Exception) {
            Timber.tag("StateMachine").e(e, "State recovery failed — starting fresh")
            _state.value = AppState()
        }
    }

    /**
     * The tail both [restoreState] exits share (#1054 round 3) — order-constrained, so it has one
     * owner rather than two copies that can drift apart.
     *
     * **ONE hygiene pass, and the state it produces is BOTH checkpointed and installed** (#1054
     * round 6). Round 5 ran it twice — once with a clock read for the checkpoint, once with a later
     * one for the install — so the served window would start at the live boundary rather than
     * before the snapshot load and tail replay. That fixed real latency but broke something worse:
     * the durable replay base then described a DIFFERENT deadline from the one the process was
     * actually running (102 500 checkpointed vs 106 500 installed), so an observation that was a
     * no-op live — a neutral timeout at 104 050 — COMMITTED the session end when the next restart
     * replayed it from that checkpoint. A replay base has to reproduce the decisions made against
     * the installed state; fixed-point arithmetic after the fold cannot undo a destructive
     * transition the fold already made.
     *
     * The cost is stated rather than engineered away: `nowMs` is read immediately before the
     * checkpoint, so the CHECKPOINT WRITE's own latency comes out of the served window. That is
     * ordinarily a few milliseconds against a 2.5–10 s grace, and seconds only if the database is
     * in a busy-timeout — which is exactly the case round 4's F2 was about, where the whole restore
     * (snapshot load + tail replay + write) was being deducted. Trading a bounded write latency for
     * a durable base that tells the truth is the right way round.
     *
     * The rest of the order is unchanged: checkpoint first, because dropping stale evidence and
     * re-basing the grace is only DURABLE if the cleaned state is the next replay base (#1052);
     * then arm, before `_state.value`, so no live observation can be interleaved between the state
     * the timers describe and the timers themselves; then arm the #438 B5 odometer reconciliation
     * for the first live observation, recovery having suppressed the external effects that keep GPS
     * alive.
     *
     * No cancels here since round 5 — `SideEffectEngine` skips a [TimeoutType.REGION_TIMERS] arm
     * while `recovering == true`, so the replay never armed one to cancel.
     */
    private suspend fun finishRestore(restored: AppState) {
        // #1271 scenario 4: the checkpoint makes the replayed tail unreachable to the next restart,
        // so the effects that tail replay re-issued (a `LogEvent` the crash cut off before it ran)
        // must have EXECUTED first. Awaited before the clock read, so draining them does not come
        // out of the re-based grace's served window.
        engine.awaitProcessed()
        val cleaned = restored.recoveryHygiene(clock.millis())
        checkpointRecovery(cleaned)
        rearmRecoveredTimers(cleaned)
        _state.value = cleaned
        recoveryReconcilePending = true
    }

    /**
     * Re-arm the wake timers of what the recovery kept (#1054) — the destructive grace, at the
     * deadline `recoveryHygiene` re-based so it serves its remaining window live, the pause-safety
     * net at the platform's own countdown, a store-less hold, and the presented offer's expiry
     * (#1076). [pendingDeadlineTimers] owns that list and names everything it deliberately omits.
     *
     * Without this a restored pending has nothing behind it: `restoreState` installs it straight
     * from the snapshot, and the tail fold emits a `ScheduleTimeout` only where the TAIL itself
     * moved a deadline — so an empty or deadline-neutral tail leaves it live with no wake at all. A
     * `SESSION_END` grace from a dash-summary snapshot then waits for the next admitted observation,
     * which an offline, backgrounded dash need never produce; a restore into Paused had no timer of
     * ANY kind before round 4 made the safety deadline state.
     *
     * The effect carries the ABSOLUTE deadline and the pending's identity (a `GraceWake`
     * generation, or an offer's `OfferExpiry` instance), and nothing else:
     * `durationMs` is the 1 ms floor because the engine ignores it whenever `deadlineMs` is set.
     * That matters here more than anywhere — the engine is a queue, and this emission lands behind
     * every effect the tail replay just produced, so a duration computed at THIS moment could start
     * its wait an arbitrary interval later and run its full length late, in exactly the case where
     * a recovered grace is most overdue. `SideEffectEngine.scheduleTimer` REPLACES by
     * (type, platform), so a timer the tail already armed is superseded rather than duplicated. One
     * INFO line, counts only (principle 7).
     */
    private fun rearmRecoveredTimers(restored: AppState) {
        val pendings = restored.pendingDeadlineTimers()
        if (pendings.isEmpty()) return
        Timber.tag("StateMachine").i("Recovery re-armed %d timers", pendings.size)
        pendings.forEach { pending ->
            engine.process(
                AppEffect.ScheduleTimeout(
                    // The floor, not a computed remainder (#1054 round 3): `deadlineMs` is set, so
                    // the engine computes the real wait at scheduling time and this value is never
                    // read. Computing one here would be dead code pretending to be a fallback.
                    durationMs = 1L,
                    type = pending.type,
                    platform = pending.platform,
                    payload = pending.payload,
                    deadlineMs = pending.deadline,
                ),
                recovering = false,
                correlationVersion = restored.correlationVersion,
            )
        }
    }

    /**
     * Persist the recovery checkpoint, retrying ONCE, and fail LOUD rather than silently (#1052
     * round 3).
     *
     * `SnapshotStore.write` swallows every `Throwable` by design (a snapshot is a cache and must
     * never take the process down), which is right for the periodic cadence — the next one is five
     * observations away — and wrong here: this write is what makes the park hygiene durable, so a
     * swallowed failure silently reopens the double-recovery hole the checkpoint exists to close.
     * ERROR is the level, per principle 7: a persistence failure is lost durability. The message
     * carries no PII — a rule id would be the most it could ever carry, and it carries none.
     *
     * It does not block or throw: refusing to install a recovered state because the DB is failing
     * would trade a bounded, stated risk for total sensing loss. One retry covers the transient
     * (a locked DB, a momentary IO failure); a second failure is a real fault worth reporting —
     * and, since round 4, worth REPAIRING: it arms [pendingRecoveryCheckpoint], and every live
     * observation retries the write until it lands. Reporting a lost checkpoint at ERROR still
     * left the pre-hygiene snapshot standing as the next replay base.
     */
    private suspend fun checkpointRecovery(state: AppState) {
        if (snapshots.checkpoint(state)) return
        if (snapshots.checkpoint(state)) return
        pendingRecoveryCheckpoint = state
        Timber.tag("StateMachine").e(
            "Recovery checkpoint failed twice — the cleaned state is NOT durable; retrying on " +
                "every live observation until it lands",
        )
    }

    // ── Legacy Bridge ───────────────────────────────────────────────────

    /**
     * Convert legacy StateEvent types to Observation.
     * Pipeline events are already Observations. Engine events (timeouts,
     * evaluations) need bridging until SideEffectEngine is updated.
     */
    private fun toObservation(event: StateEvent): Observation? {
        if (event is Observation) return event

        return when (event) {
            is TimeoutEvent -> Observation.Timeout(
                timestamp = event.timestamp,
                type = event.type,
                targetPlatform = event.platform,
                payload = event.payload,
            )

            else -> {
                Timber.tag("StateMachine").w("Unhandled StateEvent type: %s", event::class.simpleName)
                null
            }
        }
    }

}
