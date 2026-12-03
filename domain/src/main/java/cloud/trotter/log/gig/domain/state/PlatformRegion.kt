package cloud.trotter.log.gig.domain.state

import kotlinx.serialization.Serializable

import cloud.trotter.log.gig.domain.model.pay.ParsedPay
import cloud.trotter.log.gig.domain.model.ratings.RatingsSnapshot

/**
 * Region 2+ — per-platform durable state.
 *
 * Mode lives HERE, not globally. Each platform has its own session lifecycle,
 * active job/task, and transition tracking.
 *
 * A platform region only steps when an observation's [Platform] matches.
 */
@Serializable
data class PlatformRegion(
    val platform: Platform,
    val mode: Mode = Mode.Offline,
    val session: Session? = null,
    /**
     * #1311 — `endedAt` of the most recently ended session on this platform; the anchor for
     * the post-end hint grace. Survives the session reset; null for pre-#1311 snapshots.
     */
    val lastSessionEndedAt: Long? = null,
    val activeJob: Job? = null,
    val activeTask: Task? = null,
    val recentTasks: List<Task> = emptyList(),
    /**
     * A pending "destructive" transition — ending the dash or retiring the
     * active task — that is **provisional** until confirmed. Armed when leaving
     * a more-active state (online→offline, or task-flow→non-task) so a transient
     * screen flash (backing out of the app mid-pickup, or the idle map flashing
     * before the dash summary) doesn't immediately drop the task/session.
     * Resolved in [PlatformRegionStepper]: confirmed by an authoritative signal
     * (session:ended, PostTask, a fresh dash) or deadline expiry → commit;
     * cancelled when the prior more-active state returns within the window.
     * Replaces the former separate sessionGraceDeadline / taskClearGraceDeadline.
     */
    val pendingDestructive: PendingDestructive? = null,
    val zoneName: String? = null,
    val sessionType: SessionType? = null,
    val ratings: RatingsSnapshot? = null,
    val surgeMultiplier: Double? = null,
    /**
     * Most recent PostTask observation's parsed fields. Captured during
     * PostTask so the closing `DELIVERY_COMPLETED` event (emitted on
     * leaving PostTask) can include the full pay breakdown.
     */
    val lastPostTaskFields: ParsedFields.PostTaskFields? = null,
    /**
     * The drops [lastPostTaskFields] describes, captured when it was read — see [ReceiptCoverage]
     * (#1073 round 13). Set and cleared exactly where [lastPostTaskFields] is, by the one owner
     * (`ReceiptRepriceEffects.cacheReceipt` / `clearCachedReceipt`).
     *
     * Default-null so existing snapshots deserialize unchanged; null coverage describes NOTHING, so
     * a pre-#1073 cached receipt neither prices a mint nor decides a re-price (fail-null, #745 — the
     * drop falls to the receipt-less path).
     */
    val lastPostTaskCoverage: ReceiptCoverage? = null,
    val lastObservedAt: Long = 0,
    /**
     * Monotonic counter for deterministic entity-id minting (#344). Bumped by the
     * stepper on every session/job/task mint and persisted with snapshots, so
     * crash-recovery replay reproduces the live run's IDs — and two mints sharing
     * an observation timestamp still get distinct IDs.
     */
    val mintCounter: Long = 0,
    /**
     * Monotonic generation counter for wake-timer identity (#1054 round 5) — the `mintCounter`
     * idea applied to timers instead of entity ids.
     *
     * Every deadline-bearing pending on this region carries a `wakeId` drawn from here, and every
     * `ScheduleTimeout` the effect diff emits for one carries that id in its
     * `ObservationPayload.GraceWake`. The lazy expiry then matches the FIRE against the pending's
     * own id, so a superseded timer is inert by construction.
     *
     * A deadline could not do this job. Two successive pendings can legitimately hold the same
     * deadline — after a clock step-back a replacement park computes the identical
     * `now + settleWindow` — and the old timer's fire would then commit the replacement after
     * essentially no time in its own window, which is precisely the mid-spin figure #1029's settle
     * gate exists to reject.
     *
     * Bumped ONLY through [mintWakeId], and persisted with snapshots so identity survives a crash
     * (a restored pending keeps its id; a re-based one gets a fresh one). The counter starts at 0;
     * minted [WakeId] values are positive. Snapshots with a missing or zero pending id fail decode
     * and use the existing undecodable-snapshot fallback (#1427).
     */
    val wakeSeq: Long = 0,
    /** Timestamp when Flow entered Idle while mode is Online. Null otherwise. */
    val idleEnteredAt: Long? = null,
    /**
     * Per-task idempotency for the post-task announcement bubble. Set to the
     * dropoff `taskId` the moment EffectMap.diffPostTask emits the "Saved: $X"
     * bubble for that delivery. Subsequent PostTask observations for the same
     * taskId no-op — including collapse/re-expand cycles that previously
     * re-tripped the hash-based gate. Naturally resets when the next delivery
     * starts (its taskId differs from this stored value).
     */
    val lastAnnouncedPostTaskTaskId: String? = null,
    /**
     * A graced screen-implied resume out of [Mode.Paused] (#605), or a hint-only Online
     * screen shortly after a session end while Offline (#1311), provisional until committed.
     * See [PendingModeResume]. Default-null so existing snapshots deserialize unchanged. Distinct
     * from [pendingDestructive] because during the field flap that pending is BUSY holding the
     * just-completed delivery's `TASK_RETIRE` grace — the two slots cannot share.
     *
     * Cleared by a terminal session end and DROPPED wholesale by crash recovery
     * (`AppState.recoveryHygiene`, #1054 round 3). Its window is 8 s of UN-CONTRADICTED
     * observation — a confirming Paused/Offline frame inside it cancels — so committing one after
     * a restart would assert that dead process time was nobody contradicting it. The commit is not
     * inert: `applyModeTransition(…, Online)` MINTS a session when there is none and `diffMode`'s
     * Paused→Online arm CANCELS the `SESSION_PAUSED_SAFETY` net. Dropping preserves Paused/Offline, and
     * the next Online-implying frame is evaluated afresh under #605/#1311.
     */
    val pendingModeResume: PendingModeResume? = null,
    /**
     * When this platform's pause-safety net fires (#1054 round 4) — the platform's own reported
     * countdown plus `GraceConfig.pauseTimeoutBufferMs`, stamped on the transition INTO [Mode.Paused]
     * and cleared on every transition out of it.
     *
     * State, not just a scheduled coroutine, and that is the entire point. The deadline used to live
     * ONLY inside `SideEffectEngine`'s in-memory timer map, built by hand at the Online→Paused site
     * in `EffectMap`. Nothing described it, so nothing could restore it: a process death while
     * paused left a dash with no timer of any kind, and a pocketed phone whose platform countdown
     * ended kept the session live indefinitely — the next morning's dash then RESUMED that session
     * rather than starting a fresh one. As a region field it is armed by the same
     * `diffPauseSafetyTimer` shape as the other three region timers and re-armed by
     * `AppState.pendingDeadlineTimers()` on restore.
     *
     * Re-armed AS-IS across a recovery, deliberately: unlike a destructive grace (which observes
     * nothing while the process is dead, so #1054 serves its remaining window live), this countdown
     * belongs to the PLATFORM and runs on the platform's clock whether we are watching or not. Dead
     * time counted against it in reality, so a deadline already past fires immediately and ends the
     * dash — the designed outcome. Default-null so pre-round-4 snapshots decode unchanged, and a
     * restore from one simply has nothing to re-arm (fail-null, the pre-existing behaviour).
     *
     * A [PendingWake] rather than a bare `Long` since round 5, so a re-pause's arm can be told from
     * the arm it replaced (see [PendingWake.wakeId]).
     */
    val pauseSafety: PendingWake? = null,
    /**
     * This platform's presented + accepted-pending-consumption offers (#438 item 7 / B3), moved off
     * the shared global `FlowRegion.pendingOffer` so concurrent platforms no longer collide on one
     * scalar slot. Default-empty so existing snapshots deserialize unchanged (a live pending offer
     * at upgrade is lost — accepted, offers live ~30s; alpha).
     *
     * Lifecycle (in [cloud.trotter.log.gig.core.state.OfferLifecycle]): driven by THIS platform's
     * own observations only — pushed/replaced/enriched on own `OfferPresented` frames, click-latched,
     * eval-landed by offerHash, and resolved when the own flow leaves offer-presentation. An
     * accept-latched offer survives that edge as an [PendingOffer.acceptedAt]-marked
     * accepted-pending-consumption entry (this replaces the #526 accept stash) that the task edge
     * consumes into the job mint. Today the list holds at most one presented offer (the pre-B3
     * single-offer replace semantics per platform); N>1 waits on #251.
     *
     * Plain data (kotlinx-serializable); all timestamps are `obs.timestamp`, so it is replay-stable.
     */
    val pendingOffers: List<PendingOffer> = emptyList(),
    /**
     * The last **non-null** [Flow] this region actually stepped on (#438 item 5 / D3). The global
     * R0 [FlowRegion] is shared, so under concurrency `FlowRegion.flow` is whatever platform last
     * touched the screen; keying this region's lifecycle edges (PostTask entry/exit, task
     * retire/completion) off the *global* flow lets a foreign platform's frame fire THIS platform's
     * edges (a premature completion, a duplicate receipt bubble). This records the flow this
     * platform's own observations drove, so the edge diffs are per-region. (Since #438 B3 the accept
     * edge reads THIS region's own accepted-pending-consumption offer from [pendingOffers], so it is
     * structurally per-region too — the interim `offerBelongsToRegion` cross-region guard is gone.)
     *
     * Stamped by the [step] wrapper from `flowObs.flow` — NOT `nextFlow.flow`: a flow-less obs
     * (flow=null clicks/notifications) leaves it unchanged, because `nextFlow.flow` on such a frame
     * is the other platform's flow (the exact contamination this removes). Default-null so existing
     * snapshots deserialize unchanged; a null value falls back to the global flow at the read sites,
     * making single-platform behavior identical.
     */
    val lastActedFlow: Flow? = null,
    /**
     * Edge-gate state for the D6 store-lineage join-miss WARN (#526/#733): the `taskId` of the
     * dropoff for which the WARN was last emitted. The join-miss log is keyed **once per taskId** —
     * NOT per (taskId, customerNameHash) edge — because a two-form customer surface alternates the
     * hash A↔B per frame, and a per-hash key would re-storm the log on every flap (the field ×23).
     * Kept in region state (not a side channel) so the gate is pure and replay-deterministic.
     * Default-null so existing snapshots deserialize unchanged.
     */
    val lastJoinMissWarnTaskId: String? = null,
    /**
     * A dash running-total read that is parked, waiting out a settle window before it may move
     * [Session.runningEarnings] (#1029 — the **settle gate**).
     *
     * The platform renders that total as an animated digit-wheel, and captures land mid-animation.
     * `parseGlyphCurrency` throws out the malformed intermediates, but roughly one fielded read in
     * eight is well-FORMED and wrong ($470.00 during a $16.70 dash) — a string function cannot tell
     * that apart from a real figure, because nothing about the string is wrong. What distinguishes
     * them is TIME: a spin value is transient. So a parsed total that differs from the committed
     * one is parked here, and commits once it has stood **unchallenged** for
     * `GraceConfig.sessionPaySettleMs` — a different read REPLACES the park (with a fresh
     * deadline), a read equal to the committed total CLEARS it (the wheel is at rest), and the
     * commit itself happens by lazy expiry on the first observation AT or past
     * [PendingSessionPay.deadline] (a `SESSION_PAY_SETTLE` wake timer guarantees one arrives).
     *
     * REPETITION CANNOT BE THE DISCRIMINATOR, and that is not a style choice: `IdleFields.dedupeHash`
     * folds `sessionPay` into the screen's `Observation.identity()`, and `FrameGate.admit` drops a
     * frame whose identity equals the last admitted one. On a settled wheel ($16.70, $16.70, …) only
     * the FIRST frame ever reaches the state machine, so a "second agreeing read" would never arrive
     * and the figure would freeze for most of a dash. Elapsed time without contradiction is the only
     * signal available here. **This is the canonical statement of that rationale** — every other
     * site (the stepper, `ModeEffects`, `TimeoutType.SESSION_PAY_SETTLE`, CLAUDE.md) points here
     * rather than restating it.
     *
     * The park is **flow-scoped** ([PendingSessionPay.flow]): a read is evidence only while the
     * surface it was read from is on screen, so leaving that surface DROPS the park instead of
     * letting the wake timer commit a figure nothing can contradict any more — fail-null (#745).
     * The committed total simply stands, and a return to the surface re-parks.
     *
     * BOTH running-total feeds are gated: the on-dash earnings pill (`IdleFields.sessionPay`) and
     * the receipt's own "This dash so far" figure (`PostTaskFields.sessionEarnings`) — the receipt
     * renders the SAME digit-wheel component, so exempting it would leave the identical failure
     * mode open on the surface that closes a delivery. Conversely every write of
     * [Session.runningEarnings] that does NOT go through the gate (the PostTask-entry pay
     * accumulation, the dash-summary total) SUPERSEDES any park older than itself, so a stale park
     * can never expire over fresher evidence.
     *
     * **A park is born only under a session that OWNS the receipt's job** (#1103). The receipt feed
     * carries one extra admission test the pill does not need: the read is evidence about THIS dash
     * only while [activeJob] is live (the receipt's job is still open, its retire grace running) or
     * [lastClosedJobReceipt] is set (the job closed on this very receipt). Both die with the dash in
     * `endSession`, so a previous dash's receipt still sitting on screen when the next `DASH_START`
     * lands — fielded 2026-09-10, 14 ms after the start, $40.14 committed into a 0-delivery dash —
     * has nothing the new session can own, and its read is DROPPED instead of parked. Ownership by
     * (flow, platform) cannot see that: the carried-over frame really IS `PostTask` on DoorDash. The
     * pill is exempt by construction — it renders the live dash's own total and describes no job.
     * `SessionPaySettleGate.ownsReceiptJob` is the one implementation, consulted by the gate and by
     * the expiry's contradiction check alike.
     *
     * Cost: a genuinely-changed total lands one settle window late, which for a figure the dasher is
     * glancing at is the right trade against showing them a number that never existed.
     *
     * Cleared whenever the session it describes begins or ends, and DROPPED wholesale by crash
     * recovery (`AppState.recoveryHygiene`): a restored park is pre-crash evidence whose surface is
     * long gone and whose wake timer no restore path re-arms — fail-null (#745).
     * Platform-agnostic: the gate is per-region state, keyed by nothing but this region's own
     * reads. Default-null so existing snapshots deserialize unchanged.
     */
    val pendingSessionPay: PendingSessionPay? = null,
    /**
     * What the just-CLOSED job's post-delivery receipt looked like at the moment the job closed
     * (#1033 layer 2) — the minimal marker that says "this job's `DELIVERY_COMPLETED`s have been
     * minted, and here is the receipt they carried".
     *
     * `completeActiveJob` is the ONE place a job leaves the active slot, and it CLEARS
     * [lastPostTaskFields] as it goes — which is exactly why this marker is needed: after the close
     * there is nothing left in the region to say whether the completions were priced off an itemized
     * receipt or off a bare/absent one. A receipt that is EXPANDED after that close (the fielded
     * 2026-08-23 shape: collapsed → commit → expand 1.3 s late) then re-sets [lastPostTaskFields],
     * and `EffectMap` compares it against this marker to decide whether a `DELIVERY_RECEIPT_REPRICE`
     * is owed.
     *
     * **The re-price window is strictly between the close and the next job's mint** (#1033 review R1).
     * `lastAnnouncedPostTaskTaskId` falls back to `recentTasks.lastOrNull()`, so a marker that
     * outlived its job would let a NEXT job whose task screens were all missed anchor its receipt on
     * the PREVIOUS job's last drop — appending that job's money as a re-price of this one. The
     * stepper therefore clears this the moment any other job is active
     * (`clearClosedJobReceiptOnNewJob`), and the emitter independently refuses to fire while any job
     * is live.
     *
     * **Second consumer since #1103:** together with [activeJob] this marker answers "does this
     * session own the job a receipt on screen describes", which is what admits the receipt's
     * "This dash so far" wheel to the settle gate. So the clear-at-`endSession` below is load-bearing
     * for the running total as well as for the re-price — see [pendingSessionPay].
     *
     * Derived wholly from the region's own records at the close, so it is replay-stable; cleared by
     * `endSession` (a dash's receipt must not survive into the next one). Fail-null by construction:
     * with no marker no re-price is ever emitted, so a close path that never stamps one (an
     * `endSession` bail) simply keeps today's behaviour. Default-null so existing snapshots
     * deserialize unchanged.
     */
    val lastClosedJobReceipt: ClosedJobReceipt? = null,
    /**
     * The current job's FIRST-occurrence receipt anchors (#1033 review rounds 6–7) — see
     * [JobReceiptAnchors]. Read at the close into [ClosedJobReceipt]; kept across that close (the
     * receipt is still on screen after it), reset when another job becomes active, cleared at
     * `endSession`.
     */
    val jobReceiptAnchors: JobReceiptAnchors? = null,
    /**
     * `obs.timestamp` of the last accept-latch RESOLUTION on this platform (#1033 review round 6) —
     * the moment `OfferLifecycle` turned a latched offer into an accepted-pending-consumption
     * survivor, whether or not a job was ever minted from it.
     *
     * **Never cleared by the survivor's expiry, nor by the mint** — those are exactly the events that
     * used to make the machine forget an acceptance had happened and re-open the re-price window
     * minutes later. Cleared only at `endSession`: an accept belongs to the dash it was taken in.
     */
    val lastAcceptResolvedAt: Long? = null,
    /**
     * #1598: bumped by one on every FRESH offer presentation (`OfferLifecycle.pushOrReplaceOffer`'s replace arm),
     * never on an enrich or a same-presentation variant; monotonic, never cleared. A late receipt frame re-prices
     * only if it has not moved since the receipt was first read.
     */
    val possibleWorkSeq: Long = 0,
    /**
     * #1598: the receipt evidence episode in progress. Kept while each flow-bearing frame is the receipt or the
     * offer overlay reached from it (the #1460 continuity rule); any other flow-bearing frame and `endSession` clear
     * it. Not dropped by recovery: the journal replay re-derives it and the evidence effect keys dedup.
     */
    val openReceiptEvidence: OpenReceiptEvidence? = null,
    /**
     * #1672: the `obs.timestamp` of the first frame in the current receipt episode that showed the receipt expanded;
     * null = not seen in this episode. While set, the app schedules no automatic expand tap and a pending one does
     * nothing, so a dismissal (drawn as a brief collapsed frame) is never re-opened. Kept and cleared on the #1460
     * continuity rule, like [openReceiptEvidence]. Default null, so an older snapshot decodes.
     */
    val receiptExpandSeenAt: Long? = null,
    /**
     * #1119 S2: the shift-long offer pool. An offer that leaves presentation with no committed decline and no accept
     * click enters it in `OfferLifecycle`; it leaves by a link to work at its store or at `endSession`. Survives
     * recovery. Default-empty so a snapshot decodes, though a pre-S2 snapshot is never restored (`AppState.stateSchema`).
     */
    val offerPool: List<PooledOffer> = emptyList(),
    /**
     * #1119 S2: a store-less first work frame held for the pool (council round 6, [HeldWorkFrame]). Step-local:
     * replayed from the journal, dropped by recovery hygiene once past its cap, cleared at `endSession`.
     */
    val heldWorkFrame: HeldWorkFrame? = null,
    /**
     * #1601: bumped by one wherever an accept resolves (where [lastAcceptResolvedAt] is stamped); monotonic, never
     * cleared. A job records its value at its mint ([Job.ownAcceptSeq]), so "another accept resolved since" is a
     * processing-order comparison, never a timestamp one.
     */
    val acceptResolveSeq: Long = 0,
    /** #1601: the just-closed job's settlement marker; see [ClosedJobSettlement]. Cleared at `endSession`. */
    val closedJobSettlement: ClosedJobSettlement? = null,
    /**
     * #1698: the `obs.timestamp` of the live shift's latest own screen that implied Online (offers and task flows
     * included). Clicks, notifications, timeouts and flow-less frames never set it, and it never moves backwards.
     * Cleared when a shift ends or starts, so each shift measures from its own evidence. The stale-shift rule reads it
     * at the Online→Offline edge (`StaleShiftEnd`). It measures the last online evidence, not when the shift really
     * ended. Default null, so an older snapshot decodes and the rule declines.
     */
    val lastOnlineEvidenceAt: Long? = null,
) {
    /**
     * This platform's current PRESENTED offer — the accepted-pending-consumption survivors
     * ([PendingOffer.acceptedAt] non-null) excluded. The single-offer slot today (#251 makes N>1
     * reachable). The one SSOT for "what offer is on screen for this platform" — the live bubble
     * card (`LiveCardBuilder`), the HUD accept/decline dispatch (`BubbleViewModel`), and the
     * `:core:state` offer diffs all read it, so none re-derive it.
     */
    fun presentedOffer(): PendingOffer? = pendingOffers.lastOrNull { it.acceptedAt == null }
}

/**
 * The receipt state of a job at the instant it closed (#1033 layer 2) — see
 * [PlatformRegion.lastClosedJobReceipt].
 *
 * Deliberately NOT the receipt itself: all the re-price decision needs is "which job" and "did the
 * completions that were just minted already carry THIS itemization". Keeping only the total + the
 * itemized flag also keeps the marker cheap to serialize into every snapshot.
 */
@Serializable
data class ClosedJobReceipt(
    /** The job whose completions were minted at this close. */
    val jobId: String,
    /**
     * When this job's receipt FIRST appeared on screen ([JobReceiptAnchors.firstEnteredAt] at the
     * close) — the anchor for the ONE ownership question the machine can actually answer (#1033
     * review round 6).
     *
     * **A receipt carries no job identity.** Rounds 2–5 each tried a heuristic to decide whether a
     * late-arriving itemization belonged to the closed job — the announce anchor (which falls back to
     * `recentTasks.lastOrNull()`), an accepted-since flag, a same-total match — and every one of them
     * leaked, because none of them is evidence about the receipt itself. What IS knowable is
     * temporal: while no acceptance has resolved since this receipt appeared, no other job can exist
     * to own a receipt, so the frame must be a re-render of this one's. The moment an acceptance
     * resolves, that guarantee is gone and nothing on a later frame restores it.
     *
     * So the rule is exactly: re-price while
     * `lastAcceptResolvedAt == null || lastAcceptResolvedAt < receiptSeenAt`. FIRST appearance, not
     * latest (round 7): moving the cutoff forward on a re-entry admits MORE receipts, because fewer
     * accepts then satisfy the comparison — an accept resolved during an offer overlay would be
     * stepped straight over. There is deliberately NO same-total exception — a total is not identity,
     * and it let a stacked job's $20 receipt redistribute the closed job's drops ($5/$15 over a real
     * $10/$10) and install a foreign tip/base split.
     *
     * **Documented consequence (fail-null, #745):** the stacked shape — accept the next offer while
     * this receipt is up, then expand it LATE — is refused. Layer 1's 8 s collapsed-receipt window is
     * the path that lands that expansion; an expansion later than that keeps the #691 `OFFER_PAY`
     * estimate. Null (no PostTask entry known at the close) refuses everything, same direction.
     */
    val receiptSeenAt: Long? = null,
    /**
     * How many times this job's drops have been re-priced (#1033 review round 6). Bumped on every
     * admitted decision and carried into the emitted effect key
     * (`log:DELIVERY_RECEIPT_REPRICE:<taskId>:<jobId>:r<n>`).
     *
     * The key USED to fold in the receipt's own hash, which made an X → Y → X itemization sequence
     * collide with its own first event: the durable `effects_fired` idempotency dropped the third
     * emission, so the row stayed at Y while this marker said X. A monotonic revision cannot repeat,
     * so the row always follows the marker.
     */
    val repriceRevision: Int = 0,
    /**
     * The itemization this marker's LAST decision was made from (#1033 review round 8) — the only
     * thing the stepper suppresses on, compared STRUCTURALLY (round 10).
     *
     * It was a `hashCode()` for one round, which silently swallowed a real correction: base $2.05 +
     * tip $5.50 and base $2.00 + tip $5.60 collide on Kotlin's `-1866903064`, so the second receipt
     * read as "already decided" and the row kept $7.55. `ParsedPay` is `@Serializable` and a data
     * class, so keeping the value itself costs a few bytes of snapshot and cannot alias.
     *
     * **The marker deliberately does NOT model what the completion rows hold.** It tried, through
     * rounds 6–7, and both attempts failed toward refusing a legitimate correction: mirroring the
     * mint's exit edge does not mirror its task-eligibility/final-shape filtering, and one task's
     * first completion cannot describe a multi-drop job at all. The stepper cannot know what
     * persisted — the projector can, and that is where "already priced" now lives
     * (`DeliveryCorrectionApply.applyReceiptReprice` compares the row and no-ops).
     *
     * What is left here is the narrow, honest thing the stepper DOES know: whether it has already
     * decided this exact itemization, so a receipt frame re-rendering unchanged does not spend a
     * revision. A post-close expanded receipt whose itemization the mint already carried therefore
     * emits one redundant event per drop — "the receipt says X" — which the apply resolves to a
     * no-op. Cheap, and it cannot lose a correction.
     */
    val lastDecidedPay: ParsedPay? = null,
)

/**
 * The set of drops a post-delivery receipt pays, captured at the moment it was READ (#1073 round 13) — the
 * discriminator the mint's `apportion` denominator and the re-price's are BOTH intersected with, so the two cannot
 * disagree.
 *
 * The rule (#1598, strict): a receipt pays a delivery on its own only on proof — the job holds exactly one accepted
 * offer, that offer's card showed one drop, the receipt's subject is the job's only accountable drop, and its store
 * matches the offer's (`ReceiptProof.receiptCoverageAt` states every clause). A proven read covers `{subject}`; any
 * other read covers nothing, places no money and suppresses no estimate, and is kept as evidence
 * (`RECEIPT_OBSERVED`). The pre-#1598 rule covered the subject plus every accountable completed drop of its job,
 * which split one offer's receipt over another offer's drops on a multi-offer job.
 *
 * **A `completedAt` timestamp comparison was tried first and rejected in the #1073 series.**
 * `Task.completedAt` carries the LATEST retire arm's `since`, so the receipt's OWN anchor could carry a stamp later
 * than the frame the receipt was read on. A SET captured at read time has no such failure mode, and it can be handed
 * to the mint too.
 *
 * A new read always sets [scope]; `taskIds` is `{subject}` when [ReceiptScope.PROVEN_SINGLE] and empty when
 * [ReceiptScope.UNPROVEN]. `scope == null` is a pre-#1598 snapshot's coverage, still honoured as written (one
 * in-flight receipt at upgrade; alpha).
 */
@Serializable
data class ReceiptCoverage(
    /** The `taskId`s this receipt describes. Empty means it describes nothing. */
    val taskIds: Set<String> = emptySet(),
    /** #1598: what this read may pay; null = a pre-#1598 snapshot's coverage. */
    val scope: ReceiptScope? = null,
    /** #1598: the first proof clause an UNPROVEN read failed; null when proven or pre-#1598. */
    val gap: ReceiptProofGap? = null,
    /** #1598: the evidence record this read belongs to (`RECEIPT_OBSERVED`), when one was opened. */
    val evidenceId: String? = null,
)

/**
 * The current job's receipt ownership anchor, which must describe the job's **FIRST** occurrence
 * rather than its latest (#1033 review round 7).
 *
 * Created on the job's first `PostTask` ENTRY, reset when any other job becomes active, cleared at
 * `endSession`.
 */
@Serializable
data class JobReceiptAnchors(
    /** The job that owned the flow when the receipt first appeared; null if it had already closed. */
    val jobId: String?,
    /**
     * `obs.timestamp` of the job's FIRST entry into `PostTask` — when its receipt first appeared.
     *
     * **Not the latest entry.** Leaving the receipt for an offer overlay and coming back is a
     * re-entry, and re-stamping there moved the ownership cutoff FORWARD — which admits MORE
     * receipts, because fewer accepts then satisfy `acceptResolvedAt >= receiptSeenAt`. An accept
     * that resolved during the overlay would have been stepped over entirely.
     */
    val firstEnteredAt: Long,
    /**
     * Has this job's flow left `PostTask` at least once — i.e. has the completion mint RUN for it?
     * (#1033 review round 10.)
     *
     * A purely structural fact about the flow; deliberately NOT a claim about what any completion
     * carried (round 8 deleted that, twice burnt). Its one use is the terminal-session teardown,
     * which must tell a drop whose completion was already emitted on an earlier PostTask exit — and
     * so has a row to correct — from one the bail is force-completing right now, which has none. A
     * mistake in either direction is caught downstream: the projector's by-(jobId, taskId) lookup
     * finds no row and counts a skip.
     */
    val exitedPostTask: Boolean = false,
    /**
     * The task ids whose `DELIVERY_COMPLETED` was ALREADY minted by a PostTask exit of this job
     * (#1078 round 4) — the durable, PER-TASK record the teardown mint and the #810 tripwire read.
     *
     * [exitedPostTask] is job-wide, so it cannot answer "was THIS drop's completion already
     * emitted": in a stacked job D1's exit latches the flag and D2's receipt then overwrites the
     * announce id, and a derivation from those two would claim D2 was minted before D2 ever exited —
     * silently dropping D2's row. This set is written by the stepper from the SAME eligibility
     * function the emitter mints on (`exitMintCandidate`), so the record cannot drift from the
     * emission.
     *
     * Additive and defaulted: a snapshot written before round 4 decodes to the empty set, which is
     * the pre-#1078 answer everywhere it is read.
     */
    val exitMintedTaskIds: Set<String> = emptySet(),
)

/**
 * A dash running-total read waiting out its settle window (#1029).
 * See [PlatformRegion.pendingSessionPay] for why the discriminator is elapsed
 * time rather than repetition (FrameGate identity dedup never re-admits an
 * identical wheel read).
 *
 * **A park is FROZEN, not discarded, while the dash is not [Mode.Online]; its window restarts on
 * the transition back to Online** (#1052 round 3 — the canonical statement of this rule; the
 * `SessionPaySettleGate.lapse` / `modeChanged` and CLAUDE.md §3 point here). A read taken under a
 * pause sheet is still the freshest evidence there is, so it parks in any mode; what a non-Online
 * dash cannot do is CONFIRM it — its total is not moving and no screen behind the sheet can
 * contradict the figure — so the expiry is skipped wholesale while non-Online: no commit, no drop.
 * Killing the park instead was round 1's and round 2's rule, and it stranded exactly the read the
 * gate exists to land: the fielded #605 flap keeps the mode at Paused across the online-implying
 * frames (the resume is graced), the confirmed resume arrives as a TIMER with no frame behind it,
 * and every later identical idle capture is dropped by `FrameGate`'s identity dedup — so a legitimate
 * $25.20 first seen while Paused would never be seen again. Re-basing [since]/[deadline] on the
 * transition INTO Online is what makes the frozen evidence land: the park must still stand a FULL
 * window unchallenged, with the ownership rules applying, before it may commit — and, since
 * round 4, only once a fresh readable read on its own surface has AGREED with it
 * ([unconfirmed]), because a window in which nothing was ever on screen challenges nothing.
 *
 * Plain data (kotlinx-serializable) so it survives crash-recovery replay;
 * resolution is driven by `obs.timestamp`, never a wall clock, keeping the
 * reducer pure.
 */
@Serializable
data class PendingSessionPay(
    /** The parsed total being held. */
    val value: Double,
    /** The obs.timestamp of the read that parked it. */
    val since: Long,
    /** Once an observation's timestamp reaches this, the value is committed. */
    override val deadline: Long,
    /**
     * The R0 [Flow] the read was parked under — the surface it was read from.
     *
     * A read is evidence only while that surface is on screen: an offer overlay landing half a
     * second after a mid-spin pill read would otherwise leave the park unchallengeable (no other
     * screen carries a running total), and the wake timer would commit the spin value. Leaving the
     * surface therefore DROPS the park — the committed figure stands, and the next return to the
     * surface re-parks; that returning frame IS admitted, because its observation identity differs
     * from the interloper's.
     *
     * **Ownership is (this flow, the PLATFORM that put it on screen)**, not the flow alone. R0 is
     * SHARED across platforms — `FlowRegion.activePlatform` names whose screen last set it — while
     * `StateMachine.stepPlatforms` steps only `obs.platform`'s region, so a DoorDash park is never
     * stepped by an Uber frame and a flow-only test would let this platform's wake timer commit a
     * figure R0 stopped showing long ago (and two idle screens on two platforms defeat it outright:
     * R0 stays `Idle` throughout). A NON-flow observation — a timer, a click, a loopback — cannot
     * itself be the departure frame, so it checks ownership BEFORE the expiry and drops a park it
     * no longer owns instead of committing it. Another platform's screen therefore still drops this
     * platform's park; fail-null, and accepted — the alternative is committing a figure this
     * platform can no longer see.
     *
     * **Ownership must hold on BOTH sides of an observation** (#1052). Checking only the RESULTING
     * R0 is blind to a departure this region was never stepped for: another platform's frame moves
     * the shared R0 without reaching this region at all, and when the owner returns R0 reads owned
     * again — so the ORIGINAL deadline would commit a figure that was off screen for the whole
     * interlude. The stepper therefore also requires ownership on R0 as it was BEFORE the
     * observation, and drops the park when that fails, whatever the observation is; the returning
     * frame re-parks with a FRESH window. A flow-LESS observation (a timer, a click, a notification
     * carrying no flow) orders like a timer: ownership is settled before any expiry.
     *
     * Ownership is checked only while the dash is [Mode.Online]: a park on a non-Online region is
     * FROZEN (see [PendingSessionPay]), and the rules above resume the moment the dash does — the
     * first Online observation after a resume still has to own R0 on both sides.
     */
    val flow: Flow,
    /**
     * True while this park is RE-BASED pre-pause evidence that no live read has agreed with yet
     * (#1052 round 4).
     *
     * Re-basing on the resume (`SessionPaySettleGate.modeChanged`) hands a frozen read
     * a brand-new window — and a window is only evidence if something could have challenged it.
     * On the fielded shape nothing can: the resume commits as a wake TIMER, the settle timer is
     * re-armed by that same re-base, and if no readable idle frame lands in between then the FIRST
     * observation of the new window is the settle fire itself. The old rule committed there, which
     * means a mid-spin figure read before the pause became the dasher's earnings on the strength of
     * a window in which nothing was ever on screen.
     *
     * So a re-based park is held UNCONFIRMED until a fresh read on its own surface agrees with it
     * (`SessionPaySettleGate.settleSessionPay`'s equal-value arm clears the flag; a different value
     * replaces the park outright, which parks confirmed by construction). At the deadline an
     * unconfirmed park is DROPPED rather than committed: a null read means the wheel was unreadable, and a bare timer
     * means nothing was looked at at all — fail-null (#745). The committed figure stands, and the
     * settled value arrives later as a NEW observation identity (`FrameGate` admits it, because the
     * pause frames moved `lastIdentity`) and re-parks normally.
     *
     * Costs nothing when the wheel is stable and readable: the resume is exactly the point at which
     * FrameGate guarantees one admitted idle frame, since the paused frames displaced the identity
     * the pre-pause read was admitted under. Default false so an ordinary live park — and every
     * pre-#1052-round-4 snapshot — is confirmed by construction.
     */
    val unconfirmed: Boolean = false,
    /**
     * Which arm of this pending's wake timer belongs to it (#1054 round 5) — see
     * [PlatformRegion.wakeSeq].
     *
     * A DEADLINE is not an identity. A replacement pending can carry the same deadline as the one
     * it replaced (a $30 read parked at wall 10 000 after a 3 s clock step-back gets deadline 13 000
     * again, exactly like the $20 park it superseded), and the superseded timer's fire would then
     * commit the replacement after essentially zero time in its own window. A generation cannot
     * collide: it is minted fresh wherever a pending is created, replaced, re-based, or has its
     * deadline moved.
     *
     * The id is minted at installation (#1427). Missing or zero ids fail snapshot decode
     * and use the existing undecodable-snapshot fallback.
     */
    override val wakeId: WakeId,
) : WakeBearing

/**
 * A provisional screen-implied resume out of [Mode.Paused], pending confirmation
 * (#605). DoorDash's pause sheet is a `BottomSheetModal` on top of the just-
 * completed delivery summary, so accessibility frames alternate paused ↔ online;
 * flipping mode on the first online frame re-mints `DASH_PAUSED` and a spurious
 * "resumed" card on every edge. Instead, an online-implying **Screen** while
 * Paused arms this pending and stays Paused: a Paused-implying frame inside the
 * window CANCELS it (the modal is still up — the 06-28 case, receipt visible
 * ~4.3s < grace), sustained online past [deadline] COMMITS the resume once (lazy
 * expiry + a `MODE_RESUME_COMMIT` wake timer), and an `OfferPresented` screen
 * commits immediately (an offer is authoritative online evidence, structurally
 * absent from the flap).
 *
 * #1311 also uses this pending for a hint-only Online screen near a session end: stay Offline,
 * cancel on Offline or Paused evidence (including at lapse), and mint the session at [since]
 * on commit; both origins share the armer, grace, wake identity, and recovery drop.
 *
 * Plain data (kotlinx-serializable) so it survives crash-recovery replay;
 * resolution is driven by `obs.timestamp`, never a wall clock, keeping the
 * reducer pure.
 */
@Serializable
data class PendingModeResume(
    /** The obs.timestamp of the first online frame that armed it. */
    val since: Long,
    /** Once an observation's timestamp passes this, the resume is committed. */
    override val deadline: Long,
    /** Which arm of the `MODE_RESUME_COMMIT` timer belongs to it — see [PlatformRegion.wakeSeq]. */
    override val wakeId: WakeId,
    /** Latest idle parse deferred by an Offline-origin start; Paused resumes leave this null. */
    val idleFields: ParsedFields.IdleFields? = null,
    /**
     * #1698: the latest online evidence among the screens that armed an Offline-origin start (the
     * `PlatformRegion.lastOnlineEvidenceAt` rule). The session it mints starts with it as its anchor, so a shift
     * started by the timer keeps the screen that qualified it. Null for Paused resumes, flow-less hints and older
     * snapshots.
     */
    val evidenceAt: Long? = null,
) : WakeBearing

/**
 * Draw the next wake generation for this region (#1054 round 5) — the ONE place [PlatformRegion.wakeSeq]
 * is ever bumped.
 *
 * Returns the region with the counter advanced and the id to stamp on the pending being created or
 * re-based, so a caller cannot take an id without recording that it did. Pure and deterministic, so
 * a crash-recovery replay reproduces exactly the ids the live run minted — which matters, because a
 * replayed arm's identity has to match the pending the replay produced.
 *
 * Mint a NEW id wherever a pending is CREATED, REPLACED, RE-BASED, or has its deadline MOVED. An
 * otherwise-unchanged pending keeps its id, so its live timer stays valid.
 */
fun PlatformRegion.mintWakeId(): Pair<PlatformRegion, WakeId> {
    val id = wakeSeq + 1
    return copy(wakeSeq = id) to WakeId(id)
}

/**
 * A bare deadline plus the identity of the timer arm that serves it (#1054 round 5) — the shape a
 * pending takes when it carries no other state.
 *
 * Today that is the pause-safety net alone ([PlatformRegion.pauseSafety]). It was a naked
 * `Long?` in round 4, which was enough to re-arm it across a restore but not enough to tell one
 * arm from another: see [wakeId] and [PlatformRegion.wakeSeq].
 */
@Serializable
data class PendingWake(
    override val deadline: Long,
    /** Which arm of this pending's wake timer belongs to it — see [PlatformRegion.wakeSeq]. */
    override val wakeId: WakeId,
) : WakeBearing

/**
 * A provisional transition toward a less-active state, pending confirmation.
 * See [PlatformRegion.pendingDestructive]. Plain data (Gson-serializable) so it
 * survives crash-recovery replay; resolution is driven by `obs.timestamp`, never
 * a wall clock, keeping the reducer pure.
 */
@Serializable
data class PendingDestructive(
    val kind: DestructiveKind,
    /** The obs.timestamp that armed it. */
    val since: Long,
    /** Once an observation's timestamp passes this, the transition is committed. */
    override val deadline: Long,
    val reason: String? = null,
    /**
     * Armed by an authoritative-looking signal (the dash-summary screen)
     * rather than inferred from an offline flash (#431). Authoritative
     * pendings use the short grace and are NOT cancelled by a mere
     * online-resume — a post-summary online flash must not resurrect a
     * really-ended session. Only a task-flow observation (unambiguously
     * still dashing) cancels them.
     *
     * #1698: a `SESSION_END` armed by an offline screen after a stale silence (`StaleShiftEnd`)
     * is authoritative too, with the ordinary grace and no summary fields: the resume that
     * follows starts a new shift instead of cancelling the end.
     */
    val authoritative: Boolean = false,
    /**
     * The [Flow] provenance of this pending. `JOB_ABANDON` records the preceding
     * `TaskUnassigned` signal (#1312). For `TASK_RETIRE`, this is the destination screen whose
     * appearance armed the transition (#596):
     * the idle/offer arm stamps the flow it left the task for (`Idle`,
     * `OfferPresented`), the receipt arm stamps `PostTask`. A physically-complete
     * job is allowed to close on a retire commit (#596 T1/T2) **only when this is
     * not [Flow.OfferPresented]** — a retire armed by the dasher deliberating on a
     * mid-route add-on offer must NOT false-complete the still-undelivered final
     * drop; that accept is an add-on, not an independent job.
     */
    val armedFromFlow: Flow? = null,
    /**
     * The summary screen's parsed fields, stashed at arm time (#431) so the
     * deferred commit's DASH_STOP payload keeps full fidelity (earnings,
     * duration, offer counts) even though the committing observation is a
     * grace timeout, not the summary itself.
     */
    val endFields: ParsedFields.SessionEndedFields? = null,
    /**
     * The [since] of a `TASK_RETIRE` this `SESSION_END` ABSORBED when it armed over it (#1078).
     *
     * A single-slot pending must not discard destructive evidence already standing: `endSession`
     * honors it as a real completion (the task is retired at this instant, exactly as the retire's
     * own expiry would have) instead of the unqualified force-stamp the T3 guard refuses.
     *
     * **Only a PROVENANCED retire over an ARRIVED dropoff is absorbable** — see
     * `absorbableRetire` (`:core:state` `SessionEndArm.kt`), the one predicate both arm sites read: an [armedFromFlow] of
     * `OfferPresented` retires an UNDELIVERED drop, a `PostTask` one's completion is already minted
     * on the receipt's exit frame, and a null provenance is not evidence at all. An authoritative
     * abandon (`task:unassigned`) landing on the commit frame CLEARS this, so the teardown falls
     * back to the force-stamp the T3 guard refuses.
     *
     * **The honored completion is stamped at EXACTLY this instant and MARKED** (`Task.honoredRetireAt`,
     * rounds 6–7). The mark — never the stamp's value — is how `mintQualified` recognizes it: a
     * summary sharing the idle frame's timestamp makes `since == absorbedRetireSince`, so an immature
     * teardown's force-stamp (`completedAt = since`) is numerically identical to an honored one. The
     * emitter therefore reads the stepper's ACTUAL decision off the task copy it is judging rather than
     * re-deriving it, and every refusal in the stepper — an immature deadline, a disown, a lazy-expiry
     * refusal — turns the mint off with no second predicate to keep in sync.
     *
     * Only meaningful on [DestructiveKind.SESSION_END]; null = nothing absorbed (the pre-#1078
     * teardown). A `TASK_RETIRE` never carries it.
     */
    val absorbedRetireSince: Long? = null,
    /**
     * The `deadline` of the `TASK_RETIRE` this `SESSION_END` absorbed (#1078 round 5) — a FLOOR on
     * this pending's own deadline, so absorbing a retire can never make its commit land EARLIER than
     * the retire's own would have.
     *
     * Without it a summary arriving inside the retire's 10 s window replaced a deadline 10 s out
     * with one 2.5 s out and committed the honored completion early — and a contradicting
     * `task:unassigned` frame that master's retire would still have seen (it was inside the original
     * window) arrived after the commit and could no longer disown it. The absorbed evidence has to
     * carry the window it was standing in, not just the instant it armed.
     *
     * Applied at ARM and TIGHTEN time: both sites take `maxOf(candidate, this)`. It also gates the
     * HONOR itself (round 6) — `endSession` honors the absorbed retire only once the observation
     * reaches this instant; an earlier end (the `startingSession` shortcut, say) is confirmation that
     * the DASH ended, not that the retire matured, so it force-stamps exactly as an un-absorbed end
     * does.
     *
     * `recoveryHygiene` SHIFTS it by the same delta it applies to `deadline` (round 6): it is a
     * boundary in the same clock, so a re-base that moved one has to move the other, or the restored
     * floor sits in the past and the next tighten walks straight through it.
     *
     * Only meaningful on [DestructiveKind.SESSION_END] and only beside a non-null
     * [absorbedRetireSince]; null = nothing absorbed, or a pre-round-5 snapshot (no floor, which is
     * the pre-#1078 timing).
     */
    val absorbedRetireDeadline: Long? = null,
    /**
     * The [since] of a `JOB_ABANDON` this `SESSION_END` absorbed when it armed over it (#1335), the
     * whole-job twin of [absorbedRetireSince]: `endSession` closes the job as abandoned at this
     * instant before the teardown. A task frame that cancels the end discards it with the end.
     * Only meaningful on [DestructiveKind.SESSION_END]; null = nothing absorbed.
     */
    val absorbedAbandonSince: Long? = null,
    /**
     * The absorbed `JOB_ABANDON`'s `deadline` (#1335): a floor on this pending's deadline at arm and
     * tighten time, as [absorbedRetireDeadline] is, and shifted with it by `recoveryHygiene`.
     */
    val absorbedAbandonDeadline: Long? = null,
    /**
     * #1668: a `SESSION_END` armed by the dasher's end-shift confirm tap rather than by an Offline
     * edge. Its cancel rule differs: only an offer or task-flow screen cancels it, so a hint-only
     * redraw never resumes the shift under it, a flow-less frame's inherited lifecycle never clears
     * it, and its commit leaves the region Offline (from Paused too). A summary tightening it keeps the
     * mark. False on every other pending and on any older snapshot.
     */
    val armedByTap: Boolean = false,
    /**
     * Which arm of this pending's wake timer belongs to it (#1054 round 5) — see
     * [PlatformRegion.wakeSeq].
     *
     * A DEADLINE is not an identity. A replacement pending can carry the same deadline as the one
     * it replaced (a $30 read parked at wall 10 000 after a 3 s clock step-back gets deadline 13 000
     * again, exactly like the $20 park it superseded), and the superseded timer's fire would then
     * commit the replacement after essentially zero time in its own window. A generation cannot
     * collide: it is minted fresh wherever a pending is created, replaced, re-based, or has its
     * deadline moved.
     *
     * The id is minted at installation (#1427). Missing or zero ids fail snapshot decode
     * and use the existing undecodable-snapshot fallback.
     */
    override val wakeId: WakeId,
    /**
     * The wall instant at which this grace last began serving its REMAINING window live after a
     * crash recovery (#1054 round 5); null = never restored.
     *
     * It exists to make the serve-live re-base a FIXED POINT. `recoveryHygiene` re-bases the
     * deadline onto "now" and CHECKPOINTS the result, but `AppState.timestamp` — the anchor for
     * "how much of the window was already observed" — stays where the crash left it. Without a
     * second anchor, a restart before any new observation recomputes `observed` against that stale
     * timestamp and hands back the entire elapsed dead time as remaining window: a 2.5 s summary
     * grace restored at 100 000 and again at 101 000 stretched to 193 500 ms, and a crash loop
     * stretched it without bound. Anchoring on `servedFrom` when it is set makes the second restore
     * return the same 2.5 s the first one did.
     *
     * Distinct from [since], which is untouched by recovery because #732 stamps the eventual
     * commit's domain timestamp at it.
     */
    val servedFrom: Long? = null,
    /**
     * `AppState.timestamp` at the restore that set [servedFrom] (#1083): the newest observation that
     * restore already counted. Null whenever [servedFrom] is null, and on a snapshot written before
     * this field existed (which keeps the old arithmetic).
     *
     * The next restore counts only observation time past BOTH anchors. Without it a wall-clock
     * rollback broke the fixed point: a grace restored at 90 000 over a last observation at 102 000
     * served its remaining 8 000 ms, and a second restart with no observation in between measured
     * `102 000 − 90 000` as observed window and committed at once.
     */
    val servedLastSeen: Long? = null,
    /**
     * The `obs.timestamp` that last SET or MOVED this deadline (#1054 round 7) — the accounting
     * anchor for how much of the CURRENT window has been observed. Null on a pre-round-7 snapshot,
     * where [since] is the fallback — correct unless that snapshot already holds a rollback-tightened
     * deadline (`deadline < since`), which restores with no remaining window (#1083, accepted).
     *
     * [since] cannot serve as that anchor once a tighten has happened, because the two answer
     * different questions: `since` is the historical moment the destructive signal appeared, which
     * #732 stamps the eventual commit at, while this is the moment the window now being served
     * began. They agree at creation and diverge on a tighten — and a wall-clock rollback makes the
     * divergence load-bearing. A grace with `since = 100 000` tightened by a summary frame at 97 000
     * to deadline 99 500 has a real 2 500 ms window, but measured from `since` the next recovery
     * computes `remaining = max(99 500 − 100 000, 0) = 0` and commits a window that was never served
     * at all. Anchored at 97 000 it serves the 2 500 ms the tighten actually granted.
     *
     * Read as `servedFrom ?: windowFrom ?: since` — a restore anchor if one exists, else the last
     * live move, else the arm.
     */
    val windowFrom: Long? = null,
) : WakeBearing

enum class DestructiveKind {
    /** End the dash/session — online→offline without an authoritative end signal. */
    SESSION_END,

    /** Retire the active task — a task flow gave way to idle/offer mid-delivery. */
    TASK_RETIRE,

    /** Abandon the open job after an unassign → marked no-orders idle grace (#1312). */
    JOB_ABANDON,
}
