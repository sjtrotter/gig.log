> **Detailed architecture reference** (moved out of `CLAUDE.md` by trim v3, 2026-09-07; trim v4, 2026-11-06,
> moved the rest of the summary detail here). This file is the full, receipt-level narrative for this layer: every
> rule, its issue/PR receipt, and the reasoning that produced it. `CLAUDE.md` keeps only the invariants that break
> silently, plus a pointer here. When a PR changes an invariant described below, or adds or retires a rule, update
> this file in the same PR; change a `CLAUDE.md` line only when the PR makes it wrong.
> A `§N` reference below means the sibling numbered file here.

# Multi-Region State Machine (`core/state/`)

Observations reduce into `AppState(regions)` (`:domain`): **`FlowRegion`** (R0 — ground-truth screen
interpretation; the current flow + its provenance, NOT offers), one **`PlatformRegion`** per
platform (session/task lifecycle + that platform's own offers), and **`CrossPlatformRegion`**
(derived aggregates). The steppers (`FlowRegionStepper`, `PlatformRegionStepper`,
`CrossPlatformRegionStepper`) are pure and driven by `obs.timestamp` — never a wall clock — so crash
recovery can replay observations over the last snapshot. `StateManagerV2` hosts the reduction,
exposes `StateFlow<AppState>`, and owns crash recovery; `EffectMap` turns prev/next state plus the step's non-persisted `StepDecisions` into
`AppEffect`s.

**The dash running total is settle-gated (#1029).** A parsed running total moves
`Session.runningEarnings` only once it has stood **unchallenged on its own surface for a settle
window** — `PlatformRegion.pendingSessionPay` parks the read with a deadline
(`GraceConfig.sessionPaySettleMs`, 3 s, per-platform through `TransitionPolicy`) and the commit is the
stepper's **lazy expiry** on the first observation AT or past it. §2's `parseGlyphCurrency` rejects
the malformed digit-wheel intermediates, but a spin value that lands well-FORMED ($470.00 during a
$16.70 dash) is separable from a real figure only by TIME, which means state. **Repetition was
REJECTED as the discriminator:** the idle dedup hash folds `sessionPay` into `Observation.identity()`,
so `FrameGate.admit` drops every repeat of a settled wheel and a second agreeing read can never
arrive — which is also why the park arms a `SESSION_PAY_SETTLE` wake timer
(`EffectMap.diffSessionPaySettleTimer`, its own `TimeoutType` so the (type, platform) key can't
cross-cancel the `GRACE_COMMIT`/`MODE_RESUME_COMMIT` graces sharing the region): on an unchanged wheel
the timer is the ONLY observation that will ever come. The `PlatformRegion.pendingSessionPay` KDoc is
the canonical statement of the rationale.

**#1041 — absent earnings are nullable.** `Session.runningEarnings` and `accumulatedDeliveryPay`
start null; the HUD renders the shared em dash until a real figure arrives. A first nonzero read
must stand its settle window; the wheel's `$0.00` placeholder leaves null or a positive total alone.
Receipts accumulate from null, and completion payloads preserve absent earnings. A stored `0.0`
remains a read value (including old snapshots); early-offline stops still apply #1030's positive-only
report rule.

The rule:
**(a) a park is owned by (FLOW, PLATFORM)** — `PendingSessionPay.flow` + `FlowRegion.activePlatform`;
losing either DROPS it, since no other screen carries a running total and the wake timer would
otherwise commit an unchallengeable figure (the platform half is load-bearing because `stepPlatforms`
steps only `obs.platform`'s region, so two idle screens on two platforms defeat a flow-only test).
Ownership is checked on BOTH the prior and the resulting R0 (#1052 — checking only the result is
blind to a departure this region was never stepped for), a `prevFlow` failure DROPS the park whatever
the observation is, and the returning frame re-parks with a fresh window. A flow-LESS observation
(wake timer, click, loopback, flow-less notification) is never a departure frame, so it orders like a
timer (ownership before expiry) while a flow frame runs the expiry FIRST, letting a park that stood
its whole window commit on the departure frame. Another platform's screen still drops this platform's
park — fail-null, accepted. **A park is FROZEN, not killed, while the dash is not `Mode.Online`, and
its window RESTARTS on the way back (#1052):** a read parks in ANY mode, the lazy expiry SKIPS
wholesale while non-Online (no commit, no drop), and `applyModeTransition` — the single site that
moves `mode` — calls `SessionPaySettleGate.modeChanged` to RE-BASE `since`/`deadline` on the transition
INTO Online and re-arm the timer, so the park stands a full window on a LIVE dash before it may commit.
Dropping or refusing the park while non-Online both STRAND a legitimate figure, because the #605 resume grace holds `Paused` across
the pause-sheet flap, the confirmed resume arrives as a wake TIMER with no frame behind it, and
`FrameGate` never re-admits the identical idle capture. (Hence `diffDeadlineTimer`'s early-wake
re-arm is guarded on `obs.timestamp < deadline`: a park kept across its own deadline would otherwise
re-arm at the 1 ms floor and spin for the length of the pause.) **A re-based park is UNCONFIRMED
(`PendingSessionPay.unconfirmed`) until a fresh readable read on its OWN surface agrees; a null read
or a bare timer at the deadline DROPS it instead of committing** — otherwise the first observation of
the re-based window is the fire itself, committing a figure nothing was on screen to contradict. The
agreeing read clears the flag without extending the deadline; a different value replaces the park.
**An equal-value read on a DIFFERENT surface RE-PARKS there** (the keep arm requires
`flow == pend.flow`), since inheriting the old surface leaves the park owned by a screen that had left.
**The resume re-admits the screen (#1056).** `FrameGate` drops the unchanged pill behind a timer-confirmed
resume, so the fresh read that confirms a re-based park never came, and a figure first seen while Paused stayed stale
until the pill changed. `ModeEffects.diffMode` now emits `AppEffect.ReadmitScreen(platform)` on every non-Online →
Online edge that keeps the SAME session (a Paused resume, an Offline-to-Online heal), outside any `MODE_TO_ONLINE`
override; a fresh session needs none because its start clears every park. `SideEffectEngine` routes it to the
accessibility pipeline's gate (see 01-sensor-pipelines). It is unkeyed and external, so a recovery replay skips it,
which is safe because a restarted process starts with an empty gate. The pipeline marks its gate and re-reads the
window, so a frame dropped while the effect was queued is recovered (01-sensor-pipelines). The re-read is the sighting
#1055 H1 asks for; nothing commits without it (`ResumeReadmissionTest`). **Only a sighting READ after the re-base
confirms:** the agreeing arm of `settleSessionPay` leaves an unconfirmed park untouched when the read's `seenAt()`
(`Observation.Screen.acquiredAt`, else `timestamp`) is at or before `since`. Read time, not classification time, because
a tree read before the resume can be classified after it; at-or-before, so the frame that itself commits a resume never
confirms (the re-read its `ReadmitScreen` requests does). `acquiredAt` is journalled (`InternalObsPayload`), so a replay
decides as the live run did.
**(b) BOTH feeds go through the gate** — the on-dash pill (`IdleFields.sessionPay`) and the receipt's
"This dash so far" (`PostTaskFields.sessionEarnings`), read off the SAME wheel via
`parseGlyphCurrency`; for the settled re-render to be admittable at all, `PostTaskFields.dedupeHash`
folds in `sessionEarnings`. **And the receipt feed carries one admission test the pill does not**
(#1103): a receipt's running total is evidence about THIS dash only while this session OWNS the job
the receipt describes — `PlatformRegion.activeJob` non-null (the job is open, its retire grace
running) or `lastClosedJobReceipt` non-null (the job closed ON this receipt, the #1033 late-expansion
window). Both are cleared by `endSession`, which is what makes it a SESSION-ownership test. Fielded
2026-09-10 (session 483): a dash ended on its last delivery's `delivery_summary_collapsed`, the
dasher started a NEW dash 8 s later, and that PREVIOUS dash's receipt was still the frame on screen
14 ms after `DASH_START`. Rule (a) sees nothing wrong — the carried-over frame really IS `PostTask`
on DoorDash — so the $40.14 parked, stood its 3 s unchallenged, committed into the new session's
`runningEarnings`, and the `early_offline` `DASH_STOP` reported $40.14 of earnings for a 2-minute,
0-delivery dash (`ModeEffects`' `prevSession.runningEarnings.takeIf { > 0 }`). The job/task lifecycle
was inert throughout, which is why nothing else caught it. The test lives at the ONE owner,
`SessionPaySettleGate`'s private `ownsReceiptJob()`, read through its private
`Observation.sessionPayRead(region)` so the gate and the expiry's contradiction check can never
disagree about what counts as this session's running total; a refused read is DROPPED (fail-null,
#745) and logged once per frame at DEBUG under
the `StateMachine` tag — ids and platform only, no money — because the fielded failure left no trace
anywhere. The pill is deliberately exempt: it renders the live dash's own total and describes no job.
**(c) every NON-gated writer supersedes older parks** — the PostTask-entry pay accumulation and the
dash-summary total drop any park whose `since` predates them; `since >= now` keeps the receipt's own
same-frame park. The dash summary reaches the park by (f), not by this rule: `updateLifecycle` returns
early on `Flow.SessionEnded` with a live session (to arm the authoritative SESSION_END grace), so its
`updateSessionFields` arm is unreachable on the fielded path — the summary's `totalEarnings` is
instead one of the three reads `SessionPaySettleGate`'s private `Observation.sessionPayRead()`
recognizes, which is what stops a pre-"End Dash" park committing on the summary frame and riding into
the #596 close-out sweep's `DELIVERY_COMPLETED.sessionEarnings`.
**#1460 — a receipt re-entered from its offer overlay is added once.** An offer pop-up over the
receipt walks the acted flow PostTask → OfferPresented → PostTask, and `receiptEntry` runs on every
PostTask entry edge, so the same receipt's `totalPay` used to land in `accumulatedDeliveryPay` twice
(the `jobReceiptAnchors` stamp beside the call was already guarded against that re-entry; the pay was
not). The skip needs direct evidence of the same receipt EPISODE, not a matching key:
`Session.receiptEpisodeKey` is the key of the receipt last added — the owning job (`activeJob`, else
`lastClosedJobReceipt`), `receiptSubjectTaskId()` (or `?`) and the total in cents (`Formats.cents`) —
and `SessionPaySettleGate.receiptEpisode`, run from the step wrapper so no early return skips it,
keeps it only while each flow-bearing frame is the receipt (`PostTask`) or the overlay reached from
the receipt or the overlay; any other frame clears it, and flow-less observations leave it alone. An
entry is skipped only when it comes FROM `OfferPresented` and the stored key equals this receipt's.
Why a key match alone is not enough (Sol round 1): with a job's task screens missed, the subject falls
back to the PREVIOUS job's completed drop and ownership to its `lastClosedJobReceipt`, so a new job's
receipt of the same total carries the same key, and a subject-less `?` key collides the same way;
a key-only skip lost such receipts repeatedly, with no completion rows for recorded pay to rescue.
Stated trade-off: receipt → overlay → any other screen → the same receipt adds again (the pre-#1460
behaviour on that path: an over-count, which the headline's max with recorded pay does not cap). Residual:
an overlay over A's receipt followed directly by job B's receipt at the same total, with every one of
B's frames missed in between, is still read as A's re-entry. The ownership check, the #1103 refusal
log and rule (c)'s park supersession are unchanged on a skipped entry: while the dash is Online the
supersession is a no-op there (rule (a) already dropped any park when the flow left the receipt or
arrived on it), and keeping it means no entry edge leaves an older park alive. A new session starts
with the key null; an old snapshot decodes it null. Replay across the upgrade (Sol r2, developer decision
2026-11-01): a journal tail recorded by the pre-#1460 reducer replays with the skip, which can shift `wakeSeq`; in the
narrow case of receipt → overlay → the same receipt → pause → safety wake → offer inside that tail, a session end can be
lost. Accepted rather than versioning the reducer: install this build with no shift running, so the tail since the last
snapshot holds no live receipt sequence.
**(d) comparisons are cent-tolerant** (`accumulatedDeliveryPay + totalPay` is not bit-equal to the
2-dp figure the wheel renders).
**(e) a pending's own wake lapses it by IDENTITY; a frame lapses the park at-or-past** — the timer is
armed for `deadline − obs.timestamp` against a wall clock, so its fire lands ON the deadline
ordinarily and BEFORE it after a step-back, with no frame coming to retry. **Since #1054 round 4 that is settled by IDENTITY, not arithmetic** — the one rule, in
`GraceExpiry` (`isWakeFor` / `graceLapsed`, housed outside the oversized stepper): every arm from the
shared `ModeEffects.diffDeadlineTimer` carries `ObservationPayload.GraceWake(wakeId)` — **a
per-region GENERATION drawn from `PlatformRegion.wakeSeq` through the one `mintWakeId()` helper, not
the deadline** (#1054 round 5; a deadline is not unique — a replacement park computed after a clock
step-back holds the identical `now + settleWindow`, and the superseded wake then committed it after
zero time in its own window). So **a pending's OWN wake lapses it whenever it arrives** (an NTP step
between arm and fire changes the stamp, not the fact that the window elapsed) and a fire from a
REPLACED pending is inert. A new id is minted wherever a pending is created, replaced, re-based or
has its deadline MOVED — `withWakeIdIfDeadlineMoved` is the one installer for a destructive pending
and preserves an identity only for the SAME logical pending (same kind AND unchanged deadline; a
kind change is a replacement, and after a clock rollback a fresh `TASK_RETIRE` really can land on a
standing `SESSION_END`'s deadline, whose nearly-elapsed timer then committed it after ~10 ms); an id is a `WakeId` minted at install through `WakeInstall.kt`. Snapshots without a positive id
are discarded on decode through the existing ERROR-logged fallback (#1427). **A FRAME lapses a grace strictly PAST the deadline and the park at-or-past**, so a
contradicting frame stamped exactly on a grace's deadline still reaches its own cancel arm (a paused
frame cancels a resume #605, a task frame cancels a misrecognized `SESSION_END` #431; on the resume
the alternative also MINTED a session whose Online→Paused follow-up left `diffMode` with no edge, a
dash no `DASH_START` describes). The park needs no such carve-out — rule (f) already makes a
contradicting read on the expiring frame supersede it. **There is no re-arm logic left at all:**
rounds 1–3's early-wake re-arm, equality carve-out and its `(type, platform)` narrowing were four
patches on one substitution of coincidence for identity, and all four are deleted. The arms also
carry `deadlineMs`, so a tail-REPLAYED arm lands on time instead of a full window late
(the `OFFER_EXPIRY` and `SETTLE_UI` arms carry it too since #1076; the offer's is re-armed by recovery instead,
and a settle arm is never replayed, see the recovery paragraph), and the pause-safety net joined the shared diff as
the fourth region timer (see the recovery paragraph).
**(f) a contradicting read on the expiring frame supersedes the park** it contradicts, rather than
committing the stale figure and re-parking the fresh one.
**(g) a `$0.00` read never overwrites a positive total** — the pill renders that placeholder for
seconds before the figure loads, and a dash total never legitimately returns to zero mid-dash.
Deliberately NOT a general monotonic guard.
Pure and platform-agnostic throughout (keyed by the region's own reads, deadlines from
`obs.timestamp`, no `Platform` branch, no wall clock); split immediate/gated fields —
`zoneName`/`sessionType` still write on sight; cleared on session start and end; a genuinely changed
total lands one settle window late by design. **Crash recovery DROPS any restored park**
(`AppState.recoveryHygiene`): its surface is gone and no restore path re-arms its wake timer,
so it would sit forever or be committed by whatever frame happens past its deadline — fail-null
(#745), at a cost of one settle window. It runs at the **LIVE boundary — on the FINAL state after the
tail fold, never on the snapshot** (#1052), because the tail must replay against the snapshot exactly
as recorded and scrubbing at the end also discards a park a TAIL frame re-created (its
`ScheduleTimeout` is a region timer, which the recovery fold SKIPS since #1054 — `reconcileRecoveredTimers`
is their sole armer after a restore). The drop is
**CHECKPOINTED**: `restoreState` writes the cleaned state back through `SnapshotStore.checkpoint`
(unconditional, sharing `maybeSnapshot`'s writer — one encoder) at the restored correlation version,
where snapshot rows REPLACE by key — in memory alone is not durable, and a SECOND restart with no
ordinary snapshot in between would replay the park over a since-grown journal tail. Two corrections
ride on it. **Replay stamps each journal row's own `correlationVersion`**
(`ObservationJournal.tailAfter` returns `JournalRow(cv, obs)`): `StateMachine.step` numbers its result
`prev + 1`, which matches the journal only while it is gap-free, and `append` is a fire-and-forget
queue whose writer LOGS and drops a failed insert — so after a lost row the fold undercounted and the
checkpoint would make that wrong boundary DURABLE, leaving the next restart to re-consume rows it had
already applied. **And the checkpoint is retried and fails LOUD** — `checkpoint` returns whether the
row landed (`write` splits its try: the insert is the durability, the prune is housekeeping),
`restoreState` retries once and then logs at ERROR under the `StateMachine` tag that the cleaned state
is not durable rather than letting `SnapshotStore`'s catch-all swallow it. It proceeds either way
(blocking live observations on a failing DB would trade a bounded, stated risk for total sensing
loss), **and a failed checkpoint stays PENDING, retried on every live observation until it lands**
(`StateManagerV2.recoveryCheckpointPending`, cleared on the first successful write, one DEBUG line per
attempt) — an ERROR alone left the pre-hygiene snapshot standing as the next replay base, and since
the journal and the snapshot share one database, a journal append that persists is direct evidence
the checkpoint can land too.
**A snapshot never gets AHEAD of the effects of the steps it covers** (#1271 scenario 4). Recovery
restores the latest snapshot and replays only the journal after it, so a snapshot of step N written
while N's `LogEvent`s still waited in the engine's queue made them unreachable: a process death in
between lost them for good (the end-to-end receipt — `CrashRestartE2ETest` — lost a retire's
`DELIVERY_CONFIRMED`; a session end's `DASH_STOP` had the same exposure, and a backlogged queue widened
the window to seconds). Every cadence / major-transition snapshot is now queued BEHIND the step's
effects through `EffectExecutor.afterProcessed` (the engine's `SerializedEffectQueue` runs it on its
serialized worker, in queue order), and `finishRestore` first `awaitProcessed()`s the effects the tail
replay re-issued before the hygiene's clock read and the checkpoint. A snapshot that LAGS is harmless:
the replay re-issues the keyed effects it covers and `effects_fired` dedupes them. If the process dies
first, the queued write dies with it — which is the point. Two consequences, from the review: (a) the
#1052 round-4 live RETRY no longer writes the live observation's state — that would either race its
effects or, queued behind them, leave the pre-hygiene row standing longer — it re-writes the CLEANED
recovered state at its OWN version, synchronously and BEFORE the live observation is journalled (its
effects were drained before it was built; REPLACE-by-version overwrites exactly the stale row; a live row
that landed first would replay over the stale base); (b) `restoreState` rethrows `CancellationException`
rather than treating a shutdown as a failed recovery and starting fresh. Not closed here (#1289): a
fresh install whose FIRST snapshot has not landed yet has nothing to replay its journal from — the
same exposure as before, at most a step's effects long; inferring an empty base from a journal that
starts at version 1 was tried and rejected in review (an unreadable snapshot can leave two histories
in one journal).
Pinned by `StateManagerV2SnapshotOrderTest`. Still open: a `LogEvent` whose insert FAILS (DB error) is
logged and passed, so a later snapshot can cover it — the barrier orders, it does not acknowledge
durability (#1289).
**Recovery: what is dropped, what is re-based, what is re-armed** (#1054) — the rule being *evidence
is dropped, a decision in flight is re-armed*. `AppState.recoveryHygiene(nowMs)` (the widened
`droppingSessionPayParks`, taking the ONE wall-clock read of the recovery path) **drops** the settle
park and the graced resume; a resume's 8 s window is UN-CONTRADICTED observation, so committing one
after a restart asserts dead process time was nobody contradicting it — and the commit MINTS a
session when the region has none and CANCELS `SESSION_PAUSED_SAFETY` through `diffMode`. It **re-bases**
`pendingDestructive` to serve its REMAINING window live (`remaining = (deadline − base) − (lastSeen −
base)` where `base = servedFrom ?: windowFrom ?: since` — `windowFrom` is the observation that last set or
moved the deadline, so a tighten after a clock rollback keeps its window (#1054 round 7), `lastSeen` = `AppState.timestamp`, `since` untouched per
#732): a restored grace has observed NONE of its window, and dead time is not un-contradicted time —
the collapsed receipt's expansion (#1033) and the misrecognized summary's contradicting task frame
can still land, where round 3's re-arm at the stale deadline fired at the 1 ms floor and committed
first. **`PendingDestructive.servedFrom` is what makes that re-base a FIXED POINT** (round 5): the
re-base moves the deadline but not `AppState.timestamp`, so without a second anchor a restart before
any new observation handed the whole elapsed dead time back as fresh window — a 2.5 s grace restored
twice became 193 500 ms, and a crash loop stretched it without bound. Idempotence is what makes a crash LOOP safe — each restart
serves the same remaining window — **and under a wall-clock rollback it takes a third anchor
(#1083):** `PendingDestructive.servedLastSeen` records the `lastSeen` a restore already counted, and observation time
counts only past both it and `servedFrom`. A restore at 90 000 over a last observation at 102 000 sets
`servedFrom` behind `lastSeen`; without the third anchor a second restart with no observation in between
measured that gap as observed window and committed at once. Clamping `observed` at the deadline (the
issue's other option) does not fix it: `min(102 000, 98 000) − 90 000` still spends the whole window.
The stated cost: after such a restore, live observation time stamped before the old `lastSeen` is not
counted, so the window served can be that much longer, never shorter. A snapshot from before the field
decodes it null and keeps the old arithmetic. The hygiene runs exactly **once** per restore (round 6):
`finishRestore` checkpoints and installs the SAME state. Round 5 ran it twice so the served window
would start at the live boundary, which made the durable base describe a different deadline from the
one the process was running, and an observation that was a no-op live then COMMITTED when the next
restart replayed it. The checkpoint write's own latency is deducted from the window instead —
milliseconds ordinarily, and a stated cost. **A live deadline MOVE re-anchors the accounting:** `withWakeIdIfDeadlineMoved` clears `servedFrom`
and stamps `PendingDestructive.windowFrom` with the MOVING observation, so the hygiene reads
`servedFrom ?: windowFrom ?: since`. Neither of the other two anchors survives a wall-clock rollback:
a stale `servedFrom` sits in the new deadline's future, and `since` — the historical arm instant #732
stamps the commit at — can be AHEAD of a tighten that landed behind it, both computing zero remaining
for a window that was never served.
`AppState.pendingDeadlineTimers()` then **re-arms** that grace, the store-less hold, the
**pause-safety net** at the platform's own deadline, AS-IS with dead time included (it is the
platform's countdown on the platform's clock), and **the presented offer's `OFFER_EXPIRY`** (#1076)
at the instant the live arm used (`PendingOffer.expiryDeadline`: the card's countdown end, else
`presentedAt` + the 120 s TTL), with the presentation's `OfferExpiry` identity. The card's countdown is
the platform's too, so a card PAST that instant at the restore timed out while the process was dead:
the hygiene pools it `via EXPIRY_TIMER` at its own deadline, exactly as its fire would have
(`OfferPool.pooling`, shared with `leavePresentation`), and it then links only to work at its store or
ends `OFFER_NOT_TAKEN` at the shift end — one outcome per instance. That is decided on the installed
state, not left to a 1 ms timer fire, because live events buffered during the restore are processed
before any fire: an accept click among them would latch onto a card long gone from the platform, and
the next task frame would consume it as an accepted survivor at any store (the phantom accept). A
buffered refresh of that same card (same hash or presentation key) stamped at or before its deadline
is then ignored by `pushOrReplaceOffer` (`expiredBefore`, keyed on the card's own `expiryDeadline()`),
so it cannot mint the card again with a fresh expiry; a frame stamped after it is a real
re-presentation. The guard applies ONLY to an entry the hygiene pooled (`PooledOffer.restoredAt` set):
a card pooled by a live expiry is never guarded, because a late fire or a wall-clock rollback can put a
genuine re-presentation before the deadline. Accepted residual (single-user alpha): the `restoredAt` marker survives snapshots and later restarts, so after a wall-clock rollback below a restored card's old deadline a fresh presentation matching its hash or presentation key is dropped (no evaluation, no notification) until timestamps pass that deadline or the entry leaves the pool; later work still meets the pool's ordinary matching. A card
a click already decided (a committed decline, an accept latch) keeps its decision and its re-armed
timer, whose immediate fire resolves it through the ordinary expiry. The issue's other framing (a task
frame stamping `acceptedAt` on the stale card through destination inference) no longer exists: #1119
retired that inference, and a card that leaves without a click is pooled. That net is state now — `PlatformRegion.pauseSafetyDeadline`,
stamped by `applyModeTransition` into Paused and cleared on the way out, armed/cancelled by
`EffectMap.diffPauseSafetyTimer` like the other three region timers — because before round 4 its
deadline lived ONLY in the engine's in-memory timer map, so a restore into Paused had no timer of any
kind and a pocketed phone whose countdown ended kept the session live for the next morning's dash to
RESUME. **The paused-dash PUSH is deliberately NOT a mode writer (#1090, decision pass 2026-10-05):**
`doordash.notification.dash_paused` recognizes DoorDash's "Your current dash has been paused" push
(it lands ~8 s before the screen-derived `DASH_PAUSED`) with a log effect only — no `state`, no
`modeHint`. The pause-safety deadline is observation time + the PARSED remaining pause + a 1 s
buffer, and the push carries no countdown, so letting it declare Paused would arm a net that ends the
session almost immediately; a stale or re-posted push could also re-pause a resumed dash. The screen
stays the authority; the push is corroborating evidence for desk analysis. Promoting it to a lifecycle
input needs a countdown source and two field sightings showing it never arrives late.
`NotificationNeutralityTest` (#1224, outside `AllMatchersSuite`) enumerates generated notification
rules with no `state` and no intent in `StateMachineContract.EFFECT_INTENTS` (25-rule floor, zero
allowed skips). It prefers notification corpus fixtures, otherwise synthesizes minimal `require`
witnesses, and verifies the intended rule through the production classifier. From online idle,
paused with a live `pauseSafety: PendingWake`, and pending-resume/task-retire states, the real
`StateMachine` must preserve mode, session, pause deadline/wake identity, both pendings, and active
task/job, with no pause-safety or mode-resume timer arm/cancel. Deadlines are deliberately live:
overdue graces may legitimately expire on any observation. The mixed replay sends the #1090 push
at t, then a real `dash_paused` screen at t+8 s: exactly one `DASH_PAUSED`, a safety deadline and
timer arm derived only from the screen's countdown, and zero `MODE_RESUME_COMMIT` arms/cancels.
**A replayed REGION timer is never executed** (round 5): `SideEffectEngine` skips a
`TimeoutType.REGION_TIMERS` arm or cancel while `recovering == true`, because such an arm is
scheduled against a replayed frame's timestamp and so fires at the 1 ms floor mid-recovery — logging
a `Timer Expired` WARN into the shareable log for a pending the hygiene may be about to drop (P7),
and not merely inertly, since `graceLapsed`'s timestamp arm can still COMMIT. The recovery reconcile
is their sole authoritative armer, which is also why round 4's cancel-after-the-fact is gone: by the
time it ran, the coroutine had already fired. A **legacy payload-less `SESSION_PAUSED_SAFETY`** fire
is honoured when the region has no `pauseSafety` of its own **or when it lands at/after the armed
one's deadline** (round 6) — a payload-less fire is by construction a pre-round-5 arm, and a
master-era tail can contain the PAUSE FRAME itself, so the replay may have just reconstructed the
very net whose countdown produced the fire. Refusing it left a dash master had ended checkpointed as
still running; one landing strictly BEFORE the armed deadline is still refused. **Two stated
residuals** (round 7): a legacy fire whose OLD build's clock rolled back between arm and fire lands
before its reconstructed deadline and is refused, losing that terminal transition — identity cannot
be recovered across a wall-clock discontinuity, and the exposure is one process lifetime (the journal
tail is 48 h; every arm from this build's first run carries an id); and "payload-less means
pre-round-5" is not strictly true, since the rule-driven timer API can emit a payload-less fire of any
type (no checked-in rule does so for safety — an open provenance residual, proposed separately from
#1076). `initialize()` awaits the merge collector's SUBSCRIPTION before
`restoreState`, because `engine.events` is a `replay = 0` `SharedFlow` and an already-elapsed re-arm
fires at once — emitted with no subscriber it would be dropped silently. Everything goes out on the
LIVE path (`recovering = false`) before `_state.value` is set, `durationMs` is the bare 1 ms floor
(`deadlineMs` is the authority), and one counts-only INFO line reports the re-arms
(`Recovery re-armed N timers`, tag `StateMachine`); each restored card timed out by the hygiene logs
one INFO line with its hash. `OFFER_EXPIRY` is a `TimeoutType.REGION_TIMERS` member since #1076, so the
replay skips its arms and the reconcile is its sole armer. **An offer evaluation in flight is re-asked, not
replayed** (#1773): the replay runs no `EvaluateOffer`, the hygiene marks a presented offer with no evaluation
unrequested, and its first card frame after the restore asks once (see "The store leg in the state layer").
**Deferred-action recovery is still not
supported:** a `SETTLE_UI` tap (expand earnings, confirm decline) lives only in its timer's payload, and
`ObservationJournal` stores no screen targets, so the tail replay cannot re-emit its arm and nothing
re-arms it; a tap pending at the crash is lost and the dasher taps by hand. Its arm carries `deadlineMs`
since #1076 only so a live arm queued behind other effects does not stretch the wait.
(The Offline arm's overwrite of a standing `TASK_RETIRE`
with `SESSION_END`, once listed beside these gaps, is CLOSED by #1078's absorb rule below; the re-based
grace carries `absorbedRetireSince` across recovery, pinned by `StateManagerV2RecoveryHygieneTest`.)

**The odometer follows installed states, not effects (#917).** `StateManagerV2` hands
`OdometerArbiter.demand(state)` (the live session ids and whether GPS should run: any live session moving → on,
every live session parked at an arrived task → paused, none → off; paused and grace-window sessions are live) to
`OdometerControl.onStateInstalled` right after each live `_state.value` write, before the step's effects are
enqueued, and for the restored state in `finishRestore` (`restored = true`), never for a replayed tail step. The
restored demand is taken from the folded state and handed over BEFORE the `awaitProcessed` drain barrier, so a
worker wedged during the replay cannot keep a live shift's GPS off; the cleaned state's demand follows only if the
hygiene changed it. No live demand can overtake it: the event loop starts after the restore returns. The level replaces the #438 B5 edge diff (`diffCrossPlatform`) and the first-live-observation recovery
reconcile (`recoveryReconcilePending`), both removed with the four odometer effects. The call never suspends; the
`:app` implementation queues each distinct demand on its own worker (§4).

**A shift ended by hand (#1533).** When recognition misses a shift's end, the dasher ends it from Home's
end-shift sheet. The sheet dispatches `Observation.UiInput(action = end_shift)` carrying `targetPlatform`,
the `sessionId` it shows and the chosen `endAt`; the journal round-trips both new fields, so replay reproduces
the end. `ManualShiftEnd` (called by `PlatformRegionStepper.stepCore` before lazy expiry, so an overdue grace
cannot pre-empt it) acts only when the region's live session has that exact id; a mismatch, no session, or a
repeated command returns the region unchanged. The end instant is `endAt` clamped to `[session.startedAt,
obs.timestamp]`. It drops `pendingDestructive` and `pendingModeResume`, calls `endSession(timestamp = clamped,
observedAt = obs.timestamp)`, then forces `Mode.Offline` with `pauseSafety` cleared, so the next Online frame
mints a fresh session under the normal rules. `diffMode` emits one `DASH_STOP` (source `manual`, `endedAt =
lastSessionEndedAt`, no reported total, occurredAt = the command time) ahead of a pending summary or
early-offline end. The active pickup the teardown force-stamps is excluded from the close-out
`PICKUP_CONFIRMED` sweep (no shop-rate sample); pickups completed earlier keep their confirmations. A dropped
`TASK_RETIRE` or absorbed retire is force-stamped rather than honored, so it mints no completion. Backdating
the end does not repair miles the open shift already accrued, nor split later shifts it absorbed: the stop fold
keeps the odometer delta from the start.

**The end-shift tap ends the shift, graced (#1668, #1697).** A shift that earned nothing gets no dash summary, so
the end used to wait for the offline home, which DoorDash 8.107.10 often renders in a shape no rule claims (11-16:
the end landed 11 s late). The tap is the earlier signal. A click whose rule declares
`SessionIntent.END_SHIFT_CONFIRM` (`doordash.click.end_dash_confirm`, the "End your current dash" sheet's End dash)
or `SessionIntent.GO_OFFLINE` (#1697: `uber.click.go_offline`, Uber's one-tap GO OFFLINE, which has no confirm
sheet; on 11-20 the dasher switched to DoorDash before Uber drew its offline screen and the Uber shift stayed open
for hours) arms the same non-authoritative `SESSION_END` the Online→Offline edge arms, through the one armer
`armSessionEndGrace` (`SessionEndArm.kt`): live session and no `SESSION_END` standing, `since` = the tap,
deadline = `since + gracePeriodMs`, a fresh `WakeId`, and the same `absorbableRetire` absorption. DoorDash's
timeline End dash only opens the confirm sheet, where the dasher can still go back, so its rule carries the informational
`open_end_dash`. Uber's Carbon button also renders on its splash and active-trip windows, so the destructive click
is scoped `screenIs: awaiting_offer` (the online "Finding trips" sheet). `EndShiftTap.isEndRequest` reads both
intents. The click does not move mode: the region stays Online (or Paused) while the grace stands. The pending is
marked `PendingDestructive.armedByTap`, because its cancel rule differs from the Offline edge's (whose pending any
resume to Online cancels); `EndShiftTap` owns the rule, for a tap-armed end that the summary has not made
authoritative:

- An offer or task-flow SCREEN cancels it (`yieldToWork`, after lazy expiry): DoorDash often sends an offer as
  the dasher taps, and the dasher is still working.
- No other frame moves the region toward Online (`holdsMode`). The timeline's online redraw lands about 0.35 s
  after every confirm tap with no flow; it must neither cancel the end nor, from Paused, arm the 8 s resume whose
  commit would cancel the 10 s end. A graced Paused resume standing at the tap is dropped.
- A flow-less frame (the tap, the redraw) steps the lifecycle on the inherited acted flow, where a phased task's
  update clears the destructive slot and a receipt replaces it with a retire; the end that stood before the
  lifecycle is kept (`keepThroughInheritedFlow`).
- Its commit leaves the region Offline with `pauseSafety` cleared, from Paused too (`afterCommit`).

Inside the window the summary tightens the standing pending as it tightens any (authoritative, short deadline,
`since` kept, so the end is the tap), and the offline home neither re-arms nor moves `since`. The commit (wake or
lazy expiry) ends the shift at the tap; `diffMode` emits `DASH_STOP` (`early_offline`, `endedAt` = the tap), and
the #1311 post-end window then graces any hint-only redraw. An offer after the commit starts a new shift on the
existing path. Accepted residual (#1697): if Uber refuses to go offline and no offer or task screen arrives inside
the 10 s grace, the end commits, and the next Uber offer starts a new shift. Neither intent is load-validated yet
(click intents are #1322); `TriageRulesTest` pins both rules to their constants. On DoorDash's Compose confirm
sheet (#1823, fielded 12-16) no click event arrives, so the tap is not observable there. A DoorDash shift that earned
nothing then ends at the offline home again, and merges with the next dash when the offline home is never drawn
(#1140).

**A stale shift ends at the offline screen (#1698).** On 11-20 an Uber shift stayed open from noon (the #1697 gap);
for 7.5 h no Uber screen arrived, then Uber's offline home armed the ordinary end, the dasher tapped GO, and
"Finding trips" seven seconds later hit the Offline→Online arm that treats any non-authoritative standing end as a
transient flash and cancels it. The evening shift merged into the noon one. The rule (`StaleShiftEnd.kt`):

- **Anchor.** `PlatformRegion.lastOnlineEvidence` is the `OdometerWitness` (`obs.timestamp` plus the frame's
  odometer total, #1708) of the live shift's latest own `Observation.Screen` whose flow is non-null and resolves to
  Online (offers and task flows included). Clicks,
  notifications (a promo push), timeouts and flow-less frames never stamp; a foreign platform's observation never
  reaches the region. It never moves backwards and is cleared at both session boundaries (`endSession` and the mint
  in `applyModeTransition`), so each shift measures from its own evidence. `stampOnlineEvidence` runs in the step
  wrapper after `stepCore`, so the offline edge reads the anchor as it stood before the frame. Default null: an older
  snapshot, or a shift with no online screen yet, declines the rule.
- **Threshold.** `GraceConfig.staleShiftSilenceMs` through `TransitionPolicy.staleShiftSilenceMs(platform)`, null =
  disabled. Uber = 30 min (fielded Uber offers arrive every 10 to 30 s while online); DoorDash and the default are
  null. Silence alone never ends a shift; only a positive offline screen after it does.
- **Arm.** At the screen-driven Online→Offline edge of a live shift, a silence of at least the threshold arms the
  same `armSessionEndGrace` with `authoritative = true`: ordinary grace, `since` = the offline frame (the first
  observed end evidence; never backdated to the anchor, which would erase unseen working time and move the #1311
  window). A Paused region keeps its countdown and pause-safety path, and a short flash inside a live shift (recent
  anchor) arms the ordinary end that a resume cancels. One DEBUG line (tag `StateMachine`): platform, session id,
  silence, threshold.
- **Then.** Every reader of `authoritative` behaves as for the summary's end minus the summary fields: a resume does
  not cancel it, a task-flow screen does (#431; a phase-less `task:active` screen too, in `TaskLifecycle`'s
  `phaseLessWorkCancelsShiftEnd`, while a `TASK_RETIRE` still ignores it), the #1311 hint path arms the next
  shift's graced start from the first "Finding trips" frame, the end commits at the offline frame (`DASH_STOP`,
  `early_offline`), and the new shift starts at the first hint. A later summary tightens it as usual.
- **Timer order.** The 8 s start can lapse before the 10 s end (a hint 1 s after the offline frame). While an
  authoritative end stands over a live session, a lapsed Offline-origin start is kept (`startWaitsForEnd`), never
  committed against the old shift; the frame or wake that commits the end commits it next, in the same step, with
  its first-hint `since`. This also covers a summary end whose deadline an absorbed retire pushed past the start's.
- **Timer-started shifts keep their evidence.** `PendingModeResume.evidence` carries the latest online evidence
  among the screens that armed the start, and the mint installs it as the new shift's anchor.
- **Miles stop at the last evidence (#1708).** The end time stays the offline frame, but the odometer kept counting
  through the silence. `StateManagerV2.processEvent` reads the live total once per admitted screen through the
  injected `OdometerReader` (`:app` binds `OdometerRepository.totalMiles`, null until loaded) and puts it on the frame
  (`Observation.Screen.odometerMiles`) before the step and the journal append; the journal stores it
  (`InternalObsPayload.odometerMiles`) and a replay reads it back, never the reader. The stale arm freezes
  `prev.lastOnlineEvidence` as `PendingDestructive.mileageCutoff` (`installSessionEnd`). The pending is copied, never
  re-read, so a summary tightening it, recovery hygiene and the snapshot keep it, and next-shift screens that stamp the
  region's evidence during the grace (the old session is still live) cannot move it; a task frame that cancels the end
  takes it along. `diffMode` puts it on the stop (`SessionStopPayload.mileageCutoff`, early-offline and summary
  branches; a manual end and an ordinary end carry none). A frame with no reading (odometer not loaded, a hand-built
  or pre-#1708 frame) freezes a cutoff with a null total: the shift's miles fold unknown (§5 of the read model), never
  the late total. No interpolation of unobserved driving; the dasher's miles correction stays the repair path.
  `StaleShiftEndTest` (freeze, missing reading, next-shift evidence, summary, either wake order, cancel by work),
  `CrashRestartE2ETest.staleMileageWitnessSurvivesRestart`.

Residuals. Replay: a journal tail recorded before this rule shipped replays through it, so a tail holding both a 30-min
Uber silence and an offline frame would replay to a different end than the live run recorded (no schema bump; the
single-user alpha accepts it). A shift started only by flow-less hints has no anchor until its first online screen.

**Graces.** Destructive commits are graced through the unified `pendingDestructive` slot and woken
by `GRACE_COMMIT` timers (#431), including short authoritative windows for the dash summary AND the
delivery receipt, plus `JOB_ABANDON` after unassign → marked no-orders idle (#1312,
`GraceConfig.jobAbandonGraceMs`, default 5 s per platform); a separate
`pendingModeResume`/`MODE_RESUME_COMMIT` grace debounces a
screen-implied Paused→Online *resume* so a pause-sheet-over-receipt can't flap `DASH_PAUSED` (#605).
The Offline twin (#1311) graces a **HINT-ONLY** Online screen when no session remains and the most
recent session ended within `GraceConfig.postEndHintGraceWindowMs` (60 s, per-platform). The anchor,
`PlatformRegion.lastSessionEndedAt`, survives the session reset. Hint-only means the frame's flow
alone implies no mode (`resolveMode(flow, null) == null`: null flow, Idle, TaskUnassigned); an offer,
task flow, or PostTask remains authoritative and starts immediately. Both arms use the same arming
helper and `pauseResumeGraceMs` (8 s), preserving the first hint's `since` and the standing wake ID.
An Offline-implying frame cancels the Offline-origin pending, just as Paused cancels a paused resume.
Sustained hints or the matching `MODE_RESUME_COMMIT` wake commit once; a newly minted session's
`startedAt` and `DASH_START` payload use the first hint's `since`, not the commit observation's time.
While pending there is no start event or session bubble. Recovery drops either origin and re-arms
no resume timer (#1054); the next screen supplies fresh evidence.

**The resume edge (`PlatformRegion.lastResumedAt`, #1347)** is when the shift was last Online again after a pause.
`applyModeTransition`, the one site that moves `mode`, owns both halves: entering Paused stamps
`PlatformRegion.pausedSince` (the earliest unresumed pause), and the next move to Online with the session intact
stamps `lastResumedAt = startedAt` and clears `pausedSince`. Every pause exit passes there: a graced resume (by wake
or frame; `startedAt` is the pending's `since`, so a wake with no frame still gets the hint's time), an offer that
flips the pause at once, and a pause that went Offline (an offline screen, the pause-safety timeout, or an end-shift
tap) and came back inside the end grace, including the tap-armed end that `EndShiftTap.yieldToWork` clears before
the mode moves. A plain Online-Offline-Online flash never set `pausedSince`, so it never stamps: a flash must not
reset the wait. A new session mints both null and `endSession` clears both; both ride the snapshot, so a restore
mid-pause or mid-grace still stamps at the resume. The bubble's waiting anchor (`WaitingAnchor.resolve`, design
#1333 §4.1) is the latest of dash start, job completed, job unassigned and this resume, so paused minutes never
count and a declined or expired offer never restarts the wait. `idleEnteredAt` is NOT the anchor: every offer frame
clears it, and it re-stamps when the dasher leaves the receipt rather than when the job completed.

**The delivery-receipt window is receipt-SHAPE-keyed (#1033 layer 1):** a COLLAPSED receipt
(`parsedPay == null`) arms `GraceConfig.receiptExpandGraceMs` (8 s, per-platform through
`TransitionPolicy`) instead of the 2.5 s `authoritativeGraceMs`, because a collapsed receipt states a
total and nothing else — a completion committed off one is priced by the #691 `OFFER_PAY` estimate,
and the fielded 2026-08-23 expansion landed 3.9 s later, 1.3 s past the old window. An EXPANDED frame
keeps 2.5 s and, through the arm's `minOf(existing, new)`, TIGHTENS the widened deadline the moment
it arrives; a PostTask frame that parses no receipt at all keeps the pre-#1033 timing (fail toward the
old behaviour). Cost: a receipt that never expands commits ≤ 5.5 s later; the receipt bubble is
unaffected (it fires on the PostTask frame, not the commit) and the #596 T2 next-offer guard tolerates
it. **Layer 1 is also the ONLY path that lands an expansion in the STACKED shape** (accept the next
offer off the receipt, then expand it): layer 2's ownership rule refuses that case outright — see §5.

**Every receipt read is evidence, and a late frame needs a quiet episode (#1598).** The PostTask arm
computes the read's proof once (`receiptCoverageAt`, strict: §5 "Receipt evidence and strict coverage"),
records it through `observeReceiptEvidence` and caches it beside the receipt. The evidence episode
(`PlatformRegion.openReceiptEvidence`) shares the #1460 continuity rule (`receiptEpisodeContinues`, the one
owner the settle gate's `receiptEpisodeKey` also reads): it survives the receipt and the offer overlay
reached from it, and any other flow-bearing frame or `endSession` clears it; a flow-less timer does not,
so a retire committed on its timer keeps the episode, and with it the proof, across the close. The automatic expand's
once-per-episode mark (`receiptExpandSeenAt`, #1672, `04-side-effect-engine.md`) is the third reader of the rule. It is not
dropped by recovery: replay re-derives it and the evidence keys dedup. `possibleWorkSeq` counts fresh
offer presentations (the replace arm of `pushOrReplaceOffer`; never an enrich or a same-presentation
variant), and a receipt FRAME read after its job closed re-prices only while it still equals the
episode's `possibleWorkSeqAtOpen`. Cost: a proven single drop whose receipt expands after the close keeps
the mint's receipt total, without the tip/base split, whenever any offer appeared in between.

**Whole-job settlement decides at the close, never mid-job (#1601).** Each pay-bearing evidence revision is also
recorded on its job (`trackJobReceiptRead`): on `Job.receiptReads` while the job is live, and, after the close, on the
closed-job marker (`PlatformRegion.closedJobSettlement`) only for a record it already tracks (the same episode). The
proof (`jobSettlementAt`, §5 "Whole-job settlement") is asked at three points: `completeActiveJob` (every close: the
receipt exit, the T1 retire, the T2 close, an abandon), `endSession`'s teardown, and each changed post-close read. The
teardown asks on the PRE-flush region: `flushAtShiftEnd` empties the offer pool, which clause 10 reads, so the decision
runs first; the honored-retire maturity gate is read off the same pre-flush region. Two counters feed the proof:
`acceptResolveSeq` (bumped wherever an accept resolves; a job keeps its own value as `Job.ownAcceptSeq` at its mint, and
each tracked record snapshots it when FIRST seen, `JobReceiptRead.acceptSeqAtFirstSeen`, kept across its revisions, so
"another accept before the paying read" is processing order, never `acceptedAt`, which a pooled link sets to
`min(leftAt, edge)`; clause 10's pool windows end at the same first sighting) and
the dropoff activation stamp (`Job.dropoffActivatedSeq`, `possibleWorkSeq` when each dropoff first becomes the active
task, stamped by the step wrapper). The marker is cleared when another job becomes active (`closeSettlementWindow`,
beside the #1033 R1 rule) and at `endSession`. **Ordering invariant:** `EffectMap.diffJobSettlement` runs after
`diffDeliveryCompletion` and `diffReceiptEvidence`, so a `JOB_RECEIPT_SETTLED` always sequences after the same step's
`DELIVERY_COMPLETED`s and `RECEIPT_OBSERVED` (`JobSettlementSessionTest` pins both); its key is the decision revision
(`log:JOB_RECEIPT_SETTLED:<jobId>:r<n>`), and decisions travel in `RegionDecisions.jobSettlements`, never in region
state. A T2 close settles: the accept that closes the job resolved after the paying read was on screen, so it cannot
own it.

**A dash end ABSORBS a standing task retire (#1078) — it never discards it.** The destructive slot
holds ONE pending, and both `SESSION_END` arm sites used to REPLACE whatever stood in it. Fielded
2026-09-08 (build 8028691a, db seq 2007/2008): the dropoff screen gave way to `dash_along_the_way`,
arming a `TASK_RETIRE` at 17:43:43.859 (deadline +10 s); the dash summary armed a `SESSION_END` over
it at 17:43:52.265 — **1.614 s before the retire's own deadline** — and the retire, with it the
evidence that the delivery finished, was gone. At the `GRACE_COMMIT` (17:43:54.707) `endSession`
force-stamped `completedAt`, and `mintQualified`'s amdt-#5 T3 guard correctly refused to mint a row
for an unqualified force-stamp: **$21.00 delivered, no `DELIVERY_COMPLETED`, no row, not one WARN** —
only the `DASH_STOP` + `DELIVERY_CONFIRMED`-same-instant signature.

The fix is a new nullable field, `PendingDestructive.absorbedRetireSince` (`:domain`, additive and
snapshot-compatible; only meaningful on `SESSION_END`, a `TASK_RETIRE` never carries one). Both arm
sites — the summary arm (`updateLifecycle`, `Flow.SessionEnded`) and the Online→Offline mode arm —
absorb through **one predicate**, `absorbableRetire()` (`SessionEndArm.kt`), so they can never
disagree about what a teardown may honor. It takes a standing `TASK_RETIRE`'s own `since`, and only
when that retire's PROVENANCE (`armedFromFlow`, #596) says the task it retires actually finished:

- `Flow.OfferPresented` is **refused** — the dasher stepped off the task to deliberate on a mid-route
  add-on, so that drop is not delivered. `retireActiveTask` already refuses to close the job on such
  a retire; honoring it at a dash end would mint a completion AND an offer-pay share for undelivered
  work, which is #1078's own failure mode pointed the other way.
- `Flow.PostTask` is **refused** — a receipt-armed retire's completion is already minted by the
  PostTask-exit block on the frame that left the receipt. Honoring it again at the teardown emits a
  SECOND raw `DELIVERY_COMPLETED` for the same task: the engine's per-task `effects_fired` key hides
  it live, but a replay (and any consumer counting raw effects) double-counts.
- A **null** `armedFromFlow` is refused: unprovenanced evidence is not evidence (#745).

**Delivery evidence is an ADDITIONAL condition** (#615/#1101/#1315). T1 close, absorption and
endSession share one standard — arrival OR a completion-steps tap the dasher did not navigate away
from (#1315). The active task must be an EVIDENCED, un-unassigned DROPOFF. A gift sheet can supply
the tap without an arrival stamp; a SESSION_END armed inside that drop's retire window now absorbs
it and honors the completion once the retire matures, minting `DELIVERY_COMPLETED` just as T1 does.
When the tap is the only evidence, the honored instant is the later of the retire's `since` and
`completionStepsAt`; an arrived drop keeps the retire's `since` (#1315). A different navigation
screen clears both witness fields during accumulation and resume, including the geofence refusal.
**Accepted residual (Astra r3 of PR #1321):** a refusal or navigation frame that arrives only AFTER the
retire grace has already committed the tap-witnessed drop cannot undo it — `DELIVERY_COMPLETED` is append-only — exactly
as an ARRIVED drop abandoned inside its retire window closes today (#1101 class). A refusal rendered when the tap is
refused (the realistic ordering) lands before the retire and clears the witness.
`completedInline` lets `isDeliveredEvidenced` read the committing retire consistently at each gate.
Provenance still requires a watched retire: evidence is an extra condition on rule 1, never a
substitute for the standing retire (the rejected rule 2 below).

**The retire's DEADLINE is absorbed too, as a FLOOR** (round 5, `absorbedRetireDeadline`). Absorbing
moved the evidence into another slot but was shortening the window it stood in: a summary arriving
1 s into a 10 s retire replaced a deadline 10 s out with one 2.5 s out, so the honored completion
committed EARLIER than the retire's own expiry would have — and a contradicting `task:unassigned`
frame that master's retire would still have been standing for arrived after the commit and could no
longer disown it. Both arm sites and the summary's tighten branch therefore take
`maxOf(candidate, absorbedRetireDeadline ?: candidate)`: a dash end may be DELAYED to the retire's
window, never pulled ahead of it. `withWakeIdIfDeadlineMoved` mints a fresh wake when the deadline
moves, so the timer follows; the `DASH_STOP` payload's `endedAt` is `since` and is unaffected. On the
fielded 09-08 timing (summary 8.4 s into the retire) the summary's own deadline is already the later
one and nothing changes. `recoveryHygiene` SHIFTS the floor by the same delta it applies to
`deadline` (round 6): it is a boundary in the same clock, so a re-base that moved one has to move the
other. Left at its stale pre-crash wall value it sits in the past after any real downtime, and a
summary RE-RENDER after the restore tightens straight through it. `absorbedRetireSince` is
deliberately not shifted — it is a historical domain instant (#732 stamps the honored completion at
it), not a window boundary.

**The honor itself is MATURITY-gated, and the emitter agrees with it BY CONSTRUCTION** (round 6). The
floor gates the pending's DEADLINE, but not every teardown arrives through that deadline: the mode
arm's `IdleFields(startingSession = true)` shortcut (#279-B) calls `endSession` on the spot, so a
retire with seconds still to run — seconds in which a `task:unassigned` frame could have disowned it —
was honored anyway. A dash ending early is confirmation that the DASH ended, not that the retire
matured, so `endSession` honors only from `absorbedRetireDeadline` onward and force-stamps before it.

The honored branch returns the task id in `StepDecisions`; `mintQualified` consumes that decision
(#1423). `Task.honoredRetireAt` remains durable history. A timestamp alone cannot distinguish a
force-stamp from an honored retire: the summary and idle frames may share an instant, or the clock
may roll back. Every refusal (immaturity, disown, lazy-expiry refusal) leaves the retire decision
absent, so the effect side needs no second predicate. `mintingDropoffTasks` deliberately keeps its
pre-step structural evidence: it supplies the apportionment denominator, including when called by
`decideReceiptReprice` before teardown has recorded its retire decision. That denominator and its
payloads are unchanged.

The tighten branch keeps an already-absorbed value, and its two halves move TOGETHER — a `since` from
one retire beside a `deadline` from another would be a floor belonging to neither.

**A "rule 2" was designed, reviewed and REJECTED** (round 2): absorbing at the AUTHORITATIVE summary
whenever an ARRIVED, un-unassigned dropoff was still active would have covered the retire-less 09-05
sighting on the reasoning that the platform does not let a dasher end a dash with an active order —
but it fabricates a completion, and an offer-pay share, for an arrived drop that was cancelled or
unassigned through a path the sensor never captured, and for a misrecognized summary. Fail-null beats
fail-wrong (#745): the machine records only a delivery it watched finish, so that shape stays on the
T3 side and is now made LOUD by the #1095 tripwire instead.

**An authoritative abandon disowns an absorbed retire.** The lazy-expiry branch's #736 same-frame
supersession is extended, and since round 3 it has ONE owner, `disownAbsorbedRetire`, called from
BOTH the commit frame and — because a `task:unassigned` frame arriving INSIDE the window falls
through `updateLifecycle`'s `Mode.Offline` early return, where `abandonActiveTask` is unreachable —
from a site just ahead of that return. It has two inseparable halves: `absorbedRetireSince` is
cleared (so `endSession` force-stamps and the T3 guard refuses the mint) **and** the active task is
marked `unassignedAt`. That marker remains the durable abandonment history read by the close-out
`unassignedAt` skip, `isJobPhysicallyComplete`, and `detectAcceptMismatch`, and lets `TaskEffects`
emit `TASK_UNASSIGNED`. The step returns no retired-task decision for this refusal; the effect side
no longer re-derives it from the pre-step pending (#1423).

**A completion the PostTask exit already minted is recorded PER TASK** (round 4). The exit block
mints the drop the receipt was about and leaves it ACTIVE — its `completedAt` is stamped only when
the retire commits — so on a later step neither `recentTasks` nor the current pending's provenance
can say the mint happened, and a re-entry (receipt → back to the same dropoff screen → idle → dash
end) let the teardown honor a FRESH, absorbable retire and emit a second raw `DELIVERY_COMPLETED`.
Round 3 derived the answer from the job-wide `exitedPostTask` flag plus `lastAnnouncedPostTaskTaskId`
and that was wrong three ways — in a stacked job D1's exit latches the flag while D2's receipt moves
the announce id, so D2 read as already-minted before it ever exited (a silent LOSS); an identity-less
task whose exit the #498 firewall refused read as minted; and a `ParsedFields.None` PostTask that set
no announce id read as not-minted, leaving the double emission in place. So the eligibility is now
ONE pure function, `exitMintCandidate` (the acted `PostTask` → non-`PostTask` edge, the
`receiptSubjectTaskId` subject, #596 amdt 2's unscoped-fallback guard, and the #564 phase / #653+#498
identity / #736 unassigned firewalls — the emitter has no eligibility logic of its own left), and the
stepper's `stampPostTaskExit` calls that SAME function on the same acted-flow edge (`actedFlowEdge`)
and records the taskId in `JobReceiptAnchors.exitMintedTaskIds` (`:domain`, additive, defaults to
empty). `mintedAtPostTaskExit(taskId)` is a set lookup — and since round 5 it is read **only** as evidence
for the #1095 tripwire and its floor, never as a mint gate. Round 3 also used it to skip the close-out
sweep's arm (b); that is fail-toward-LOSS under a crash, because `StateManagerV2` snapshots before the
exit's effect is durably written, so a restored region can claim a completion that never reached
`app_events` and the skip would suppress the retry master permits — a permanently missing row, the
exact class #1078 exists to fix. A duplicate RAW emission is the lesser evil: master already does it
on this path and the engine's per-task `effects_fired` key (`log:DELIVERY_COMPLETED:<taskId>`)
collapses the two into ONE durable row, which is what the tests assert. As tripwire evidence the same
record fails toward QUIET — being wrong can at most stop a WARN. Two accepted over-reports, both in
that quiet direction: a rule-driven `TASK_COMPLETED` trigger override replaces the mint at the emitter
and the stepper cannot see it (no checked-in ruleset declares one), and a PostTask exit straight into
`task:unassigned` records the id while the emitter, reading `unassignedAt` on the post-step task,
mints nothing.

**One session-attribution rule for a closing job**, `closingSession(prev, next)` (round 3, corrected
in round 4): `next` when the session SURVIVES the step — a #1029 settle park can commit on the very
observation that closes a job, so `next` holds the total this step decided — `prev` when the session
ends or changes, because the closing job lived there, and `next` again when nothing was live before
the step (the first captured frame of a dash can mint the session and the task together). The
close-out sweep's id AND `sessionEarnings`, `diffReceiptReprice`, `diffJobClose` and `diffTask`'s
PREDECESSOR-task edges (`DELIVERY_CONFIRMED` on the retiring task, `TASK_UNASSIGNED` + its bubble)
read it. `diffTask`'s NEW-task edges (`PICKUP_NAV_STARTED`, arrivals, nav starts, their bubbles) keep
the live next-first read: on a step that ends dash A and mints dash B, B's own first pickup belongs
to B. The pickup→dropoff edge splits BOTH ways in one place (round 5): the `pickupConfirmSweepEffects`
call confirms PREDECESSOR pickups and takes the predecessor id, while the `DELIVERY_NAV_STARTED`
beside it is a new-task edge and keeps the live one — and because the confirm's per-task
`effects_fired` key is shared, the wrong attribution is the one that would have landed.

**Two accepted fail-null residuals**, both leaving master's own failure direction in place rather
than guessing: a genuine delivery whose ARRIVAL frame was never captured is not absorbable (the #615
gate), and a retire restored from a pre-#596 snapshot with a null `armedFromFlow` is not absorbable
(unprovenanced evidence is not evidence). Each ends as an unhonored teardown — no row, exactly as
before #1078 — and each is now LOUD through the #1095 tripwire instead of silent. Tracked as #1101.

`endSession` then honors it: `completedTask = activeTask.completedInline(honoredAt)` (the one
spelling of the retire copy, `JobCompleteness.kt`) instead of the unqualified
`copy(completedAt = timestamp)`. The three retire commit sites return the retired task's id in
`StepDecisions`; `mintQualified` reads that decision for the close-out mint, completeness mask, and
tripwire. `PlatformRegion.retirePendingForMint()` still supplies structural retire evidence to
`mintingDropoffTasks` and `ReceiptRepriceEffects`, preserving the apportionment denominator (#1423).
Receipt re-prices likewise travel in `StepDecisions`, never in region state; replay rebuilds them.
**The T3 guard is untouched:** an end with nothing absorbed still force-stamps and mints nothing.
The cancel path needs no code — a task-flow frame inside
the window clears `pendingDestructive` outright, and the absorbed value goes with it.

**#1095 — the #810 job-close tripwire sees EVERY close edge.** `JobCloseEffects.diffJobClose` v1
required the session to survive the step with the same id, which put the `endSession` teardown out
of scope — the second silencer on the 09-08 loss. That guard existed purely to stop the same-step
stale-end + fresh-mint shape being logged against the NEW session, so it is replaced by the fix it
stood in for: the event and WARN are attributed to the job's OWN session
(`prev.session?.sessionId ?: next.session?.sessionId`). Two more changes make the teardown legible:
its evidence is the mint-qualified view (`next.recentTasks` masked by `mintQualified(prev, …)`,
widened in round 4 by `mintedAtPostTaskExit` so a normal receipted delivery whose dash ended before
the receipt's retire expired is not read as a lost drop), so `endSession`'s force-stamp cannot
silence its own close; and the pure detector gains
`minAccepts: Int = 2`, with the caller passing **1** for exactly one shape — the session ENDED, the
qualified evidence holds NO completed dropoff of this job, and the job DID reach an ARRIVED dropoff.
That names "the dash ended over a drop the dasher stood at and nothing was ever minted for it" in
lifecycle evidence alone (principle 8 — no platform literal), and deliberately leaves three
neighbours at the 2-floor: a coarse `task:active` job that never rendered a dropoff, a pickup-only
teardown, and a receipt-backed delivery with no arrival frame (its completion is qualified). WARN text and level are
unchanged (P7: ids, counts and hash prefixes only), as is the `EffectMap` ordering — `diffJobClose`
still runs after `diffDeliveryCompletion` so the store evidence is complete (see §5's Tier-1 note).

**Offers are platform-owned** — `pendingOffers: List<PendingOffer>` on the `PlatformRegion` (#438
B3, moved off the shared global R0 slot so concurrent platforms don't collide; N≥1 satisfies
ADR-0007, N>1 waits on #251). The lifecycle (`OfferLifecycle.kt` on the stepper, `OfferEffects.kt`
on `EffectMap`) runs on THIS platform's own observations: push/replace/enrich on `OfferPresented`,
click-latch (#594 decline-commit), eval-land by `offerHash`, leave through `leavePresentation` (the offer pool,
#1119 S2, below).
**Future rule (#251/#858, not implemented):** when the board is evaluated (evaluate-all + rank, 07-25 ruling), a card expiring must not trigger re-evaluation of the cards already evaluated.
**Offer identity is presentation-scoped (#830), with ruleset-declared identity (#1069):**
`ParsedFieldsFactory.buildOffer` hashes a parsed `assignmentId` as `sha256("assignment|" + assignmentId)`
into `assignmentIdHash` and uses it as the EXACT `presentationKey`, never a scoring or `offerHash`
input. Otherwise the rule's `presentationIdentity` literal selects `store` —
`sha256(storeNames|orders.size|orderTypes)`, the STABLE subset used by Uber — or `economics` —
a null key, replacing on any hash change, the fail-closed DEFAULT. A false MERGE loses an offer's
presentation and inherits its predecessor's latches; a false SPLIT only costs a duplicate
presentation. Fielded evidence (2026-10-05, 1,142 offer envelopes) shows every DoorDash card since
mid-September uses the 8.97.8 Compose card, renders no `assignment_id_text`, and never re-quotes
within a presentation (the two pay-change pairs within 12 seconds across 110 runs had different
routes: new offers). The legacy View card parses its per-assignment UUID; the Compose branch
uses the economics default. `offerHash` still folds in the ticking pay/distance/time. On a
live-re-quoting card (Uber re-renders pay/miles/minutes every few seconds), a different-hash frame
carrying the SAME non-null `presentationKey` as the offer currently on screen is an
**enrich-as-variant** (update `offerHash`/`offerFields`/targets, CLEAR evaluation → re-eval, but
KEEP `presentedAt` + all click latches + the speak-once `PendingOffer.firstEvalLandedAt` + the instance id), NOT a
replace — so the offer never leaves, no accept latch is discarded, and
`AppEffect.SpeakOffer` fires ONCE per physical presentation while `PostOfferNotification` still
live-updates every landing. The `OFFER_EXPIRY` re-arm on a variant keeps the deadline anchored on
the original `presentedAt` (churn can't extend the TTL) and carries the new hash; the stale old-hash
heads-up is cancelled (`BubbleManager.offerNotificationId` is per-hash). Fail-CLOSED +
platform-agnostic (P8): a null `presentationKey` degrades to replace-on-any-hash-change — a false
MERGE is impossible, and there is no `Platform` branch. A genuinely different presentation still
REPLACES. A REPLACE takes the old offer off the screen through `leavePresentation` (#1119 S2): a committed decline
or an accept click is decided there, anything else waits in the offer pool `via REPLACED`, while offer 2 gets its
own presentation, instance id, `presentedAt`, and fresh click/speak latches. **Presentation KIND (#881):** a ruleset may parse `offerKind: match|direct` (Uber
discriminates on the card's own CTA); it rides `ParsedOffer.offerKind` → `PendingOffer.offerKind` (a
read-through, never a copy) → `OfferPayload.parsedOffer`, is NOT an input to scoring / `offerHash` /
`presentationKey`, and is null on any platform whose ruleset lacks the concept. Its one consumer is
the replace path: a DIRECT offer landing over a MATCH one is the platform's EXPECTED
direct-preempts-match hand-off: the old offer leaves `via SUPERSEDED_BY_DIRECT` (its shift-end row reads
`"Superseded by direct offer"`), and a decline or accept decided at that edge posts no chat line; every other
pair is a plain replace. Kind-keyed, never `Platform`-keyed. **Display vs identity on a stacked card
(#882):** an Uber `Delivery (N)` card renders the type chip above ONE visible store line, so the
chip used to win both store reads. The uber rule negates `^Delivery \(\d+\)$` on the **top-level**
`storeName` list ONLY (`ParsedOffer.displayStoreName`); the `orders[]` list DELIBERATELY still reads
the chip, keeping `presentationKey` chip-anchored and therefore immune to the card cycling which
store it shows (mirroring the negation would trade a display bug for a replace-storm; the
divergence is documented at both sites). Every human-facing read goes through the
`ParsedOffer.displayStores`/`displayStoreText` SSOT (evaluator `merchantName` → TTS/ledger/store
resolution, `FlowCardSnapshot.Offer.storeNames`, the fold's eval-less fallback), which prefers ≥2
real order stores, else the card headline, else the order list — so DoorDash (no top-level
`storeName` parse) is byte-identical. Review-round additions: a parsed assignment token also enters `offerHash` (two assignments with identical economics must not share a hash, or the same-hash arm merges them before the key is consulted); a present token whose digest fails yields NO key (never the store fallback); a REPLACE now logs the replacing offer's own `OFFER_RECEIVED` (`AppEffect.LogEvent` is the only `app_events` writer — a rule `log` effect is a debug line); `presentationIdentity` is one entry in `StateMachineContract.PARSE_DECLARATION_LITERALS`, validated by `RuleCompiler` in the `{literal}` or bare-string form and offered as an enum constant by the census draft tool (`RuleAuthoringVocabulary.PRESENTATION_IDENTITIES`, pinned equal). One-time effect: an offer restored from a pre-#1069 snapshot keeps its store key, so its next re-render logs one spurious "Replaced by new offer".

**Incremental offer quotes (#1121).** `OfferQuoteBasis` defaults to serialized TOTAL. INCREMENTAL
returns a non-null NOTHING/UNKNOWN evaluation with placeholder score zero, bypassing every automatic
verdict. `hasDistanceMetrics` requires TOTAL and positive distance: raw incremental pay, distance,
items and platform delta minutes remain visible, but costs, net, rates, score and full-time estimates
are unavailable. Bubble, compact/expanded notification and TTS say add-on and no verdict; delta
minutes are extra time, never a completion ETA. `RecordFolds` applies the same gate to estimate
columns and fuel/non-fuel splits. Explicit acceptance keeps gross and distance, leaves net/handling/
full-time null even without an evaluation, and carries the basis into `AcceptedOfferEconomics`.
An INCREMENTAL accept in `appendAddOn` mints `stopCount − |new pickup hints|` dropoffs (floored at 1
(an add-on is at least one new order; the zero floor stranded the new order when tracking began mid-job),
null (3+-digit route, or a pre-#1304 journal row) or out of 1..8 → 1), never `orders.size`, because the card lists the owned order too
(#1304, fielded 2026-10-09 ×3).
`quotedItemCount`/`offerUnitCount` are null for an INCREMENTAL accept.
A job containing an increment has no complete blended net/rate/time. #1119 S2: the offer pool matches an
ADD_ON card only on the stores new to the job it was presented over (all of them with no live job), and a
pooled add-on whose work appears inside a live job stays unlinked until S3 (#1600). Marginal scoring and route
recomputation remain out of scope.

**Offer scope (#1119 slice 1).** A parsed STANDALONE offer accepted over a live job that has not
proven complete closes it through the whole-job abandon: un-arrived drops and unconfirmed pickups
are unassigned; an ARRIVED (or complete-steps-witnessed) un-completed drop completes at the accept
instant and is mint-qualified through `Task.staleCloseCompletedAt`; already-evidenced drops are
untouched. That arrived drop's `completedAt` is the accept instant, an UPPER bound on the real delivery
time; dwell/mileage folds read `arrivedAt` and are unaffected. Touched copies go to the tail of
`recentTasks` so same-step cap eviction removes untouched history, and pre-step fallback recovers
only copies that were already delivery-evidenced. The old active task is cleared, the job closes,
and a fresh job mints. ADD_ON appends; an unparsed accept keeps the append path. The #596
physically-complete check runs first, closing and minting even for the same offer hash; a re-accepted
owned offer over a still-open job is then a no-op before the standalone close. A legacy serialized offer
with absent scope derives it from the quote basis (incremental → ADD_ON, otherwise STANDALONE);
fresh parses set it explicitly. At compile time, `quoteBasis: incremental` requires
`offerScope: add_on`. Only DoorDash declares `add_on` today; Uber's add-on form is unlabelled and
inert until #826 lands (see the rule's comment).
Residual risk: a standalone card that really was a stack (never observed in 918 fielded offers)
splits one job in two; an arrived drop is paid as a normal completion would be (the same
exposure today's displacement stamp already carries); an un-arrived one is never paid.

**Offer outcomes and the offer pool (#1119 S2).** A Compose control emits no click for a human tap, so on the
8.97.8 card an accept or a decline can only be seen in what the screens do next. Every presented offer leaves the
screen through ONE function, `OfferPool.leavePresentation` (a frame of another flow, a replacing card, a
direct-over-match supersession, or its own `OFFER_EXPIRY` timer), with one of three results:

- a committed decline (`declineCommittedAt`, the confirm-sheet click) → `OFFER_DECLINED` at the leave;
- an accept click (`isAcceptLatched`) → `OFFER_ACCEPTED` at the leave; leaving by a frame it stays as the
  accepted survivor (below), by a replace it drops (#526 supersession/revocation);
- anything else enters the platform's shift-long pool, `PlatformRegion.offerPool`, as a `PooledOffer`: the offer
  with its `targets` emptied, `leftAt`, the leave `via` (`FRAME`/`REPLACED`/`SUPERSEDED_BY_DIRECT`/
  `EXPIRY_TIMER`), its session, and its candidate stores — the `StoreKeys.normalizedChain` of every order's store
  for a STANDALONE card, only the stores new to the live job for an ADD_ON card (`AddOnStops.newStores`, all of
  them with no live job). No event is logged at that leave.

The outcome is a stepper decision (`OfferOutcomeDecision` on the step's `RegionDecisions`); `OfferEffects` emits it
first in the offer diff, keyed `log:<type>:<instanceKey>`. `PendingOffer.instanceKey` (`"<platform wire>:
<presentedAt>"`, minted with the presentation, kept by every enrich) is the one identity every pool entry, expiry
timer payload (`OfferExpiry.instanceId`), outcome payload (`offerInstanceId`) and effect key reads, so an instance
logs one outcome however its leave, link or shift end replays. The job-graph dedups in `JobAcceptFlow` stay on
`offerHash` (a re-presented same offer must not split a live job). The chat line fires on a link or a confirmed
decline; a pooled offer posts none.

**The work edge.** `poolWorkEdge` runs in `updateJobLifecycle` after the accept-survivor consumption, on a task
frame that names a store (`TaskFields.storeName`, not blank, not `Unknown`). The candidates are the pool entries
whose store set holds that store's chain key; nothing orders them (no recency, no scope preference):

- **fresh work** — no live job, or the live job is physically complete (`startsNewJob`, the #596 T2 predicate,
  extracted from `consumeAcceptIntoJob` with `closeCompletedJob`): one candidate LINKS — removed from the pool,
  `acceptedAt = min(leftAt, edge)`, consumed through `acceptInputsFromPending` + `consumeAcceptIntoJob` exactly as a
  click accept, `OFFER_ACCEPTED` with `decidedAt = acceptedAt` and `linkedJobId`; two or more TIE — the finished job
  closes, a bare job mints, and every candidate records the job in `ambiguousJobIds`; nothing links (WARN);
- **a stale job (OQ2)** — a live, unfinished job and exactly one candidate that is STANDALONE, presented after the
  job started over a non-task flow, at a store the job does not own → links through the slice-1 stale close;
- anything else → null (today's absorption).

`lastAcceptResolvedAt` is stamped at a link before any T2 close, so the close-time re-price ask keeps refusing an
accept resolved over the receipt. `possibleWorkSeq` (#1598) is unchanged and is already the right counter: it bumps
on every fresh presentation, which precedes every pool entry in processing order, the late-frame guard compares it
by processing order, and a new-work edge needs no bump because any new job clears the closed-job marker and a live
job refuses every re-price.

**The decline sheet demotes, it does not decide (council round 6).** At a frame leave, an entry is DEMOTED when its
LAST confirm-sheet sighting (`declineSheetSeenAt`, from a screen whose rule declares `state.offerSurface:
decline_confirm`) is at or before the leave, its countdown was parsed (`countdownExpiresAt`) with more than
`countdownExpirySlackMs` (3 s) left, and no card frame of the same
instance arrived after that sighting (`PendingOffer.lastCardFrameAt`, stamped on the
fresh push and every enrich: the card coming back is the dasher cancelling the sheet). A demoted entry stays in the
pool, is never a candidate, and ends the shift `OFFER_DECLINED` with `declineEvidence = SHEET_WINDOW`. **The
sighting's age is not read (#1398).** `FrameGate` admits a frame only when its identity changes, so an unchanged
sheet is admitted once and `declineSheetSeenAt` holds its first frame; a dasher who read the sheet for more than 15 s
before confirming left outside the old `declineSheetWindowMs` (deleted) and the decline was pooled live, ending
`OFFER_NOT_TAKEN`. The card-back test and the countdown slack already separate a cancelled sheet from a decline,
and the sighting still commits nothing at the leave. **The
timer arm (#1610):** an expiry-timer leave counts ANY sighting, parsed countdown or not (the slack
check does not apply: the sheet stood until the countdown ran out), and the card-back test still cancels it. Before
#1610 a timer leave never demoted, so on a one-chain shift a run-out decline stayed a candidate all shift and tied
every later job at its chain; the desk measurement found 12 timer leaves, 5 with a sighting, 1 with the card back
and 4 demoted, none of them a true accept. **Tie guard:** a sole candidate at a store shared with a demoted entry
that left at most `demotionTieGuardMs` (60 s) before the edge is a TIE over both, never a link, unless the sole
candidate is STANDALONE and was presented strictly after the demoted entry left (#1610: the guard protects only an
older rival a false demotion could substitute; 0 fresh cards came between any of 132 true accepts and their work).
An equal timestamp, an older candidate or an ADD_ON candidate keeps the guard; the fresh-work and stale-job
branches read the same filtered list. The 2026-11-11 desk measurement (402
DoorDash presentations, 09-20 → 11-05) found the card back after the sheet in 0 of the 261 sighted offers without
accept evidence and in 9 of the 10 sheet-then-accepts, all of which reached the pickup within seconds; the
retired #1104 claim that "the card re-renders after every decline" was wrong. Residuals: a sheet-then-accept with
no card re-render loses its link (10-04, 1 of 131 accepts), and becomes a wrong link only when its work edge comes
more than 60 s later with a same-store rival in the pool.

**The store-less hold (council round 6).** A store-less task frame with no live job and a non-demoted pool entry
does not mint: it is recorded as `PlatformRegion.heldWorkFrame` (timestamp, flow, the acted flow before it,
rule id, parsed fields) for at most `storelessHoldMs` (10 s of `obs.timestamp`) or `storelessHoldFrames` (3 task
frames). The first store-bearing task frame inside the hold runs the work edge from the held frame (one job, one
task, both started at the held frame). At either cap, on any non-task frame, or when the edge finds no candidate,
the held frame is replayed into today's bare mint (`mintBareJob` + `updateTaskLifecycle` on the held frame), and
the frame that ended the hold steps on that; a link instead replays the held frame's task lifecycle on the linked
job, so its arrival, customer, deadline and shopping fields stay. Before that replay the held task takes the
releasing frame's store (same phase only; blank and `Unknown` count as no store, the one predicate the hold's
entry uses), so a releasing navigation frame updates the same pickup instead of reading as a stacked-pickup
transition. A flow-less observation (a push, a flow-less click) neither counts toward the frame cap nor ends a
hold; only the time cap applies to it. A non-task acted flow (Offline, a dash summary) releases a standing hold
into the bare mint at the top of `updateLifecycle` (`releaseInterruptedHold`), before those flows' early returns.
A dropoff released from a hold announces its leg (`DELIVERY_NAV_STARTED`) with the task's preserved start time.
The time cap is checked on every observation
before the stepper's early returns (`lapseHeldWork`), and the hold arms its own `STORELESS_HOLD` wake (a
`WakeBearing` installed by `heldWorkWindow`, a region timer), so it ends within the cap even when no later frame
arrives. Offline-to-Online healing mints nothing while offers wait in the pool: the work edge decides. No adoption,
no placeholder husk. Recovery replays the hold from the journal; `recoveryHygiene` drops one past its deadline and
`pendingDeadlineTimers` re-arms a kept one; `endSession` clears it. A link keeps the entry's earlier
`ambiguousJobIds`, and the tie guard measures to the edge's own observation.

**The shift end.** `endSession` first runs `flushAtShiftEnd` at its committing frame: a still-presented card gets
`OFFER_DECLINED` (committed decline), `OFFER_ACCEPTED` (latched) or `OFFER_NOT_TAKEN` ("On screen at shift end");
every pool entry gets `OFFER_NOT_TAKEN` (`decidedAt = leftAt`, its own session, its `ambiguousJobIds`) or, demoted,
the inferred `OFFER_DECLINED`; the pool empties. INFO summary line per shift.

**Recovery.** The pool survives a snapshot untouched (each entry's demotion was decided at its leave; the
presented offer's sighting is still scrubbed). `AppState.stateSchema` names the reducer generation; a restore whose
snapshot differs from `AppState.STATE_SCHEMA` starts fresh at `max(snapshot cv, latest journal cv)` and replays no
tail, so no old-reducer observation runs through the pool; with no usable snapshot over a non-empty journal it starts
fresh above the journal's latest version and checkpoints that too. Cost: the step that installs S2 drops a live shift's
in-memory state; install between shifts.

**History.** #1104/#1114/#1118 inferred the outcome at the leave: a click-less accept from the destination flow
(`destinationImpliesAccept`, a phased task screen over a non-task `returnFlow`), a decline from the sheet window.
About 40 % of real accepts left through an idle frame, a hybrid frame or the expiry timer, logged `OFFER_TIMEOUT`,
and minted a job with no offer (no receipt proof since #1598). S2 retires both inferences and `OFFER_TIMEOUT`
(history only). Stated costs: a store-less first work frame past the hold mints bare; Uber work never links (no
store on its task screen; its click path is unchanged); same-store ties link nothing for the shift; a pooled add-on
whose work appears inside a live job waits for S3 (#1600); a pooled offer has no outcome on the HUD log or the
running shift page until it links or the shift ends (the HUD's received count adds the pool, `liveOffersReceived`);
an offer we never saw can link an older same-store pooled offer (the INFO link line's "left Ns before" is the desk
check).

**Accept survives the offer-presentation edge** as an `acceptedAt`-marked accepted-pending-
consumption entry (this REPLACED the #526 accept stash + `AcceptStash` + `offerBelongsToRegion`,
all deleted): `OFFER_ACCEPTED` fires at the edge, and the survivor is minted by the task edge
(`acceptInputsFromPending`) with full economics + pre-created placeholders even across the
`waiting_for_offer` teardown race — cleared on supersession/revocation/session-end/accept-grace
lapse. It never enters the pool. The accept grace is **per-platform** (`GraceConfig.acceptGraceMs` — DoorDash
120s / Uber 600s, #762 D2), which also added the **phase-less `task:active` flow** (`Flow.TaskActive`, a coarse
platform's in-job token — a task flow for accept-consumption/mode-Online, but `toTaskPhase()`→null so it is inert
to task lineage). A per-offer `OFFER_EXPIRY` timer (instance-carrying payload, EffectMap-armed, no-ops on an
accept-latched offer) takes an overlay offer that vanishes without a frame into the pool `via EXPIRY_TIMER`.

**Pickup arrival anchors (#1141).** `task:pickup:arrived` is declared by the screens whose own chrome
states the arrival — `pickup_arrival` and, since #1141, the first branch of `pickup_wait_survey` (the
restaurant "Stay in your car / Merchant notified of your arrival" wait screen, anchored on the curbside
card's view id inside the `pickup_survey_view` host, rejecting the unassigned-confirmation and GoPuff
`Pickup steps` chrome). That branch PARSES the pickup task shape (store from `instructions_title` where
the contact card renders, hashed customer, `Pick up by` deadline, item count) so `TaskLifecycle` resumes
by store onto the right placeholder on a stacked job; a parse-less arrival would fall to `singleOrNull`
and mint a store-less pickup with ≥ 2 open placeholders. The survey-only renders stay flowless (the
#501 GoPuff posture). `TaskLifecycle` stamps only the FIRST arrival, so repeat renders are inert; the
fielded 16-minute wait that folded to 0.0 dwell was exactly this missing anchor.
#1306 adds `pickup_wait_survey` branch 1, a STRUCTURAL anchor — the at-store card itself (`at_store_contact_view` + `mx_contact_view` + `pickup_survey_view`), independent of which survey copy ('Merchant delay protection', 'What's causing your wait?', or none) the slot shows, because 8.101.8 dropped branch 0's curbside/'Merchant notified' chrome and the card appears only post-arrival in the whole corpus; the 8.9x 'causing your wait' at-store renders become arrivals too (they were), while the survey-only pre-arrival renders (no at-store card) stay flowless. The rule's two rejects are hoisted to rule level (#1222).

**Placeholders and store lineage.** An accepted offer pre-creates **symmetric placeholders**: one
dropoff per order AND one PICKUP per distinct store, each dropoff stamped with the minting accept's
`Task.mintedByOfferHash` (#997's per-drop↔offer provenance HINT, not an identity: placeholders
activate blind first-open, so the money side treats the drop's reconciled STORE as authoritative and
consults the stamp only when no store resolved — see §5). #1776: on a TOTAL card the drop count is the larger of
the order rows and the card's stated drops (`ParsedOffer.dropoffCount`, used only within 1..`MAX_ADDON_STOPS`), so a
two-customer shop at one store (one row, two stops) gets two drops and its first delivery no longer closes the job.
Residual (accepted in review): two customers in one batch whose names hash the same resume onto one drop task (the
#498 name-hash resume), leaving the second placeholder open; the next STANDALONE accept's whole-job abandon or the
shift end closes that job.
Pickup/dropoff screens resolve onto them
by hint/customer-hash keeping the offer-owned taskId; a stacked pickup displaces another without confirming
it (`PICKUP_CONFIRMED` comes from the confirm sweep at the pickup→dropoff edge). #1331: when the active pickup holds its own visit and the screen store's
`StoreKeys.normalizedChain` equals exactly one other pickup's chain (an open placeholder or a displaced,
unconfirmed visit; "Panera - Corporate" vs an active "Panera Bread"), `chainSiblingPickup` makes it a
stacked transition at any subflow: the active pickup is displaced with its data and the sibling activates
or resumes, so alternating order cards never move one visit between slots. A pickup whose data is not
its own is repaired by the #526 D4a swap guard (`maybeSwapMisboundPickup`), which moves the accumulation
onto the one other open slot the screen store names (exact chain while the active slot is store-less or
already holds that chain, else a shared leading token with that hint and none with its own); never on an
own-chain match or an ambiguous one. A dropoff's store is re-attributed from its pickup lineage
(`reconcileDropoffStore`, #526/#733/#745) via the **customer-hash join** (normalized,
cross-surface-stable): the drop's `customerNameHash` joins its pickups — all matches map to ONE
store → resolve it (exact single-match, unconditional); matches span ≥2 stores → the
earliest-confirmed store, but ONLY when this is the **sole activated dropoff** carrying that hash
(≥2 activated drops sharing it → INCONCLUSIVE → fall through, fail-null beats fail-wrong); a
0-match/inconclusive drop falls back to store-name-token match, never to a store outside its own
lineage. The former structural single-drop arm was DELETED (#745 — its
placeholder-count==physical-drops premise desyncs on per-order placeholders + the unparsed-offer
`dropoffCount=1` fallback). That same desync also left a same-customer multi-order job's leftover
TBD placeholder outstanding forever, defeating `isJobPhysicallyComplete` so the #596 T2 guard never
fired and the next offer folded into the finished job (the job-61 class); #749 added a **per-customer
coverage arm** (`JobCompleteness.kt`, evaluated only when the strict arm fails) that proves
completion from the pickup side — when pickups map 1:1 to orders (one trip per order, including
confirmed-store re-visits), their hash set IS the job's customer set, so "every customer hash has a finished drop with delivery evidence" ⟺ complete,
placeholder count irrelevant. The D6 join-miss WARN is edge-gated once per taskId
(`PlatformRegion.lastJoinMissWarnTaskId`).

**Same-store add-ons (#1315).** Dedup incoming store hints against OPEN pickups only
(`confirmedAt == null && unassignedAt == null`). `Task.confirmedAt` records the pickup→dropoff
sweep edge, including arrived, unassigned-free recent pickups of the job; pickup→pickup displacement
alone leaves a pickup open for fold-in and resume. A CONFIRMED pickup never absorbs a same-store
add-on: a revisit gets its own pickup placeholder. An open matching placeholder blocks resume
of an earlier confirmed or abandoned pickup; navigation resolves onto the new placeholder.
The #1304 incremental dropoff count subtracts
only stores new to the route (deduplicated against ALL pickups), not same-store revisit placeholders.

**JobCompleteness delivery evidence (#615/#1315).** A completed, un-unassigned drop needs either
`arrivedAt` or a complete-delivery-steps tap the dasher did not navigate away from afterwards
(`Task.completionStepsAt`). The click's recognized screen rule is stored as identity data in
`completionStepsScreen`: a later navigation frame of that same screen keeps the tap (the gift sheet's
35_win re-render); a different navigation screen clears both fields. A null screen context clears
on any navigation frame. ARRIVED, Idle and flowless geofence-warning frames keep the witness.
A different customer's navigation creates a sibling drop without transferring the witness.
A grace stamp alone remains insufficient. The tap uses the click observation timestamp and is
mirrored through `reconcileJobTasks`; it never substitutes for arrival in dwell/mileage. T1 close,
absorption and endSession use the same evidence standard, with retire provenance and maturity
still required for session-end honoring.
Residual: tap → back out → Idle with no further frame still closes on the grace, just like an
ARRIVED-then-abandoned drop today (pre-existing #1101-class behavior). A delayed click still stamps
whichever drop is active; the click's own `screenIs` gate bounds it to a drop-off surface.
The nullable defaults are additive to kotlinx JSON snapshots; no migration.

**A retire armed for an offer card runs from the card's last frame (#1777).** A `TASK_RETIRE` with
`armedFromFlow == OfferPresented` measures its leave-grace from when the card is gone, not from when it
appeared: each further card screen frame moves the deadline to that frame plus `gracePeriodMs` through
`withWakeIdIfDeadlineMoved` (a new `WakeId`, so the earlier timer's fire is inert) and keeps `since`, the honest
leave time. The lazy expiry skips such a frame even past the deadline, so it reaches that move instead of
committing (`heldByOfferCard`, the one predicate both sites read). Before this, an add-on read for more than
10 s over a shopping pickup retired and confirmed it while the card was up, and the store-less shopping frame
then minted a second "Unknown" pickup. A card that leaves to a sustained idle still retires the task at `since`;
a flow-less observation (a tap, a timer) never moves the deadline.

**A stacked job's quote counts at its completion edge (#1458).** A stacked or add-on job's
`DELIVERY_COMPLETED` rows land at the job's close, never drop by drop, so its quote counts once the whole
job is judged delivered. The judge is `isJobPhysicallyComplete` at the two edges: T1
(`retireActiveTask`: a dropoff retire commits and the job is complete; a retire armed on an offer card,
`armedFromFlow == OfferPresented`, never closes) and T2 (`consumeAcceptIntoJob`: an accept over a
complete job commits any pending retire inline and closes it). The close-out mint in
`DeliveryCompletionEffects` then writes one row per qualified drop, priced by `closeAttribution` or the
cached receipt; the projector folds them within one tick, so the headline moves about one retire grace
(10 s) after the last drop. An intermediate drop credits nothing, whether it was displaced by the next
drop's or the next pickup's screen or retired by its own grace. An add-on's drops join `Job.tasks`, so
the job waits for them too; an unassigned order never blocks the close and keeps its share off the
delivered drops. **Cannot judge** means no edge fired (an outstanding placeholder, a drop with no arrival
or tap, or the offer-card provenance): today's close stands, at the next accept (T2) or `endSession`
(#1489 tracks the never-activated-placeholder job). When a dropoff retire commits and its job stays
open, `logJobLeftOpen` writes one DEBUG line (tag `StateMachine`): the job and drop ids, the
outstanding, unevidenced and finished dropoff counts, the first failed #749 coverage gate
(`CoverageGate`), and whether the retire was armed on an offer card. It reads `completenessGap`, the pure
sibling of `isJobPhysicallyComplete` (one evaluation of each arm, null exactly when the predicate is
true); no decision reads it. Pinned by `StackedJobCloseTimingTest` (the October shapes J1–J6, add-on,
unassigned, offer-card last retire, single), `CompletenessGapTest`, and `StackedJobCloseE2ETest` (J2
through the engine, Room and the projector). Pre-existing and unchanged: a mid-stack PostTask exit with
no pay mints its drop inline as NONE and the close can never price it (#1490), and a split receipt
re-price group can show a transient double count (#1491).

**Per-offer crediting shadow (#1493).** `OfferCreditShadow` logs DEBUG lines prefixed `#1493 shadow` (`link:` at each
dropoff retire commit or displacement, `credit:` when a proven offer's own drops are all delivered, `write:` at each mint) and has no
state outputs; its proof rule and variants are in its KDoc.

**Unassign-via-help** (`Flow.TaskUnassigned` = wire `task:unassigned`, #736) is an **inline
(ungraced) abandon** of the active task: `abandonActiveTask` marks `Task.unassignedAt` and leaves
`completedAt` **null**. The `PICKUP_CONFIRMED` close-out sweep's `unassignedAt == null` FILTER is
the load-bearing defense that stops the seq-71 fabrication, and an explicit `unassignedAt == null`
filter in `isJobPhysicallyComplete` keeps an abandoned drop from ever reading as delivered —
whether it carries a null `completedAt` (inline shape) or a grace-stamped one (retro shape) — so
un-accounted keeps the job OPEN, never a false complete. It retires the abandoned drop's own
placeholder (by `taskId` for a dropoff-phase abandon — never a hash-join that could over-remove a
colliding sibling; by customer-hash for a pickup-phase abandon) and closes a single-order job on the
confirmation frame. Two commit shapes are handled: a **same-frame** abandon (an overdue
`TASK_RETIRE` lapsing ON the `task:unassigned` frame is dropped, not committed, so the abandon
supersedes it) and a **cross-frame retro-mark** (a help-flow retire that already committed on a
prior frame, edge-gated to the ENTRY into `task:unassigned` so a second consecutive frame can't walk
the mark onto another task; it stamps `unassignedAt` on the most-recently-retired task of the
still-open job — any phase, #752 — leaving `completedAt` intact and retiring that drop's placeholder
by `taskId` so a multi-dropoff job can still close). `Job.tasks` is reconciled EVERY step as the
**non-unassigned** lineage mirror (#752): an unassigned task lives on only in `recentTasks`, never
as an outstanding placeholder — so the #691 estimate denominator unions `job.tasks` ∪ the job's
`recentTasks` dropoffs (`OfferPayFallback.owedDropoffs`), letting a quoted-but-unassigned order
still divide the offer-pay split. It emits ONE `TASK_UNASSIGNED` event (own payload, read-model-inert
via the projector's liveness `else` arm, per-`taskId`-idempotent, fired for both the inline-abandon
and the retro-mark shapes) + an "Unassigned: <store>" bubble. A misread self-heals when a genuine
same-order frame resumes the task (the resume copy sites clear `unassignedAt`) — but ONLY while the
job stayed OPEN; after a single-order abandon the job closes and a later same-order frame mints a
NEW jobId the resume lookup can't reach (documented residual).

**#1312 — whole-job abandonment.** In the 10-09 session both orders ran on one task; the
second unassign confirmation was recognized but swallowed by the retro-mark gate, Idle appeared
5 seconds later, and the next accept was absorbed into the abandoned job. Confirmation wording
is not scope evidence. The next flow-bearing frame must be the Finding-offers screen, rule-declared
`state.idleSurface: no_orders` (`IdleSurface.NO_ORDERS`), with `flow: idle` and a policy-resolved
Online mode (`TransitionPolicy.resolveMode`, the seam every other edge reads; for Idle that is the rule's
`modeHint: online`, #1335).
Bare `Flow.Idle` is insufficient: `navigation_generic` is also idle, and a full-screen navigation
frame between confirmation and a surviving order must keep the job. Offline idle screens cannot
trigger this close either. A bare Looking-for-offers/progress render can flash while a sibling order
survives, so the marker declares the screen's meaning rather than proving abandonment immediately.
With no active task and an active job, the marked online screen after `TaskUnassigned` arms
`pendingDestructive(kind = JOB_ABANDON, armedFromFlow = TaskUnassigned)` for
`TransitionPolicy.jobAbandonGraceMs` (default 5 s, per platform). A live pending is preserved: the
single slot must not discard another destructive decision's evidence or wake. The #1054 installer
mints the wake ID and `ModeEffects.diffDeadlineTimer` schedules `GRACE_COMMIT` with `deadlineMs`.
Any task-flow frame cancels (the simpler retire-grace rule, without checking task identity), restoring
absorption; `OfferPresented` neither cancels nor commits, even past the deadline. `PostTask` clears
the abandon so #596 owns closure. Those frame guards precede lazy expiry. The matching
`GRACE_COMMIT` wake commits, as does any other non-task frame strictly past the deadline; a frame at
the deadline does not. Commit calls `abandonActiveJob(region, pend.since, observedAt)`, marking every
still-OPEN task with `unassignedAt = pend.since` — the original marked idle instant, never the timer
instant — while the close's receipt re-price and settlement decisions are stamped at `observedAt`, the
committing frame, exactly as the `TASK_RETIRE` commit stamps them (#1335). The abandon logs at INFO
(a milestone: job id, a fixed reason and counts, no raw text).
**A shift end inside the window absorbs the abandon (#1335).** A dash summary or an Offline frame arms
`SESSION_END` over the standing `JOB_ABANDON` the way it absorbs a `TASK_RETIRE` (#1078): one builder,
`installSessionEnd` (which also mints the wake id), records `absorbedAbandonSince`/`absorbedAbandonDeadline`, and the end's deadline is
floored at the abandon's (at arm and at the summary's tighten; `recoveryHygiene` shifts the floor with the
deadline). `endSession` then closes the job through `abandonActiveJob` at the abandon's `since` before the
teardown, so the shift's open tasks end unassigned rather than force-stamped. There is no maturity gate,
unlike the absorbed retire: the only contradiction an abandon has is a task frame, and that cancels the
end and the absorbed abandon together, restoring absorption. Residual: an online resume that cancels a
non-authoritative end drops the absorbed abandon with it (the job stays open), as it drops an absorbed
retire.
Recovery uses the generic `recoveryHygiene` remaining-window rebase and `pendingDeadlineTimers`
re-arm; the kind and original `since` survive, while the wake ID is fresh.
Open per phase: a dropoff until `isDeliveredEvidenced()` (`completedAt != null`, `unassignedAt == null`,
and arrival or `completionStepsAt` evidence), a pickup until CONFIRMED (`confirmedAt`, #1315).
A drop displaced en route by a pickup switch has a `completedAt` stamp but no delivery evidence;
it is abandoned too. A displaced pickup likewise stays open without confirmation (the fielded
"Panera Bread" slot displaced by the "Panera - Corporate" relabel). Existing `completedAt` stamps
are left intact, the #736 retro-mark precedent; the delivery sweep's `unassignedAt == null` filter
prevents those stamps from minting completions.
The tasks move into `recentTasks` with NO eviction on this step, even if the batch overflows the cap:
the close sweep must still see older delivered drops awaiting receipt-less completion. The next
ordinary capped task update trims the overflow. The non-unassigned job mirror is reconciled and
`completeActiveJob` closes the job with its existing receipt bookkeeping. Each newly marked task
emits one per-taskId `TASK_UNASSIGNED`, but the batch emits only one bubble (`Unassigned: N orders`
counting newly marked DROPOFF placeholders, one per order; the existing store message for one order).
No pickup confirmation, pay, or delivery row is fabricated for abandoned tasks; evidenced older deliveries remain eligible for their close sweep.
The normal `diffJobClose` tripwire still runs. Its existing accounting counts explicit unassignments
as resolved orders and keeps the two-accept floor for this in-session close, so the one-accept
fixture emits no `JOB_ACCEPT_MISMATCH`; abandonment is not an "accepted 1 / accounted 0" mismatch
under the current detector.
Flow-less recognize-only frames leave R0's flow unchanged and preserve the edge. A sibling task
frame or `OfferPresented` overlay between confirmation and Idle deliberately keeps the job for
absorption; an interlude does not re-open this edge. `TaskUnassigned → PostTask → Idle` still closes
through #596, without this abandonment sweep. Refusing the next add-on merely because the last
lifecycle evidence was an unassign without physical progress was rejected: a legitimate add-on
while a sibling survives would mint a fresh job and strand the sibling's placeholders. Absorption
is the preferred failure direction; marked Idle supplies the graced terminal signal (#527).


## The store leg in the state layer (#1729)

The state layer only CARRIES the store leg; no step branches on the distance basis or the platform.

- **Transient field.** `ParsedFields.OfferFields.pickupLeg` (set exactly when the offer's rule declares
  `distanceBasis: "delivery_leg"`, §2) is `@Transient`: no snapshot, journal row or event holds it, and after a
  restore it is null, so a restored offer evaluates on its parsed miles. The same-hash arm of `pushOrReplaceOffer`
  already replaces `offerFields`, so the frame that first shows the store's address updates the presented offer in
  place (same `presentedAt`, same instance).
- **The address diff.** In `diffOfferLifecycle`'s same-hash block, a presented offer whose `pickupLeg.address` goes
  null → non-null emits one `EvaluateOffer(addressRefresh = true)`: a hand-over to the evaluation already waiting at
  the edge (§4), never a second evaluation, and no `OFFER_RECEIVED`, cancel, speak or chat line. An offer with no leg
  never takes it. It reads parsed data only.
- **The request carries the presentation.** Every `EvaluateOffer` carries the offer's `pickupLeg` and its
  `PendingOffer.instanceKey` as plain data.
- **Pinned landing.** `landOfferEval`: an `EvaluationResult` with a non-null `instanceKey` (a result that waited at
  the edge) lands ONLY on the pending or pooled offer with that instance key and hash, or is discarded (DEBUG, a hash
  prefix). It never lands on a later showing of the same economics (the batch left and reopened inside the wait). A
  result with no instance key (every whole-trip offer) lands exactly as before.
- **The recovery retry (#1773).** `PendingOffer.evaluationRequested` is `@Transient` and true for every offer the
  machine builds (a decoded snapshot too). `recoveryHygiene` sets it false on a pending offer with NO evaluation: its
  request died with the process, and the replay runs none (04, "One offer pipeline"). An evaluation the journal tail
  replayed keeps it true. `pushOrReplaceOffer`'s same-hash and variant arms set it true, so the first admitted card
  frame of that presentation after the restore is the edge (false → true, still unevaluated) on which
  `diffOfferLifecycle` emits ONE `EvaluateOffer(recoveryRetry = true)` for the same instance, carrying that frame's
  leg. It takes the address hand-over's place on that frame; a later address frame hands over to it as usual. No
  `OFFER_RECEIVED`, cancel or re-arm beyond the ordinary countdown refresh; presentation time, instance and
  `firstEvalLandedAt` are untouched, so the landing speaks only if the presentation never did. A confirm-decline
  sheet frame is not a card frame and asks nothing. Generic: a whole-trip offer takes the same retry on its parsed
  miles. A variant frame after the restore asks through its own enrich, as live.

## Arrival re-evaluation (#823 Phase 2)

A single accepted shopping offer with exactly one pickup task can request a display-only time
correction on its first coherent arrived-shopping frame. Eligibility counts unresolved pickup
placeholders too, refusing multi-store stacks before their activities resolve; multiple accepted
offers (add-ons) are also refused. Both `itemsRemaining` and `itemsShopped` must be present in ONE
frame, nonnegative, with a positive sum. Accumulated fields from different frames never qualify.
After task reconciliation, `TaskLifecycle` stamps `Job.arrivalEstimateRequestedAt = obs.timestamp`
and latches that frame's pair sum in `Job.arrivalEstimateObservedItems` once. The observed count
rides the job: the EffectMap diffs state only, emitting `EvaluateArrival` without rereading the
observation.

The correction re-prices from the ACCEPT-TIME pace/base carried by the evaluation and accepted
offer, so a Settings or learned-pace change between accept and arrival cannot masquerade as a count
correction. Only legacy null pricing inputs fall back to the platform economy resolved by
`SideEffectEngine`. It swaps only the captured handling term (preserving drive minutes) and returns
`EFFECT_ARRIVAL_ESTIMATED` with `ArrivalEstimated(jobId, estimate)`. The quoted count is the accepted
card's count as shown (items or units). Missing legacy handling/time anchors produce no correction.
`ArrivalEstimateLanding` lands only on the same eligible, requested job with no existing estimate.
An add-on accept clears the estimate, request timestamp and observed count; late, duplicate,
unsolicited and closed-job results are inert. Recovery drops an unanswered request and its observed
count so a fresh coherent frame can re-ask; a landed estimate is retained.

The landing edge emits one Dispatcher completion-rate advisory only when a corrected hourly is
known AND the store's item count differs from the offer's quote (#1291 — an equal count says nothing
new; an offer that quoted no count still gets it): no advisory without an hourly, though the HUD still
uses the revised minutes. Live
pickup/delivery cards read `Job.liveEstMinutes` and mark the rate “revised at arrival” only while
`Job.activeArrivalEstimate` is present. A landed estimate is served only while the job stays
eligible: a second pickup activating later stops it being served immediately, keeps the stored
estimate, and restores the frozen blend. Accepted economics, `blendedEstMinutes`,
scoring, analytics and historical cards remain frozen. No `LogEvent` or `app_events` entry is emitted
for the correction; its typed payload is serializable for observation-journal replay. Phase 3 list
peek is outside this flow.
