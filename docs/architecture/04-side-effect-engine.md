> **Detailed architecture reference** (moved out of `CLAUDE.md` by trim v3, 2026-09-07; trim v4, 2026-11-06,
> moved the rest of the summary detail here). This file is the full, receipt-level narrative for this layer: every
> rule, its issue/PR receipt, and the reasoning that produced it. `CLAUDE.md` keeps only the invariants that break
> silently, plus a pointer here. When a PR changes an invariant described below, or adds or retires a rule, update
> this file in the same PR; change a `CLAUDE.md` line only when the PR makes it wrong.
> A `§N` reference below means the sibling numbered file here.

# Side Effect Engine (`app/.../state/effects/`)

`SideEffectEngine` executes `AppEffect`s with `effects_fired` idempotency dedup (recovery-aware),
runs the evaluation loopback (offer eval → `OfferEvaluationEvent` back into the machine; never during a recovery
replay, #1773, see "One offer pipeline" below), and owns
the fail-closed action gates (#417): live `PermissionTierChecker` + the capability consent gate on
automation-triggered `RuleAction`s (grant store: `RuleCapabilityRepository` over the
`rule_capability_grants` DataStore; **no auto-grant (#843)** — `reconcile` only publishes the
enumeration, every capability lands *undecided* until the user opts in via the consent prompt).
Before the grant lookup, an AUTOMATION fire of an action with no automatic trigger
(`RuleAction.hasAutomaticTrigger` false: Accept, Decline) is refused with a WARN (#1457); a grant on
such an action never authorizes a tap, and `AutomationTriggerGuardTest` pins the `EffectMap`
`DeferredAction` sites (the only AUTOMATION source) to flagged actions.

**An automated offer tap is for the offer it was armed for (#1239).** `RuleAction.actsOnOffer` marks the controls that
decide an offer (Accept, Decline, Confirm decline; not the receipt's expand arrow). A `PerformRuleAction` of such an
action carries an `OfferTapBinding`: the offer's hash, its `presentationKey`, its presentation instance
(`PendingOffer.instanceKey`) and the version of the evaluation it held (`OfferEvaluation.version()`, the sha256 of the
serialized evaluation, since neither the evaluator nor its configuration has a version of its own; null before an
evaluation lands). The confirm-decline arm binds the offer presented under the sheet and the binding rides the
`DeferredAction` payload to the `SETTLE_UI` fire; a dasher's press from the bubble or the heads-up binds the offer it
resolved. After the grant lookup, an AUTOMATION fire of an offer action is refused unless its binding names the
platform region's presented offer in the state the engine reads AT DISPATCH (`LiveAppState`, bound to
`StateManagerV2.state`; never the state the effect was built from): a different hash (a refreshed or replaced card), a
different presentation key, a different instance (the same offer presented again), no presented offer, or no binding at
all is a refusal (`OfferTapRefusal`). A refusal is a WARN under `Effects` naming the action, platform, refusal,
offer hash and instance key, with the process's running count (`SideEffectEngine.offerTapRefusals`); the tap is not
attempted and the throttle is not stamped, so the dasher acts by hand. A null `presentationKey` is part of the
identity, not a missing one: a rule that declares no presentation identity gives every card a null key, and on such a
card any hash change is already a new presentation. USER taps carry the binding and are not gated on it; tier,
throttle, package, label and click checks are unchanged for both. The evaluation version is provenance only, never a
gate. The `OFFER_ACCEPTED` and `OFFER_DECLINED` payloads (`OfferPayload`) already carried the identity analytics
needs to join a tap to its outcome: `offerHash`, `parsedOffer.presentationKey`, `offerInstanceId` (the instance key)
and the `evaluation`, whose `version()` reproduces the tap's evaluation version; the tap itself is the `Performing …
for offer …` INFO line, not an `app_events` row, so no payload, Room schema or `PROJECTOR_VERSION` changed.
Handlers: `ScreenShotHandler`, `TipEffectHandler`, `TtsEffectHandler`,
`UiInteractionHandler` (package-scoped, label-verified `RuleAction` taps — the only path that ever
clicks a third-party app, #425), `OfferActionReceiver` (notification Accept/Decline actions).

`UiInteractionHandler` resolves the clickable OWNER first (`isClickable` OR an advertised `ACTION_CLICK`, one
predicate with bind time's `UiNode.takesClick`), through one generic `actionOwner` walk shared by bind and fire
(#1424). Its go/abort ladder is the pure `TapAbortPolicy` (#1424). The full tap rules are below.

**One offer story (#1442).** `domain.offer.story.OfferStories` owns the landed figures, combined-job
calculation, quoted add-on deltas, display-precision target comparisons, missing inputs and all preference
hits. `OfferRules.hits` is shared with the evaluator, whose first-hit precedence and stored score/action/quality
are unchanged. A TOTAL quote uses its landed evaluation without another evaluation. A combined add-on
keeps the existing count-unit guard and two evaluations under one resolved configuration.

`SpeakOffer(pending, platform, job)` carries the inputs to the engine; it builds a story with the strategy
configuration and selects `AddOnSpeech` from developer settings. The card and notification use the same
builder and setting. The source story keeps both job totals and quoted deltas; `forPresentation` selects
which facts every renderer reads. `JOB_TOTALS` is the default, `DELTAS_ONLY` is the experiment.

`OfferStoryText` supplies the pop-up title and body and the chat line. `ChatPersona.Offer` uses a neutral
receipt icon and logs only `[Offer]`; legacy GOOD_OFFER/BAD_OFFER/INSPECTOR rows decode to it and stay
out of the HUD log. `Platform.appName` supplies titles without platform branches. Both RemoteViews
layouts replace the score gauge with a one-line first-rule/first-missing note; all gauge setters are gone
so applying the views preserves the action buttons. `OfferSpeech` uses localized English/Spanish resources,
`Formats.wholeDollars` for amounts, and hourly last. Losses are named explicitly, including under one dollar.
Re-quotes update the pop-up but add no chat row and do not re-speak. The HUD log, analytics offer rows and
Settings preview contain no scores or recommendations; persisted columns and their readers remain.

`OfferStory.preferences()` is the one order of the dasher's preference hits (store and shopping rules, limits,
Protect last): the pop-up note and voice take the first (voice speaks one clause, never items or Protect), and the
card badges and chat line list all. The dasher's minimum net, max distance and max items become limit notes ("Net
under $7.00", "Over 10.0 mi", "Over 30 items"), judged on the shown figures at displayed precision, never on an
add-on's deltas. One chat row per presentation: `PostOfferChat`, emitted beside `SpeakOffer` under the same
once-per-presentation rule, external (skipped on replay). The outcome chat line ("Offer accepted", "Offer
declined") fires on a link or a confirmed decline; an offer waiting in the offer pool posts none (#1119 S2).

**Barriers on the serialized queue (#1271 scenario 4).** Besides effects, the one drain worker runs
`EffectExecutor.afterProcessed` actions in queue order — after every effect enqueued before them, before
anything enqueued after. `StateManagerV2` writes every state snapshot through one, and recovery
`awaitProcessed()`s before its checkpoint, so a snapshot never lands ahead of the `LogEvent`s of the
steps it covers (§3). A barrier failure is isolated and logged like an effect failure; a barrier
queued when the process dies simply never runs.

**Bubble observability (#916).** The stable `Bubble` tag records INFO session start/end (registry
platform wire + app-minted session id), bubble post requested/returned (notification id + whether
bubble metadata was attached), and activity create/start/stop/destroy (`isFinishing`). Failed posts
log ERROR with only the notification id and exception class, then rethrow unchanged. The non-exported
`BubbleDismissReceiver`, wired only to the bubble notification's delete intent, logs `bubble
notification removed (deleteIntent)` — which fires on a shade swipe / Clear-all / channel ban, NOT on
the chathead's dismiss gesture (Android keeps the notification in the shade for that); the reason-coded
removal through our own `NotificationListener` is #1226. `canBubble` logs the dasher's actual bubble
preference (`PermissionUtils.hasFullBubblePreference`), the usual "vanished" cause. These shareable
lines carry no message, persona display name, or merchant text. Diagnostics only: explicitly NO
watchdog or re-poster — a later chat/offer post still re-notifies as it always did.

**Every odometer fix is gated (#1057/#918).** `OdometerRepository` used to add ANY inter-fix
displacement over 5 m straight into the persisted cumulative total, so one spurious fused fix ~1,457 km
away added **905.37 mi in 18.4 min** (2026-09-03) — freezing `netProfit −302.73` on a $22.95 delivery
and leaving every session since 905 mi high — while indoor multipath jitter accrued phantom miles at a
parked desk, both silently. The pure `:domain` `OdometerFixPolicy` now judges each fix against the last
**accepted** one (`MIN_DELTA_METERS` 5, `MAX_ACCURACY_METERS` 50, `MAX_SPEED_MPS` 67 ≈ 150 mph,
`MAX_DELTA_WITHOUT_TIME_METERS` 2 000 when no clock is shared by both fixes — `Coordinates` gained
nullable `accuracyMeters`/`timestampMs`/`monotonicMs`, which `FusedLocationDataSource` had been dropping
on the floor) and returns Accept / Reference / Ignore / Reject: **neither an Ignore nor a Reject moves the
reference**, so a teleport anchors nothing AND slow creep inside the jitter floor still accumulates as
one later Accept, and a poor-accuracy fix cannot even seed the reference (fail-null). Four properties
carry the design (round 2, all four Astra-found). **`INVALID_FIX` comes first:** every bound is a
comparison and every comparison against NaN is false, so a non-finite/out-of-range fix used to fall
THROUGH into `Accept(NaN)` — one NaN in the cumulative total destroys it permanently — and
`Coordinates.distanceTo` clamps its haversine intermediate into `[0, 1]` so a near-antipodal pair can
never produce that NaN in the first place. **Elapsed time is measured on the MONOTONIC clock**
(`Location.elapsedRealtimeNanos`) wherever both fixes carry one, falling back to wall time only for
clock-less sources: `Location.time` is settable, and an NTP step-back mid-drive used to reject every fix
(`NON_MONOTONIC_TIME`, then `IMPLAUSIBLE_SPEED`) for ~110 s of silently lost mileage per correction.
**An `Ignore` refreshes the reference's TIMING, not its position** (the repository does it, so the
policy stays a pure function of two fixes): the reference is an accrual anchor, not a last observation,
and leaving its timestamp stale let a 1,457 km teleport after seven parked hours imply a plausible
57.8 m/s. And **rejection logging is EPISODE-gated** — poor reception is a condition, not an event, and
one WARN per rejected fix is 720–1,800 lines an hour that drown the exceptional rejects (principle 7):
a streak of consecutive rejections WARNs on entry, WARNs again every `STREAK_REMINDER_EVERY` = 100, and
closes with ONE INFO on recovery, while a rejection whose reason DIFFERS from the streak's opening one
still WARNs individually. The repository owns only the side effects — every line carrying **numbers and
the reason enum only** (a latitude/longitude is the dasher's location PII and is never logged, at any
level) plus ONE bounded DEBUG `Odometer fixes:` summary per 100 judged fixes. **Standing residual:** the gate is
forward-looking only — the pre-fix +905 mi offset in the persisted total, and delivery row 1801's
frozen economics, are **not** auto-repaired (frozen economics are immutable by design; a rebase
mechanism for the cumulative total is an open dev decision on #1057).
**The evaluator fails CLOSED on a missing input (#936).** A `?: 1.0` distance fallback invented a
favourable **one-mile trip** — near-zero operating cost, near-zero drive time, an inflated `$/hr` —
biasing the verdict toward ACCEPT precisely where the input was least trustworthy (the #827 class of
seam). Distance is now the `0.0` "no distance" sentinel, and an offer that would otherwise be
*scored* without one returns the existing no-verdict shape instead — `OfferAction.NOTHING` / score 0
/ `OfferQuality.UNKNOWN`, mirroring the no-scoring-rules return. The three **distance-independent**
verdicts stay in front of it (shopping opt-out #762 D12, protect-stats, merchant BLOCK). The
returned economics are the honest subset: real gross pay and the economy's own
`operatingCostPerMile` (a profile constant the projector freezes as the session cpm — zeroing it
would make the session's deliveries look cost-free), with every distance-derived figure an explicit
`0.0` placeholder and `netPayAmount` == gross (no cost deducted ≠ a one-mile cost).
**`OfferEvaluation.hasDistanceMetrics` is the one predicate consumers branch on** so those
placeholders are never rendered as measurements. `OfferStories.build` also requires parsed pay;
its nullable facts feed the card, pop-up, chat line and voice. Unknown inputs remain words or `—`.
Other consumers remain guarded:
`JobAcceptFlow.acceptInputsFromPending` + `FlowCardMapper`'s #460 co-hero, and
`RecordFolds.foldOffer` (null frozen estimates, so `AVG(score)`/`AVG(estDollarsPerHour)` aren't
dragged toward a fabricated 0). The #659 fuel/non-fuel split was already guarded at the fold
(`distanceMiles > 0.0` → null split → 3-step waterfall), so no NaN can reach a frozen economics
column and no `PROJECTOR_VERSION` bump was needed (historical evaluations froze the fabricated 1.0
mile, so a refold reproduces them byte-identically).
**A missing pay gets no verdict either (#1733).** `offer.payAmount ?: 0.0` once scored an unread pay as a `$0` offer: a
negative net and `$/hr`, a DECLINE/BAD verdict, frozen into `offer_records` for every platform. A TOTAL quote with no
pay now returns the same no-verdict shape as a missing distance, at the same precedence (the three pay-independent
verdicts first; a review-listed store is not reviewed): `OfferEvaluation.payKnown` false, `payAmount`, `netPayAmount`,
`dollarsPerMile` and `dollarsPerHour` `0.0` placeholders. Distance, operating cost, time and handling stay computed,
since none reads pay, so `hasDistanceMetrics` stays true for them. **`OfferEvaluation.hasPayMetrics`**
(`hasDistanceMetrics && payKnown`) gates every net, rate and score read: `OfferStories.build`, `FlowCardSnapshot.Offer.from`
(the log's job score and accepted rates), `FlowCardMapper`'s co-hero, `JobAcceptFlow` (gross and net stay null, so the
#691 offer-pay estimate never stamps `$0`) and `RecordFolds.foldOffer`. `payKnown` defaults to true so stored payloads
decode; the fold and the card snapshot read through the parsed pay (`scoredFor`, `withVerdictFor`), so an event recorded
before the fix also folds unscored with an UNKNOWN verdict (`PROJECTOR_VERSION` 20). The card and the voice did not
change: the story already dropped every evaluated figure without a parsed pay.
**The evaluator's minutes are its own (#1712).** `OfferEvaluator` times an offer as drive (miles ×
`effectiveAvgMinutesPerMile`) plus handling (shop items at the learned pace, else the base pickup allowance per
order) and never reads the platform's `timeToCompleteMinutes` or deadline; for a TOTAL-basis offer `OfferStories`
shows `evaluation.estimatedTimeMinutes`, and the voice and the bubble card render that story. So a card that shows
no time is still fully evaluated: an Instacart batch (`instacart.screen.batch_offer`, debug build) carries no time
at all, the evaluator's estimate is the only time it has, and its `dueBy` stays null. `Missing.ESTIMATE` means the
evaluation has not landed, never that the platform showed no time. Rules contract 2 made the platform's time an
optional offer field (`02-rule-engine.md` § Rule source scopes).
**Dedupe granularity is the rule's to declare (#859).** The durable `effects_fired` row is "at most
once per 48h"; a rule effect that declares its own `throttleMs` opts OUT of it and into that
declared window (the engine's wall-clock throttle, keyed by the same `effectKey`) — one declared
value, one gate. Without that the strictly-stronger row silently subsumed the declaration, making a
*stable* dedupe key destructive (`offer-ss-{presentationHash}` would capture one offer per store per
48h). Residual: the throttle map is in-memory, so a process restart re-arms it (at most one extra
capture). App-emitted keyed effects (bubbles, sessions, `EffectMap` captures) declare nothing and
keep the 48h idempotency unchanged. Evidence **filenames** are sanitized at the one evidence gate
(`EvidenceFilename.sanitizePrefix`): a rule's `"Offer - {storeName}"` whose field parsed null saves
as `Offer`, never the literal token — a fail-safe under, not a replacement for, the
`ParseOutputGoldenTest` arg-template lint that still flags the un-interpolating rule.

**Evidence capture-time boundary (partial #883, option 2).** A capture is skipped if this switch is off or
another app is in front when it fires. Anything else on screen, such as a video or keyboard, can appear in the
image. After the 500 ms settle delay, `ScreenShotHandler` calls the live master/category callback, `stillAllowed()`.
If allowed, it reads only `service.rootInActiveWindow?.packageName` and recycles the root in `finally`.
`EvidenceCaptureBoundary` checks disabled capture, a null front package, gig.log's own package (allowed for
its bubble), then membership in the enabled delivery platforms, in that order. Root or package read failures
skip the capture. There is no window enumeration, tree mapping, capture budget or sensitive-marker scan.
Any denial skips `takeScreenshot` and logs `Evidence capture skipped at capture time: %s` at INFO under `Effects`,
with only the verdict substituted. A capture already being saved finishes. Images contain the whole display
(`Display.DEFAULT_DISPLAY`), save to `Pictures/gig.log`, are not uploaded by gig.log and survive uninstall;
gallery sync or sharing can send them. Pixel redaction remains in #883.

The pipeline's `AccessibilityNodeMapper` recycles every obtained child in `finally`, including rejected children
and failed conversions. The caller owns the root; the produced `UiNode` tree and ingestion limits are unchanged.

**The engine is a data-integrity boundary and must never die silently (#909).** `AppEffect.LogEvent`
is the ONLY writer of `app_events`, so a dead drain worker inside a live process is total silent
loss: `process()` keeps `trySend`-ing into `Channel(UNLIMITED)` while the app looks healthy. That
fired on 2026-07-28, when a `Regex` literal valid on the host JVM but **rejected by Android's
ICU-backed engine** threw an `ExceptionInInitializerError` — an **`Error`** that slipped past the
worker's per-item `catch (e: Exception)` — and destroyed 91.7% of that evening's data. Three
standing rules follow: (1) the per-item catch is **`Throwable`**, with only `CancellationException`
rethrown — the scope is a `SupervisorJob`, so rethrowing a `VirtualMachineError` would surface
nothing and only trade a loud bounded per-effect failure for unbounded silence; (2) the drain loop
is **supervised** with a capped linear backoff (`superviseDrainWorker`, the #430 pipeline precedent)
and every failure logs at ERROR with an honest message (`"Effect failed — isolated, the engine is
still draining"`) — the scope handler covers only the **detached** coroutines (timers, delayed
posts); (3) the ICU/JVM regex divergence is **not executable from any unit or Robolectric test**, so
it is caught by source scan — `IcuRegexGuardTest` (`:app`, the #764 `TimberTagGuardTest` doctrine)
fails the build on a bare, unescaped `}` in any main-source `Regex(…)`/`.toRegex()` literal. Write
`\}`, never `}` (reference shape: `Ruleset.TEMPLATE_PATTERN` = `\{(\w+)\}`). Rule-authored
patterns are a separate path that #1053 closed differently: they do not run on that engine at all
(§2 — RE2J, not `java.util.regex`).

A wedged worker is detected, not cancelled (#913): `SerializedEffectQueue` watches only while work is
pending, sampling completed effects and barriers every 30 s. Two ticks without progress emit one
`Effects` WARN per stall with only the pending count and in-flight class name (or `barrier`); progress
after a warning emits one INFO with the approximate stall duration and drained count. The watchdog
exits when the queue empties and restarts for new work; it never time-bounds the in-flight item.

**The miles do not wait on the queue, and the dasher hears about an outage (#917).** On 2026-07-28 the
drain worker was dead while the process lived, and the dashes after it never measured a mile: GPS start and stop
were the `StartOdometer`/`StopOdometer`/`PauseOdometer`/`ResumeOdometer` effects and the per-session anchor rode
`StartSession`, all behind the dead worker. Those four effects are gone (from `AppEffect`, `EffectMap`, the engine
and recovery), and so is the anchor call in the `StartSession` branch, which now only opens the bubble session. The
odometer's one control path is `OdometerRecorder` (`:app`, `state/odometer/`), driven by `StateManagerV2` through the
Android-free `OdometerControl` (§3): each installed state's `OdometerArbiter.demand` goes into the recorder's own
ordered worker in the application scope, never conflated, so a session shorter than a heartbeat still gets its
boundaries. The worker waits for `OdometerRepository.awaitLoaded()` (the persisted total and the current session's
anchor), anchors a new session with `anchorSession` (an anchor already in memory or saved is never replaced),
restores a relaunch's sessions with `restoreSessionAnchor` (a session with no saved anchor stays without one and
logs a WARN: no mileage is invented), then switches GPS through `OdometerGps` (the former effect handler: the
notification, and a live LOCATION-permission check before each start; GPS goes off before the notification is
withdrawn, so a notification failure cannot keep GPS on). `OdometerRepository` serializes start, stop and every
fix, and takes a fix only from the run that collected it. `OdometerFixPolicy`, the raw cumulative
`metadata.odometer` stamp and the frozen economics are unchanged; the event stamps still ride `LogEvent`, so an
outage still loses attribution, and the heartbeat below is what the desk rebuilds it from. One stamp does not ride the
queue (#1708): each admitted screen carries the odometer total `StateManagerV2` read before stepping it (`OdometerReader`,
journaled with the frame), and a stale shift's `DASH_STOP` carries the last online screen's reading as its
`mileageCutoff`, which the fold prefers to the stop's own execution-time `metadata.odometer` (05 § Shift miles).

The recorder writes INFO readings under `Odometer` directly through Timber:
`Odometer <start|resume|end|beat> total_m=<m> session=<id> anchor_m=<m|missing> tracking=<0|1> expected=<0|1>`, a
`start`/`resume` and `end` at each session boundary and one `beat` a minute per live session. Numbers, the
app-minted session id and two flags only, never a coordinate (principle 7). `tracking 0 expected 0` is a parked
pause; `tracking 0 expected 1` is GPS that should run and does not (permission revoked, a failed start).

`SerializedEffectQueue.health` (forwarded as `SideEffectEngine.health`) is `STALLED` from the stall WARN until the
backlog has drained, and `STOPPED` for good when the worker's job ends without `close()` (one ERROR). The
supervisor's restarts stay unlimited: a worker that keeps dying drains nothing, so it surfaces as a stall.
`RecorderHealthMonitor`, started from the application scope, posts one `RecorderHealthNotifier` alarm per incident
on its own HIGH-importance channel (`recorder_alarm_channel`, id 108; the app notices channel is DEFAULT and shares
an unrelated mute) and withdraws it when health returns; a failed post logs and leaves the HUD alarm working. The
bubble reads the same health (`RecorderHealth`) and replaces the whole HUD with "gig.log stopped recording" and
Restart app (§6). Neither the alarm nor the HUD goes through the queue. Both restart controls
use `AppRelauncher`, once per process: it opens `RestartActivity`, non-exported, in the private `:restart` process
where `GigLogApplication.onCreate` returns before Hilt injection, which ends the main process, opens `MainActivity`
in a fresh task and ends its own process; nothing in storage is touched, and the new process's crash recovery
restores the shift. A worker wedged during a relaunch's replay still holds the restore's drain barrier
(`awaitProcessed`), so the state machine waits; the odometer does not, because `finishRestore` hands it the folded
state's demand before that barrier (`RestoreWithHeldDrainTest`). Every demand is queued and the worker skips only one equal to the demand
it last applied, so the latest state always wins. It marks a demand applied only after an install succeeds, so a
failed install (a throwing anchor read or GPS call) is retried by the next identical demand;
anchors are never replaced on the retry.

**The offer voice is the family's fifth member (#991).** `TtsEffectHandler` built its `TextToSpeech`
once in `init` and latched `isReady` true forever, so a dropped engine binder lost every utterance
across three dashes with nothing but a WARN. The engine now comes from a `TtsEngineFactory` seam and
EVERY way an utterance can be lost — a non-SUCCESS `speak()` return, an async
`UtteranceProgressListener.onError`, a FAILED `onInit`, and an offer skipped while a rebuild is
outstanding — escalates through the pure `TtsRecoveryPolicy`: rebuild immediately, then rebuilds
gated by a linear 30 s-step / 5 min-cap backoff, then (3 consecutive losses **and** ≥2 rebuilds
attempted **and** ≥60 s of streak — the floor exists because the notice is once-per-process and must
not be burnt by a burst during one slow recovery) a `TtsHealthNotifier` notice. Notify and rebuild
compose — telling the dasher is not a reason to skip the rebuild. A `speak()` SUCCESS means only
QUEUED, so the reset lives on `onDone`; engine identity is generation-checked so a superseded
engine's late callback can't ready or mis-language its replacement; and the rebuild is detached onto
the app scope so a wedged TTS binder can never block the drain worker that owns the `app_events`
writer.
**A tap that never landed is not a fire (#1102).** `EXPAND_EARNINGS` is emitted as a
`ScheduleTimeout(SETTLE_UI)` carrying the bind's `NodeRef`, and the tap re-resolves that ref when the
timeout fires. The 09-13 and 09-15 pulls show DoorDash's prism receipt sheet still SLIDING when the
frame that reaches the state machine is captured, freezing `expandButton` at `top` 4435 / 4395 / 4263 /
2224 / 1982 against a settled 1774–1890 on a 1080×2400 screen — so that first tap re-resolves against a
rect nothing overlaps and fails closed (`Could not find any live node`, never a label rejection). What
the trail ALSO shows, on all 7 failures: the settled re-render was admitted ~600 ms later, re-armed a
fresh `SETTLE_UI` with live bounds, and that retry was swallowed by the engine's 1 000 ms action
throttle as "within 1000ms of the last fire" — the failed attempt had stamped the window. The fix is at
the throttle: the stamp is taken before the click (#618 F3's queued-duplicate guard) but RESTORED to its
prior value when `performVerifiedClick` returns false — for AUTOMATION taps only. A USER tap keeps its
completion stamp even when it failed: its #602 bounded retry can spend ~1.5 s, and rolling the window
back would let a queued duplicate start another retry that could land on a REPLACEMENT offer's button
(a USER tap carries its offer's binding but is not gated on it, #1239). For the automated path nothing widens — every retry is
a full re-resolve behind the same package, label and consent gates, and only a newly ADMITTED frame can
arm one. Two roads not taken, both reviewed:
raising `expandSettleMs` (500 → 900 ms) cannot repair a ref whose bounds were frozen mid-slide — the tap
fails whenever it fires — and only widens the confirm-decline vs `OFFER_EXPIRY` window; and a
label-hash re-find when the bounds walk comes back empty was built and WITHDRAWN (a clickable parent
containing a non-clickable row satisfies label CONTAINMENT; a budget cut-off could leave one wrong
survivor; unbudgeted child fetches; label collection crossing the package boundary — the constraints
are on #1102). #1149 rebuilt that re-find as strategy 2b under exactly those constraints (next section).

**One automatic expand per receipt episode; once expanded, never re-tapped (#1672).** The expand arm used to
schedule a tap on every admitted frame whose `isExpanded` is false, with no memory of the receipt. DoorDash
draws a dismissed receipt collapsed for a moment before the next screen (the flow-less `task_feedback` prompt),
so on the 2026-11-15 shift each dismissal armed a fresh `SETTLE_UI` and the app re-opened the receipt the dasher
had just closed, twice in 18 s. An automation tap must never fight the dasher. `PlatformRegion.receiptExpandSeenAt`
now holds the `obs.timestamp` of the first frame of the receipt episode that read the receipt expanded; the
episode is the #1460 one (`receiptEpisodeContinues`, `03-state-machine.md`), kept by `receiptExpandEpisode` in the
step wrapper beside the settle gate and the evidence episode. While it is set, `diffExpandAction` schedules
nothing and `diffSettleUiTimeout` drops a pending `EXPAND_EARNINGS` fire (DEBUG, tag `StateMachine`).
`CONFIRM_DECLINE` is untouched. Before any expanded frame the arm is unchanged, so a first tap that fails closed
(the #1102 slide) still retries on the next collapsed frame. A receipt the dasher collapses by hand stays
collapsed for the rest of the episode. Not covered: an expand that landed while no expanded frame was admitted,
so the next collapsed frame still arms a tap. Also not covered: when every frame between two receipts is missed, the second receipt
continues the first one's episode (a PostTask frame always continues it), so its expand is suppressed and the
dasher expands it by hand.

**One automatic confirm-decline tap per sheet opening (#1097).** The confirm sheet is admitted more than once per
decline, more than one settle wait apart, so each frame armed its own `SETTLE_UI` and the 2026-09-08 dash logged two
denial WARNs per decline. `PendingOffer.confirmDeclineArmedAt` latches the first frame that carries the
`confirmDeclineButton` binding over a presented offer (`latchConfirmDeclineArm`, last in the step wrapper). One
predicate (`confirmDeclineArmTarget`) feeds the latch and `diffConfirmDeclineAction`, which arms only when `prev` held
no latch for that `instanceKey`. A later frame arms nothing, even inside the settle wait: a frame's timestamp cannot
prove the first timer is still pending (a frame stamped before the deadline can reach scheduling after the timer
emitted), and an emitted timeout cannot be retracted, so a re-arm could become a second tap. A frame without the
binding (the `ddb1d4` render) latches nothing, so the populated re-render still arms. A card frame after the latch
(`lastCardFrameAt` past it, the #1610 sign the dasher cancelled the sheet) clears it, so a reopened sheet arms
again; a new presentation starts unlatched; recovery drops the latch with `declineSheetSeenAt`, because the armed
tap died with the process. The cost: the one tap may aim at a frame captured mid-animation, and one that fails
closed is not retried for that sheet opening (the dasher confirms by hand); #1149's fire-time re-resolution is the
mitigation. The expand arm keeps no such latch: two arms inside one settle wait share the engine's timer slot, and a
later arm is the #1672 retry, dropped once a frame reads the receipt expanded.

**Tap target re-resolution (#1149).** From the 2026-09-21 TalkBack study
(`~/dashbuddy/research/talkback-study/ASTRA-REPORT.md`, wins 1 + 2: refresh the actual action owner before
dispatch; re-resolve a bind semantically before geometry). gig.log taps with `performAction(ACTION_CLICK)`,
never coordinates, so frozen bounds never aimed a tap — they decided WHICH node resolved.

- **Owner first (D1).** `AccNodeUtils.resolveActionOwner` is the one "what does a tap land on" rule: self →
  parent, at most `MAX_OWNER_WALK` = 32 steps, a cycle guard (`==` on visited nodes), clickable =
  `isClickable` OR an advertised `ACTION_CLICK`; no owner → no tap. `performVerifiedClick` maps every candidate
  to its owner BEFORE verification: owner-less or foreign-package owners are dropped (WARN, counts only);
  candidates sharing an owner are deduped (a button's title TextView and the button are one control, not a #734
  tie; the matched node stays the ranker's text/bounds `evidence`). **Each distinct owner is `refresh()`ed once,
  up front (review I1)** and dropped if the refresh fails, so every scan and verification reads its CURRENT
  state (a recycled row that rebinds Decline → Accept is verified as Accept); `clickNodeStrict(owner, pkg)` then
  clicks with NO second refresh — it only re-checks that the owner still takes a click in the scoped package.
  Labels are verified on the OWNER's bounded subtree plus EVERY fresh matched member's bounded subtree through the
  same `LabelHorizon` rule — so the evidence choice never decides verification (review I8/Y1/Z1 — a title, or a container whose label sits on its child, more than 3 levels
  below its button still verifies; the semantic fingerprint stays owner-scoped). An owner's evidence is its STRONGEST fresh member under the cross-owner
  ranker's own tiers — exact stored text, then max overlap with the captured rect (review W1) — so owners compete
  strongest-vs-strongest, independent of child order; a tie INSIDE one owner keeps a tied-strongest member
  (`ClickCandidateRanker.strongest`, review X1 — they are interchangeable), while a tie between distinct owners
  still fails closed. That evidence is as fresh and scoped as the owner
  (review J1): a matched node that is not the owner is refreshed first, must be in the scoped package and must
  still resolve to the same owner, else the target is dropped as stale. The #1093 nested abort, #788 window scoping, #600
  ranking and #734 tie abort all operate on owners.
- **A clickable descendant's labels are its own (review I3 — replaced the compound-owner rule).** Every label
  scan stops at a clickable descendant. A container therefore never borrows a nested button's "Decline" and
  passes the expectation — the danger the first-round "compound owner" refusal targeted, which is GONE: it
  failed open when its own scan was cut, and it refused legitimate composite rows (a receipt row holding an info
  chevron and a link). Consequence: a label-less clickable wrapper around the row no longer inherits the row's
  fingerprint, so the ROW is found and clicked; the #1093 nested abort still fires when a wrapper carries its own
  copy of the labels. The FOREIGN boundary is inherited at mapping (review V1): a same-package node beneath a
  foreign wrapper is `foreignPackage` too, so its bind is refused exactly as fire-time discovery never reaches it.
- **One label horizon (review I2) and one clickability predicate (review J2).** `NodeRef.LABEL_SCAN_DEPTH` (3) /
  `LABEL_SCAN_NODES` (24) in `:domain` are the single owner, and so is the RULE (review N8): `LabelHorizon.scan`
  over a tiny `LabelNode` adapter (`ownLabels`, `takesClick`, `foreign`, `unreadableChildren`, `children()` with
  null = an unreadable slot) is the one implementation — bind time wraps a mapped `UiNode` (`UiLabelNode`, via
  `Ruleset.buildNodeRef` → `NodeRef.hintLabelsOf`), fire time wraps a live node (`LiveLabelNode`, fetching lazily,
  each slot budgeted before it is touched) for the post-refresh verification scan and the 2b walk's
  already-fetched nodes (`WalkNode`, no second fetch) for each candidate's horizon. Both sides therefore read the
  same horizon with the same ownership rule, and
  "takes a click" is ONE predicate on both sides: `UiNode.takesClick` (`isClickable || hasClickAction` — the
  #1147 field brought forward; `clickAction` in the DTO, default false and omitted, so fixtures are unchanged; set
  by the mapper from the action list; not in `allText` or any content hash) mirrors
  the live `AccessibilityNodeInfo.takesClick()` (one extension, #1149 T7). Otherwise an action-only descendant was absorbed at bind time and excluded at
  fire time, and a twin could become the sole survivor. **The bind side fingerprints the ACTION OWNER (review L2):**
  `NodeRef.bindHintsOf` walks from the bound node to its nearest `takesClick` self-or-ancestor (`MAX_OWNER_WALK`,
  owned by `NodeRef`) and hashes THAT region, as fire time does; the owner's class rides the ref as
  `ownerClassHint`, the 2b class filter (`classNameHint` stays the bound node's, for strategies 1–3). **Package and
  readability parity (L3/L4):** the mapper stamps `UiNode.foreignPackage` (DTO `foreign`) on nodes of another
  package than the window root and `UiNode.unreadableChildren` (DTO `nullKids`) from its null-`getChild` count —
  both default-and-omitted, so fixtures are byte-identical, and neither is in `allText` or any hash;
  `hintLabelsOf` spends a foreign child's slot without reading it (as `scanLabels` does) and marks the bind
  INCOMPLETE when an in-horizon node reports unreadable children (so the ref is unprovable and 2b is skipped).
- **Completeness rides the ref (review J3).** `NodeRef.labelHintsComplete` (default false — legacy
  journal/snapshot refs load as unprovable) records that the bind-time scan was complete AND (review P7) that the
  distinct set fit in `MAX_LABEL_HINTS` — truncation is recorded where it is known, so a control with exactly 6
  labels is provable (no size proxy); `NodeRef.hasExactFingerprint` (hints present and complete) is the one owner,
  required by `fingerprintMatches` and gating strategy 2b. An unprovable ref skips 2b for strategy 3's containment
  check.
- **The click-action label is a label (#1147 review W3/Z2).** `LabelNode.ownLabels` is text, contentDescription
  AND the `ACTION_CLICK` label on both sides (`UiLabelNode` reads `UiNode.clickActionLabel`; `ownLabelsOf` reads
  the live node through `NodeClick.clickActionLabelOrNull` — no IPC, only when the bitmask advertises a click),
  so a text-less Compose control bound by its action label has a provable fingerprint. A bind persisted before
  #1147 may be unprovable until re-armed by a fresh frame (its hints lack the click label; fail closed).
- **Labels before geometry (D2, strategy 2b).** Between the text strategy and the bounds walk: a ref with
  `labelHintHashes` is re-found by walking each root for nodes that take a click, match `ownerClassHint` (L2), and
  whose COMPLETE label region is the ref's **exact** fingerprint (`NodeRef.fingerprintMatches`). Bounds are not an
  entrance test. The four #1102 review constraints on the withdrawn re-find are the design: (1) EXACT set, never
  containment — a clickable parent card holding the row plus other text is not a candidate, and a bind-time set
  that filled `MAX_LABEL_HINTS` is unprovable; (2) a search that cannot complete leaves no lone survivor;
  (3) every child fetch is budgeted before the binder call, nulls included — and the walk is ONE pass (review I7):
  each node's label region is derived post-order from the children the walk already fetched, so the fetch
  budget counts real IPC once; (4) label collection never reads an embedded foreign-package subtree, in discovery
  AND verification.
  - **The outcome rule (review L1/N1, `decideSemanticOutcome` — one owner).** **The DECIDING set is the active
    platform window's search when it produced ≥ 1 hit, otherwise every scoped window's search (with all their
    incompleteness) — the #788 "active contributes none → keep them all" rule** (a small same-package dialog
    active over the still-sliding receipt sheet must not hand the tap to frozen bounds). The active root is walked
    FIRST and the others only when it has no hit (N2); under our bubble all are walked. The roots and the active
    root come from ONE enumeration (`AccessibilitySource.getLiveWindowRoots()` → `LiveRoots(active, roots)`, N3).
    H = the deciding set's 2b hits, I = any of its windows incomplete: **|H| = 0 → fall through to strategy 3
    (whether or not I); |H| ≥ 1 ∧ I → abort ("semantic re-find inconclusive"); else use H (≥ 2 are twins).** Why: `👻 NULL CHILDREN` appears in ~5 % of
    fielded frames (23 957 lines across 143 pulled files; `recycler_view` 3 219×), and the round-2 "any null
    child aborts, no fallback" veto would have refused the expand tap on that share of receipts. A 2b hit that
    becomes unprovable at verification — a failed owner refresh (L5), an incomplete post-refresh scan or a
    fingerprint mismatch (J6) — counts as |H| ≥ 1 ∧ I in the deciding set and aborts.
  - **Incompleteness (review I4, J4, J5).** A null child makes a scan incomplete. A window's search is
    INCOMPLETE when a bound cut the walk — the MAPPER's own tree budget
    (`TreeLimits.MAX_TREE_DEPTH` 60 / `MAX_TREE_NODES` 4 000, review J5: "incomplete" means a tree the mapper
    itself would have truncated) — or a child read null (recorded in the window AND in the enclosing label
    regions; the walk continues collecting hits), or a candidate's
    OWN label region is cut by the slot cap AND its visible labels are still consistent with the fingerprint
    (visible hint set ⊆ the ref's, review J4) — never "a non-match that lets its twin win". A region already
    carrying a label outside the set cannot be an exact match whatever is unseen, so a big unrelated card does not
    count. The `LABEL_SCAN_DEPTH` cut is the HORIZON, not incompleteness (vet decision on I2 × I4b):
    both sides define the fingerprint as the owner's labels within depth 3, excluding clickable descendants, so a
    control with deeper nodes still has a fully determined fingerprint and IS matched. Verifying a label
    EXPECTATION stays lenient: a found label suffices, and since I3 no collected label comes from a nested
    control.
  - **Id/text admission is bounded (review AA1):** at most `NodeRef.MAX_QUERY_CANDIDATES` (64) matches per root
    per query; a query returning more REFUSES the tap (WARN, counts only) rather than truncating — which also bounds
    the per-owner member scans of the verification union.
  - **Strategy 3 shares the predicate (review J7) and is bounded (review R5):** the bounds walk uses
    `takesClick()`, so an action-only Compose control at the exact rect is found, and it applies the
    mapper's `TreeLimits` (depth + fetch budget, nulls counted) — a cut walk takes NO candidates from that root.
  - **Semantic twins abort, unconditionally (review I5/R8).** ≥ 2 2b survivors after owner dedupe and #788
    scoping abort to manual (WARN, counts) — the overlap tier would pick by the captured rect, the very evidence
    2b distrusts. There is no stored-text tie-break (the round-5 one was dead by construction and was removed).
  - **A vanished candidate is stale, not an orphan (review S1):** an id/text candidate whose owner walk fails
    because the node itself is gone (parent chain null, and its own refresh fails) counts as STALE, so R6's
    abort fires instead of handing the tap to a lower window's twin.
  - **A cut ACTIVE bounds walk aborts (review S2):** the mirror of L1 for strategy 3 — if the active platform
    window's bounds walk is cut by `TreeLimits`, a background window's control never becomes the sole survivor.
    **Under keep-all scoping, ANY cut walk aborts (review T1):** with no verified active-window candidate (our
    bubble active) every window decides, so a cut window could hold the intended control past its cut.
  - **Unreadable windows are cut windows for strategy 3 (review T3):** under keep-all scoping an unreadable
    application window counts like a `TreeLimits`-cut window (abort); the active window is excluded from that count
    by its own `isActive` flag (T4), not the root read.
  - **Label-free by design is not unprovable (review T9):** an action with a null label expectation
    (`EXPAND_EARNINGS` — "the control carries no text") is never counted as unprovable for lacking a label; the
    icon-only census (S7) stays for label-verified actions.
  - **One source for "active" (review U1/U2):** `LiveRoots.active` is the root of the window the ENUMERATION flags
    `isActive` (`rootInActiveWindow` only as the fallback; if the two name different windows there is no active root
    for that attempt — keep-all, fail closed), and an active application window whose root is readable nowhere is
    COUNTED unreadable, so a background twin never becomes the sole candidate.
  - **Geometry is re-checked after the refresh (review U3):** a bounds-derived target keeps its credit only if the
    refreshed owner still has the class hint and the captured rect (exact for a hint-less or exact hit, the same IoU
    tier for a relaxed one); otherwise it is dropped as stale (the R6/S1 multi-target abort applies).
  - **The hash key is the WHOLE label (review T2):** `hintKeyOrNull` = the capped, trimmed, ROOT-lowercased full
    label (the 40-char key let "… merchant Alice" and "… merchant Bob" collide); a legacy ref's strategy-3
    containment may miss a long label across the upgrade — accepted, fail closed.
  - **Evidence labels are capped (review S3):** the matched node's own text/description join the owner's labels
    through the same `UiTextBounds` cap-then-blank-filter as every other label.
  - **A stale target among several aborts (review R6):** in the id/text arms too, a target dropped because its
    owner or matched node failed `refresh()` aborts the tap when ≥ 2 targets existed — otherwise the drop would
    also un-scope #788 and hand the tap to another window's twin. A lone stale target is simply not clicked.
  - **A refused bind is UNRESOLVED (review R1):** a bind whose bound node or owner walk is foreign, or that has
    no owner at all, emits NO `NodeRef` (so not even strategy 3's exact-bounds arm can tap a same-class control
    at the rect); for an action target it rides the #1093 `bindShortfall` census. An action target whose
    bind-time fingerprint is UNPROVABLE (unreadable children, > 6 labels) still has a reference but is counted
    in its own census (review R7): `bindUnprovable{<rule>#<bind>=n}` on the `PipelineStats` summary, one
    `Pipeline` WARN per rule+bind per process. Both censuses cover `RuleAction` target binds only.
  - **One live owner walk, scoped (review P2):** `resolveActionOwner(node, pkg)` ends with NO owner at the first
    node of another package — a foreign hop is never crossed, exactly as bind time refuses it (N5).
  - **Unreadable windows (review P3/R3):** `LiveRoots.unreadableWindows` counts enumerated APPLICATION windows —
    not the active one, not picture-in-picture — whose root was null; when every window decides (our bubble, or
    no active hit), one counts as an incomplete window. Residual: such a window's package is unknown, so a
    foreign app's unreadable window still counts.
  - **One text cap (review R2):** `UiTextBounds.cap` (4 096, `:domain`) is applied by the mapper at ingestion
    and by `LabelHorizon` before the blank filter, so bind and fire see the same string.
    The live CLASS name goes through the same cap (`liveClassName`, review V2) in semantic discovery, the bounds
    walk and the U3 re-check, so an over-long class compares like with like.
  The real receipt trees (~60 nodes, depth ≤ 19) sit far inside the bound, and on all three id-less corpus
  frames 2b finds exactly the row — including from a ref captured 400 px low or on the "Continue dashing" rect
  (`ActuationBindingResolutionTest`, which skips the legacy `"clickable"`-key fixtures — #1154).
- **Not done (D3).** A geometry-only frame refreshing bindings without re-entering the state machine: NO.
  `Observation.identity()` is the dedup SSOT and does not change; with 2b a slid control is re-found by labels,
  so the frozen-bounds problem is fixed where it bites. #1102's throttle semantics and the capability gates
  (#417/#425) are unchanged — this changes HOW a target is re-found, never WHAT may be tapped.
- **Residuals.** (−1) **Accepted bounded cost:** when 2b falls through (no hit in the deciding set), strategy 3
  re-walks the windows 2b already walked — each walk is bounded by `TreeLimits`, so the worst case is two
  budgeted walks per tap. (0) **A null child in the deciding window makes a lone hit inconclusive for THAT frame —
  ACCEPTED (review N9).** The tap aborts and is retried on the next admitted frame (the #1102 throttle restore);
  the field item watches the `semantic re-find inconclusive` WARN rate. (1) **The accessibility rebind race —
  ACCEPTED (review L9).** After an owner `refresh()`, the
  accessibility client's subtree cache can still serve a pre-rebind copy of a CHILD to `getChild`; every
  accessibility consumer lives with this, and gig.log refreshes the owner and the matched evidence node (I1/J1)
  but cannot force-refresh a whole subtree cheaply. (2) **A label-less incomplete region no longer vetoes
  (review R4):** a region vetoes only with ≥ 1 visible letter-bearing key, all in the ref's set; a hidden twin
  under an unreadable label-less region is the accepted residual. (3) An unreadable APPLICATION window of
  unknown package still counts as incomplete when every window decides (R3).
  The WARN vocabulary: `no clickable, fresh owner … (N stale)`, `semantic re-find inconclusive (N hit(s),
  incomplete)` (the |H| ≥ 1 ∧ I abort, also used for L5/J6), `semantic twins`; the L1 fall-through is DEBUG. The
  pre-existing `Could not find any live node` WARN no longer prints `ref.text` (moved to DEBUG, review I9a).

## One offer pipeline, and the store leg (#1729)

`AppEffect.EvaluateOffer` runs ONE pipeline for every offer, whatever its platform: resolve the trip distance
(`OfferDistance`), run the unchanged `OfferEvaluator` on it, emit one `EFFECT_OFFER_EVALUATED` loopback
(`SideEffectEngine.emitEvaluation`). The basis the offer's rule declares, carried as data on the effect, is the only
thing that decides the distance; no `Platform` is named anywhere on this path.

- **`whole_trip`** (the default; every DoorDash and Uber rule): the effect carries no store leg, so the parsed miles
  resolve in the engine's queue turn and the loopback carries no instance key. Same timing, same result, same landing
  as before #1729. Flipping a platform's rule to `distanceBasis: "delivery_leg"` is the whole change that would give
  it a store leg.
- **`delivery_leg`** (`matchers/rules-unbound/instacart.json5`, the batch sheet): `StoreLegEvaluations` resolves the
  trip off the queue, in `engineScope`, and evaluates ONCE per presentation:
  1. A request record per `(offerHash, instanceKey)` is registered synchronously inside the queue turn, before its
     job launches, so the address-bearing frame's effect (`addressRefresh`, later in the serial queue) always finds
     it. A duplicate key cancels the old job (`requests.put(...)?.job?.cancel()`); cleanup is `remove(key, record)`.
  2. The job waits up to `StoreLeg.ADDRESS_WAIT_MS` (1.2 s) for the address. The hand-over is
     `CompletableDeferred.complete`, atomic: the timeout side completes it with null, so exactly one side wins.
  3. With an address it asks `StoreLegLookup` (`StoreLegRepository`), which owns the `StoreLeg.LOOKUP_BUDGET_MS`
     (2.5 s) deadline for the fix and the lookup together and returns why it gave up (`NO_FIX`, `TIMEOUT`). The
     coordinator's own guard is `LOOKUP_GUARD_MS` (0.5 s) longer, so it never masks that outcome. The record is
     removed by a completion handler registered before the job starts, so a shutdown before it runs removes it too.
  4. It evaluates on `StoreLeg.withLeg(parsed, leg)` (parsed miles plus the leg), or on the parsed miles when
     anything is missing, and the loopback carries the presentation's `instanceKey`, so `landOfferEval` lands it on
     that exact instance (on screen or pooled) or nowhere (§3).
  **No late correction:** an address after the wait (`LATE_ADDRESS`) or a lookup past the budget (`TIMEOUT`) only
  fills the in-memory cache; the voice, the heads-up, the chat line and the card all show the one evaluation. The
  next batch from that store gets its leg from the cache with only the settle wait.
- **Gates.** `StoreLegSwitch.enabled` (the `FuelFeedSwitch` posture: closed before an off save lands, opened only
  after an on save lands, re-checked immediately before every geocoder dispatch) and `StoreGeocoder.available`. With
  either off, a delivery-leg offer evaluates at once on its parsed miles (unpinned) and the address hand-over is
  dropped. Turning the switch off ends every wait at once (`unlessOff`).
- **Fix.** `OdometerRepository.latestSensorFix`: the newest raw fix accurate to 100 m, kept apart from the mileage
  reference (an Ignore verdict moves only the reference's timing), not cleared by `stopTracking`, and stamped with
  its tracking run (`StoreLegFix`; the run number grows on every `startTracking`). A fix of the CURRENT run is usable
  at any age (the request's 5 m minimum displacement: an old fix means the phone has not moved); a fix of an earlier
  run, or any fix while not tracking, only up to 15 min old. With none usable, the lookup waits for the odometer's next
  fix inside the same budget. No location request of its own.
- **Lookup.** `AndroidStoreGeocoder` (`:core:location`): the API 33+ listener overload under an 8 s bound (API 33
  has no `onError`), the API 30-32 blocking overload on one dedicated thread (`GatedSerialCalls`), awaited from its
  own scope so a late answer is dropped. `StoreGeocoder.lookup` takes the switch as a gate and reads it immediately
  before the request leaves the phone, on the thread that sends it, so a blocking call queued behind a slow one is
  skipped once the switch closed. The search box depends only on the fix rounded to 0.1° (`StoreLeg.searchBox`); the exact fix
  picks among the results (house number and normalized street must match; two matches over 0.1 mi apart are
  ambiguous) and measures the leg (haversine × `ROAD_FACTOR` 1.3, to 0.1 mi; over 25 mi is no leg). Cache: positive
  by address (LRU 64, used only inside the current box), negative by address and rounded cell for 6 h, failures not
  cached; one shared request per address and cell, run to its end on the app scope.
- **Failure containment.** Everything but cancellation is caught inside `StoreLegEvaluations` and the repository and
  becomes an outcome (`FAILED`), so nothing reaches the engine's ERROR handler; the adapter logs an exception's class
  name only, never the provider's text. Engine shutdown cancels a waiting evaluation (it is a child of
  `engineScope`).
- **Diagnostics.** ONE DEBUG line per evaluation under `StoreLeg`: `outcome= batch= leg= total= results= inBox=
  houseMatch= streetMatch= fixAgeS= fixAccM= waitedMs=`; counts and miles only, never an address, a coordinate or
  provider text. Outcomes: `LEG`, `CACHED`, `OFF`, `NO_GEOCODER`, `NO_ADDRESS`, `AMBIGUOUS_ADDRESS`,
  `LATE_ADDRESS`, `NO_FIX`, `NO_MATCH`, `FAILED`, `TIMEOUT`, `NOT_CACHED` (the recovery retry's cache miss).
- **Budget, not a platform value (P8).** `ADDRESS_WAIT_MS` is an engine budget for every rule that declares
  `delivery_leg`: the settle time of the map pin the address rides on (fielded 250-400 ms), not a per-platform tuning.
- **Records.** The evaluation, and so the voice, card, heads-up and chat line, carries the total. `offer_records`
  and the historical card show `ParsedOffer.evaluatedMiles(evaluation)`: the evaluation's distance when it measured
  one, else the parsed miles; equal for every whole-trip offer, so no refold changes and `PROJECTOR_VERSION` stays.
  The event keeps the platform's own miles in `ParsedOffer`.
- **Recovery (#1773).** The leg is `@Transient`, so a restored offer has none, and no request record survives a
  process death (an evaluation in flight then is a window of about 4 s). Three rules recover it, exactly once:
  1. **The replay runs no evaluation.** `SideEffectEngine` hands `recovering` to `OfferDistance.resolve`, which skips
     every `EvaluateOffer` of the journal replay (one DEBUG line, a hash prefix), whatever the basis. A result the
     journal holds still reduces as a replayed observation. Before #1773 a replayed request ran on the parsed miles
     (the journal drops the leg) and its unpinned result could race the retry below.
  2. **The state asks again** (03-state-machine, "The store leg in the state layer"): recovery marks a presented offer
     with no evaluation unrequested, and its first card frame after the restore emits ONE
     `EvaluateOffer(recoveryRetry = true)` for the same instance. No second `OFFER_RECEIVED`; presentation time,
     expiry and speak-once marker are kept, so the landing posts the heads-up, chat line and voice once, or only
     re-posts the heads-up when the presentation already spoke.
  3. **The retry sends nothing.** It takes the same address wait and hand-over as any request, then reads the leg with
     `StoreLegLookup.cachedLeg`: the repository's gates, fix rule and cache rules (`CACHED`, a remembered `NO_MATCH`,
     `NO_FIX`, else `NOT_CACHED`) with no geocoder dispatch and no wait for a fix. The cache is in memory, so after a
     cold process start it is empty and the retry evaluates on the parsed miles; the result is pinned to the instance.
     An address that arrives after the retry's wait takes the ordinary `LATE_ADDRESS` warm. A restored whole-trip
     offer with no evaluation takes the same retry and evaluates at once on its parsed miles.
  No Room table, snapshot field or projector change: the request marker (`PendingOffer.evaluationRequested`) is
  `@Transient` too. Pinned by `StoreLegOfferStateTest`, `StoreLegEvaluationsTest`, `StoreLegRepositoryTest` and
  `CrashRestartE2ETest` (a crash while the lookup waits, and one before the request ran).

## Logging levels and sinks

Moved from `CLAUDE.md` principle 7 by trim v4; `CLAUDE.md` keeps the levels and the PII rule.

**Semantic, PII-safe logging (principle 7, full text).** Log levels carry *meaning*, not volume convenience, and the log is
two products: an on-device **DEBUG firehose** for us, and an **INFO+ slice a user can export as a
bug report** to send to the developer. Pairs with #6 (the export is a privacy surface). The
receipt was a 110k-line dash log under one Timber tag (`App`), per-frame `SCREEN:` spam at INFO
drowning the real WARNs, and raw merchant names already leaking into INFO+ lines. The level
taxonomy:
- **VERBOSE** — per-frame trace (`SCREEN:` lines, tree-mapper `👻 NULL CHILDREN`). Firehose only;
  never shipped or exported.
- **DEBUG** — single reducer/effect steps (`PROCESSING: <Event>`, grace-resume, gate decisions,
  capture writes). Firehose only.
- **INFO** — user-meaningful milestones (offer received/accepted/declined, delivery completed,
  crash recovery, periodic `PipelineStats`). This is the **shareable** stream and **must be PII-safe
  by construction**: economics, counters, state names, `sha256` hashes only — **no raw
  store/customer/address text** (the dasher's own first + last-initial is fine). Raw third-party UI
  text lives at DEBUG/VERBOSE only.
- **WARN** — a defended invariant fired (a suppressed phantom/ghost, a fail-closed gate denial, a
  grace timer waking a commit, an unhandled event). Must not be drowned by benign noise — if it's
  benign and frequent, it's VERBOSE.
- **ERROR** — lost data or a crashed subsystem (pipeline restart, snapshot/journal write or decode
  failure, recovery failure). Always shipped/exported.

Every component logs under its own **stable tag** (`Timber.tag("Pipeline")`, `"StateMachine"`,
`"Effects"`…), never the catch-all `App`. The tag rule is **enforced by a ratchet guard**
(#764, `TimberTagGuardTest` in `:app` unit tests): any new bare `Timber.i/w/e/wtf(` (incl. the
`Timber.Forest.*` form) in a main-type source set fails the build; the frozen allowlist
(`app/src/test/resources/timber-tag-guard-allowlist.txt`) is the visible debt list —
tag a file's sites, shrink its entry (counts dropping below the frozen number also fail, so the
list only burns down). The INFO-must-be-PII-safe rule is **fail-closed and
tested** (reuse `SensitiveTextMarkers`): a raw merchant/customer string in an INFO+ line is a
privacy defect of the same class as leaking it to disk — gate the shareable-export sink behind that
test, do not trust call-site discipline. When a change adds or moves a log site, state its level and
(for INFO+) confirm it carries no raw PII. Shipped as two sinks in `LogRepository` (#551): the
verbatim DEBUG firehose (`app.log`, on-device only) and the PII-safe INFO+ `shareable.log` a user
exports as a bug report (Settings → Data & Privacy → Export Data), where every INFO+ line passes a
**fail-closed scrub at the sink** — an injected `LogScrubber` bound to `SensitiveTextMarkers` (one
marker SSOT, no `:core:data`→`:core:pipeline` edge), a hit/throw/unbound scrubber redacting to a
`[scrubbed:<marker>]` placeholder rather than trusting call sites (the #590 replay gate patrols
upstream; the sink is the last line).
