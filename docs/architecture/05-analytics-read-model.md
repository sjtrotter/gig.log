> **Detailed architecture reference** (moved out of `CLAUDE.md` by trim v3, 2026-09-07; trim v4, 2026-11-06,
> moved the rest of the summary detail here). This file is the full, receipt-level narrative for this layer: every
> rule, its issue/PR receipt, and the reasoning that produced it. `CLAUDE.md` keeps only the invariants that break
> silently, plus a pointer here. When a PR changes an invariant described below, or adds or retires a rule, update
> this file in the same PR; change a `CLAUDE.md` line only when the PR makes it wrong.
> A `§N` reference below means the sibling numbered file here.

# Analytics Read-Model (`core/data/.../analytics/`, `core/database/.../analytics/`, #314)

Analytics is a **CQRS read-model** projected from the durable `app_events` log — the event log is the
source of truth; the read-model tables are a rebuildable cache. **Ordering contract (#732,
dev-decided Option B — no re-stamp):** `sequenceId` is the authoritative fold/order key; `occurredAt`
may lag it (sole carrier: `PICKUP_CONFIRMED`, whose `occurredAt` is the grace-armed
`Task.completedAt`). Consumers order by `sequenceId`; "when did it really happen" reads the payload's
own domain timestamp. KDoc at `AppEventEntity`; `GracedCommitOrderingInvariantTest` trips any silent
re-stamp. `AnalyticsProjector` (`:core:data`, started from `GigLogApplication`,
runs every launch off-main + supervised) folds `app_events` → `delivery_records`/`session_records`/
`offer_records` via the pure `RecordFolds`/`SessionFoldContext` (`:domain`). The fold is
**exactly-once** — records + a watermark advance in one `db.withTransaction`, record PKs are the
source `sequenceId` (REPLACE-idempotent) — so the one-time backfill is just the first drain from
watermark 0, and a `PROJECTOR_VERSION` bump wipes + refolds the whole log (rebuild ≡ backfill).
Realized inputs come from the log: pay from `DeliveryPayload.dropRealizedPay`/`totalPay` (#528),
else — when the WHOLE job was receipt-less (a shop order shows no per-delivery receipt; an
out-of-zone "Dash Along the Way" start shows none at all, #999) — a `PayBasis.OFFER_PAY` ESTIMATE
from `DeliveryPayload.offerPayShare`, the accepted offer's quote split across the job's owed drops
at the mint site, consumed by the fold only if no sibling drop already folded a real receipt (#691).
**A receipt with no itemization still prices its drops (#1029):** `apportion(parsedPay = null, …)`
returns an EMPTY map even for a SINGLE drop, so DoorDash 8.93.7's id-less receipt left `parsedPay`
null on every fielded receipt — every drop fell to an `OFFER_PAY` estimate, `payoutStoreForms` never
minted and the #653 guard was off, silently, because `totalPay` still resolved.
`ParsedFieldsFactory.buildPostTask` now SYNTHESIZES `ParsedPay`
from the receipt's own parsed scalars on that layout (empty line items + `totalPay > 0` + a
non-null `customerTips` — the tips line is exposed only while the breakdown is visible, which keeps
every COLLAPSED receipt at `parsedPay == null` as `sameTaskCollapsedDowngrade` requires); the
synthetic tip carries a BLANK type so `injectiveTipMatch` declines and a stacked job even-splits.
Per-store tip itemization off the flat 8.93.7 row is #1051.
**The split is store-correspondence-attributed and consolidation-aware (#996/#997 — a pure mint-site
change; historical rows refold byte-identically). Two mint sites, two policies:** the INLINE
(PostTask-exit) mint, whose job may still be OPEN, keeps the conservative pooled split over the
QUOTED owed orders (`OfferPayFallback.shareFor` — attributing earlier could make Σ stamped >
Σ quoted). The whole policy runs ONCE at the **terminal close**
(`OfferPayFallback.closeAttribution`), in order: (1) the #996 **eligible-owed shrink** — when the
close proves the job complete (`isJobPhysicallyComplete`; the #749 per-customer coverage arm IS the
consolidation proof), every dropoff that **can never mint** (`Task.isNeverActivatedPlaceholder`, the
complement of `isAccountableDropoff`, from which `JobAcceptReconciliation`'s leftover counter also
derives) leaves the denominator — "can never mint" is the criterion, not "was never touched", so a
flicker-activated identity-less placeholder shrinks too.
Completion unproven keeps the conservative dilution, an **UNASSIGNED** order is never shrunk (the
`owedDropoffs` doctrine — quoted but maybe unpaid), and an `endSession` bail can never prove
completeness: the proof reads only MINT-QUALIFIED evidence, since the bail force-stamps
`completedAt` on an arrived-but-undelivered drop. (2) the #997 **store-correspondence ladder**:
`Task.mintedByOfferHash` (stamped by `JobAcceptFlow.preCreatedDropoffs` at fresh-mint AND add-on
absorption; slot identity, so `swapTaskAccumulation` does not move it) is only a HINT — placeholders activate blind first-open — so the authoritative correspondence is the drop's
reconciled STORE against each accept's own `AcceptedOfferEconomics.storeHints`, matched through
`StoreKeys.normalizedChain` (the #159 SSOT — no second normalizer, no platform literals). Offers and
drops form components by normalized store: one offer in a component → its exact quote over its own
drops (`PER_OFFER_STORE`); N>1 same-store offers → **sub-pool** (`SUB_POOLED_STORE` — which
same-store quote is which drop is platform-side unknowable); a store-less drop joins its mint
stamp's component (`STAMP_FALLBACK`); and at a proven-complete close an offer left with NO drop
because its order **consolidated** onto a sibling's hands its quote to the component whose drops
carry that customer, evidenced from the pickup side as #749 does (`CONSOLIDATED_CUSTOMER`). A
cross-store swap auto-corrects (store beats stamp). (3) the **pooled degrade** (`JOB_POOLED`) —
bit-exactly the old job-wide equal split, and **wholesale**: a single drop placeable on neither
store nor stamp sends the ENTIRE job here (such a drop might belong to any quote; an unassigned
order must keep diluting; degrading to null was rejected — "known Σ, unknown split" IS the
`offerPayShare` semantics). **Σ invariant (structural):** each quote enters at most one component
and splits only across that component's drops, so Σ stamped ≤ Σ accepted quotes at either mint
site; a quote the ladder can place on NO drop stays unattributed and is counted
(`ClosePlan.unattributedOffers`, a one-per-job WARN — the per-drop `eligibleButUnsplit` signal
structurally cannot see a dropless offer). Every degrade logs one PII-safe DEBUG naming its arm.
`DeliveryPayload.offerPayAttributedHash`/`offerPayAttribution` ride the log as the RESOLVED
attribution — the offer a share was actually paid from and which rung resolved it, NOT the raw mint
stamp (`jobOfferHashes` carries the whole add-on CHAIN on every row, so the log had no per-drop
join at all). No fold consumer today (the `jobOfferHashes` precedent), for #756's settlement split
and a per-offer #975. Standing
residuals: history keeps its wrong-but-flagged `OFFER_PAY` shares until #756 (or a driver
`DELIVERY_ADJUSTMENT`), and a mid-stack pay-less PostTask exit still rides unattributed (#691
FIX-1). Miles from `metadata.odometer` partition deltas, time from timestamps. **Economics are FROZEN per
record, never recomputed** (dev decision): each `delivery_record` stores `netProfit` +
`frozenCostPerMile` + its frozen `frozenFuelPerMile`/`frozenNonFuelPerMile` split (#659, the 4-step
true-net waterfall Gross → −Fuel → −Non-fuel → Net; the split rides the SAME frozen
`OfferEvaluation` — `fuelCostEstimate`/`nonFuelCostEstimate` ÷ `distanceMiles`, invariant
`fuel+nonfuel ≈ cpm`; null off an `OFFER_FROZEN` basis → the waterfall falls back to 3-step) +
`costBasis`, computed at projection time against the offer's own frozen
`OfferEvaluation.operatingCostPerMile` (session granularity — the offer→delivery `jobId` link is
absent in the log, but cpm is session-uniform), so editing economy settings only affects **future**
evaluations: a record is an immutable historical fact.

**#1133 — pay-less driving still costs money:** when realized miles and frozen cpm are known,
`netProfit = (realizedPay ?: 0.0) − realizedMiles × frozenCostPerMile`; `realizedPay` stays null and
`payBasis` is unchanged, preserving unknown pay versus a $0 receipt. Zero known miles yield zero net;
missing miles or cpm keep net null. A later `DELIVERY_ADJUSTMENT` supplying pay recomputes net against
the row's own miles and frozen cpm; a miles-only edit also retains the pay-less cost.
`PROJECTOR_VERSION` 12 refolds history with this rule: previously the car cost appeared in
Σ(fuel + nonfuel) but vanished from net, making “kept” optimistic and falsely tripping the
“where your money went” split guard (`|Σcost − (gross − net)| > tolerance`).

Session hydration rehydrates `started` from a
persisted `session_records.startSource` marker (#659), not a "has a real platform" heuristic. Each
`delivery_record` also carries `cashTip` (driver-entered cash — the tip vocabulary's driver-attested
source; kept OUTSIDE `realizedPay`/`netProfit` and added to gross/net only at the read sites, so the
reconciliation's Σ-attributed stays structurally cash-free, #688) and `originalPayBasis` (the
payBasis stamped at FIRST fold, never rewritten by a correction — the #691 receipt-evidence
hydration reads `COALESCE(originalPayBasis, payBasis)` so a re-priced `USER_CORRECTED` row keeps its
original receipt evidence, #703). The v9→v10 migration is additive-only (five nullable columns —
delivery +2, offer +2, session +1); v10→v11 likewise (delivery +2 — `cashTip`/`originalPayBasis`;
`PROJECTOR_VERSION` 3→4 refolds them from the log, populating `originalPayBasis` for all history —
#703's requirement, not a corrections one — and re-stamps `CURRENT_FALLBACK` rows against today's
economy). **Store entity resolution (#159, Room v11→v12 additive):** two tables `stores`
(identity/resolution only — deterministic `storeKey = platform|normalizedChain|runningKey`, D2/F5/F7)
+ `pickup_records` (per-`PICKUP_CONFIRMED` visits; dwell = `confirmedAt−arrivedAt` derived at read),
plus `delivery_records.{storeKey,payoutStoreForms,storeKeyPinned}` +
`offer_records.{storeKey,linkedJobId}`. Recognition is one pure `:domain` resolver core
(`StoreResolver`/`StoreKeys`, shared with the field-verified shadow `StoreChainProjector` via a `Job`
adapter); the projector runs it **resolve-from-rows** inside the batch transaction
(`StoreResolutionRunner`) — a `DELIVERY_COMPLETED` persists the FULL receipt store-form set to
`payoutStoreForms` (B1/B2) and resolution reads that from the committed rows, so a payout-less
`DASH_STOP` re-run recomputes the SAME keys. A driver `newStoreName` correction
sets a sticky `storeKeyPinned` (H1, never re-keyed). Per-store reads group on the resolved key,
unresolved rows fall back to `normalizedChain(storeName)` (F9); the #315 Patterns surface (store
report card + dwell percentiles) is the consumer. `PROJECTOR_VERSION` 4→5 refolds all history and
(F8) the version-bump wipe also clears `stores`/`pickup_records`. **#773 (address running-key
fallback, `PROJECTOR_VERSION` 6→7):** a chain-bare receipt (no parenthetical code) falls back to an
address-derived key — `StoreKeys.addressRunningKey` takes the leading pure-ASCII street-number token
(1–6 digits, fail-null on ranges/suffixes/non-numeric), `@`-prefixed (`@12125`) so provenance is
self-describing; the ladder is receipt key > address(`@`) key > chain-only with tier-aware monotonic
upgrades (an address key never downgrades a receipt key), and `normalizeRunningKey` strips a leading
`@` from receipt-path keys so a payout parenthetical can't masquerade as address-tier.
**#887 (supersession sweep, `PROJECTOR_VERSION` 8→9):** a monotonic key UPGRADE (address-tier →
receipt-tier, or chain-only → keyed) re-keys the visit rows but used to LEAVE the superseded `stores`
identity row behind as a zero-visit phantom. `StoreResolutionRunner` now collects each row's PRIOR
key wherever a re-stamp actually lands (a downgrade-blocked or H1-pinned row keeps its key, so it
contributes nothing) and, STRICTLY LAST in the job — after every pickup/delivery/offer stamp is
committed — deletes each superseded row that `AnalyticsDao.storeKeyReferenceCount` proves is
referenced by ZERO pickup/delivery/offer rows. The guard **fails toward KEEPING** (deleting a row the
re-key didn't reach would orphan a *referencing* row, strictly worse than a phantom) and counts a
merchant-free WARN (P7; keys stay at DEBUG). The sweep also **converges incremental ≡ refold on the
raw `stores` table**: a from-zero refold that sees the receipt evidence in the same batch never mints
the intermediate row, while an incremental fold split across a page boundary mints then deletes it.
A driver rename sweeps its prior key at zero references (#906).
**#1000 (pickup-less offer link, `PROJECTOR_VERSION` 9→10):** `StoreResolutionRunner.resolveJob`'s
`pickups.isEmpty()` short-circuit used to discard the job's **exact** offer↔job link along with the
missing store anchor — a blown-through pickup (PICKUP_ARRIVED with no PICKUP_CONFIRMED, the
#615-class fail-null) meant the `DELIVERY_COMPLETED` fold's own carried `offerHashes` never reached
`offer_records.linkedJobId` though the link was already in the log. The runner now stamps
`linkedJobId` for the exact-hash rows via a **link-only** DAO update (`linkOfferToJobIfUnlinked` —
`SET linkedJobId WHERE linkedJobId IS NULL`, never touches `storeKey`, never overwrites an existing
link, never the unverified temporal nominee — no anchor means no brand-token agreement check to run).
`storeKey` stays fail-null by design (an offer-form fallback was REJECTED — a divergent
`normalizedChain` would permanently split the store entity, fail-wrong beats fail-null); the delivery
row's own `storeKey`/`milesToStore`/dwell sample are likewise correct residuals, not bugs.
**#1763 (source-sequence visibility, `PROJECTOR_VERSION` 22→23):** a batch upserts every offer row before any
resolution runs, so a resolution used to see offers logged AFTER its trigger. A pool-accepted offer's `decidedAt` is
its earlier leave time (#1119), so it passed the time-based nominee's `decidedAt <= pickup start` test for a job that
completed before the accept was logged; in one batch that job claimed the offer and the claim guard then blocked the
later job whose own hash named it, while one-event batches linked it to the later job. Now
`StoreResolutionRunner.resolve` takes the trigger's `sequenceId` (`ResolutionTask.sequenceId`, from both resolution
loops in `foldBatch`), and a resolution sees only rows whose source event precedes it: `nominateOfferForJob` filters
`eventSequenceId < :beforeSequenceId` in SQL before its `ORDER BY … LIMIT 1` (so a later row cannot displace an
eligible one), the exact and anchorless hash candidates are filtered the same way before any is chosen or claimed, and
a session-level trigger enumerates only jobs with a pickup or delivery row logged before it (`jobIdsForSession`). The
job's own pickup and delivery rows are cut off the same way, up to and including the trigger (a `DELIVERY_COMPLETED`
trigger's own row carries its `sequenceId`): a pickup logged after its job's drop would otherwise anchor that drop's
resolution in one batch and let the time-based nominee claim an offer a later job's hash names, while one-event batches
leave the drop anchorless. The `decidedAt` pool semantics, the brand check, session scope, the claim guards and the #1606
tie-event resolution order are unchanged. Rebuild, one-event batches and any split now link the same offers
(`StoreResolutionBatchOrderTest`). Not cut off: the batch's corrections, which still run before its resolutions (the
#1606 tie events excepted).

**#1030 (early_offline fake $0 report, `PROJECTOR_VERSION` 10→11):** the EARLY_OFFLINE `DASH_STOP`
branch stamped `totalEarnings = Session.runningEarnings`, a non-nullable `Double = 0.0` whose only
feeders were the then-dead money parses (#1029), so every summary-less dash wrote a **hard `0.0`**
that `COALESCE(s.reportedEarnings, d.deliveredPay, 0)` honoured as an authoritative "$0 reported",
tripping the over-attribution severe flag on a whole week.
**`RecordFolds.reportedEarningsOf` is the rule's ONE owner:** a `totalEarnings` of `0.0` is a report
only when the end source is the summary screen; on every other source it is the unfilled default.
Four layers. (1) The stamp is `runningEarnings.takeIf { it > 0.0 }`. (2) The fold normalizes,
because history carries the literal `"totalEarnings": 0.0` and a refold would replay the lie —
hence the bump, which re-stamps all 41 affected rows (the drill-down and CSV read the row raw).
(3) `ParsedFields.SessionEndedFields.totalEarnings` became **nullable**, dropping the factory's
`?: 0.0`, since a missed *parse* used to fabricate exactly the `$0` the summary-screen carve-out
trusts as a measurement (`ModeEffects` now stamps null and states the end without a figure;
`PlatformRegionStepper` only moves `runningEarnings` on a real parse). (4) Read-side **mirrors** of
the same source-keyed rule: the DAO's three `reportedEarnings` query families take
`CASE WHEN s.endSource = 'summary_screen' THEN s.reportedEarnings ELSE NULLIF(s.reportedEarnings, 0) END`
on **every** arm — gross AND the `unattributed`/`overAttributed` CASEs, since guarding gross alone
would leave a `0.0` row still flagging `overAttributed = deliveredPay − 0` — and `SessionDetail`
(the per-dash drill-down) applies it via `SessionRecord.endSource`. A blanket `NULLIF` was rejected:
it would silently override a genuine parsed `$0` summary with delivered pay. The bubble HUD's two
`reportedEarnings ?: 0.0` render sites became `EMPTY_VALUE` (#936). Scope:
`session_records.reportedEarnings` only — attribution metadata, so no frozen economy column moves.
`NetProfit`
(`:domain`) is the one shared cost-math SSOT for both the offer estimate and the frozen realized net.
`AnalyticsRepository` (`:core:data`, **DAO-only — no economy dependency**, so historical net is
structurally immutable) serves period economics (`SUM(netProfit)` frozen + `unattributedPay`;
all-pay gross = reported-total authoritative + the unattributed review flag; Monday-week boundaries
via `PeriodBounds`, midnight-reactive) as Room-invalidation Flows to the home glance and the
Analytics hub (#315). **Arbitrary review windows (#970, redesign epic #969 stage 1).** Every period aggregate has a second
overload taking an `AnalyticsWindow` (`:domain` — granularity + half-open span of local **dates**:
`DAY`/`WEEK`/`MONTH`/`LIFETIME`; `CUSTOM` and the range picker went with #1515), so the pager reads its span while the
rolling four-value `AnalyticsPeriod` stays as it was for the home glance. **One rule set, two
callers:** `PeriodBounds.of(window, zone)` is the primitive; `PeriodBounds.of(period, now, zone)`
delegates via `AnalyticsPeriod.toWindow(today)`, so the paths can't disagree about where Monday
starts. Each repository pair (`periodEconomics`/`dailyEarnings`/
`noSessionDeliveries`/`orphanOfferGroups`) shares ONE private `…In(boundsFlow)` core: the enum
overload feeds it the midnight-re-anchoring `periodBoundariesFlow`, the window overload a fixed
`flowOf(bounds)` — a paged window must NOT silently become a different span while on screen (the hub
re-resolves which window is current from `currentLocalDateFlow` one level up). `AnalyticsWindows`
(pure `:domain`) owns the calendar math: Monday weeks, month stepping, the **previous-equivalent
window** the recap delta compares against (null for Lifetime — the UI states that rather than
inventing a comparison), and the `canStepForward` fence. The selection persists in **app prefs** as
`AnalyticsWindowSelection(weekOffset)` — Recap's week, relative so reopening next week still means *this* week
(#1515 dropped the Day / Month / Lifetime / custom selections) — decoded fail-closed to the current pay week (any
stored granularity but `WEEK` decodes to it). **Net per day:** `DailyEarnings.net` rides beside
`gross` (`sessionGrossRows`/`noSessionDailyRows`: same frozen columns + cash + the session's
unattributed remainder), so Σ per-day net equals `PeriodEconomics.netProfit` by construction; EMPTY
axis for a single-day, unbounded, or over-`MAX_DAY_AXIS` (400-day) window.
**Pay mix + platform split (#973, stage 2).** `AnalyticsDao.payMixTotals` sums `basePay`/`tip`/
`cashTip` over the population `deliveryTotals` describes (byte-identical `WHERE`);
`AnalyticsRepository.payMixParts(window|period)` serves `:domain` `PayMixParts`, and pure
`PayMix.of(economics, parts)` composes it with that window's OWN `PeriodEconomics` at the read site —
gross keeps one owner (the repository's `assemble` fold), so the bar always reconciles with the
headline stating it. **#1135 PR 1 ("Name the money", 2026-10-06) retired `bonuses & other`** — it was
the floored residue `gross − base − tips − cash`, and because base/tip are stamped only on a sole drop
with an itemized receipt, every `OFFER_PAY` estimate, collapsed receipt and stacked share landed in it
whole (lifetime $1,757, 42 % of gross; identifiable bonus $0). The bar is now an EXACT decomposition of
Earned, by construction: `base + tips + cashTips + notItemized + notMatched − recordedAboveReported ==
gross`, where `notItemized = recorded − base − tips` (SIGNED; a negative is `notItemizedNegative`, stated,
never floored), `estimatedFromOffers` names the `OFFER_PAY` subset of it, `notMatched =
unattributedPay`, `recordedAboveReported = overAttributedPay` (a stated deduction), and `unreconciled`
is a should-never-fire guard the UI states. Vocabulary (one word per concept, every screen): Earned /
Reported / Recorded / Not matched / Recorded above reported / Not itemized / Kept — "bonus" is never
said unless the platform said it. `ReportSource {DASH_SUMMARY, IN_DASH_COUNTER, RECORDED_PAY, DRIVER_SET, NONE}`
(`:domain`) is the Kotlin statement of WHERE a dash's effective reported total came from (the
#1030/#1134 trust rule; `SessionReportRule.effectiveReported` stays the VALUE owner), mirrored by
`SessionReportSql.REPORT_SOURCE_SQL` (matrix-tested, wire literals pinned to `ReportSource.wire`);
`PeriodEconomics.grossSources` (`GrossSources`: per-source Σ + dash counts, `recordedPayReported` /
`recordedPayDashes` for #1459's RECORDED_PAY included, + `recordedWithoutReport` +
`sessionCash`) rides the SAME gross query as added columns, with the invariant `Σ sources + sessionCash
+ noSessionPay == grossEarnings`. `payMixTotals` adds `offerEstimatePay`/`offerEstimateDeliveries`/
`paylessDeliveries` (the `'OFFER_PAY'` wire interpolated from `PayBasis.OFFER_PAY`). The session
detail header labels its figure by source; `sessions.csv` gains `report_source` and `summary.csv`
splits `total_reported_earnings` into `total_dash_summary_earnings` / `total_in_dash_counter_earnings`
/ `total_driver_set_earnings` / `total_recorded_without_report` (free-tier export FORMAT change); #1459 adds
`total_recorded_pay_earnings` after `total_in_dash_counter_earnings`.
`basePay`/`tip` are stamped only on a job's SOLE drop, so partial coverage is NORMAL:
`deliveriesWithBreakdown`/`deliveries` drive a stated caveat (explanation behind the #1024 B1
disclosure) + an "at least N%" tips insight; ZERO coverage now renders the bar with the recorded pay
named as not-itemized (no "100 % bonuses" path exists). PR 2 (Earned as the hero, the ledger card) and
PR 3 (`PLATFORM_WEEK_TOTAL_ATTESTED`) follow; PR 4 (reading the "This week" pill) is gated on #1035.
`platformEconomics(window|period)` runs the by-platform aggregates ONCE through the same `assemble`
(platforms come from the DATA via `Platform.fromWire`, no fixed list) and
`periodEconomics(window, platform)` DELEGATES into that grouped fold, so a split row and a filtered
read can't be assembled two ways. `DailyEarnings.deliveries` (per-session count off the same
`GROUP BY sessionId` subquery; an orphan row counts as one) drives the tappable day bar.
**Offers tab (#975, stage 3).** *Decisions* became **Offers**; `AnalyticsTab`'s declaration order IS
the on-screen order, and the selection is transient ViewModel state — never persisted, never a nav
argument — so a rename can't strand a stored preference or deep link. (1) `AnalyticsDao.offerOutcomes`
gained a `withEstimate` counter → `DecisionEconomics.declinedWithEstimate` +
`hasDeclinedEstimates`/`declinedEstimatesComplete`, so the declined-value card states its population
and says so when NO decline was priced instead of rendering "$0.00" (§9; `SUM` already skipped a
#936 no-verdict decline, leaving the Σ honest but silently partial). (2) **Estimate vs reality**
(`AnalyticsDao.acceptedOfferRealizedRows` → pure `EstimateVsReality.of`): `offer_records`
**LEFT**-joined to `delivery_records` on `d.jobId = o.linkedJobId`, same session-anchored WHERE +
`outcomeResolved IS NULL` (#810 B2) as `offerOutcomes`, so the join's row count IS the funnel's
`accepted`. The join is deliberately **unfiltered beyond that** — it is the DENOMINATOR the surface
must state — and the inclusion policy lives in the pure factory: drop a null frozen
`estDollarsPerHour` (#936), an unlinked offer, an offer sharing its `linkedJobId` with another
accepted offer (a **stack** can't be split per offer — BOTH dropped, fail-null beats fail-wrong
#745), and a job with null `SUM(netProfit)` or no measured minutes. Both bars are a **mean of
per-offer rates**, one vote per decision, keeping the est side a straight aggregate of the frozen
column rather than a second copy of `estNetPay ÷ estTimeMinutes`; realized rate =
`(Σ netProfit + Σ cashTip) ÷ (Σ realizedMinutes ÷ 60)`. `MIN_CONFIDENT_OFFERS`=5 gates a stated
thin-data caveat, never a hidden card. (3) **The offers list** (`offersBetween(...)` + a
byte-identical-WHERE `offerCount`): paged, `OfferFilter`-filtered, ordered
`decidedAt DESC, eventSequenceId DESC` (the sequence tie-break makes a LIMIT/OFFSET boundary
deterministic across same-millisecond closes), mapped to typed `:domain`
`OfferListing`/`OfferOutcome` — the `AppEventType.name` ↔ chip ↔ pill mapping has ONE owner, no
`"OFFER_DECLINED"` literal anywhere. `AnalyticsRepository` clamps the page to `MAX_OFFER_PAGE`=250
itself (bounded ingestion is the read's job, not the UI's), and the list feed is its own
`OffersFeedState` `StateFlow` beside `uiState` (the `pickerMonth` precedent) so a chip tap doesn't
re-emit every other tile.
**Simple analytics + More numbers (#1255).** Presentation only: `app_prefs.analytics_show_more`
defaulted to false and fed `showMore` in the Analytics and Playbook ViewModels. Recap dropped its toggle in #1515;
#1513 dropped the Plan tab's, then deleted the setting (`SimplePrefs`, the repository accessors) and the
`MoreNumbersToggle`; the guard that banned their names was removed as low-signal by the test audit (#1782). The unused `is_pro_mode` API is retired
without migration.
The hub starts with its hero and compact tiles: Earned, Car costs, Net/hr online and qualified Tips;
Accept rate; Net/hr working and Typical gap. Needs-a-look stays visible whenever flags exist.
Real vs est. and On time remain behind More, along with the charts, distributions and lists;
tile-owned figures are removed from the expanded sections. Store scales and outlier marks always use the full
list. Each screen has one `HowNumbersWorkFooter`, with screen-specific explanations folded into that footer. Home and dash
detail have no toggle. Home's week comparison is a neutral prior total (or the distinct empty-week
message); the hub suppresses up/down/flat percentages while a window reaches today, retaining
completed-window percentages. Latest dashes remain the newest ten across all periods, with reported
totals and separately shown cash. All read-model queries, interpretation owners and tickers are unchanged.

**Recap is the week (#1515, PR A).** The hub's Money / Offers / Time sections, its tab switch, the More numbers
toggle and footer, the granularity chips and the range picker are gone; Recap pages Monday weeks only. Top to
bottom: the period bar ("‹ This week, Oct 26 to Nov 1 ›", `RecapPeriodBar`), the Earned / Est. Profit switch
(`RecapMeasure`, in the ViewModel's `SavedStateHandle`), the week's total from `periodEconomics` with the
comparison under it and "Cash included" (`PeriodEconomics.cash`: Σ cash tips of the shifts' and the no-shift
deliveries, the `deliveryTotals` `cash` already folded into gross and net, so nothing adds it again), the chart by
day, two tiles (Est. Profit/hr and /mi against `previous(week)`, the em dash for a missing figure), Shifts to check,
the no-shift delivery assign row, and the rows Shifts and Spending. **Day marks** are pure `:domain`
(`analytics.recap.RecapDays`): one rule owns "has this day happened" (`DayTime.of(date, today)`: before today
HAPPENED, today IN_PROGRESS, after AHEAD), and each day gets one `DayMark`: NO_SHIFT, EARNED_ZERO (pay seen,
summing to $0), NO_PAY_FOUND (shifts, none with an effective total, a priced delivery or a cash tip), AHEAD, or
NORMAL; only NORMAL and EARNED_ZERO draw a value, and a no-shift delivery counts as pay for its completion day. The
input is `RecapRepository.days(window)` over the new `RecapDao.shiftDayRows` (per shift: the same gross and net
expressions as `sessionGrossRows`, now shared as `SessionReportSql.SESSION_GROSS_SQL` / `SESSION_NET_SQL`, plus
`SESSION_PAY_SEEN_SQL`) and `noSessionDailyRows`; Home's `dailyEarnings` was unchanged (until #1521). **The comparison**
(`RecapComparisons.of`) covers the completed days, the leading HAPPENED run (Monday to yesterday in the current
week, all seven in a past week, none on its Monday), against the same weekdays of the week before, printed as
"Mon to Sat $527.40" / "Last week, Mon to Sat $550.00", no percent, and is null while a shift runs. "A shift is
running" has one owner, `:app` `state.liveSessions(AppState)` / `shiftRunning`, which the bubble's switcher
reads too. **Shifts to check** fan out `ShiftChecksRepository.checks(sessionIds)` over the week's ended shifts
(`ShiftChecks.of` stays the only judge); a tap opens the shift page at the first offer with no delivery
(`row=offer:<seq>`), else at its top. **A day** with one shift opens that shift; two or more open the day page
(`Screen.Day`, `analytics/day/{date}`, ISO date; `DayViewModel` reads `periodEconomics` over the one-day window and
`RecapRepository.shifts`); a day with no shift is not clickable. **States:** no shift ever recorded
(`RecapDao.anyShift`) shows one line; a week with no shift shows "No shifts Oct 19 to 25", last week's total and
the Spending row; REBUILDING keeps only the period bar. Spending is `LedgerRepository.spending(window)`, the total
of `spendingSummary(window)` (#1520: `LedgerDao.expensesBetween` / `fuelBetween`, rows by `occurredAt` voids included,
folded by the pure `:domain` `PeriodSpending.of`: one row per category, Gas first, voids left out, the total the sum
of the rows), a separate ledger. Recap's Spending row opens the Spending screen (`Screen.Spending`,
`analytics/spending?week={week}`, `SpendingViewModel`) on the same read, so the row and the screen show one figure;
its Log spending is the bubble's expense entry (`ui/bubble/ExpenseEntry.kt`, the same `ExpenseActions` save and
Undo).
**Reads retired with the sections:** `decisionEconomics`, `estimateVsReality`, `offers` / `offerCount`,
`timeEconomics`, `gapStats`, `payMixParts` and the public `platformEconomics` (each with its DAO query and row
type: `offerOutcomes`, `offerScoreOutcomes`, `acceptedOfferRealizedRows`, `offersBetween`, `offerCount`,
`deliveryTimeTotals`, `pickupDwellTotals`, `completionEvents`, `acceptEvents`, `sessionEndBounds`,
`payMixTotals`), and their pure models (`DecisionEconomics`, `EstimateVsReality`, `OfferListing` / `OfferFilter`,
`TimeEconomics`, `WorkGaps` / `GapStats`, `HourComposition`, `NetPerHourPair`, `PayMix` / `PayMixParts`).
`periodEconomics(…, platform)` keeps its grouped by-platform fold. The paragraphs below on stages 2, 3 and 7 are
the history of what those sections were.

**Home's week card follows Recap (#1521).** Home's "This week" card is Recap's week on its Earned switch: the
figure is `periodEconomics(week).grossEarnings` under the label "Earned", the comparison is Recap's (waiting while a
shift runs, the same `shiftRunning` owner), and "1 shift to check" shows only when `ShiftChecks` flags an ended shift
of the week, opening that shift's page at `landingRowOf` on Recap's stack (`MainNavActions.openRecapShift`, after
`writeRecapWeek` sets this week); several open Recap. **One reader:** `:app` `recap.RecapWeekReader.read(week, today)`
owns the assembly both screens used to hold apart: the week's and the week before's `RecapRepository.days` judged by
`RecapDays`, and `ShiftChecksRepository.checks` over the week's ended shifts. `RecapWeek.comparison(measure,
running)` is `RecapComparisons.of`, and `RecapDays.noShift` is the one "no shift this week" rule (Recap's week off,
Home's "No shifts this week"). The card loads and fails on its own (its own attempt counter, `catch` and records
status, joined after the catch), so a failed week read leaves the rest of Home standing; REBUILDING holds the figure
and the check row back. Retired with it: Home's per-day net sparkline (`AppSparkline`, which drew days ahead as
$0), its last-week delta line (`NetDelta`), and its review row (`reviewTexts` and the `ORPHAN_OFFERS` flag, a second
judge of the accepted-offer-with-no-delivery check `ShiftChecks` owns). `AnalyticsRepository.dailyEarnings` and
`orphanOfferGroups` have no caller in the app since.

**The Shifts list (#1515, PR B).** Recap's Shifts row opens every shift, newest first, under one header per Monday
week (`Screen.Shifts`, `ShiftsViewModel`). **The read** is one Flow, `RecapRepository.allShifts()` over
`RecapDao.allShiftRows` (the `shiftDayRows` columns and the shared `SessionReportSql` gross / net / pay-seen
fragments, no window, `ORDER BY startedAt DESC`); the pure `:domain` `recap.ShiftWeeks.of(shifts, target, zone)`
groups it: a shift belongs to the Monday week of its local start day, newest week first, and the target week (the
route's `week`, else this week) is inserted empty when it has none; no other week is ever empty. A row's Earned is
the em dash when its pay was not seen, never $0.00. **Checks follow the screen, never every shift:**
`ShiftChecksRepository.checks(ids)` builds two Room flows per id, so the list reports the Mondays of the weeks in
view (`LazyListState.layoutInfo` through `snapshotFlow`, which emits only on a change) and the ViewModel reads
checks only for the ended shifts of those weeks (`flatMapLatest`); a row whose week has not been read shows no
reason line. A row with a check carries `allCheckLines`' first line and opens the shift page at `landingRowOf`.
The list opens with the target week's header first (the list composes only once loaded); when too little follows an
old target to scroll it to the very top, `LazyColumn` clamps at the end and the newer week's last rows show above the
header, which stays in view (an accepted limit). The list never writes Recap's `AnalyticsWindowSelection`, so Back
returns to Recap on the same week. An empty visible set (not laid out yet) is never reported.

**The date picker and the Month screen (#1515, PR C).** One title-bar picker (`RecapDatePicker.kt`: Material's
`DatePickerDialog`, dates after today disabled by `UpToToday`, today from `LocalNowProvider` in the device zone) offers
Cancel plus a context's choices and prints the period each would open ("Week  Oct 26 to Nov 1", "Month  October
2026") as the selection moves. **One week owner:** Recap's Week (`AnalyticsViewModel.selectWeek`), its arrows
(`stepWeek`) and a Month row all write the persisted `AnalyticsWindowSelection` through `writeRecapWeek`; the offset
is the pure `AnalyticsWindowSelection.weekOf(date, today)` (whole Monday weeks back, never positive), so the period
bar and the picker never disagree. The Shifts list's Week (`ShiftsViewModel.jumpTo`) writes only the list's own
`week` key in its `SavedStateHandle` and never Recap's week. **The Month screen** (`MonthViewModel`) holds its month
and switch in its `SavedStateHandle` under the route's keys (a future or unparsable month resolves to the current
one) and reads `RecapRepository.days` for the month and the month before, judged by `RecapDays.ofMonth`; no new SQL.
Its total is `MonthWeeks.total` (each day's value, none counting $0); its rows are `MonthWeeks.of`: Monday-to-Sunday
weeks cut at the month's edges, oldest first, only the weeks that have started in the current month, each summing
the days that draw a value (null = the em dash, a week with no shift = "No shifts"), and they sum to the total.
**The comparison** (`MonthComparisons.of`): a finished month against the whole month before; the current month's
completed dates (the leading HAPPENED run) against the same dates of the month before, cut at its length (March 30
compares Mar 1 to 29 with Feb 1 to 28); null on the current month's 1st and while a shift runs; a month before with
no shift on those dates reads "no shifts". No percent. A month with no shift shows "No shifts in October" and the
comparison's other side.

**Home = "Today" (#977, stage 4).** A forward-looking glance over the SAME read-model, **zero** new
queries: **So far today** is the rolling `TODAY` `periodEconomics` (replacing the old four-window
`PeriodReview` selector, whose windows live on the #970 pager now); **This week** is
`periodEconomics(week)` + `previous(week)` + `dailyEarnings(week)`, and `Recap →` writes the hub's
*persisted* `AnalyticsWindowSelection.Relative(WEEK, 0)` **before** navigating, so the DataStore
stays the selection's one owner (no nav argument, no Home-local copy). **The plan strip** is the
pure `:domain` `DayPlanner` over today's weekday row of the LIFETIME `earningsHeatmap`: spent hours
dim, the best still-available contiguous 2–4 h run is outlined, and its headline rate is
**coverage-weighted** (`Σ net ÷ Σ coverage`, the heatmap's own division applied to the run) rather
than a mean of cell rates. A cell qualifies only with a real, positive rate — a masked hour is
unknown and a `≤ $0` hour is a measured bad hour, so both END the run. **Thin data is the
load-bearing rule:** the heatmap unions + apportions session spans before it exists, so the dash
COUNT is structurally unrecoverable read-side; "~5 samples" is therefore honestly measured as
`DayPlanner.MIN_SAMPLED_HOURS`=5 **rate-bearing hour buckets** on that weekday, stated in hours, and
below it the card states the count INSTEAD of any rate (§9). Every headline names the weekday it
quotes; the lifetime-scope + not-a-guarantee qualifier lives in the screen's single
`How these numbers work` footer (`weekly_plan_provenance`), not per-card copy (#1024 D2).
Time-derived values follow Reactive-UI rule 2 — state holds the anchors (heatmap + local date), the
composables derive clock/current-hour from `rememberNow()` through a `derivedStateOf`. Two SSOT
moves rode along: `RecapModel` became `:domain` `NetDelta` (a feature module can't reach an `:app`
owner) and `PatternsTab`'s private heat ramp became `:core:designsystem` `AppHeatScale`. Home's
review rows read the hub's action-FREE `reviewTexts` resolver and render the extracted `ReviewList`
(the hub keeps `reviewItems` + `NeedsALookCard`'s container), so Home structurally cannot receive a
per-row action it would have to strip; the action normalises to *navigate* into the hub, which owns
the assign/attest dialogs.
**Heatmap toggle + store leaderboard (#979, stage 5; both renders moved to the Playbook in #1024; #1513 retired the
Plan tab's heatmap card and its toggle with `PatternsModel.HeatmapMode`; the Rate grid stays on the Weekly Plan
screen).**
UI-only over the already-free `storeReportCards()`/`earningsHeatmap()` reads — **zero** new queries,
under an `ALL TIME` chip so the lifetime scope reads as deliberate rather than
as ignoring the #970 pager. The Rate/Hours `AppSegmented` toggle runs over the SAME grid
(`EarningsHeatmapCell.coverageHours` was already computed beside `.dollarsPerHour` and never
rendered); Hours mode reuses `AppHeatScale.cellColor` UNCHANGED (Principle 5 — no second color path)
by folding a genuinely-zero coverage cell to `null` first, landing it on the same "no data" swatch a
masked Rate cell uses, so Hours has no Rate-equivalent "worked, no net" third state and carries its
own legend/caption, while the best-hour $/hr callout stays Rate-mode only. The leaderboard reuses
the existing chain/location-key `StoreLocationChip` (there is no city/neighborhood data anywhere in
the schema); its bar scale (`StoreRanking.barScale`) and outlier fleet
(`PatternsModel.isWaitOutlier`) are computed over the FULL list regardless of the active sort
(`PatternsModel.leaderboard`), so switching sort chips reorders rows without rescaling or
reflagging them underneath the driver. **Profit ranking (#1484):** stores rank by profit per delivery
(lifetime `net / deliveries`), not total profit, which mostly measured visit count. `:domain`'s `StoreRanking` is
the one owner of the figure, the ranked/unranked split and the bar scale; the Plan tab's top three and the Stores
screen's profit sort both read `byProfitPerDelivery`. A store takes a rank only at `MIN_RANKED_DELIVERIES` (5),
stated once by the list ("Ranked at 5+ deliveries"); below it the store never enters the top three and follows the
ranked stores on the Stores screen without a rank, in the same order. Ties go to more deliveries, then name, then
store key. The row's figure is profit per delivery and the bar scales to the best ranked store's (a zero or negative
figure draws an empty bar, a below-minimum store that out-earns the scale fills it and no further); the detail sheet
keeps the totals. By wait and Recent are unchanged and number every store. **Outlier definition (no prior convention to anchor to, so
documented at the constant):** a store's own `p50DwellMillis` is flagged at `>= 1.5×`
(`OUTLIER_MULTIPLIER`) the FLEET's median `p50DwellMillis`, computed across every listed store
carrying a real dwell sample and gated on at least 3 such stores (`MIN_FLEET_SAMPLE_FOR_OUTLIER`,
§9 thin-data honesty); a store with no wait sample of its own is never flagged. "Recent" reuses the
DAO's existing `ORDER BY lastSeenAt DESC` rather than a new query.
**Weekly Plan (#981, stage 6)** — the redesign's NEW surface, and the first thing in this section
that is **not** a projection of the event log. (1) **The read:** the plan ranks weekday×hour cells by
**median** realized net $/hr, which `EarningsHeatmap` structurally cannot answer (its cell rate is
`Σnet ÷ Σcoverage`, a coverage-weighted MEAN with the individual days summed away), so
`AnalyticsRepository.hourOfWeekSamples()` feeds the **same two lifetime DAO reads** (`sessionSpans`
+ `deliveryNets`) to the pure `:domain` `HourOfWeekSampler`, which apportions them one calendar step
earlier — into `(date, hour)` buckets — so a cell's samples ARE its own separate days. No new query,
no schema change; it inherits the heatmap's union / apportionment / completion-hour rules verbatim
(Principle 5), and its coverage floor is the heatmap's own `DEFAULT_MIN_COVERAGE_HOURS` expressed as
a FRACTION (half the range asked about). (2) **The planner** (`WeeklyPlanner`, pure): median ranking,
`MIN_SAMPLE_DAYS`=3 separate days per cell, adjacency merge (greedy tie-break rate → **longest** →
earliest day → earliest start; longest-first is what performs the merge — shortest-first would
render one 4h run as two stapled 2h rows), the ≥2h floor + 4h cap shared with `DayPlanner`, greedy
fill to an hours or `$`-goal target (`MAX_PLAN_HOURS`=40 bounds the dollars arm), `median × hours`
projection, and an overall-median-of-every-worked-hour random baseline. Every weekday holding no
window is returned with a MEASURED reason (`NO_HISTORY`/`THIN_HISTORY`/`NO_CONTIGUOUS_RUN`/
`NO_POSITIVE_RATE`/`TARGET_ALREADY_MET`/`REMOVED_BY_YOU`), never omitted. Driver edits are
**replayed**, not applied: the ViewModel holds an ordered `List<PlanEdit>` and the base plan is
recomputed every emission, so a moved window re-derives its rate at its NEW hours (or prices
nothing, visibly) and a dropped window's range is banned so the re-fill takes the next-best hours.
(3) **Storage + the loop:** `SavedWeeklyPlan` is FROZEN at save time (the driver is graded against
the plan they were shown — the `delivery_records` doctrine applied to a commitment), encoded by the
fail-closed `WeeklyPlanCodec` into the `weekly_plan` DataStore via `WeeklyPlanRepository` (keep the
last 2 weeks). `WeeklyPlanWorker` is a **periodic 7-day** WorkManager job whose initial delay is
computed to the next Sunday 18:00 local by the pure `WeeklyPlanSchedule`, re-anchored on every app
start (which also corrects the 1h DST drift a 7×24h interval accrues); it grades the finished week
with the pure `WeeklyPlanGrader` (planned vs actual hours and dollars **inside the planned windows
only**; money earned outside is reported separately, never folded in) and posts on its **own**
channel — `weekly_plan_channel`, id 104 — deliberately not `app_notice_channel`, because a recurring
engagement nudge must be mutable without also muting the Pledge disclosures. Notification copy is
counts and dollars only (P7). Home's pointer row reads the plan for the week the driver is IN
(`weekStartOf`, not `planWeekStart` — on a Sunday those differ), and "where the plan came from"
renders the SAME `HeatmapGrid` with the picked cells outlined.
**Best hours (#1513).** The Plan tab opens on "My best hours so far": up to three windows that do not overlap, best
first, and a By weekday screen one tap deeper. **Candidates by the planner's rules, ranked by the shown rate:** the
pure `:domain` `BestHours` takes `WeeklyPlanner.candidates` (made `internal` for it, with `runsOf`): 2-to-4-hour runs
of hours each on at least 3 separate days. An hour's bar is the per-date median `occurrenceRates(day, h, h + 1)` the
planner qualifies the hour with, and a window's shown rate (`BestWindow.dollarsPerHour`, one owner: `BestHours.shown`)
is the median of its hours' bars. The list takes the candidates by shown rate, best first, greedy and apart, a tie
keeping `WeeklyPlanner.RANK_ORDER`, so the list, its order and the weekday screen's key read one number, the one the
bars one tap deeper show. The planner's window rate (the median of per-date rates over the whole range) can sit far
from the bars when an hour pays well on some dates and badly on others (dates paying (10, 100), (10, 10), (100, 10)
rank at $55 and show $10); the weekly plan keeps the planner's ranking, a separate surface over all-time data. The
evidence ("6 Fridays") is the planner's count of dates that covered the window. **12 weeks, not lifetime:** `BestHours.window(today)` is the twelve Monday weeks ending
with the current one, applied as `HourOfWeekSamples.within(window)` to the same lifetime `hourOfWeekSamples()` read;
the Weekly Plan screen, its grade and Home keep the lifetime record. A weekday's `bestWindow` is that weekday's best
candidate by shown rate, and the weekday screen's key states its rate; the screen opens on the list's top row's
weekday. Hour rows: `Ranked` at 3 or more separate days, `MoreDaysNeeded` below,
`NotRecorded` for an hour with no recorded time between the weekday's first and last worked hours. While no window
ranks, `NotEnoughYet` lists up to three 2-to-4-hour runs worked on 1 or 2 days (most days, then longest, then best
median); `NoShifts` when the 12 weeks hold no recorded time. The weekday bars share one $0 scale across the week
(`BestHoursByWeekday.barMax`). No new query, no schema change.
**Time tab: the two rates, the typical hour, gap stats (#983, stage 7/7)** — surfaces
`docs/design/running-hourly-rate.md`, the **semantic SSOT** for hourly rates; all read-side.
(1) **The gap fold.** `WorkGaps` (pure `:domain`) pairs each completed drop with the **next accepted
offer in the same dash** and measures the span. Rules, all fail-null: never across dashes or days (a
session-less "(No session)" row therefore contributes nothing — the ONE window aggregate with no
null-session fallback, by definition, not oversight); "which accept came next" is a **`sequenceId`**
question while "how long" is a **timestamp** question (#732); a dash's LAST drop is a **tail, not a
gap**; a pairing whose accept escapes the dash's own effective end
(`COALESCE(endedAt, lastEventAt)`, the `sessionTotals`-shared definition) is incoherent and dropped.
A gap ≥ `LONG_GAP_MILLIS` (2 h) is **counted and stated, never excluded** — the doc names
break-vs-dry-market as unresolvable on-device, so deleting the time would be a worse lie than
reporting it unjudged. **Source: the read model, not `app_events`** —
`delivery_records.completedAt`/`offer_records.decidedAt` ARE those payloads' own domain timestamps
and each row's PK IS its source event's `sequenceId`, so paging the log would re-decode JSON for
identical numbers while re-implementing the session-anchored windowing (Principle 5). The accept
side deliberately KEEPS a resolved orphan (#810 B2) unlike every other offer read: the row is the
instant the driver stopped waiting, and dropping it would fuse two real gaps into one fabricated
long one. (2) **The net/hr pair** (`NetPerHourPair`) is the doc's **active** / **scheduled**
denominators under the driver-facing labels *while working* / *whole shift*: whole-shift = Σ session
durations (zero estimates); while-working = Σ per-delivery partition deltas **minus the measured
gaps** (the delta already swallows the dry wait the doc excludes). Both residuals are one-sided and
documented (a dash's pre-first-offer wait has no preceding completion, so it stays in the
denominator), so while-working is conservative by construction; the numerator is the window's own
FROZEN net, shared with the recap hero. A missing denominator yields **null, never `$0.00/hr`**
(#936 discipline). (3) **"Your typical online hour"** (`HourComposition`) splits the online span
three ways: *at stops* = Σ pickup dwell (`confirmedAt−arrivedAt`) + Σ **door** dwell
(`completedAt−arrivedAt`) — "at stops", not "at store", because a doorstep is not a store; *waiting*
= the gaps (disjoint from dwell by construction — a gap runs completion→accept, a dwell sits inside
a job); *the rest* = the residual, labelled "driving & other" and NEVER as pure driving, since it
also holds the pre-first-offer wait, the post-last-drop tail, and every untimed stop. **Coverage is
a field, not a footnote** (§9): `stopsTimed`/`stops` and `gapCount`/`completionsWithoutGap` ride the
models, an untimed stop is never estimated from its neighbours (so at-stops is a floor), and the
card states all three coverage states separately. The waiting leak is priced at the **while-working**
rate (the whole-shift rate would be circular — it already contains the idleness).
Plumbing: `deliveryTimeTotals` gained door dwell + its coverage counters, new
`pickupDwellTotals`/`completionEvents`/`acceptEvents`/`sessionEndBounds` DAO reads landed, and
`TimeEconomics` gained the dwell/stop fields (+ derived `atStopsMillis`/`stops`/`stopsTimed`).
`Percentiles.nearestRank` is ONE owner for the #159 dwell p50/p95 and the gap median/p90. **A known
seam:** the Weekly Plan's `NOT PICKED` rows would want a **per-weekday, lifetime** gap median, but
these stats are window-scoped — appending one to the other would back a per-weekday claim with an
all-week number (a §9 violation) — so it is left until a grouped lifetime read exists.
**The three destinations (#1024 — the declutter arc; pure re-composition, zero read changes bar one
deletion).** Home = "today", the hub = "the past", the **Playbook** = "the next move".
`AnalyticsTab` lost `Patterns` (Money · Offers · Time) — a pure deletion, the selection being
transient ViewModel state on one argument-less route — and `AnalyticsViewModel` dropped the two
lifetime reads with it, so every source the hub collects is window-anchored. `ui/main/playbook/`
(`Screen.Playbook`, reached from a Home entry tile) holds four sections over **zero new queries**:
this week's plan with live progress; **when you earn** (the `HeatmapGrid` + Rate/Hours toggle, saved
plan's picked cells outlined via `SavedWeeklyPlan.covers`; replaced by #1513's best hours); **where you earn** (the #979
leaderboard, moved verbatim — the app's ONLY store list); and the locked **Demand around you** row,
split out of `GrowthRows` so both screens render ONE owner of that copy. `PatternsModel` +
`HeatmapGrid` + `DisclosureRow` live in `ui/components/` (a shared render whose home is a deleted
surface is the drift Principle 5 punishes), joined by `NetBar` and `HairlineDivider`;
`:feature:dashboard` keeps module-internal copies for Home by the honest-deps doctrine.
**`PlanProgress` (pure `:domain`) is a VIEW of `WeeklyPlanGrade`, not a second grading:** a finished
grade + the clock (today + hour), adding only the elapsed classification. Its `elapsedPlannedHours`
counts a window's hours only once they are OVER (hour granularity, matching `HourOfWeekSamples`'
buckets), so progress is conservative, never flattered — with ONE documented exception: the count is
WALL-CLOCK, so a DST-forward day overcounts the schedule side by an hour (characterization-tested;
correcting it would need a `ZoneId`, i.e. clock-awareness in a pure type, and the worked side is
immune because the sampler apportions real milliseconds). No clock is in the state: the card reads
`rememberNow` ONCE per tick and derives BOTH the local date and the hour from that single instant
through a `derivedStateOf` (Reactive-UI rule 2), ticking once a minute — a flow-supplied date beside
a ticker-supplied hour would skew across midnight and time-zone changes. A decoded plan with NO
windows is treated as no plan at the first consumer, and the screen renders nothing until the first
emission rather than flashing every empty state over real data. Home is four blocks (a `Today` card,
a `This week` card of hairline rows, one row of four entry tiles — Analytics · Playbook · Ratings ·
Settings, the settings FAB and Strategy/Economy tiles retired with the gated permission/first-run
states carrying their own Settings link — and the shared footer); the recap hero is the kept figure,
the delta, and ONE facts line, gross having moved to the money card's headline and acceptance to the
Offers funnel. In the Money tab `PayMixSection` sits INSIDE `MoneyWentCard` (one card, two bars,
headlined `$X came in. $Y went to the car.`; the kept clause is dropped because the hero states it,
**except on a LOSING window**, where it returns in the bad tone, because `AppStackBar` weights on
the value so a negative kept segment is a zero-width sliver and the legend note is silent — without
the clause a window that cost more than it paid would show a green key beside nothing, the #662-F1
anomaly papered over); the card renders for EVERY window with only the chart half hidden on an empty
day axis (a Lifetime/single-day window must not lose its rates); and
`NeedsALookCard`/`RecentDashesCard` keep their content untouched (Home reuses `reviewItems`
verbatim, so the flags/copy SSOT could not move). `TopStoresCard` was DELETED with its **whole dead
chain** — `AnalyticsUiState.topStores`, the ViewModel's collection,
`AnalyticsRepository.perStoreEconomics` (both overloads + core + `chainBucket`),
`AnalyticsDao.deliveryTotalsByStore`/`storeChainDisplays` + their row types, and the `:domain`
`StoreEconomics` chain model — two overlapping store models being the drift Principle 5 names.
`DisclosureRow` gained `HowNumbersWorkFooter`, the shared **one-disclosure-per-screen** row whose
frozen-cost and estimate lines reuse the exact strings their originating cards ship, plus an opt-in
projection line for screens that project (the Playbook opts in; a period-scoped review surface
projects nothing). It renders in **`AnalyticsScreen`, below the tab content** — NOT inside
`MoneyTab`: the recap hero states frozen net ABOVE the tab switch, so a Money-only footer would
leave Offers and Time showing that headline with its qualifier nowhere on screen. **Every §9 state
still states its reason**, in a named place: pay-mix zero coverage / partial coverage /
parts-exceed-gross inside `PayMixSection`, the fuel-split coverage guard inside the merged card's
expanded disclosure, the null-denominator em-dash on each rate row, and the no-predecessor line
(`analytics_hero_delta_none`) on the hero — whose facts-line comparison clause requires a
**non-EMPTY** predecessor (`NetDelta.isEmpty`), since an unworked previous week arrives as a real
zero-filled `PeriodEconomics` and `vs $0.00 the window before` would read as a measurement of a
worked week. The design system gained a first-class **three-way legend note**
(`AppSegment.noteHidden` + the pure `legendNote`, unit-tested in `:core:designsystem`): a stated
figure, a `null` falling back to the computed PERCENTAGE, and an explicit "say nothing here" for a
figure another surface owns (the Money card's kept segment — the `""` sentinel it shipped with first
was one `isNullOrBlank()` tidy-up away from silently rendering a share).
**The "(No session)" bucket (#660 piece 1):** `delivery_records` rows whose source event carried NO
`sessionId` were already counted in net (`deliveryTotals`'s own-`completedAt` fallback, #655) but
invisible to gross (`grossAndUnattributed`/`sessionGrossRows` iterate `session_records` only) — a seam
that could let displayed net exceed gross. Fixed by folding the same null-session population
(`AnalyticsDao.noSessionTotals`/`noSessionTotalsByPlatform`/`noSessionDailyRows`) into
`PeriodEconomics.grossEarnings` and the per-day chart (bucketed on the delivery's own `completedAt`
day, there being no session start to anchor on), and surfacing it as its own
`noSessionPay`/`noSessionDeliveries` review signal (Money tab callout). **Piece 2: categorize an orphan into its real dash.** The correction
event `DELIVERY_SESSION_ASSIGN` (`DeliverySessionAssignPayload{targetEventSequenceId, newSessionId
(null⇒unassign/undo), note}`, folded by `CorrectionFolds.foldDeliverySessionAssign` — #761 split the
correction folds out; `RecordFolds.foldEvent` stays the dispatcher) is written by
`CorrectionRepository.assignDeliverySession` from the tappable Money-tab callout (orphan list +
±48h/same-platform/ended-only session picker, `NoSessionAssignDialogs.kt`) and the drill-down undo.
The projector's `applySessionAssign` re-attributes **attribution ONLY** — `sessionId` + the additive
marker `delivery_records.sessionAssigned` via `row.copy`, every frozen economy column byte-identical
(never re-prices) — behind FIVE fail-closed guards (movable rows only = null-session OR
already-assigned; real ENDED target session, load-bearing for hydration determinism; platform
coherence; cash-bearing-unassign block; missing row), each a counted ids-only-WARN skip. The session
`deliveries` counter rides a **relative** `bumpSessionDeliveries` ±1 (refold-stable). No
`PROJECTOR_VERSION` bump — a new event type can't exist in folded history. Period totals are **read-side only** — they never re-enter the pure state machine (the
dead `CrossPlatformRegion.PeriodTotals` fields were deleted). The free-tier **CSV export** (#319) is a second
read-side consumer: `AnalyticsRepository.buildCsvExport` reads raw `deliveriesBetween`/`sessionsBetween`
rows (row-level, bucketing-free — the driver's own records dumped, not session-anchored periods) and the
pure `CsvExporter` (`:core:data`, RFC-4180 + machine `Csv`/`IrsMileage` primitives in `:domain`) formats
deliveries/sessions/summary CSVs; the SAF directory-write edge is a `:app` ViewModel (Settings → Data &
Privacy → Export Data). Merchant/store names are exported (driver-owned); customer/address hashes are
excluded; no network. The mileage deduction prices each shift's miles at the IRS rate period its local
start date falls in (`IrsMileage.deduction`, the one function the CSV and the mileage card read; #1506); a
year with two rates lists each period in `summary.csv`. **Driver corrections (#650/#688 phase A)** are append-only events written by
`CorrectionRepository` from the per-dash drill-down (`SessionDetailScreen`): `MANUAL_DELIVERY` (a
driver-entered missed drop → `MANUAL`-basis row) and `DELIVERY_ADJUSTMENT` — one **Adjust delivery**
dialog (store/pay/tip/cash-tip/miles/note) writing a single all-optional-fields event. The
orchestrator applies each non-null field by-PK: `payBasis` flips to `USER_CORRECTED` **iff pay
changes**, so a store/tip/cash edit never drops an "est. offer pay" disclosure; a MANUAL row stays
MANUAL; net recomputes only when pay/miles change, against the row's OWN frozen cpm;
`originalPayBasis` is preserved via `row.copy`; `newCompletedAt` is banned outright. Legacy
`PAY_ADJUSTMENT` stays readable for history but new UI never writes it. The projector folds
corrections non-destructively (the original event/row is never deleted) and rebuild-faithfully. **Per-leg mileage (#688 phase B, Room
v12→v13 additive, `PROJECTOR_VERSION` 5→6):** the fold consumes the lifecycle `metadata.odometer`
stamps (PICKUP_ARRIVED closes a to-store leg; DELIVERY_ARRIVED closes a to-dropoff leg keyed by the
drop's own taskId, re-arrivals accumulate; PICKUP_CONFIRMED/DELIVERY_CONFIRMED/DELIVERY_COMPLETED
advance the anchor; null-odometer anchors don't advance, so miles roll forward; per-leg floor at 0)
into `delivery_records.{milesToStore,milesToDropoff}`. A drop's `milesToStore` claims one store leg
of its job (exact store-form match, else FIFO; claim-once — a shared-store sibling gets null, no
fabricated split). Measured legs stay as provenance, including the existing legacy completion's
retirement of already-closed store legs; they need not sum to the allocated miles. **The HUD's cash tip (#1333 S3a)** is one `DELIVERY_ADJUSTMENT` with `newCashTip = previous + entered` through `CorrectionRepository.adjustDelivery`, and its Undo is a second adjustment restoring the previous value (0.0 when there was none); the HUD does not apply the drill-down's cash-locked rule, and the undo window is UI state (the committed sequence id and a deadline), never a column.

**Forward allocation (#1108, Room v18→v19, `PROJECTOR_VERSION` 13→14):** per-job AND per-session
budgets use positive-delta accumulation. Each `JobMileageBudget` stores `lastOdometer`, `measured`,
`allocated`, and `anchored` in `LegState.jobMileageBudgets`. The first odometer-bearing job event seeds
its last reading from `prevDropOdometer ?: startOdometer`: inbound anchor = previous drop or dash start,
independent of leg arrivals/confirmations. With no anchor it seeds from the event's reading and marks
`anchored = false`.
Every job reading adds max(odo − lastOdometer, 0) to measured, then replaces lastOdometer, so a reset
re-anchors and subsequent travel counts. An unanchored budget that has measured nothing folds UNKNOWN/null
miles, with or without a measured leg (#1330: a leg of 10 against that budget once folded a false 0.0
BUDGET_CAPPED); travel it measures after its seed still counts. An anchored zero-mile completion stays 0.0.

The session likewise adds positive deltas from its rolling `lastOdometer` (initial anchor:
`startOdometer`) to serialized `LegState.sessionMeasured` before each event is folded.
At completion, jobRemaining = max(0, measured − allocated): an arrived drop's job allocation is
min(leg sum, jobRemaining), a legacy drop's is jobRemaining. Every allocation is then capped by
max(0, sessionMeasured − sessionAllocated), and advances both allocated counters. By induction,
Σ machine allocations ≤ sessionMeasured AND each tracked job's allocations ≤ its measured miles.
Earlier rows stay frozen. Overlapping J1/J2 budgets cannot spend shared miles twice: J1's 13 miles
leave 7 of the session's 20 miles for J2's legacy drop, despite J2's 20-mile job budget when its first
event precedes J1's completion (both seed from dash start). If J2 starts after J1 completes, its seed
is J1's completion odometer. If J2 completes first in the overlapping example, it receives 20 miles
and the session cap leaves 0 for J1.

`MAX_JOB_BUDGETS = 128` is independent of the 32-entry pending-leg caps. At capacity, evict the oldest
budget whose job is in `deliveredJobIds` before inserting a new job; refuse with UNKNOWN only when
all tracked jobs are live. All allocation state survives `legStateJson` boundaries.
`MilesBasis` is a domain enum; Room stores its name, and the mapper reads unknown strings as UNKNOWN.
A row is BUDGET_CAPPED only when its allocation falls more than 1e-6 mi below its leg sum: the job and
session budgets sum the same travel in different steps, so an uncapped row can land an ulp short. The
tolerance picks the label only; the allocation stays exactly capped.

**Restart and lost state (#1330, `PROJECTOR_VERSION` 21→22).** `hydrate()` seeds `prevDropOdometer` from
the latest non-null machine completion odometer by sequence, so a null-odometer drop keeps the inbound
anchor exactly as the live fold does. Both restart selectors read machine rows only: MANUAL rows and
driver-assigned orphans (`sessionAssigned = 1`) are excluded, and a driver-corrected machine row counts
through its `originalPayBasis`. A null, blank or corrupt `legStateJson` decodes to an empty `LegState`:
pending legs, job budgets and the session's measured and allocated miles are gone, and recovery does not
recreate them. A later drop can spend only travel read after the loss (the projector test: 2.6 mi
LEGACY_SPAN where the intact state gives 2.9 mi LEG_SUM). The completion high-water is not lost: when the
decoded state has none, `hydrate()` restores it from the maximum `completedAt` of the session's machine
rows, falling back to the session start when there are none, so time a stored completion already received
is never allocated again. The bump refolds history under the UNKNOWN and tolerance rules.
Net uses allocated miles and frozen cpm. (The old delivery drill-down disclosed BUDGET_CAPPED and LEGACY_SPAN
beside each row; the shift page that replaced it (#1516) shows no per-delivery mileage.)

An all-live budget map can still produce a paid UNKNOWN row with null miles and null net. Period
aggregates retain its pay in gross and separately sum `payWithoutNet` over the same delivery population,
including the null-session fallback and per-platform reads. MoneyWentModel derives car costs as
`gross − net − payWithoutNet`, so missing mileage cannot turn that pay into phantom car costs.
Cash tips already enter both gross and net and are not subtracted again; recorded gross/net stay unchanged.

In the job …-500 fixture, A's arrival precedes both completions. **B→A in sequence order:** legacy B
receives 8.817050829 mi; A retains its 5.998 mi arrival leg but receives 0 mi (BUDGET_CAPPED).
**A→B:** A claims the pending store leg, receives min(6.390 mi, R), and legacy B receives the
remainder. Both orders conserve the same job span. The separate 9.507525650 mi job is unchanged;
repaired session allocations total 18.324576479 mi ≤ the 18.700151870 mi session span.
Session/period/IRS/CSV mileage totals remain odometer-span-anchored, unless a driver set the shift miles (#1535). Driver `newMiles` edits win
realized miles/net on event replay; neither measured legs nor machine basis is rewritten.

**Per-drop minutes (#1108):** `LegState.completionHighWater` is the maximum machine
completedAt folded so far, persisted in `legStateJson`. Allocate max(0, completedAt −
max(startedAt, prior high-water)), then advance the high-water. These are disjoint allocations of
session time, not each drop's duration; for in-session completions their sum cannot exceed the session
span. B→A allocates 20.61/0 min; A→B allocates A's elapsed time followed by the remainder. A zero-minute
sibling adds nothing to #983's while-working denominator. MANUAL rows do not advance this anchor. A lost
`legStateJson` restores it from the machine rows (see Restart and lost state above).

**Residuals:** B→A attribution is coarse: the first folded legacy sibling takes the measured job
budget and elapsed session time. A future job-close rebalance event is the accurate attribution
follow-up; this fold never rewrites frozen siblings. Odometer resets and driver miles edits are exempt
from the session-span comparison; resets never decrease a tracked job's B or make allocations negative.
The per-session budget also bounds overlapping jobs. `WorkGaps` is unchanged: siblings can still produce overlapping gap deductions
(#983 class). CSV retains its measured `miles_to_store`/`miles_to_dropoff` columns. Related: #653/#655/#703.
**Orphan-offer resolution (#810 B2, Room v14→v15 additive `offer_records.outcomeResolved`,
`PROJECTOR_VERSION` 7→8):** an accepted offer whose job produced no matching delivery (surfaced by
the `JOB_ACCEPT_MISMATCH` tripwire) is resolved in two tiers, both write-only to the nullable
`outcomeResolved` column — the original `outcome` is never rewritten (the #688 edit-trail pattern).
**Tier 1 (projector, automatic):** folding a `JOB_ACCEPT_MISMATCH` emits an `OfferReconcileFold` the
orchestrator runs resolve-from-rows in-transaction — the pure `JobAcceptMismatchResolver` joins the
closing job's delivered-drop store evidence (`delivery_records.storeName` + `payoutStoreForms`,
normalized via `StoreKeys`) against each accepted offer's parsed store; EXACTLY one store-unaccounted
offer while all others are accounted → `UNASSIGNED_INFERRED`; any other shape (same-store tie,
multiple/zero unaccounted, no evidence) is INCONCLUSIVE → Tier 2 (fail-null beats fail-wrong, #745). **Tier 2 (driver attestation):** originally a Money-tab callout
opening `OrphanOfferAttestDialog`; since #1517 the shift page's "What happened to this offer?" sheet (see "Shift checks and the
missed-delivery repair" below). The driver marks the offer unassigned →
`CorrectionRepository.correctOfferOutcome` appends an `OFFER_OUTCOME_CORRECTION` event →
`CorrectionFolds.foldOfferOutcomeCorrection` → the orchestrator stamps `UNASSIGNED_ATTESTED` (null ⇒
undo), rebuild-faithfully. **Read-side exclusion:**
`AnalyticsDao.offerOutcomes`/`offerScoreOutcomes` gain `outcomeResolved IS NULL`, so a resolved
orphan no longer inflates `accepted`/`received`; the session-level `session_records.offersAccepted`
live counter (bubble ModeCard + CSV) is a DIFFERENT fold, left as-is — a documented residual. The
Tier-1 reconcile reads only delivered rows sequenced BEFORE the mismatch event, and `EffectMap`
emits `JOB_ACCEPT_MISMATCH` AFTER the closing job's final `DELIVERY_COMPLETED`, so the store
evidence is complete by construction and the fold is paging-independent (historical logs carrying
the old mismatch-first order deterministically fall to Tier 2). The only state-machine touch is that
emission ORDER within one close step — no new events, no reducer change. **#1095 widened the
tripwire's SCOPE** (see §3): every close edge is in scope now — including the `endSession` teardown —
attributed to the job's own session, reading mint-qualified evidence, with the single-accept floor
lifted from 2 to 1 on a session-end close. Tier 1/Tier 2 resolution below is unchanged; there are
simply more mismatch events reaching it, and each names the session the job actually lived in.

**#1033 layer 2 (late-expanded receipt → `DELIVERY_RECEIPT_REPRICE`, Room v15→v16 additive
`delivery_records.receiptRepricedAt` + `.driverAdjustedAt`, `PROJECTOR_VERSION` UNCHANGED):** layer 1 widens the window; this
is the other half — when the expansion still lands AFTER the completion was minted off the collapsed
shape, the itemization is real evidence that arrived late, and the drop is re-priced from it instead
of being left on the estimate forever. A machine **Tier-1** correction with the same append-only
posture as the driver ones: the original `DELIVERY_COMPLETED` is never rewritten.
`EffectMap.diffReceiptReprice` emits ONE `DELIVERY_RECEIPT_REPRICE` per delivered drop of the job
(since #1598 that is the one proven drop; before, a stacked receipt re-priced every sibling), with shares from LITERALLY the same expression the mint
apportions over — `DropPayApportioner.apportion` across `mintingDropoffTasks(…).describedBy(coverage)`
(the `Task.isAccountableDropoff` denominator, intersected with the receipt's own `ReceiptCoverage`) —
so `Σ dropRealizedPay == parsedPay.total` to the cent holds by construction rather than by two copies
of a rule agreeing; keyed `…:<taskId>:<jobId>:r<repriceRevision>` in `effects_fired`, so a
distinct DECISION always lands (a content hash collided with itself on an X→Y→X sequence and the
third emission was dropped). Decided at THREE points: every itemized receipt FRAME (round 4), the job
close from the receipt `completeActiveJob` is about to clear (round 9), and the terminal teardown
`endSession` (round 10) — a job whose itemized receipt was already on screen when it closed may never
render another frame, and its row can still be un-itemized (its first completion was minted on an
earlier PostTask exit, and the close's re-emission is dropped by the per-taskId completion key); the
two cached-receipt points share ONE implementation (`decideFromCachedReceipt`). It can fire at all
only because of TWO markers: `PlatformRegion.lastClosedJobReceipt` (jobId + `receiptSeenAt` +
`repriceRevision` + `lastDecidedPay`, stamped at the job close and SYNTHESIZED at a terminal
teardown, cleared by `endSession`) and
`JobReceiptAnchors` (the job's FIRST `PostTask` entry, plus `exitedPostTask` — the latch saying the
completion mint has RUN for this job, stamped in the `step` wrapper beside `lastActedFlow` so no
early return in `stepCore`/`updateLifecycle` can skip the acted-flow edge the emitter mints on).
The closed-job marker deliberately does NOT model what the completion ROWS hold — it tried
through two review rounds and both attempts failed toward REFUSING a legitimate correction (mirroring
the mint's exit edge misses its eligibility/final-shape filtering; one task's first completion cannot
describe a multi-drop job). The stepper suppresses only its OWN repeated decision
(`lastDecidedPay`, compared STRUCTURALLY since round 10 — a `hashCode` collided two real receipts),
so a receipt whose itemization the mint already carried emits a redundant
"the receipt says X" event that **`DeliveryCorrectionApply.applyReceiptReprice` resolves to a no-op** by
comparing the row (no rewrite, so no `receiptRepricedAt` churn). "Already priced" is the projector's
question: the stepper cannot know which completions persisted, the projector can just look.
**The decision is a pure STEPPER transition, not an effect diff** (`decideReceiptReprice`, in
`updateSessionFields`' PostTask arm): it must update the marker atomically as it decides, which an
effect diff cannot do — `EffectMap.diffReceiptReprice` only reports the re-price returned in that
step's `StepDecisions`. Decisions are never persisted; journal replay rebuilds them (#1423). **Ownership is ONE temporal question — "has any acceptance resolved since this
receipt appeared?"** (`lastAcceptResolvedAt` vs `receiptSeenAt`, two region facts; the accept anchor
is stamped at the `OfferLifecycle` accept-latch resolution and survives BOTH the survivor's expiry
and the mint, since forgetting either is what re-opened the window in review). A receipt carries no
job identity, so every other test tried in review — the announce anchor (which falls back to
`recentTasks.lastOrNull()`), an accepted-since flag, a matching total — leaked; a total in particular
is not identity, and it let a stacked job's $20 receipt redistribute the closed job's drops ($5/$15
over a real $10/$10). **Stated cost (fail-null, #745): the STACKED shape — accept the next offer while
this receipt is up, then expand it LATE — is refused and keeps the `OFFER_PAY` estimate; layer 1's 8 s
window is the path that lands it in time.** **A receipt speaks only for the drops it described when it
was read (#1073, rounds 13–14):** `ReceiptCoverage` (since #1598 the strict rule in the next section: the subject alone, and only on
proof; before, the subject + every accountable drop of its job with completion evidence at that frame) is captured beside the cached receipt, and the mint's
`apportion` denominator, the mint's receipt ATTACH and the re-price's denominator are all intersected
with it — one owner, so they cannot disagree and Σ `dropRealizedPay` == the receipt total holds by
construction; an uncovered sibling folds unpriced (fail-null, one WARN at the close) instead of taking
an older receipt's money. Gating the SHARE alone was not enough: the fold prices any drop carrying a
receipt at the whole `totalPay` (`RECEIPT_TOTAL`), so an uncovered drop folded $20 while the covered
one was re-priced at the same $20. But **completion eligibility is NEVER coverage-gated** — a
delivered, arrived drop always mints, and coverage gates only the attach and the share (round 14
coupled them and could delete a delivered drop's row forever: the exit refused it while it was still
active, so the close-out sweep, which scans `recentTasks`, never saw it either). The **subject** is
one resolver — `receiptSubjectTaskId()`, read by the cache, the "Saved: \$X" announce AND the
PostTask-exit mint — and it is the ACTIVE dropoff (arrival or not: the field renders deliveries with
no arrival frame at all — the 06-16 session runs `dropoff_navigation` → `dropoff_pre_arrival` → the
receipt), else the job's last COMPLETED drop; never a pickup, never a prior job's. **Which drop a PostTask frame completes is
NOT changed by #1073** — that is master's semantics, made explicit and shared. **Stated residual,
`#1081`:** a false `post:task` frame while an un-arrived drop is active makes that drop the subject,
and the exit after it — the same task's navigation, an offer overlay, idle, a dash end, any of them —
completes it and spends its durable key. Pre-existing on master (whose announce picks the same drop),
so the coverage layer neither fixes nor worsens it. Three discriminators were tried and each refuted
by a sequence: arrival evidence (the field delivers with NO arrival frame), a foreign announce id
(inert for a dash's first job), and refusing an exit that resumes the same task (it swallowed a
GENUINE receipt followed by a `dropoff_handoff` re-render, and disagreed with the stepper's own lazy
expiry). The one half #1073 does close is its own: the round-10/11 teardown widening now admits the
announced anchor only when that anchor carries arrival or completion evidence, so a false frame can
never re-price its genuinely delivered siblings DOWN (fail-null, #745).
A cached receipt that names no drop of the job is not evidence about it, so it does not suppress the
#691 estimate either. A `completedAt` timestamp was tried first as the coverage discriminator and
rejected in the same series: it is the LATEST retire arm, so the receipt's own anchor could fall
outside its own receipt. (Before #1598 a post-close re-render of ONE drop's own receipt was split
across every covered drop; the strict rule leaves no multi-drop coverage to split over.) Effect keys are
`…:<taskId>:<jobId>:r<revision>` off `repriceRevision`, NOT the receipt's content hash: an X→Y→X
itemization sequence hashed back onto its own first key and the durable `effects_fired` idempotency
dropped the third emission, freezing the row at Y. `CorrectionFolds.foldDeliveryReceiptReprice` → a `ReceiptRepriceFold` the projector applies
by **(jobId, taskId)** — the state machine never sees sequence ids — setting `realizedPay`/`tip`/
`basePay` (itemization only on the receipt's sole drop, via the new shared `soleDropOfReceipt` SSOT
`DeliveryFolds` now also reads), flipping `payBasis` → `DROP_SHARE`, recomputing `netProfit` against
the row's OWN frozen cpm, preserving `originalPayBasis`, and stamping `receiptRepricedAt`. Two
fail-closed guards: a missing target row is a counted skip (the mid-stack shape where the mint is
still pending — that mint carries the itemization itself), and a DRIVER-owned row is never
overwritten — `MANUAL`/`USER_CORRECTED`, **or** the new `delivery_records.driverAdjustedAt` (v16,
stamped by any monetary `DELIVERY_ADJUSTMENT`/`PAY_ADJUSTMENT`). That column is load-bearing because a
TIP-ONLY edit deliberately leaves `payBasis` intact (#688 VET F1), so the basis test alone let a later
re-price overwrite the driver's own tip. **Log-order rule:** a LATER driver `DELIVERY_ADJUSTMENT` wins
the pay (the driver is the higher authority on their own money) while the `receiptRepricedAt` trail
survives; an EARLIER one is never superseded. Read side: `receiptRepricedAt` stays on the row (the old drill-down's
"re-priced from the receipt" line went with it in #1516; the shift page names the pay's source word only). Named residual:
`payoutStoreForms` is NOT back-stamped by a re-price, so a job whose only receipt arrived late keeps
its pre-existing #159 store keys.

### Receipt evidence and strict coverage (#1598, Room v25)

A receipt carries no job identity, and the wide #1073 rule split one offer's receipt over another
offer's drops on a multi-offer job (2026-09-20: $49.01 recorded as $20.50; 2026-10-11: a $10.40 receipt
split five ways). Since #1598 **a receipt places money only on proof**, and every receipt read is
evidence.

**The proof** (`ReceiptProof.receiptCoverageAt`, clauses in order, the first failure is the
`ReceiptProofGap`): a subject drop was named (`NO_SUBJECT`); a job is live (`NO_LIVE_JOB` — after the
close only the SAME receipt episode, already proven while its job was live, stays proven: the collapsed →
commit → late-expand shape); the job holds exactly one accepted offer (`OFFER_COUNT`); that offer's card
showed one drop (`AcceptedOfferEconomics.cardDropoffCount`, parsed from the Compose card's `Customer
dropoff` / `Multiple dropoffs (N stops)` holder: `CARD_COUNT_MISSING`, `CARD_COUNT_NOT_ONE`); the subject is
an accountable drop and no other drop of the job is (`SUBJECT_NOT_ACCOUNTABLE`, `OTHER_DROPS` — a
never-activated placeholder is not accountable, so the one-customer two-store card, which mints one
placeholder per merchant row, still proves); its store matches the offer's through
`StoreKeys.normalizedChain` (`STORE_MISSING`, `STORE_MISMATCH`). Proven covers `{subject}`
(`ReceiptScope.PROVEN_SINGLE`); anything else covers nothing (`UNPROVEN`): no share, no attach, no
re-price, and it suppresses no estimate (`receiptSuppressesEstimate` needs a covered drop). Residual: a
hidden offer whose single drop stands in for this offer's drop after its order vanished unseen. Narrow,
and visible through the per-receipt check. Whole-job settlement (#1601, below) places a one-offer stack's receipt when its
own proof holds; the dasher's matching sheet (#1599) covers the rest.

**The marker and its fold gate.** Every new `DELIVERY_COMPLETED` carries `receiptScope`: `PROVEN_SINGLE`
when receipt money rides it, else `UNPROVEN` (receipt-less or unproven), plus `receiptEvidenceId`.
`DeliveryFolds` reads an `UNPROVEN` payload's `totalPay`/`parsedPay`/`dropRealizedPay` as null, so a stray
total can never reach `RECEIPT_TOTAL`; a null marker (every pre-#1598 event) folds byte for byte as
before. A re-price carries the same marker, and an `UNPROVEN` one is a counted skip. **No
`PROJECTOR_VERSION` bump:** history keeps its meaning, so a rebuild reproduces today's rows; the three
known wrong amounts are corrected by events (#1602), not by refolding.

**Evidence: `RECEIPT_OBSERVED` → `receipt_records`.** Each pay-bearing receipt read in a session that owns
its job is one `RECEIPT_OBSERVED` (money, the app's job and drop ids, the scope and the first failed
clause). Identity is one record per (receipt episode, subject): the episode
(`PlatformRegion.openReceiptEvidence`) lives while the flow stays on the receipt or the offer overlay
reached from it (the #1460 continuity rule, `receiptEpisodeContinues`), and a changed read inside it — a
new total, a new itemization or a new scope — is a new revision of the same `evidenceId`
(`receipt:<subject>:<firstSeenAt>`); an unchanged re-render records nothing. Equal totals are never
identity: another subject or a broken episode is a new record, and #1599's matching never joins two by amount.
The effect key is `log:RECEIPT_OBSERVED:<evidenceId>:r<revision>`. The fold is bookkeeping
(`RecordFolds.foldBookkeeping`: no liveness advance, no odometer measurement), so every other row is
byte-identical with or without these events. `receipt_records` (Room v25, new table, `AutoMigration`
24→25, no refold): `evidenceId` (PK), `sessionId`, `platform`, `jobId`, `subjectTaskId`, `firstSeenAt`,
`lastSeenAt`, `totalCents`, `basePayCents`, `tipCents`, `isExpanded`, `scope`, `proofGap`, `revision`,
`lastEventSequenceId`; upserted by `evidenceId`, so the latest revision wins; wiped and refolded by a
version rebuild. `PostTaskFields.dedupeHash` includes the itemization and `isExpanded`, so an expansion
at an equal total reaches the machine.

**The late-frame guard.** A receipt FRAME read after its job closed re-prices only if no offer has been
presented since the receipt was first read in its episode (`PlatformRegion.possibleWorkSeq`, bumped on
every fresh presentation, against `OpenReceiptEvidence.possibleWorkSeqAtOpen`). The #1033 accept guard
misses an offer shown and then timed out or declined (on the Compose card a decline resolves as a
timeout), yet that offer may own the frame on screen. The close-time and teardown asks are not late
frames: their receipt was read while the job was live.

**Stated costs.** A one-offer, two-drop stack no longer gets receipt-backed shares: its drops keep the
inline or close estimate, and a first drop whose sibling had already activated when it exited stays
unpriced (`NONE`), as receipt-less stacks do today (#1599 is the repair). A proven single drop whose
receipt expands after its job closed is not re-priced if any offer appeared since the receipt was first
read; the row keeps the mint's receipt total, without the tip/base split. Legacy View card receipts (none
fielded since 2026-09-17) are all unproven: that card shows no drop count.

### Receipt matching (#1599, Room v27)

A receipt's money reaches a delivery the proof did not cover only through the dasher's Confirm, once per delivery,
summing to the receipt to the cent. With no match in the log every row folds as before.

- **Events.** `RECEIPT_MATCHED` (`ReceiptMatchedPayload`: a `commandId` minted when the sheet opens, the shift, the
  receipt's `evidenceId`, `receiptCents`, and one `ReceiptMatchLine` per delivery, `COVERED` with its share in cents or
  `CLEARED` with none, each with the pay and basis the preview showed, and `suggested`: the delivery ids the sheet
  pre-ticked when it opened, so a match whose COVERED ids equal it confirmed the suggestion unchanged; null on events
  written before #1601, and never read by the fold or the apply) and `RECEIPT_MATCH_UNDONE` (the shift and the
  match's command id). Both are dasher-owned, append-only and dispatched by `RecordFolds.foldBookkeeping`.
- **Fold.** `ReceiptMatchFolds` (the `foldSessionReportCorrection` shape): the envelope, the context and the payload
  name one shift that has ENDED at the event's log position, and the outcome carries no context. A malformed match
  (blank command id, a receipt of 0, no covered line, a delivery twice, a covered line with no or negative cents, a
  cleared line with cents, covered cents not summing to the receipt) is a counted skip in any batch.
- **Apply** (`ReceiptMatchApply`, in the batch transaction, in event order). Every check runs before any write, so a
  match applies whole or not at all, each refusal a counted skip with a WARN of ids: the command id is new (a double
  tap); the receipt exists, is of this shift, is `UNPROVEN` and still records `receiptCents`; no active match names
  it; its job is not FUNDED by another receipt's match (below); and every covered delivery is among the shift's rows sequenced before the match (the #1517 batch-boundary rule)
  and open to this receipt (`ReceiptMatch.openTo`: selectable, and not of a FUNDED job). The projector writes each `receipt_records` revision in log order among the
  corrections, so the match reads the receipt as of its own log position in one batch, many or a rebuild; a revision
  logged after the match only updates the saved receipt (a `lastEventSequenceId` past the match is refused as a
  backstop that never fires). The check is structural, never by amount: the payload's prior amounts are a
  record, so a later projector change that re-prices estimates cannot drop the dasher's statement on refold. The
  apply derives the cleared set itself (`ReceiptMatch.cleared`); a difference from the payload's is a WARN. Writes:
  `DeliveryCorrections.applyReceiptShare` on each covered row (basis `RECEIPT_MATCHED`, net against its own frozen cpm,
  tip and base only for a sole covered row of an itemized receipt, `driverAdjustedAt` = the event's `occurredAt`),
  `clearEstimate` on each cleared row (no pay, basis `NONE`, net keeps the driven cost), and one `receipt_match_rows`
  row per delivery with what it found there.
- **One owner.** `domain.analytics.receipts.ReceiptMatch` owns `selectable` (an `OFFER_PAY` or `NONE` row, no
  `driverAdjustedAt`, not moved into the shift by the dasher, not covered by an active match; a cleared row stays
  open), `lock` (matched to another receipt, paid by a receipt, changed by you), the suggestion (the receipt's own
  delivery when open, plus every other open delivery of its job when that job has at most one offer; no store, time or
  quote ranking), the even split (`DropPayApportioner.evenSplitCents`: every share is `floor(total / n)` and the
  first rows in the sheet's order take one remainder cent each, so no share is negative and the shares differ by at
  most 1¢), the cleared set (the open `OFFER_PAY` rows of a covered row's job, when that job has at most one offer: there every
  estimate is a share of the one offer the receipt pays), `plan` (the preview Confirm sends) and `holdsWritten`. The
  sheet, the checks and the apply all call it.
- **`receipt_match_rows`** (Room v27, new table, `AutoMigration(26, 27)`, `AnalyticsMigration26to27Test`): PK
  (`commandId`, `deliveryEventSequenceId`), `sessionId`, `evidenceId`, `role`, `matchEventSequenceId`, `matchedAt`,
  the row's prior `realizedPay`, `payBasis`, `netProfit`, `tip`, `basePay` and `driverAdjustedAt`, `newPayCents`,
  `undoneAt`, `undoEventSequenceId`. Wiped and refolded by a version rebuild. **No `PROJECTOR_VERSION` bump:** the two
  event types cannot exist in folded history, so an empty table is right for every past shift. Columns on
  `receipt_records` would be clobbered by its `REPLACE` upsert per revision; columns on `delivery_records` would not
  hold a cleared row's prior values.
- **Statuses** (`ShiftReceipts`). A proven receipt is SETTLED; one an active match names is MATCHED (undoable while
  every row it wrote holds it); an unproven one whose own delivery is missing or open is OPEN and raises
  `ShiftCheck.ReceiptNotMatched`; any other is SETTLED. Five rules keep two reads of one physical receipt from paying
  twice: a job with at most one offer that another receipt's active match pays (a row it wrote is of the job, or its
  receipt is) is FUNDED (`ReceiptMatch.funded`): every other receipt record of the job is SETTLED, whether or not its
  subject was ticked, no delivery of the job takes another receipt (`ReceiptMatch.openTo`: the sheet shows it disabled
  as "Matched to receipt $X", the paying receipt's total), the apply refuses either match, and undoing the paying
  match re-opens them; a delivery is covered
  by at most one active match (the sheet shows it disabled, the apply refuses it); a
  receipt whose own delivery already carries receipt money, a match or the dasher's pay asks nothing; on a job with at
  most one offer the suggestion is the whole job, so the first Confirm covers the later read's delivery; and the preview
  shows the shift's independent total beside the new delivery pay.
- **Undo.** `ReceiptMatchApply.applyUndo` restores every row the match wrote from its stored priors and stamps
  `undoneAt`, only while each row still holds what the match wrote (`ReceiptMatch.holdsWritten`); a later "Fix this
  delivery" pay edit on any of its rows, a cleared one included, refuses it. No second match can write a row of a job
  this one pays, so two active matches never share a row. The job sheet shows "Undo match" under each delivery an undoable match covers.
- **Driver ownership.** A matched row carries `driverAdjustedAt`, so the machine re-price refuses it (its guard also
  names `RECEIPT_MATCHED`), and whole-job settlement (#1601) refuses any job with a row an active match names. A later "Fix this
  delivery" still wins by log order (`DeliveryCorrections.applyPay`/`applyDelivery` are unchanged).
- **Stated costs.** On a job with two or more offers the suggestion is the receipt's own delivery alone, so two reads
  of one offer's receipt confirmed on that offer's two drops separately count it twice (the app total line and the money
  check show it; Undo takes it back). A repeated read whose total changed between reads, when the earlier read was
  matched first, settles at the earlier amount; "Fix this delivery" corrects the row. After a match on a multi-offer
  job, the job's other estimates stay and can hold part of the matched offer's quote until their own receipts are
  matched. An even split is the platform's own per-delivery split only by chance; the rows say "Matched by you". A later
  pay edit on a matched row wins, the receipt stays matched and Undo is no longer offered. No amount editing in v1.

### Whole-job settlement (#1601, Room v28)

A one-offer job whose card said N ≥ 2 stops gets its receipt placed on its drops without the dasher, when the state
machine can prove the receipt paid the whole offer. The proof and the decision are the stepper's; the projector applies
the decision all or nothing. With no `JOB_RECEIPT_SETTLED` in the log every row folds as before.

- **The proof** (`ReceiptProof.jobSettlementAt`, `:core:state`; the first failed clause is the `JobSettlementGap`):
  reads tracked from the job's mint (`Job.receiptReads`; `READS_UNTRACKED`); one accepted TOTAL offer (`OFFER_COUNT`); a
  card count of at least 2 (`CARD_COUNT_MISSING`, `CARD_COUNT_ONE`: one stop is #1598's path); no drop unassigned on any
  copy, exactly N accountable drops, each minted (`UNASSIGNED`, `DROP_COUNT`, `DROP_NOT_MINTED`); each with arrival or
  the completion steps (`NO_DELIVERY_WITNESS`, the #1081 class); each at a store the offer quoted
  (`STORE_MISSING`, `STORE_MISMATCH`); every read's rule declares its total the whole offer's pay (`SCOPE_UNDECLARED`,
  below); a read names the drop that completed last, and its latest record is the PAYING read (`NO_TERMINAL_READ`);
  every record attributed to the job agrees on the total (`READS_DISAGREE`: a part receipt or a tip change refuses,
  never picks); no other work could own the paying read, so each window ends at the paying record's FIRST sighting
  (work that came after a read was on screen cannot own it): no accept resolved after the job's own resolution stamp and
  before the paying read (the read's `acceptSeqAtFirstSeen` against `Job.ownAcceptSeq`, never `acceptedAt`:
  `OTHER_ACCEPT`), no non-demoted pool entry presented after the job's accept and before the paying read
  (`POOLED_OFFER`), and none presented before the paying read (however long before) still waiting at a store of the
  job's drops, nor an ADD_ON entry with no candidate store presented after the accept and before the read
  (`RIVAL_POOLED`); and no fresh presentation between the terminal
  drop's activation (`Job.dropoffActivatedSeq`) and the paying read (`LATE_FRAME`, which also covers #1598's late-frame
  guard for a post-close revision). Shares come from the paying revision alone: its itemization through
  `DropPayApportioner.apportion` only when its items sum to its own total in cents, else `evenSplitCents` in taskId
  order.
- **The declaration (P8).** A receipt total counts as the offer's pay only when the read's rule declares
  `receiptTotalScope: "offer"`, a load-validated literal in `StateMachineContract.PARSE_DECLARATION_LITERALS`
  (`PostTaskFields.receiptTotalIsOffer`). Both DoorDash summary rules declare it: their figure is the one under
  DoorDash's own "This offer" label. A platform that declares nothing never settles.
- **Decision points.** The job's close (`completeActiveJob`: the receipt exit, the T1 retire, the T2 close, an
  abandon), a teardown (`endSession`, on the pool BEFORE the shift-end flush), and every changed read of the same
  receipt episode after the close (the closed-job marker `PlatformRegion.closedJobSettlement`, cleared when another job
  becomes active and at the shift end). Never mid-job. An unchanged allocation decides nothing; after a settlement, a
  quiet revision of the paying record with all records still agreeing is a replacement, records that now disagree
  withdraw it (and nothing is decided for the job after that), and any other failed clause changes nothing applied.
- **Event.** `JOB_RECEIPT_SETTLED` (`JobReceiptSettledPayload`: command id `settle:<jobId>`, the shift, the job, the
  decision revision, `SETTLE` or `WITHDRAW`, the policy version, the receipt's `evidenceId` and revision, its cents,
  the card count, one line per drop with its cents). Effect key `log:JOB_RECEIPT_SETTLED:<jobId>:r<revision>`, by
  decision revision (X → Y → X keeps three keys). `EffectMap` emits it after the step's `DELIVERY_COMPLETED`s and its
  `RECEIPT_OBSERVED`, so the rows and the receipt revision it names precede it. Bookkeeping, machine-owned.
- **Fold.** `ReceiptMatchFolds.foldJobSettled`: the shift must EXIST at the event's log position (it folds while the
  shift is live; the #1599 folds require ENDED). A malformed payload is a counted skip: a blank id, a command id that is
  not the job's, a revision below 1, and on `SETTLE` a receipt of 0 or less, a card count below 2, lines that are not
  exactly that many distinct drops, a negative share, shares not summing to the receipt, or a tip/base split stated on
  some lines and not others, or not summing to its line.
- **Apply** (`JobSettlementApply`, in the batch transaction, in event order; every check before any write, a refusal
  is a counted skip with a WARN of ids):
  - **initial** (no row yet for the command): the receipt exists, is of this shift and job, unproven, at exactly the
    payload's evidence revision and total; `ReceiptMatch.settlement` (the strict whole-group entry point, never `plan`)
    finds each drop's one row sequenced before the event, no other row of the job, every row an estimate or no pay
    with no `driverAdjustedAt`, not moved into the shift and named by no active match row of either role, and the job
    not funded by another receipt. Writes `DeliveryCorrections.applySettlementShare` (basis `DROP_SHARE`, net against
    the row's own frozen cpm, NO `driverAdjustedAt`: the machine never poses as the dasher) and one
    `receipt_match_rows` row per drop, origin `APP`, holding the ORIGINAL priors;
  - **replacement** (a later revision while one is active): the same receipt checks; the revision is past the active
    one; the payload names exactly the settlement's rows; each still holds the active allocation and no other match
    names it. Rewrites the shares and the rows' `newPayCents`/`settlementRevision`; the priors stay. Revision numbers
    may skip;
  - **withdraw**: while every row holds the active allocation, restore the original priors and end the rows
    `WITHDRAWN`; otherwise write nothing and end them `CONFLICT`.
  An ended settlement (undone, withdrawn, in conflict) takes no further revision.
- **Statuses.** `holdsWritten`, `lock`, `funded` and `ShiftReceipts` read the row's origin (`MatchOrigin`). The paying
  receipt is MATCHED with origin APP; the job's other reads are SETTLED through `funded`; no check. The sheet shows a
  settled delivery as "Settled from receipt $X" (`MatchLock.SettledFrom`), never "Matched by you". A CONFLICT
  settlement neither counts as MATCHED nor funds its job: its paying receipt is OPEN with `changedAfterSettle`, and the
  check reads "changed after settling". The machine re-price (#1033) also refuses any row an active match names.
- **Undo.** `RECEIPT_MATCH_UNDONE` on `settle:<jobId>` restores the original priors while every row holds the active
  revision (the job sheet's existing "Undo match"), on an ended shift. The stepper settles only live, so an undone
  settlement never comes back; a later revision is refused. A manual match after that is the ordinary #1599 Confirm.
- **Dasher edits.** A pay, tip or miles edit (`driverAdjustedAt`), a hand-added row or a row moved into the shift
  refuses the whole settlement before it applies; after it, the edit wins its row by log order, the other rows keep
  their shares, Undo is no longer offered, and the job stays funded. A cash, store or note edit does not block.
- **Storage: columns, not a table.** `receipt_match_rows` gains `origin` (`NOT NULL DEFAULT 'DASHER'`),
  `settlementRevision` and `endReason` (`AutoMigration(27, 28)`, `AnalyticsMigration27to28Test`). `undoneAt` set means
  inactive for any reason (undo, withdrawal, conflict), so every active-row query is unchanged. The settlement's state
  is one row set per command id: no rows = none yet; active rows = the active revision; only inactive rows = ended.
  A separate `job_settlements` table would duplicate that state. No `PROJECTOR_VERSION` bump: the event type cannot
  exist in folded history, and no history is backfilled (#1602 and the sheet own the past).
- **Logging (P7).** INFO one line per decision (job id, drop count, cents, revision); DEBUG one line per refused
  candidate at the close with its `JobSettlementGap`; WARN on an apply refusal, ids only.
- **Stated costs.** Strict by design, each measured on the developer's lifetime data before the build: a stack with an
  offer presented mid-stack before the receipt read (2 of 20) stays on the sheet (a next offer presented and accepted
  over the receipt does not: a T2 close settles); so does a drop without an arrival or completion-steps witness (about 2 of 41) and
  every multi-offer job (manual in v1). The even split is the platform's own per-drop split only by chance; v1 states no
  tip/base split per drop (the lines' tip and base fields stay empty). A settled row's pay source reads "Receipt split"
  on the shift page (its basis is `DROP_SHARE`).

### Tie answers (#1606, no schema change, no projector bump)

A job the offer pool left unmatched (two or more pooled offers tied at its store, `ShiftCheck.OfferNotMatched`) gets
its offer only from the dasher's answer. With no answer in the log every row folds as before.

- **Events.** `OFFER_TIE_ANSWERED` (`OfferTieAnsweredPayload`: the shift, the job, the chosen offer's
  `offer_records` sequence id, and one `OfferTieLine` per delivery the preview estimated, with the pay and basis it
  showed and the new cents; a record, never read as a gate) and `OFFER_TIE_ANSWER_UNDONE` (the shift, the job and the
  offer). Both are dasher-owned, append-only and dispatched by `RecordFolds.foldBookkeeping`. `OfferTieFolds` is the
  `ReceiptMatchFolds` shape: the target shift must have ENDED at the event's log position and the outcome carries no
  context; a blank job, a sequence id below 1, a delivery twice or negative cents is a counted skip.
- **One owner.** `domain.analytics.timeline.OfferTie`: `isCandidate` (the offer tied on the job, is still
  `OFFER_NOT_TAKEN` or a demoted `OFFER_DECLINED`, and no job claims it), `candidates` (most recent first, a display
  choice; none pre-selected), `answers` (accepted, `linkedJobId` the job, the job in its `ambiguousJobIds`, and its
  source event a not-taken or declined offer), `plan`, `estimates` and `undoBlocked`. The provenance is the row's own
  source event type (`TimelineOffer.sourceOutcome`, read by joining `app_events` on the row's sequence id:
  `AnalyticsDao.offersWithSourceForSession`, `StoreSearchDao.offersForSessions`), because the row shape alone is not
  an answer: an offer the pool accepted keeps its tie list. An answer joins its linked job before
  the hash join (`ShiftTimeline.joinedJob`), since a content hash can name another job's offer instance; no other join
  changes. `JobCard.tieAnswerOfferSeq` names the answering offer; `ShiftChecks` raises no `OfferNotMatched` for a job
  whose card has one. The shift page's offer read now also observes `app_events`.
- **Pay.** The chosen offer's quoted pay becomes an `OFFER_PAY` estimate split evenly in cents
  (`DropPayApportioner.evenSplitCents`, display order) only when every delivery of the job is open: no pay, basis
  `NONE`, no `driverAdjustedAt`, not moved into the shift, named by no match row, and the job carries no offer hash of
  its own. Otherwise no row moves and the sheet says "Delivery pay $X, no change": receipt pay, another estimate, a
  match or a dasher edit on any delivery of the job keeps the whole job as recorded (the #691 no-mixing guard), so a
  driver-owned row and receipt pay are never overwritten. An add-on quote (`ShiftTimeline.isAddOnQuote`) or an offer
  with no pay adds no estimate. The estimate is the machine's kind (no `driverAdjustedAt`), so a later receipt match
  replaces or clears it like any offer estimate. A receipt match never answers a tie and a tie answer never matches a
  receipt. The preview's before and after totals come from `receipts.PayPreview`, which the receipt match's `plan`
  shares.
- **Apply** (`OfferTieApply`, in the batch transaction, in event order; no table of its own). Answer: the offer row
  exists, is of the shift and is a candidate for the job, and no offer of the shift already answers it (so a second
  write of one Confirm is a counted skip). It rewrites the row's `outcome` to `OFFER_ACCEPTED` and stamps `linkedJobId`
  (the one place an offer row's outcome changes: the original outcome is the type of the row's own source event, which
  stays in the log), and writes the plan `OfferTie.plan` derives over the shift's delivery rows sequenced before the
  answer (`DeliveryCorrections.applyOfferEstimate`); a difference from the payload's lines is a WARN. Undo: the row
  still answers the job (its source event read with `AppEventDao.eventAt`), and no match row
  names a delivery of the job (`undoBlocked`: that match's own undo would restore an estimate the answer no longer
  owns). It writes the outcome back to the source event's type, `linkedJobId` and `storeKey` back to null (sweeping a
  key only that row held), and `clearEstimate` on each `OfferTie.estimates` row: a job with no offer of its own gets
  an `OFFER_PAY` row only from an answer, so these are the answer's; a row the dasher edited since keeps the dasher's
  pay. Every refusal is a counted skip with a WARN of ids.
- **Resolution order.** A tie answer or undo changes which offers store resolution may nominate, so the projector runs
  the batch's resolutions sequenced before it first, as an earlier batch would have; with no tie event in a batch the
  order is unchanged (every correction, then every resolution), so history folds byte-identically.
- **No `PROJECTOR_VERSION` bump.** The two event types cannot exist in folded history, and no existing row's fold
  changes. Rebuild equals the incremental fold (`OfferTieProjectorTest`).
- **Stated costs.** The session row's offer counters (`offersAccepted`, `offersTimeout`, `offersDeclined`) keep what
  the app recorded during the shift; the offer rows, which the funnel reads, carry the answer. A row the dasher changed
  with a tip-only edit after the answer keeps its estimate through an undo. While a receipt match names a delivery of
  the job the job sheet offers no Undo offer choice; undoing the match first brings it back.
- **Page.** The tie check line carries a Choose button while a candidate is left; it opens "Which offer was this
  delivery from?" (`OfferTieSheet`): each candidate with its time, store, outcome, offered pay and miles as a radio
  row; picking one shows "Delivery pay $A to $B" or "Delivery pay $A, no change"; Confirm (enabled after a pick) writes
  `OFFER_TIE_ANSWERED`; Not sure, Back, a swipe or a scrim tap save nothing. A tie check's link (`tie:<jobId>`,
  `landingRowOf`) opens the sheet while the tie is open, else lands on the job's card. The answered job's sheet ends in
  "Undo offer choice", which writes `OFFER_TIE_ANSWER_UNDONE`.

### Session report correction (#1134, Room v17)

`SESSION_REPORT_CORRECTION` is an append-only driver statement about a dash's platform-reported
total. It leaves the original `DASH_STOP`, the machine `session_records.reportedEarnings` column,
and all delivery economics untouched. The three operations have distinct stored shapes:

| Operation | reportOverrideMode | reportOverride | reportCorrectedAt |
| --- | --- | --- | --- |
| CLEAR — no report for this dash | `CLEAR` | NULL | correction occurredAt |
| SET — the driver's stated total | `SET` | stated value (including 0) | correction occurredAt |
| RESTORE_MACHINE — undo | NULL | NULL | NULL |

`SessionReportRule.effectiveReported` is the one owner: SET wins, CLEAR means no report,
otherwise use the machine value under #1030's source-keyed trust rule. The DAO mirrors this in
`SessionReportSql.EFFECTIVE_REPORTED_SQL`; a source × machine × override matrix tests SQL/Kotlin
agreement. Domain `SessionRecord.reportedEarnings` is effective; `machineReportedEarnings` retains
provenance. Cards, drill-down, CSV, period and daily totals all use the effective report.

**Eligibility is judged by the pure fold at the correction's position in the log** (Astra r1 P1): the
target must already be an ENDED session in the fold context, so one batch or any batch boundary gives the
same answer and a refold can never flip a correction. **The fold carries NO context back** (fable F1): a
bookkeeping event must not mark the ended session `touched` and re-upsert its whole row from a hydration
round-trip (itself batch-dependent) — the by-PK write is the only row effect. The projector applies by
session PK within the batch transaction, after session upserts and in event order
(`SessionReportApply.kt`, its own file — `AnalyticsProjector.kt` was past the P3 ceiling), with guards that
skip and WARN (ids/enum only) as defence-in-depth: a missing session, a session that is not ENDED, an
unknown operation, or a SET failing `SessionReportRule.isValidSet` (finite, 0..10 000 — the ONE validity
owner the dialog, the repository and the projector all call). The applied triple — never a re-read — is
copied onto any in-memory context so a later same-batch upsert cannot wipe it. The SQL mirror lives in
`SessionReportSql.kt`, interpolating the `:domain` operation / end-source constants, and uses `WHEN
reportedEarnings > 0` so a NEGATIVE non-summary machine value is no report in SQL exactly as in Kotlin
(the matrix carries −5.0; the unattributed remainder stays floored at 0). The repository rejects values on
CLEAR / RESTORE_MACHINE; the dialog disables a tap that would append a no-op duplicate (already SET to the
same cents, already CLEAR). The decode-error log in `AppEventRepo` names the exception class only — its
message embeds the payload JSON, a driver note included. Hydration and lifecycle upserts carry all three
override columns.
Room v16→v17 adds only these nullable columns; there is no `PROJECTOR_VERSION` bump because this
event type is absent from history.

Day-one use: clear session 483's phantom $40.14 (`early_offline`, zero deliveries). The Sep 7–13
week drops from $646.34 to $606.20; Restore detected value brings the machine $40.14 back.

### Odometer measurement outside the effect queue (#917)

The GPS odometer no longer starts, stops or anchors through effects: `OdometerRecorder` drives it from each installed
state (§4), so a stalled or dead effect worker no longer stops the miles being measured. What still rides the queue
is attribution: the `metadata.odometer` stamp is taken when a `LogEvent` executes, so events lost in an outage carry
no reading and the fold measures nothing for them. Nothing here repairs a past record; the read model, its folds,
`PROJECTOR_VERSION` and the Room schema are unchanged. The recorder's INFO readings (`Odometer start|resume|end|beat
total_m=… session=… anchor_m=…`) are the desk's evidence for such a shift: its miles are its last `total_m` minus
its `anchor_m` (desk playbook, odometer reconstruction).

### Shift miles correction (#1535, Room v22)

A shift's miles are its odometer span, `MAX(lastOdometer - startOdometer, 0)`, where `lastOdometer` is the last
odometer stamp of any event attributed to the shift before it ended, or a stale end's cutoff (#1708, below). A shift left open by mistake keeps absorbing every mile driven
afterwards (shift 1152 read 59.4 miles, nearly all of it overnight GPS drift, after it was ended by hand under #1533).
`SESSION_MILES_CORRECTION` is the earnings correction's twin for that figure: an append-only driver statement with
two operations, SET (finite, 0 to 2 000, `SessionMilesRule.isValidSet`) and RESTORE_MACHINE. There is no CLEAR.

- **Storage.** One nullable column, `session_records.milesOverride`: null means tracked, any value (zero included)
  means corrected. "Corrected by you" derives from its presence; the event keeps the correction time, so there is no
  `correctedAt` column. The machine `startOdometer` / `lastOdometer` columns and every delivery row are never
  rewritten.
- **Fold.** `CorrectionFolds.foldSessionMilesCorrection` keeps the #1134 safeguards: the envelope, the context and
  the payload name the same session, which has ENDED at the correction's log position; the outcome carries no
  context. It also judges the operation and the SET bounds, so a malformed correction is a counted fold skip in any
  batch. The event is dispatched by `RecordFolds.foldBookkeeping`, so an odometer stamp on it never measures the shift.
- **Apply.** `SessionMilesApply.kt` writes the override by session PK inside the batch transaction, after the
  session upserts and in event order, with the same skip-and-WARN guards (missing row, live row, bounds, unknown
  operation; ids and enum names only). The written value is copied onto any cached context. The override rides the
  context-to-entity and entity-to-context mappings, so a later lifecycle upsert of the row, in this batch or any later
  one, keeps it. No `PROJECTOR_VERSION` bump: the event type cannot exist in folded history.
- **One owner.** `SessionMilesRule.effective(start, last, override)` returns the override when present, even with a
  missing anchor, else the floored span or null. Its SQL twin `SessionMilesSql.EFFECTIVE_MILES_SQL`,
  `COALESCE(milesOverride, MAX(lastOdometer - startOdometer, 0))`, feeds both `AnalyticsDao` period sums (SQLite's
  two-argument `MAX` is NULL on a missing anchor, so such a shift adds 0, as before); the entity mapper fills
  `SessionRecord.miles` (effective), `machineMiles` (the tracked span) and `milesOverride`; `CsvExporter.sessionMiles`
  feeds `sessions.csv` and the per-year and per-vehicle tax totals. Home, Analytics and the ended-shift HUD inherit
  it. `SessionMilesSqlGuardTest` fails on any `:core:database` source that computes the span outside the twin;
  `SessionMilesCorrectionProjectorTest` proves the sums, the mapper and the HUD reads equal the Kotlin rule and
  count a corrected shift once.
- **Not changed.** The live HUD miles (a correction needs an ended shift), the GPS-axis garage usage and
  `MileageReconciliation`, and the #1108 allocation budgets, which allocate measured legs and keep the machine span.
  A SET below the shift's Σ `realizedMiles` is accepted with a warning in the dialog; the deliveries keep their
  own miles and net.
- **Time tab (retired by #1515).** When a window's delivery miles exceeded its effective shift miles by more than
  0.05 (`TimeEconomics.deliveryMilesExceedTotal`), the empty-miles card withheld its delivery / no-delivery split
  and said why. The card, `TimeEconomics` and its read went with the Time section; Miles and taxes (#1514) owns the
  split next.
- **CSV.** `sessions.csv` miles is the effective figure, with a final `miles_source` column (`tracked` or
  `corrected`); the odometer columns stay the machine anchors.

Room v21→v22 adds only the nullable column (`AnalyticsMigration21to22Test`, instrumented).

**A late-learned end stops the miles at its last evidence (#1708, `PROJECTOR_VERSION` 23→24, no Room change).** A
stale shift (03 § stale shift end) used to keep every mile driven between its last online screen and the late offline
frame. Its `DASH_STOP` now carries `SessionStopPayload.mileageCutoff` (an `OdometerWitness`: the last online screen's
time and odometer total, read at admission and journaled, never a location). Fold rules:

- **The cutoff is the endpoint.** `RecordFolds.measuringOdometer` gives a stop with a cutoff the cutoff's total as its
  measuring reading (so `measureSession` measures to it, never past it) and `foldDashStop` sets `lastOdometer` to it,
  even below a reading the shift's end-time events stamped. A cutoff whose total is null sets `lastOdometer` null: the
  shift's machine miles are unknown, not the late total. A stop with no cutoff (every other end, every historical
  payload) keeps the execution-time `metadata.odometer`, as before.
- **The budget stops at the cutoff too.** An offer outcome logged at the late end is stamped with the late odometer
  and measured before the stop. `LegFolds.measureStop` takes the readings past the cutoff (the rolling anchor minus the
  cutoff) back out of `sessionMeasured`, never below `sessionAllocated`, so a close-out completion folded after the
  stop cannot spend the silence's miles; rows already minted keep theirs. A cutoff with no reading withholds the rest
  of the budget (`LegState.sessionBudgetWithheld`, in `legStateJson`): a later completion folds UNKNOWN (null) miles,
  never the silence's miles and never a fabricated 0.0.
- **An ended shift's endpoint never advances.** `SessionContextFolds.endpointAfter` keeps `lastOdometer` once the
  context has `endedAt` (a stop or an inferred close), for `advance`, both `foldDashStart` arms and the completion fold.
  `measureSession` measures nothing for an ended shift, so a completion folded after the stop can spend only the miles
  measured up to it. One exception: an inferred close (`SessionEndSource.INFERRED`, the projector's guess for a
  crash-orphaned shift) is not confirmed (`endConfirmed`), so that shift's own later `DASH_STOP` still measures and
  sets the endpoint; after a real stop, a repeated stop changes nothing. The context carries `endedAt` through hydration, so the
  rule holds across a batch boundary. Job budgets and delivery rows are untouched; a delivery's pay, miles and net stay
  frozen as minted.
- **Corrections still win.** `milesOverride` is applied over the machine span as before; RESTORE_MACHINE returns the
  cutoff-measured span.

`SessionMileageCutoffProjectorTest` (10 measured miles paged, in one batch and after a rebuild; no growth from a
post-stop event; correction precedence; frozen delivery economics; a historical stop; a missing reading; an end-time
outcome past the cutoff and a close-out completion, with a reading and without; a real stop after an inferred
close).

**A non-summary running total is floored at recorded pay (#1459).** A shift ended without its summary screen
(`early_offline`, or no `DASH_STOP` at all) keeps the app's last running total, which can lag the deliveries
the shift actually recorded. `SessionReportRule.effectiveReported` now takes a REQUIRED `deliveredPay` (the
shift's recorded pay, `SessionReportRule.recordedPayOf`: Σ non-null `realizedPay` over ALL rows with the
session's id, assigned rows included, cash-free, null when nothing is priced) and, on a non-summary end with a
positive running total, returns the recorded pay when `recordedPayAbove(running, delivered)` (more than
`ANALYTICS_MONEY_EPSILON` above, so a float sum of whole cents that ties the total, 0.10 + 0.20 against 0.30,
stays the running total), else the running total. SET still wins, CLEAR is still no report, a summary total
stays authoritative even when lower, and an absent or non-positive running total stays no report (decision
D1: gross already falls back to recorded pay, so only the label would differ). It is applied at read time: no
schema change, no `PROJECTOR_VERSION` bump, and past shifts change, including after a delivery-only change
(a re-price or an assign). `ReportSource.RECORDED_PAY` names the case (session detail: "Recorded pay" with
the context line "Above running total"); a tie stays `IN_DASH_COUNTER`. The SET dialog pre-fills the floored
value, the figure the screen shows.

The SQL mirror needs the shift's recorded pay beside `s`, so every `s`-anchored read joins ONE const,
`SessionReportSql.SESSION_DELIVERY_JOIN_SQL` — alias `d`, one row per session, columns `deliveredPay`,
`cashTip`, `net`, `deliveries` — and both `EFFECTIVE_REPORTED_SQL` and `REPORT_SOURCE_SQL` use one fragment,
`RECORDED_PAY_ABOVE_SQL` (`d.deliveredPay > s.reportedEarnings + 0.005`, the epsilon written out and pinned by
`ReportSourceSqlTest`). A read that maps a session row to the domain carries the recorded pay to
`SessionRecordEntity.toDomain(deliveredPay)` (required): `recentSessions` projects `d.deliveredPay`, the two
`HudShiftDao` reads project it as `recordedPay` (the orphan picker's candidates reuse
`HudShiftDao.endedSessionsBetween`), `sessionDetail` passes `recordedPayOf` over the rows it already reads, and
the CSV export passes `CsvExporter.recordedPayBySession` over ALL deliveries even for a bounded export (a
shift's deliveries can complete outside the window). Per session `eff ≥ COALESCE(delivered, 0)` on a floored
early end, so `overAttributed` is 0 there; gross rises by exactly the `overAttributed` it loses, net and
`unattributed` are unchanged, and the pay-mix identity holds as is. The matrix gains a fourth dimension,
delivered ∈ {no rows, one unpriced row, −5, 0, 20, the 40.14 tie, 60, 0.10 + 0.20} with a 0.30 machine value,
asserted on all three aggregate reads plus `recentSessions` and both `HudShiftDao` reads.

Field basis (#1459, the 2026-10-31 field pull): 12 early-ended shifts, 11 with no running total (unchanged, D1) and 1 with a
running total below its recorded pay; 124 summary shifts, none below their recorded pay.


### Ledger: expenses, fuel fill-ups, cash tips from the HUD (#1333, ADR-0012)
Decided in [ADR-0012](../adr/ADR-0012-dasher-ledger.md); built in #1333 slice 1 (Room v20).

`EXPENSE_LOGGED`, `FUEL_FILLUP`, and `LEDGER_ENTRY_VOIDED` join the user corrections.
`LedgerRepository.logExpense` / `logFuel` / `void` append them through `appendUserEvent`.
`appendUserEvent`, `logExpense`, and `logFuel` return the appended sequence id for a later `void`;
`void` returns Unit.
`CorrectionFolds.foldExpenseLogged` / `foldFuelFillup` / `foldLedgerVoid` produce `ExpenseLoggedFold`,
`FuelFillupFold`, and `LedgerVoidFold` through `FoldOutcome`. The folds carry no session context in
any branch, so bookkeeping cannot mark a session touched and re-upsert its row from hydration.
The projector collects them as `Adjustment` decisions and calls the `LedgerDao` extensions in
`LedgerApply.kt` by primary key in event order inside the batch transaction, following `SessionReportApply.kt`.
All three are dispatched by `RecordFolds.foldBookkeeping`; their odometer stamps never feed mileage measurement.

Room v19 to v20 adds `expense_records` and `fuel_records` by `AutoMigration`, with exported schema
and migration checks. Each row uses its source `eventSequenceId` as primary key and carries nullable
`sessionId` and `voidedAt`. Expenses hold category, amount, and optional note; fuel holds total,
optional gallons, and optional `odometerMiles` from `OdometerRepository.totalMiles(): Double?` (gig.log's
GPS odometer, which runs only while a dash is tracked; null until loaded).
Both carry `occurredAt`. `ExpenseCategorySerializer` encodes payload categories by name and decodes
with `ExpenseCategory.fromStorage`; unknown names in payload JSON or Room fall back to `OTHER`
without losing the expense amount or note. S3b adds `CAR_CARE` (displayed as “Car care”) without a
schema change. `LedgerDao.recentNotes(category, limit)` derives distinct, non-blank notes from
non-voided expenses, ordered by their newest surviving occurrence (then sequence id), surfaced
as `LedgerRepository.recentLabels(category, limit = 6)` (one window-function pass: each note's newest surviving occurrence orders it; blank notes are stored as null by the fold, and `PROJECTOR_VERSION` 17 refolds rows projected before that rule); there is no separate label store. An expense is logged any time; one with no owning dash is unassigned and still shows in the HUD log beside the dash of that day; an entry with no dash on a day with no dash is in the export.

The S3b HUD expense sheet writes Long cents through one cents-to-amount conversion in
`ExpenseActions`. Gas writes `FUEL_FILLUP`, with required positive gallons parsed once at the
action boundary (five integer and three fractional digits) and the current `gpsTotalMiles` as
`odometerMiles`, null until loaded. Other picks write `EXPENSE_LOGGED`; Car care, Supplies and
Other use the existing note for an optional label. `BubbleViewModel.expenseOwner()` is the one owner rule: the active dash, else none. Existing rows keep their saved attribution.
Expense is available in both the active and resting docks, including before the first dash. Undo voids the committed sequence id; all three HUD notices share
one newest-token decision, with a ten-second expense strip and retry after failed undo.
The log queries unassigned rows in the local start day of the displayed dash (active while live,
last dash at rest), using inclusive local midnight and exclusive next midnight; with no dash yet,
it uses today from the injected clock. The day remains anchored across midnight while that dash is
displayed. Merged dashes on the same day share one unassigned window.
`pricePerGallon` is derived at read time, null for null or zero gallons, never stored.

Undo appends `LEDGER_ENTRY_VOIDED(targetEventSequenceId)` and stamps the target's `voidedAt`.
One void per entry: the first wins. A repeat void changes zero rows; like a void of a void or
unknown or forward target, it is a counted skip with a sequence-id-only `WARN`.
Cash tips stay `DELIVERY_ADJUSTMENT` through `CorrectionRepository.adjustDelivery`; undo is a
reversing adjustment with the previous `newCashTip`, or `0.0` when absent; one undo window is open
at a time. Cash targets a delivery of the focused dash; the projector drops cash on null-session rows.
Expenses and fills without an active dash carry a null session; the hub does not render ledger rows yet.
Commit writes at the tap; the 10 second undo window is UI state. An active-drop tip waits for its
row, and is dropped with a `WARN` and a log line to the dasher when the task is unassigned or no row
appears within a bound after the dash ends. ADR-0012 lists four questions open before slice 3,
including how a cash tip interacts with the #1033 re-price guard (`driverAdjustedAt`).

**Daily goal (#1333 S3c, re-based by #1443).** The goal is app earnings only (no cash, no costs),
across every app, for the local day; it does not follow the switcher. The HUD writes
`app_prefs.daily_goal_dollars` through `AppPreferencesRepository`; null means no goal, and the
preference stays set across local calendar days. The old profit goal (`daily_kept_goal_dollars`) is
no longer read and is left in place, so the pill reads "Set goal" once. There is no goal event or new
projection. `TodayEarnings.of` (`:domain`) sums each shift once by session id: the day's ENDED rows
(`HudShiftDao.endedSessionsBetween`, started inside `[dayStart, dayEnd)`) at `ShiftEarnings.rested`,
and every platform region's live session started inside the same bounds at `ShiftEarnings.live`
(its recorded pay from `sessionDetail`, keyed by id); a live id wins over its ended row. The bounds
come from the date `goalDay`'s per-date `flatMapLatest` carries, never a fresh clock read. Accepted
gap: between a shift leaving state and its `DASH_STOP` fold it is neither live nor ended there, so it
briefly adds nothing. `goal_met_mark` stores only the latest `date|earned|goalCents` key; #1443 added
the metric, so an old `date|goalCents` profit mark never suppresses the first earnings celebration.
The sequence runs when earnings cross the goal with the goal sheet closed. While editing, a crossed
goal shows Met without a sequence or mark write. Closing with an already-met goal writes its new key
silently; stepping between crossed values cannot replay the sequence. A later earnings crossing of an
unmarked goal still celebrates once.

**Odometer readings (#1333 S2f).** `ODOMETER_READING` is a bookkeeping event: the typed car reading (whole miles), the vehicle id and `OdometerRepository.totalMiles()` at that moment; `sessionId` is always null. Its `RecordFolds.foldBookkeeping` arm returns an empty `FoldOutcome` with no context, like the ledger events, so a session-attributed reading can never re-upsert a session row (proven by `folds to nothing with a session context present` and the projector case `a session attributed odometer reading upserts no session row`). The GPS odometer stays the mileage source of every fold; a reading never moves it. `MileageReconciliation` (`:domain`, pure) compares the active vehicle's two most recent readings, never a dash: it returns car miles (the readings' difference), tracked miles (per-vehicle dash miles on the GPS axis when covered, otherwise the GPS reading stamps' difference), other miles (car minus tracked, a figure in its own right, never an error) and the span's start time; null with fewer than two readings, when a GPS stamp is missing, when the tracked span is negative (a reset GPS store), when the later reading is below the earlier (a mistyped reading), or, for spans before the first stamped dash or otherwise outside attribution coverage, when another vehicle has a reading inside the span (the legacy per-device fallback; a switch without a reading remains undetected there). A covered span keeps its comparison even when another vehicle has a reading inside it. The sheet's live check keeps its existing withholding rule unchanged. Three review rounds of a dash-bracketing rule (a window around the dash start) each found a new hole, so the dash was dropped from the rule (the dev's ruling named two readings over one span, not a dash); the dock's Odometer block lights in accent at the start of a dash and after one until a reading (`OdometerCue`, behind the `odometer_prompts` pref; the dev replaced the two text links with the lit block on 2026-10-19 because the block sits directly below them), which steers the dasher to read at the start and the end and makes a dash's span the usual pair. No fold, no read-model column, no projector change.

**Odometer capability (#1361).** `VehicleType.odometerSupport` is built in for cars, hybrids, EVs,
motorcycles and scooters or mopeds; it is optional and hidden by default for e-bikes and bicycles.
`Vehicle.odometerShown` is nullable: null follows the type, while the vehicle page's Odometer switch
writes an explicit Boolean through `GarageRepository.setOdometerShown`, independently of the Save draft.
`Vehicle.showsOdometer` is computed without a backing field and is not serialized; the storage version
stays 2, and an absent v2 key decodes to null. `odometerShownFor` is the shared host rule: no readable
active vehicle keeps the odometer shown, including the empty-garage Add vehicle entry point.
The dock block, accent cue, session-start odometer line and resting reading/comparison follow the
active vehicle's choice. The header vehicle chip remains reachable. GPS tracking, fill-up GPS stamps,
`DASH_VEHICLE`, the swap lock, the cue window, readings and reconciliation retain their existing rules.

**Dash vehicles (#1360).** `DASH_VEHICLE` is bookkeeping, never a session row or session advance;
its event `sessionId` and metadata are null, while `DashVehiclePayload` carries the dash id, nullable
saved vehicle id (null means unknown), nullable GPS total and `START`/`SWAP` kind (unknown strings
read as `SWAP`). No Room schema or projector-version change. `DashVehicleRepository` reads durable
event sequences; the app's
`DashVehicleStamper` observes live sessions and the readable active garage vehicle independently of
the state machine. Every dash the app sees gets a `START` stamp. It names the active vehicle only
within `OdometerCue.WINDOW_MS` of the session start; with no active vehicle, or when first seen after
the window, it records an unknown (null) vehicle. A changed non-null active vehicle, including one
chosen after an unknown start, gets `SWAP` plus "This dash: <name>" through the inclusive ten-minute
window measured from the first stamp; after that only "<name> from your next dash", once per live
(session, vehicle) pair. A null active vehicle never produces a swap or notice.
Concurrent live dashes are decided separately. Failures are isolated per emission; only exception
classes reach WARN, stamp kinds reach INFO, ids reach DEBUG, and vehicle names never reach logs.

`DashVehicles.perDash` orders by each dash's first stamp sequence. The latest stamp sequence wins
the vehicle; the first stamp keeps the dash's start time and GPS total, even after a swap or clock
rollback. Each dash owns `[its startGps, the next dash's startGps)`; the last span is open, because
GPS accrues only while online. `milesFor` clips these spans to the reading window and sums only the
requested vehicle's spans. An unknown vehicle still bounds the preceding dash's interval, but
any reading span overlapping its interval is uncovered (`milesFor` returns null). It also returns
null before the first start, for unknown GPS boundaries that could affect the window, or
non-increasing starts (a GPS reset). Reconciliation first retains its
reading-pair and monotonicity checks, then uses attributed miles if available, skipping the
other-vehicle-reading withhold. A null attribution keeps the original computation and withholding
exactly. The start line names the readable active vehicle using the app's display-name rule; its
odometer cue repeats that same line. LIVE/OFFER HUD heads resolve the focused dash's stamped vehicle,
including retired vehicles; an unknown latest stamp shows no vehicle, as for an unstamped dash.
RESTING/LOG do not show it. Nothing is retroactive: frozen economics,
GPS totals and session anchors, the odometer reading flow and `OdometerCue` are unchanged.

**The garage is the vehicle list (#1355).** A `Vehicle` carries a typed `VehicleProfile` (identity, propulsion, wear and fixed-cost overrides, null meaning the type preset) and a `retiredAt` mark. `AppPreferencesRepository.userEconomy` converts the ACTIVE vehicle's profile through `VehicleEconomyInputs.from` and assembles it with shared preferences through `UserEconomy.from`, so switching the active vehicle changes the economy for every read from then on while frozen records keep theirs (§5); with no readable active vehicle it falls back to the preference values. `GarageSeeder` runs once (an `app_state` flag) from the application start: an empty garage gets the wizard's saved car as its first active vehicle; a garage with vehicles has the wizard's identity attached to the active one and never gains a duplicate. The Economy editor writes the active vehicle's profile; a setup re-run writes the vehicle the dasher picks (update the active one, or add a new one that becomes active, #1474). Retiring a vehicle hides it from the switcher and keeps its readings.

**Vehicles as types (#1358).** `VehicleProfile` is sealed by type (gas car by class, hybrid, EV, motorcycle, scooter or moped, e-bike, bicycle). Each type produces the one `VehicleEconomyInputs` (energy per mile from its own consumption and price, wear per mile from part cost over part life, depreciation, fixed costs over annual miles, a travel profile) and `UserEconomy.from(profile, shared)` assembles the economy the evaluator reads, so the evaluator never sees a type; the sedan with defaults is pinned to today's cost per mile to the cent. Presets are estimates in one `VehiclePresets` object. `VehicleStorage` is versioned: a v1 garage is read through a legacy mapping that keeps every typed figure and carries unknown keys as extras, and is rewritten on the first successful write. The current learning source is a Room observation query without vehicle provenance; production still materializes only platform medians. Producing vehicle-specific histories is blocked on the provenance decision and must not relabel historical samples using today's active vehicle. Frozen per-record economics are untouched.

**One owner for every cost figure (#1364).** `UserEconomy` holds the vehicle profile, not copies of its costs:
`UserEconomy()` is a default sedan at default prices, and `vehicleInputs` is always derived from the profile at the
economy's own gas and electricity prices, so there is no no-vehicle cost fallback. Each cost part (`CostPart`: tires,
oil, brakes, fluids, chain, battery, belt, misc, depreciation, insurance, registration) has one rate,
`VehicleEconomyDisclosure.perMile`; the editor's rows read it through `UserEconomy.costPerMile` and
`VehicleEconomyInputs` sums the same rates (wear in a fixed order, so the evaluator's figures are bit-identical to
before). Insurance and registration stay one allocation in the evaluator, so the rows match it to rounding.
`EconomyCostPartsTest` pins both: the rows plus fuel and phone equal `operatingCostPerMile` for every vehicle type,
and every evaluation equals the pre-#1364 formula exactly. Tests build economies from a profile (`TestEconomies` in
`:domain` test fixtures). The legacy settings store reads only the shared keys for `sharedEconomy`.

**The bubble's headline (#1443).** `SessionNet`, `LedgerRepository.sessionNet` and
`BubbleViewModel.sessionNet` are retired: the hero is the displayed shift's earnings, unlabelled,
never changed by tips or costs, and cash tips show apart as `+$X cash` (only the displayed shift's
attributed cash, only when above zero). `ShiftEarnings` (`:domain`) is the figure's one owner: a live
shift shows the larger of `Session.runningEarnings` and its recorded pay; an ended shift its effective
report (`SessionReportRule`: SET wins, a summary total including `$0.00` is authoritative, CLEAR is no
report), else its recorded pay, the same fallback as analytics gross (`COALESCE(effective,
deliveredPay, 0)` in `grossAndUnattributed`, the SQL twin). Recorded pay is
`SessionDetail.recordedPay`: the delivery rows' `realizedPay` (re-priced in place, cash-free,
`OFFER_PAY` rows included), null unless a row is priced, so an unpriced shift shows the em dash
(#1041); `deliveredPay` stays non-null for its accounting readers. `Session.accumulatedDeliveryPay` is
never read (a receipt re-entry can add it twice, #1460). Nothing in the settle gate, `Session`,
`ModeEffects` or any fold changed. A stacked or add-on job's quote reaches the headline at the job's close (its last drop's retire, or the next accept), not drop by drop: its rows land there, about one retire grace after the last drop (#1458, §3 of `03`). #1459:
`rested` takes no max of its own; an early-ended shift's stale running total reaches it already floored at
recorded pay through the effective report (`HudShiftDao.latestSession` and `endedSessionsBetween` carry the
recorded pay to `toDomain`).

`BubbleViewModel.displayedShift` is the one shift every hero and resting input reads. Its identity
(`DisplayedShifts.target`, `:feature:bubble`) is built inside one `flatMapLatest` on the focused
platform (else `lastSession`'s at rest with nothing focused): a region holding a session is live, even
in an end grace while the HUD rests; otherwise `HudShiftDao.latestSession(platform.wire)` (newest by
`startedAt`, open rows included) is accepted only when its platform matches, it has ended, and it did
not end before the region's `lastSessionEndedAt` (the state machine and `DASH_STOP` stamp the same
honest end instant). A rejected or still-loading row shows the em dash with no cash mark and no
cash-entry target, never an older shift. One `sessionDetail(id)` subscription keyed by the displayed
id supplies recorded pay, cash and the live row; each emission is tagged with its id and an id change
emits `(newId, null)` first, so the hero shows a figure or cash only from the displayed id's read. The
target and the shift share with `replayExpirationMillis = 0`: once the bubble stops collecting past the
5 s timeout the cached value is dropped, so a reopened bubble starts unknown and re-derives from the
current region, never replaying a shift the region has moved past. The platform chip, `RestingModel`
(span, deliveries, offers, Earned/hr), the resting top row and the cash-tip sheet's target key off it.
A pending shift (row loading, open or rejected) gives a `RestingModel` of em dashes; "No shift yet" is
first run only (`lastSession` null). `RestingModel` carries anchors, not strings: during an end grace
its Earned/hr span ticks from the live start (the card reads `rememberNow`), fixed once the shift has
ended, and the waiting card's Earned/hr cell shows the em dash rather than disappearing; first run and the odometer cue stay on the cross-platform
`lastSession`. The two shift reads live in `HudShiftDao`/`HudShiftRepository`, a small owner beside
`AnalyticsDao` (no schema change). `AnalyticsRepository` depends on neither `LedgerRepository` nor
`LedgerDao`; expenses and fuel are a separate ledger that never enters the headline or the goal
(2026-10-19 ruling). The deduction preference is removed; its old key remains unread in the existing
DataStore.
`LedgerDao.allExpenses()` / `allFuel()`, surfaced through `LedgerRepository`, read every projection
row ordered by `occurredAt`, including voids. Settings → Export Data writes `expenses.csv`
(`date,time,category,label,amount,dash_id,voided`) and `fuel.csv`
(`date,time,total,gallons,price_per_gallon,tracked_miles,dash_id,voided`) beside `deliveries.csv`,
`sessions.csv`, and `summary.csv` in the same chosen folder. Dates/times use the device’s local
zone; `tracked_miles` is the app's tracked miles at the fill-up (its GPS lifetime total),
not a typed car odometer reading. Labels use the CSV text neutralizer, and dash ids preserve stored attribution (empty when null).
`AnalyticsRepository.buildCsvExport` bounds ledger rows by `occurredAt` in the same `[start, end)` range as earnings.
`summary.csv` appends `expenses_total` and `fuel_total` for non-voided rows; existing figures stay unchanged.

Fuel never changes the economy: no change to `UserEconomy.fuelCostPerMile`, the gas-price preference,
`NetProfit`, or existing `frozen*` columns. Cost per mile between fills is a read-time figure only.
No `PROJECTOR_VERSION` bump: these event types are absent from existing history, so the tables start
empty. A later wipe rebuilds them from `app_events`.

## Per-platform time learning (#254)

Room **18** adds seven nullable evidence columns: delivery `jobOfferCount`, `soleOfferHash`,
`odometerAtArrival`; pickup `odometerAtConfirmation`; offer `orderCount`, `orderCountProven`, `isShop`.
Projector **13** refolds historical payloads to backfill them. Delivery lineage requires a nonempty
list of entirely nonblank offer hashes, deduplicated before count/singleton projection. Pickup
confirmation odometer comes from the closing event metadata; delivery arrival odometer comes from
the structurally identified stamping `DELIVERY_ARRIVED` event's metadata in the fold (#1310).
Empty orders yield null classification/count; any UNKNOWN order type yields null
`isShop`, never proven non-shopping. The domain-owned #882 `OrderChipShape` stamps chip multiplicity
into `orderCount` and permits `orderCountProven == true` only for nonempty orders whose names are
nonblank stores or explicit `(1)` chips; learning requires that proof as well as `orderCount == 1`.
`AnalyticsRecordMappers` preserves the existing frozen mappings.

**#1310 — arrival odometer.** Field evidence in the 2026-10-11 pull showed 258/258 `DELIVERY_ARRIVED`
events stamped with an odometer but 0/266 delivery rows populated. Like the pickup side, the fold now
reads event metadata from the ONE `DELIVERY_ARRIVED` whose `occurredAt == payload.arrivedAt`:
the event emitted on the step that stamped `Task.arrivedAt`. It retains an
`ArrivalReading(arrivedAt, odometer)` by dropoff taskId, even without a measurable leg. A re-arrival
or resume re-sight carries the kept `arrivedAt` and a later `occurredAt`, so it never qualifies,
including after eviction or an unassign purge. A null odometer stays unknown; non-finite readings
are stored as null. Completion stamps `odometerAtArrival` only when the stored reading's
`arrivedAt == completion.arrivedAt` (the second lock against eviction + reinsertion), then consumes
the entry. A dropoff-phase unassign purges it. The map drops the oldest entry at `MAX_PENDING`,
independently from `pendingDropoffLegs`; a missing fact folds null. A blob written before the map
existed decodes with an empty map and keeps its other facts (the codec's field-default rule); a blob
whose entries are not `ArrivalReading` objects (the unshipped review-round shapes) is malformed and
fails closed to an empty `LegState`.
Projector **15** refolds history to backfill qualifying finite readings that survived the bounded
map, supplying the #254 sampler's measured transit distance alongside pickup
`odometerAtConfirmation`. The sampler refuses a row whose accumulated dropoff leg disagrees with
`arrivalOdometer − confirmationOdometer`; zero extra miles can preserve a coherent stamped pair.
The residual is metadata TIMING: the odometer is sampled when the `LogEvent` executes, not when the
observation was reduced, so a delayed effect queue — and recovery replay of an UNFIRED
`DELIVERY_ARRIVED` — can place a later odometer under the original `occurredAt`; because the same
reading then feeds both the leg distance and the arrival odometer, such a row can pass the sampler's
equality. This is a pre-existing property of every edge-stamped odometer, including
`odometerAtConfirmation`; it is not introduced here.
The reducer never reads GPS.

`TimeConstantDao` reads only these read-model tables, selecting numerical/provenance facts. It groups
all delivery/pickup children and linked accepted offers by `(platform, sessionId, jobId)` before
selecting singleton children, and counts exact offer-hash matches within the same job/session/platform.
This avoids fan-out. Its DAO-only repository never decodes events or consults live state/economics.

Eligibility fails closed: known platform, machine session attribution, original pay basis in
DROP_SHARE/RECEIPT_TOTAL/OFFER_PAY/NONE, exactly one job offer, one delivery, one pickup, one linked
accepted offer and one exact match; a proven single non-shop order and no resolved orphan outcome.
Shopping pickup activity also excludes a row. Both machine mileage legs must be finite/nonnegative,
the dropoff leg positive, and pickup confirmation/arrival and dropoff arrival stamps present.
Confirmation and arrival odometers must be finite/nonnegative with a positive difference equal to the
machine dropoff leg within 1e-6 mile. Edited `realizedMiles` and quoted miles are never denominators.
Manual/suspect rows, bundled offers, add-ons, partial stacks, missing arrivals and mixed measurement
spans contribute nothing; the #1108 stack family remains excluded even if only one child has arrived.
Driver pay corrections retain eligibility only through their valid original machine provenance.

The partition anchor is `A = completedAt − realizedMinutes × 60000`. Require
`A ≤ offerDecidedAt ≤ pickupPhaseStartedAt ≤ pickupArrivedAt ≤ pickupConfirmedAt ≤ phaseStartedAt
≤ arrivedAt ≤ completedAt` (1 ms tolerance for numerical partition containment).
Pace is **pickup confirmation → dropoff arrival minutes / machine dropoff miles**. Combined stop
overhead is **pickup arrival → confirmation dwell + dropoff arrival → completion dwell** per order.
All derived values must be finite, transit positive, overhead nonnegative, and the partition must
contain transit plus overhead. Partition minutes include between-job waiting: subtracting dwell
alone would not isolate driving. The two measurements are independent; no seed residual estimates
stop overhead. Applying measured transit pace to the offer's entire distance assumes comparable
travel pace to the store. Store/chain tiers remain #159.

Deduplicate eligible sequence IDs per platform, count **all eligible lifetime history** as `n`, and
select the latest `min(n, 30)` by descending delivery event sequence ID. Each component gets a separate
nearest-rank p50 over that same window (lower middle for even windows). Below 10 samples automatic
values are seeds. Thereafter each component is `seed × 10/(n+10) + median × n/(n+10)`; cumulative `n`,
not window size, controls trust and blending. Corrections can decrease both count and median.

`StrategyRepository` supervises one distinct-snapshot collector with cancellation-preserving retry.
It replaces the whole per-platform DataStore map atomically, removing absent entries and rejecting
partial/nonfinite/invalid tuples. Persisted values are raw medians/counts, never blends or seeds.
Replay, late joins, corrections and restart recompute the same snapshot; during rebuild the available
qualifying rows determine the trust gate. Shop pace and items:units learning retain their own keys.

The seed is the active vehicle's travel profile (`EvaluationConfig.travelSeed`); `TimeConstantSeeds.DEFAULT` is the
car's pair. (#1364 retired the empty per-platform seed map: the vehicle is always present, so it was never read.)
`forPlatform` clears absent learning and resolves each unset raw time field to the seed. Each explicit global override marker independently wins, even at the seed
value; clearing removes only that field's key/marker. Learned tuples live apart from app preferences,
so vehicle reseeding and Reset defaults cannot touch them. The platformless simulation explicitly
resolves Unknown (generic seeds plus global overrides). Evaluation uses effective pace/overhead,
including per-order stack multiplication, shop floors, mixed offers and every accepted pricing
snapshot. Frozen accepted overhead remains authoritative for arrival correction; legacy snapshots
fall back to effective overhead. Historical delivery/offer economics are never repriced by learning.

The Economy settings host and shared editor family remain in `:app`. The new presentation section
receives immutable display data and callbacks; lifecycle-aware collection keeps recommendations,
effective values, eligible counts, default progress and latest-30 disclosures visible under overrides.
Automated build/migration/export-drift checks and two field confirmations are separate completion gates.

### Row-local corrections are pure (#1420)

`DeliveryCorrections` (`:core:data`, `analytics/DeliveryCorrections.kt`) owns the single-row decisions of the three
delivery corrections: `applyPay` (legacy `PAY_ADJUSTMENT`), `applyDelivery` (`DELIVERY_ADJUSTMENT`) and
`applyReceiptReprice` (`DELIVERY_RECEIPT_REPRICE`), and of the receipt match (#1599): `applyReceiptShare`,
`clearEstimate` and `restoreBeforeMatch`, and of the tie answer (#1606): `applyOfferEstimate`, each a `row.copy` of the
money columns it names. The re-price's driver-owned
guard refuses `MANUAL`, `USER_CORRECTED`, `RECEIPT_MATCHED` and any `driverAdjustedAt`. Each takes the row the projector already read and returns
`CorrectionOutcome.Write(row, followUps)` or, for a re-price only, `Skip(DriverOwned | AlreadyPriced)`. Pay and delivery
always write (a note-only edit writes an identical row; `adjustmentSkips` depends on it). Follow-ups are the two WARN
notices (#653 suspect-receipt pay/tip block, F3 sessionless cash) and `SweepStoreIfUnreferenced(priorKey)`, which the
projector runs AFTER the upsert (#906: before it, the row still references the old key). The projector keeps the DAO
reads, the missing-row skips, every log line byte-identical, the upsert and the transaction; corrections that touch other
rows (session assignment, offer reconciliation, store-rename resolution) stay orchestrated there. The functions take the
Room entity, not the domain `DeliveryRecord`, which lacks the frozen cost per mile, original pay basis, driver-adjusted
time, store pin and re-price time. Both driver pay corrections read one private predicate, `payTipLocked`
(`originalPayBasis == SUSPECT_FULL_RECEIPT`), for the #653 block; see the #1428 section below.

### Shift timeline (#1516, Room v23, projector 18)

- **Columns.** `offer_records.offerScope` (`ParsedOffer.effectiveScope.name`, so a payload from before the scope field
  records its scope from the quote basis) and `offer_records.quoteBasis` (`ParsedOffer.quoteBasis.name`);
  `delivery_records.jobOfferHashes` and `pickup_records.jobOfferHashes`, the job's distinct, blank-free
  `DeliveryPayload` / `PickupPayload` (`PICKUP_CONFIRMED`) `jobOfferHashes` as a JSON string array (`StringListColumn`,
  the `payoutStoreForms` encoding), null when none and on MANUAL rows. All four are nullable; the `PROJECTOR_VERSION` 17 to 18 refold fills them from the log, and corrections never touch them.
- **Reads.** `AnalyticsDao.offersForSession` (every outcome, no `outcomeResolved` filter, by `decidedAt` then
  `eventSequenceId`), `pickupsForSession`, and the existing `deliveriesForSession`, mapped by
  `ShiftTimelineRepository` onto the `:domain` inputs `TimelineOffer` / `TimelinePickup` / `TimelineDelivery`.
- **Fold.** `domain.analytics.timeline.ShiftTimeline.fold(offers, pickups, deliveries, running)` is the timeline's one
  owner. An accepted offer joins the job whose delivery or pickup rows name its hash (a delivery's full set, else
  `soleOfferHash` on a pre-18 row) when exactly one job does; else its `linkedJobId`, unless the hash names other
  jobs; else it is a card of its own. The pickup hashes join a live job before its first delivery, before store
  resolution stamps `linkedJobId`. No time or store inference. A card with an offer is keyed `offer:<first accepted
  offer's seq>` from accept to delivery; a job with no joined offer is `job:<jobId>`. A job card carries its first offer (`OfferLine`, absent when
  the job has no offer or only add-on quotes), its later accepts as `AddOnLine.Incremental` (INCREMENTAL quote),
  `NewTotal` (TOTAL-basis add-on) or `Offered` (scope and basis not recorded), one `DeliveryLine` per drop with a
  `PaySource` (`PaySource.of(payBasis, pay, jobDeliveries)`: `DROP_SHARE` is RECEIPT on a sole drop and
  RECEIPT_SPLIT on a job of two or more; `RECEIPT_MATCHED` is MATCHED_BY_YOU, "Matched by you", #1599), the paid total without cash, cash tips apart, a state (NORMAL, or
  ACCEPTED_NO_DELIVERY_YET while the shift runs, else NO_DELIVERY) and the sheet's milestones (accepted, at store,
  picked up, at customer, delivered) from the offer, pickup and delivery rows (missing ones absent). Cards sort by first offer, a card with no offer by its first delivery;
  every maximal stretch of declined, expired and not-taken (#1119 S2) offers between cards is one `PassedRun` with
  separate counts, each passed offer carrying its `ambiguousJobIds`. Ties
  fall to the event sequence id. The model has no estimate, score, rate or minutes field.
- **Page (PR 2).** `SessionDetailScreen` / `SessionDetailViewModel` are the shift page: `sessionDetail`, the timeline
  (folded as running while `endedAt` is null) and `RecordsStatus` in one `SessionDetailUiState`, with Retry.
  `ShiftPageModel.kt` owns the page's pure pieces: `MoneyCheck` (only when `ReportSource.independent`, i.e.
  DASH_SUMMARY or DRIVER_SET; RECORDED_PAY, IN_DASH_COUNTER and NONE get no check; half-cent tolerance through
  `ANALYTICS_MONEY_EPSILON`), `ShiftMoney` (Earned = `ShiftEarnings.rested` + cash; Est. Profit = Σ frozen delivery
  net + unattributed pay + cash, Recap's sum) and `RowLanding` (a `row` route argument `offer:<seq>` lands on the card
  that holds that accepted offer and opens its sheet, or opens the run that holds that passed offer and scrolls to its
  thin row, keyed `offer:<seq>` too). The old drill-down's per-delivery rows went with it, including their mileage
  allocation, re-price and "assigned by you" disclosures; the sheet's "Fix this delivery" opens the same
  `AdjustDeliveryDialog`, which keeps the unassign undo.

### Shift checks and the missed-delivery repair (#1517, Room v24, projector 19)

- **Columns.** `offer_records.unassignedAt` and `delivery_records.sourceOfferSeq`, both nullable (`AutoMigration(23, 24)`,
  `AnalyticsMigration23to24Test`); the `PROJECTOR_VERSION` 18 to 19 refold fills them from the log.
- **Unassign stamp.** `TASK_UNASSIGNED` still folds into leg state, and its arm also emits `OfferUnassignFold`
  (`OfferRepairFolds.unassign`: the event's session, its distinct non-blank `jobOfferHashes`, `unassignedAt`, its own
  sequence id). `OfferRepairApply.applyOfferUnassign` runs in the batch transaction in event order and sets
  `unassignedAt` on the shift's `OFFER_ACCEPTED` rows with those hashes, sequenced before the unassign and not yet
  stamped (the first unassign of a job wins). The `outcome` column is never rewritten. No context carries offers, so
  nothing is mirrored. An unassign that names no row is a no-op, not a skip.
- **Missed delivery from an offer.** `ManualDeliveryPayload.fromOfferEventSequenceId` (optional, default null) makes
  `foldManualDelivery` emit `ManualSourceLinkFold` beside its MANUAL row. `applyManualSourceLink` stores the offer's
  PK on the delivery row (`setDeliverySourceOffer`) and never touches the offer row (`stampOfferLink`'s claim guard
  would refuse an offer already linked to a job with no delivery). It refuses, as a counted skip with a WARN of ids
  only, keeping the delivery row without the link: a missing offer or delivery row, an offer not accepted, resolved
  (`outcomeResolved`), unassigned (`unassignedAt`), of another session, already named by a delivery's hash (the
  timeline's rule, `TimelineDelivery.offerHashes`), or already the source of another missed delivery (a duplicate).
  The evidence is the session's delivery rows sequenced before this one; `linkedJobId` is not read, because store
  resolution stamps it after the batch's corrections and the refold would decide differently.
- **Timeline.** `TimelineOffer` carries `outcomeResolved` and `unassignedAt`, `TimelineDelivery` carries
  `sourceOfferSeq`. A delivery whose source is an accepted offer of the shift joins that offer's card: the job the
  offer joined by hash or `linkedJobId`, else the delivery's own `manual:<seq>` job, which the offer then joins. A
  card's `openOffers` are its accepted offers with neither stamp. A card with no delivery is NO_DELIVERY (or
  ACCEPTED_NO_DELIVERY_YET while running) while any offer is open; else UNASSIGNED ("Unassigned 5:12", from the first
  `unassignedAt`, or no time for a Tier-1 inferred resolution) or MARKED_UNASSIGNED ("You marked it unassigned", an
  attestation).
- **One owner.** `domain.analytics.checks.ShiftChecks.of(session, timeline, moneyCheck)`: an ended shift raises
  `NoDelivery(offerSeq)` for each open offer on a card with no delivery, `MoreAcceptsThanDeliveries(jobId, accepted,
  delivered)` for a card with deliveries and more open offers than deliveries (one group; the app never picks which
  offer was lost), and `MoneyDiffers(higher, amount)` from `MoneyCheck` (moved to `:domain` with
  `SessionDetail.reportSource()` / `effectiveReport()`). #1119 S2 adds `OfferNotMatched(jobId, offerSeqs)`: one per job
  a tie at its store left unmatched, from every passed offer carrying that job in `ambiguousJobIds` (a demoted,
  inferred decline included), in first-seen order with the sequence ids sorted; none for a job the dasher answered
  (#1606). #1599 adds `ReceiptNotMatched(evidenceId,
  totalCents, firstSeenAt)`: one per OPEN saved receipt (`ShiftReceipts`), after the tie checks and before the money
  check, also when the totals agree. A running shift raises none. The shift page computes it from its
  own detail and timeline (`SessionDetailUiState.checks`); `ShiftChecksRepository.checks(sessionId)` is the read for
  other screens.
- **Page.** Under the money check, one line for the offers with no delivery ("1 accepted offer has no delivery
  recorded"), one per group ("1 job has 2 accepted offers and 1 delivery") and one per tie ("1 job could be from 2
  offers", #1119 S2; a link lands after the other two kinds and opens its answer sheet, #1606), then one row per unmatched receipt
  ("Receipt $20.50 · 2:14 PM · not matched", #1599) with a Match button that opens "Which deliveries did this receipt
  pay for?" (`ReceiptMatchSheet`); its link, `match:<evidenceId>`, lands last and opens the sheet. The sheet lists
  every delivery of the shift with the suggestion ticked and marked Suggested, a locked delivery disabled with its
  reason, and the preview (each row's new pay or "Estimate removed", "Delivery pay $A to $B", the independent total);
  Confirm writes `RECEIPT_MATCHED`, and nothing else on the sheet writes. It is the one sheet that shows estimates.
  The tie check's Choose button and link open the sheet that answers it (#1606, "Tie answers" above). A NO_DELIVERY card opens "What happened
  to this offer?" (`OfferQuestionSheet`) for its first open offer: "It was unassigned" writes `OFFER_OUTCOME_CORRECTION`;
  "Add a missed delivery" opens `AddMissedDeliveryDialog` prefilled with the offer's store and pay and writes
  `MANUAL_DELIVERY` at the offer's decision time naming it; Close leaves it open. A group shows its line and no sheet.
  The Money tab's orphan dialog (`OrphanOfferAttestDialog`) and its hub read are gone; Home's review row read
  `orphanOfferGroups` until #1521 replaced it with the shift-to-check row, and Tier 1 (`JobAcceptMismatchResolver`) is
  unchanged.
- **Removing a hand-added delivery.** `MANUAL_DELIVERY_REMOVED` (`ManualDeliveryRemovedPayload`: the MANUAL row's
  sequence id, its shift, an optional note; dispatched by `RecordFolds.foldBookkeeping`, so it measures no odometer and advances no
  liveness) is the ledger void's twin for a delivery. The pure fold (`OfferRepairFolds.removeManual`) lowers the shift's
  `deliveries` and removes `manual:<seq>` from its delivered-job set (so `jobsCompleted` follows) only when the context
  is the payload's shift and still holds that job, and returns no context otherwise. The counts move in the context,
  not as a relative SQL bump like `DELIVERY_SESSION_ASSIGN`'s: a hydrated context reads the set from the rows, so an
  in-batch context upserted after a relative bump would have kept the removed job in `jobsCompleted`, and a refold
  would differ. `ManualDeliveryRemoveApply.applyManualDeliveryRemove` then deletes the row (its `sourceOfferSeq` goes
  with it, so the offer's NoDelivery check returns) and the projector sweeps a store key only that row held. Refused,
  as a counted skip with a WARN of ids only: a missing or already removed row (the first removal wins), a row that is
  not MANUAL (`originalPayBasis`), or a row of another shift. Every DB-loaded context is built by the projector's one
  `hydrate(row)`, the inferred close of an open shift included: that path once built a bare row context with empty
  delivered and receipted job sets and no last-drop odometer or frozen offer cost basis, so a fold after it in the same
  batch (this removal, a late completion's #653/#691 guards, a manual delivery's frozen basis) and the shift's written
  `jobsCompleted` depended on where the page boundary fell. The Fix dialog (`AdjustDeliveryDialog`) shows "Remove this
  delivery" only for a MANUAL row, behind the confirm "Remove this delivery? Its pay leaves this shift."
- **Undo of "It was unassigned".** A MARKED_UNASSIGNED card carries `markedOfferSeqs` and an Undo that writes
  `OFFER_OUTCOME_CORRECTION` with no resolution, the documented undo shape; the offer is open again and its check
  returns.

### Offer pool outcomes (#1119 S2, Room v26)

- **`OFFER_NOT_TAKEN`.** The offer pool (`03-state-machine.md`, "Offer outcomes and the offer pool") records it at the
  shift end for every offer still waiting for work at its store, and for a card still on screen. It decodes
  `OfferPayload` and folds through `foldOffer` as an offer row like the other three outcomes; on the session row it
  counts in `offersTimeout` ("offered, neither accepted nor declined"), so `offersReceived` (the sum) counts it and no
  session column was needed. `OfferOutcome.NOT_TAKEN` is its typed form; the timeline counts it in a `PassedRun` as
  `notTaken` (the page's "Not taken" row and "N offers not taken" run line). `OFFER_TIMEOUT` stays for history; nothing
  emits it after S2.
- **Payload fields.** `OfferPayload.offerInstanceId` (the presentation, one outcome per instance), `linkedJobId` (the job
  a pool link minted or joined), `ambiguousJobIds` (the jobs it tied on) and `declineEvidence` (`SHEET_WINDOW` on a
  demoted entry's inferred decline); `OfferReceivedPayload.offerInstanceId`. All additive with defaults.
- **Column.** `offer_records.ambiguousJobIds`, nullable, a `StringListColumn` JSON array (null when empty;
  `AutoMigration(25, 26)`, `AnalyticsMigration25to26Test`), read back into `TimelineOffer.ambiguousJobIds`. **No refold:**
  `PROJECTOR_VERSION` stays 19, because `OFFER_NOT_TAKEN` and the tie list cannot exist in folded history, so null is
  right for every historical row. `declineEvidence` has no column.
- **Live count.** A pooled offer has no outcome event until it links or the shift ends, so the HUD's received count
  is `liveOffersReceived(record, region)` (`:domain`): the folded `offersReceived` plus the shift's pool entries. One
  owner; the resting card and the waiting card read it.
- **Stated cost.** The step that installs S2 starts fresh (`AppState.stateSchema`), so a live shift's `DASH_START`
  folds as an open shift until the projector's inferred close.

### Unread offer pay folds unscored (#1733, projector 20)

- An offer whose parsed pay is null folds with null `score`, `estNetPay`, `estDollarsPerHour` and `estDollarsPerMile`
  and an UNKNOWN quality / NOTHING action; a pay-independent verdict (shopping off, protect, a blocked store) stands.
  `estTimeMinutes`, `estOperatingCostPerMile` and the fuel/non-fuel split still record, since none of them reads pay.
- The fold reads the stored evaluation through the payload's parsed pay (`OfferEvaluation.scoredFor`,
  `withVerdictFor`), not only through `payKnown`: an evaluation recorded before the field existed decodes as pay known
  and carries the `$0` score. The `PROJECTOR_VERSION` 19 to 20 refold rewrites those rows from the log. No schema change.

### The legacy pay correction honours the suspect-receipt block (#1428, projector 21)

- `PAY_ADJUSTMENT` is no longer written, but older logs may hold it. Before #1428 it re-priced a
  `SUSPECT_FULL_RECEIPT` row, putting back money its siblings' receipt shares already counted. `applyPay` now asks
  the same `payTipLocked` predicate as `applyDelivery`: on a locked row it writes the row back unchanged with no
  `driverAdjustedAt` stamp, and the projector logs one WARN with the row id (`PAY_ADJUSTMENT: pay edit blocked on
  SUSPECT_FULL_RECEIPT row %d`). An unlocked row re-prices as before.
- The `PROJECTOR_VERSION` 20 to 21 refold applies the block to history; that is the only path by which it reaches an
  already-folded legacy event, since the app writes no new ones. No schema change. Precedented side effect: the refold
  re-stamps `CURRENT_FALLBACK` rows against today's economy.

### Store search (#1540)

- **The all-shifts read.** `StoreSearchDao` (its own DAO; `AnalyticsDao` is near the size limit) reads names and ids
  only: `(eventSequenceId, sessionId, merchantName)` of every offer and `(eventSequenceId, sessionId, storeName)` of
  every delivery that has a shift and a recorded name. A row with no shift is out of scope (it has no shift page).
  `StoreSearchRepository.matchingShifts(query)` filters those rows in Kotlin with `domain.analytics.search.StoreQuery`
  (lowercased with `Locale.ROOT`, whitespace runs collapsed, trimmed; a substring of the name, never
  `StoreKeys.normalizedChain`) and joins the matched ids to `RecapRepository.allShifts()`, newest first. Filtering
  runs over every row before any page is taken, so a match in an old shift is found.
- **A page.** `results(shifts, query)` reads the page's offers, pickups and deliveries in three batched flows
  (`sessionId IN (:ids)`), groups them by shift, folds each with `ShiftTimeline.fold` (running while the shift has no
  end) and keeps the matching rows with `TimelineSearch.filter`: a `JobCard` whole when any of its accepted offers
  (add-ons included) or deliveries matched, and from a `PassedRun` only the matching `PassedOffer`s, each alone and
  keyed `offer:<seq>` like its thin row. Resolved offers count. One `ShiftMatches` per shift, so two shifts on one
  date, and two apps, never share a group. The Search screen (`SearchViewModel`) folds 10 matched shifts per page; the
  query and the page count live in its `SavedStateHandle`, and `WhileSubscribed` keeps the last results, so a return
  from a result never blanks the list.
- **This shift.** The shift page needs no new SQL: `ShiftTimelineRepository.read(sessionId, running)` returns the fold
  with the offers and deliveries it came from (`ShiftTimelineRead`), and `SessionDetailUiState` carries them so the
  page filters its own timeline with the same `TimelineSearch`.
- **Logs.** The query is a merchant name and is still never written to an INFO or higher line; the one log is the
  failed read's WARN with the exception class only (`SearchViewModelTest` plants a recording tree to prove it).

### Records status (#1512)

Every look-back screen reads one value, `RecordsStatus` (`:domain`): REBUILDING, UPDATING or UP_TO_DATE. Its one
owner is `RecordsStatusRepository` (`:core:data`), which combines three flows through the pure `RecordsStatus.of`:
the projector's in-memory `AnalyticsProjector.rebuilding` flag, `AnalyticsRepository.projectionWatermark` and
`AppEventDao.maxSequenceId()`. The flag wins; a watermark below the latest event id (or none yet, over a non-empty log)
is UPDATING; anything else is UP_TO_DATE.

No stored value can show a rebuild: the version wipe writes the new `projectorVersion` and watermark 0 in the same
transaction that deletes the tables, so after it the store looks like a first backfill. Hence the in-memory flag. Only
the projector writes it: `rebuildIfVersionChanged` sets it just before the wipe, and the caller (`start`'s first pass
or `catchUp`) clears it once a drain after the wipe completes, or when the projector is cancelled (`start`'s
supervision loop clears it on cancellation too, so a stop during the backoff after a failed refold clears it). A refold that
throws leaves it set: the supervised retry finds the version already current and would not set it again, so the
partial records stay held back until the retry's drain completes. A process death mid-refold loses the flag (it is
in memory); the next launch reads the partial records as UPDATING until the drain catches up.

Recap, its day page, the Playbook and the screens below it (By weekday, Stores) carry the status in their UI state
(`records`) beside `failed`. While
REBUILDING they hold back totals, comparisons and correction actions: Recap keeps only its period bar and an open
assign dialog is hidden. One rule decides both, `AnalyticsUiState.figuresShown()` (loaded, not failed, not
REBUILDING), and Recap joins the status after its reads' `catch`, so a failed read keeps the real status rather than a default UP_TO_DATE.
UPDATING shows one "Updating records" line under the title bar, but only once the status has stayed UPDATING for
`RECORDS_UPDATING_LINE_DELAY_MS` (2 s, a `LaunchedEffect` delay on the composition's clock), so an ordinary fold's
brief lag never shifts the content; the status itself stays immediate. A failed read (a `catch` on the state flow,
with `CancellationException` rethrown) shows the designsystem `CouldNotLoad` pattern, whose Retry bumps a
ViewModel-owned attempt counter that re-subscribes every read. Before the first read they show
`AppPlaceholder` blocks shaped like their figures (pulsing on the frame clock, still under reduced motion, read once
as "Loading"). Home (#1448) shows placeholders for the whole screen until the setup flag is read; then each card loads
and fails on its own, apart from the live state, so a failed read never holds back the status pill, the setup gate, the
end-shift button or the recognition cards. The week card has its own placeholder, records status and failure (#1521).
The Today card's reads (today's economics, the heatmap) ride `DashboardViewModel.retryToday`'s attempt counter, and
`DashboardUiState.todayRead` (`HomeRecordsRead`) and `todayRecords` decide its placeholder, Couldn't load, Rebuilding or
the card; the Updating line under the title bar follows `todayRecords`. A day with nothing recorded (no delivery, no
online time, no pay) says so in place of its figure; Today keeps its figures while a shift is live. Every read Home joins is held
behind a default and contained in its owner, so `uiState` never waits on a record read or ends. The records status is
one of each card's reads: a status that cannot be read fails both cards (Couldn't load and Retry), never a guess at
UP_TO_DATE. The end-shift candidates are the shifts the state knows, at once; a failed shift-activity read leaves them
without `lastActivityAt`. A failed plan read is no plan. Each failure logs one WARN naming the read and the exception
class only.

## Database safety posture (`:core:database`)

**Data-safety posture (#690):
no `fallbackToDestructiveMigration`.** `app_events` is the analytics source of truth (the
read-model tables are a rebuildable projection of it), so an upgrade that Room has no path for must
**fail loud** (`IllegalStateException`) rather than silently DROP-and-recreate the log — the dev
backs up + resolves instead of losing history. The supported upgrade base is **v8+**: on-disk
versions below v8, and downgrades (on-disk newer than the code), are an **intentional loud crash at
startup**, each preceded by a fresh pre-crash snapshot. `DatabaseModule` **eagerly opens** the DB
at injection time (`openHelper.writableDatabase`) so the failure is a deterministic startup crash,
not a lazy first-query one that the projector/recovery supervision would swallow; just before the
open it takes a pre-open file snapshot (`DatabaseBackup`, WAL-aware version read, dedup-marked,
version-prefixed dirs, last 2, failure-tolerant) whenever the on-disk version ≠ the code version. Schema version is one SSOT const
(`GigLogDatabase.VERSION`). **Release checklist when changing the schema: bump
`GigLogDatabase.VERSION` → regenerate the exported schema JSON (`exportSchema`) → add the
`AutoMigration` (or a manual `Migration`) covering the new edge → add its `MigrationTestHelper`
case** (`core/database/src/androidTest`). Two **real gates** enforce this: the CI
`Schemas committed (Room export drift)` step fails if the build regenerated an uncommitted schema
JSON, and `SchemaVersionGuardTest` (unit) source-scans the `@Database` migration edges (it's BINARY
retention) to prove they chain v8 → `VERSION` with no gap — the forgotten-`AutoMigration` class the
retired fallback used to mask. Migration-*correctness* tests are instrumented (`connectedAndroidTest`)
and do NOT gate the unit-only PR CI.
**The on-phone wipe is not a migration path (#1579).** Settings > Data & privacy > Delete everything on this phone
removes the database (with its WAL/SHM sidecars and the `db-backups/` snapshots) only as an explicit, confirmed act of
the dasher, through Android's own Clear storage (`PhoneWipe`, `docs/architecture/01-sensor-pipelines.md`); nothing
in the open or upgrade path ever deletes it.
