# Desk-validation playbook

**Purpose.** Resolve as many [`CHECKLIST.md`](CHECKLIST.md) items as possible from a
post-dash data pull alone (each item is a file under `checklist/open/`; record findings there and
in a new `sessions/` entry) — no dev eyes needed while driving. Run these checks against
the pull under `~/dashbuddy/logs/YYYY/MM/DD/`: the Room DB (`sqlite3` on the pulled db —
remember the WAL sidecar), `app.log` (DEBUG firehose), `shareable.log` (INFO+ only), and
the capture envelope tree.

Classification of the current 0/2–1/2 items (audit 2026-07-12):
**fully desk-resolvable:** #749, #660p2, #688B, #630, #736, #752, #733, #501 (items 1-2
and 3), #159, #691-mechanism. **desk-partial** (data half here; UI half needs dev eyes):
#588, #315 H5, #438 B3/B4/B5, #688A, #693, #701-positive. **dev-eyes only:** #722
(bubble gas control has no durable trace — pure UI/DataStore surface).

> `app.log` matters: some decision logs are DEBUG by design (reducer steps). Pull it,
> not just the exported bug report.

> **SSOT caution:** the item list above is a dated snapshot ([`CHECKLIST.md`](CHECKLIST.md) indexes the
> live SSOT, one file per item under `checklist/`), and the grep strings below are literal copies of log messages verified
> against the code on 2026-07-12. A later rename of a log string breaks its grep
> *silently* — if a grep returns nothing where a hit was plausible, verify the string
> against the code before reading "no hits" as "invariant held".

## Pull the logs (#1236)

**Firehose rotations moved:** the device path is now `files/logs/app_log_rotated_*.log`.
`files/app.log` and `files/shareable.log` stay where they were. `LogRepository` also moves legacy
root rotations into `logs/` on every initialization until none remain; failed moves attempt deletion.
Android backup excludes these logs; pull them explicitly for desk validation. With `D` set to the dated pull directory and the device
selected through `ANDROID_SERIAL` when needed. `PKG` is the build on the phone: the sideloaded debug build is
`cloud.trotter.log.gig.debug` (only a debuggable build answers `run-as`); a Play build is `cloud.trotter.log.gig`.

```bash
PKG=cloud.trotter.log.gig.debug
mkdir -p "$D/logs"
adb pull /sdcard/Android/data/$PKG/files/app.log "$D/app.log"
adb pull /sdcard/Android/data/$PKG/files/shareable.log "$D/shareable.log"
adb pull /sdcard/Android/data/$PKG/files/logs/. "$D/logs/"
# Optional: the single previous shareable log, if it has rotated.
adb pull /sdcard/Android/data/$PKG/files/shareable.log.1 "$D/shareable.log.1"
```

`logs/` only exists on the device once rotations have been written or moved. If external storage was unavailable,
the same relative paths are under internal `files/` (read them with `adb shell run-as $PKG`).

## Step 0 — identify the build

**Do this first.** Every other reading in this playbook is a reading *of a specific build*, and
until PR #1066 the build had to be inferred (the 2026-09-05 pull inferred a pre-#1044 build from the
ABSENCE of log lines, because `:app:installDebug` reported the same `versionName=0.230.0` for two
different commits).

```bash
# the startup line — one per process, in app.log AND shareable.log (INFO, tag `App`)
grep -h -m1 -E 'gig.log .* starting' "$D"/app.log "$D"/logs/app_log_rotated_*.log "$D"/shareable.log

# or off ANY periodic summary line — the build id leads it
grep -h -o -m1 'app=[^ ]*' "$D"/*.log "$D"/logs/*.log
```

Both render `<semver>+<8-hex sha>` with `.dirty` appended when the tree had uncommitted changes.
The sha names the commit — resolve it:

```bash
git log -1 <sha>
git log --oneline <sha>..master   # what the phone was MISSING
```

A `nogit` sha or a `.dirty` suffix means the build is not reproducible from a commit; treat any
finding against it as provisional.

## SQL checks

```sql
-- #749  same-customer double-order job closes; next offer is its OWN job
SELECT eventSequenceId, jobId, taskId, storeName, payBasis, realizedPay
FROM delivery_records ORDER BY eventSequenceId;
-- expect: one drop per customer for the double job; the NEXT offer's rows carry a DIFFERENT jobId;
-- no unattributed spike for that stretch (see the #701 query).
-- also: grep '#749 coverage arm closed' app.log   (DEBUG, tag StateMachine — jobId + counts)

-- #660p2  orphan delivery categorized into its real dash
SELECT eventSequenceId, sessionId, sessionAssigned, netProfit, realizedPay, payBasis
FROM delivery_records WHERE sessionAssigned = 1;
-- expect: sessionId now non-null = the picked dash; frozen economics unchanged vs pre-assign.
-- guard rejections: grep 'DELIVERY_SESSION_ASSIGN' shareable.log  (WARN = a skip; INFO = the append)

-- #688B  per-leg mileage + the ONE-SIDED Σ invariant
SELECT jobId, taskId, milesToStore, milesToDropoff, realizedMiles
FROM delivery_records WHERE sessionId = :sid;
SELECT (SELECT SUM(realizedMiles) FROM delivery_records WHERE sessionId = s.sessionId) AS drop_miles,
       (s.lastOdometer - s.startOdometer) AS span
FROM session_records s WHERE sessionId = :sid;
-- expect: stacked drops each nonzero (not one lump + 0.0); drop_miles <= span ALWAYS
-- (undershoot expected; exceed = the mixed-basis double-count, a #688 Fix-1 regression).
-- one-time refold on first post-install launch: grep 'projector version' shareable.log

-- #1598 per-receipt reconciliation (each saved receipt vs the pay it placed)
-- Placement is read from the log by evidence id, not from delivery_records. A driver edit (USER_CORRECTED,
-- RECEIPT_MATCHED) rewrites the row but not what the receipt placed, so an edited row neither drops out of the sum
-- nor reads as a break. Per drop: the latest re-price naming the receipt, else its FIRST completion naming it that
-- carries money; a later completion of the same drop (null totalPay, no receipt) is never a placement.
WITH named AS (
  SELECT e.sequenceId, e.eventType,
         json_extract(e.eventPayload, '$.receiptEvidenceId') AS evidenceId,
         json_extract(e.eventPayload, '$.jobId') AS jobId,
         json_extract(e.eventPayload, '$.taskId') AS taskId,
         COALESCE(json_extract(e.eventPayload, '$.dropRealizedPay'),
                  json_extract(e.eventPayload, '$.totalPay')) AS pay
  FROM app_events e
  WHERE e.eventType IN ('DELIVERY_COMPLETED', 'DELIVERY_RECEIPT_REPRICE')
),
placed AS (
  SELECT evidenceId, jobId, taskId, pay, sequenceId,
         ROW_NUMBER() OVER (PARTITION BY evidenceId, taskId
           ORDER BY eventType = 'DELIVERY_RECEIPT_REPRICE' DESC,
                    CASE WHEN eventType = 'DELIVERY_RECEIPT_REPRICE' THEN -sequenceId ELSE sequenceId END) AS rn
  FROM named WHERE evidenceId IS NOT NULL AND pay IS NOT NULL
),
-- the receipt that pays each drop NOW: the one whose placement is latest in the log; any earlier one is superseded
latest AS (
  SELECT jobId, taskId, evidenceId,
         ROW_NUMBER() OVER (PARTITION BY jobId, taskId ORDER BY sequenceId DESC) AS rk
  FROM placed WHERE rn = 1
)
SELECT r.evidenceId, r.jobId, r.scope, r.proofGap, r.totalCents,
       COUNT(p.taskId) AS drops,
       ROUND(COALESCE(SUM(p.pay), 0) * 100) AS placedCents,
       SUM(l.evidenceId IS NOT NULL AND l.evidenceId <> r.evidenceId) AS supersededDrops,
       ROUND(SUM(CASE WHEN l.evidenceId = r.evidenceId AND d.driverAdjustedAt IS NULL
                      THEN d.realizedPay END) * 100) AS machineRowCents,
       SUM(l.evidenceId = r.evidenceId AND d.driverAdjustedAt IS NOT NULL) AS driverOwnedRows
FROM receipt_records r
LEFT JOIN placed p ON p.evidenceId = r.evidenceId AND p.rn = 1
LEFT JOIN latest l ON l.jobId = p.jobId AND l.taskId = p.taskId AND l.rk = 1
LEFT JOIN delivery_records d ON d.jobId = p.jobId AND d.taskId = p.taskId
WHERE r.sessionId = :sid GROUP BY r.evidenceId ORDER BY r.firstSeenAt;
-- expect: PROVEN_SINGLE → drops = 1 and placedCents = totalCents (placedCents is what this receipt placed when it
-- was read, kept per receipt for the record). Only the drop's latest paying receipt is compared with the row today:
-- there machineRowCents = placedCents unless the row is driver-owned (driverOwnedRows = 1: the dasher's own figure,
-- not a break). supersededDrops = 1 means a later receipt of the same drop re-priced it (a collapsed read, then a new
-- expanded episode); machineRowCents is then null for this one, and the later receipt carries the comparison.
-- UNPROVEN → drops = 0 and placedCents = 0; whatever its job's rows hold came from a match or a whole-job settlement
-- (#1599/#1601), which the matched-receipts query below reconciles from receipt_match_rows, so a later driver edit
-- cannot skew that either.
-- Not a break: a drop the machine never saw arrive, whose shift ended inside the retire grace, keeps its first
-- pricing (#1084); a proven receipt that expanded after its job closed, with an offer shown in between, keeps the
-- collapsed total (#1598). Both read placedCents below the expanded total. Gap counts: GROUP BY proofGap.
-- grep '#1598 receipt' app.log → evidence, placement and late-frame lines (DEBUG).

-- #1599 matched receipts (each active match against its receipt)
SELECT m.commandId, m.evidenceId, r.totalCents,
       SUM(CASE WHEN m.role = 'COVERED' THEN m.newPayCents END) AS coveredCents,
       SUM(m.role = 'COVERED') AS covered, SUM(m.role = 'CLEARED') AS cleared
FROM receipt_match_rows m JOIN receipt_records r ON r.evidenceId = m.evidenceId
WHERE m.sessionId = :sid AND m.undoneAt IS NULL GROUP BY m.commandId;
-- expect: coveredCents = totalCents; one active commandId per evidenceId.
SELECT deliveryEventSequenceId, COUNT(*) FROM receipt_match_rows
WHERE role = 'COVERED' AND undoneAt IS NULL GROUP BY 1 HAVING COUNT(*) > 1;
-- expect: no rows (a delivery is paid by one receipt).

-- #736 / #752  unassign produces NO paid/confirmed artifacts (either phase)
SELECT eventType, json_extract(eventPayload,'$.phase') AS phase,
       json_extract(eventPayload,'$.taskId') AS tid
FROM app_events WHERE eventType = 'TASK_UNASSIGNED';
-- expect: exactly one per abandon; phase PICKUP (#736) or DROPOFF (#752); then verify NO
-- PICKUP_CONFIRMED / DELIVERY_CONFIRMED / DELIVERY_COMPLETED shares that taskId, and no
-- delivery_records row for it. (A prior-frame DELIVERY_CONFIRMED before a dropoff-phase
-- unassign may exist — expected, row-inert.)

-- #733  multi-pickup job lands under a REAL store
SELECT jobId, storeName, storeKey FROM delivery_records;
-- expect: the multi-pickup drop carries a real storeName/storeKey, not NULL/Unknown.
-- grep -c 'D6 join miss' shareable.log   → <= 1 per drop (ideally 0), never the old x23 storm

-- #159  store entity resolution
SELECT storeKey, runningKey, chainDisplay FROM stores;
-- expect: runningKey non-empty (…|target|02426, not …|target|); BOTH stores of a stack keyed.
-- guard held on a payout-less close: grep 'downgrade averted' shareable.log

-- #691  receipt-less shop folds est. offer pay (mechanism half)
SELECT jobId, taskId, payBasis, realizedPay FROM delivery_records WHERE payBasis = 'OFFER_PAY';
-- expect: real $ (not 0); a stack shows ~equal halves summing to the offer total.

-- #701  over-attribution (negative path) — also the #749 unattributed check
-- Cash tips stay out: the platform's total never includes them, and the app's own check compares against the
-- cash-free delivered pay (AnalyticsDao, SessionDetail). Adding them reads a recorded cash tip as over-attribution.
SELECT s.sessionId, s.reportedEarnings,
       (SELECT SUM(realizedPay) FROM delivery_records d
        WHERE d.sessionId = s.sessionId) AS delivered
FROM session_records s;
-- expect: delivered <= reported on every session → no over-attribution callout.

-- #315 H5  Patterns data sanity (render half is dev-eyes)
SELECT taskId, (confirmedAt - arrivedAt)/60000.0 AS dwell_min FROM pickup_records;
-- expect: minutes-scale dwell values, not seconds/hours artifacts.

-- #438 B3 / B5  offer lifecycle + odometer arbitration (data halves)
SELECT eventType, COUNT(*) FROM app_events WHERE eventType LIKE 'OFFER_%' GROUP BY eventType;
SELECT taskId, realizedMiles FROM delivery_records;
-- expect: zero OFFER_TIMEOUT after the #1119 S2 install (OFFER_NOT_TAKEN replaces it at shift end); accepts
-- minted jobs WITH economics; mileage deltas sane (no stuck-0 runs, no mid-dash reset shape).
-- #1119 S2 offer pool: run the desk checks of checklist item 1119-the-offer-pool-links-a-missed-accept
-- (missed links after a NOT_TAKEN, ties, stale-link suspects, linked receipts, snapshot size).
```

## Log greps (shareable.log unless noted)

| Item | Grep | Expect |
|---|---|---|
| #749 | `grep '#749 coverage arm closed' app.log` | the coverage-arm close (DEBUG, jobId+counts) |
| #630/#756 | `grep '#630 mid-stack non-final receipt exit'` | never (a hit is an invariant break) |
| #733 | `grep -c 'D6 join miss'` | ≤1 per drop, ideally 0 |
| #688B | `grep 'projector version'` | the one-time 5→6 refold line on first post-install launch |
| #588 | `grep 'ShopRate'` | every line tagged `[<platform.wire>]`; the trailing `→ learned …/min (n=…)` shows the relearn trajectory (seed-reset visible as n resetting). `learned ?/min (n=0)` = nothing learned yet (an out-of-band sample folds nothing) — NOT a zeroed mean |
| #438 B4 | `grep 'OfferActionReceiver:'` | each tap line carries `(offer=<hash>)` (full hash, same rendering as OfferEffects) — exact-match it to the resolved `OFFER_*` event's hash; a mismatch = acted on the wrong offer |
| #731 | `grep -i 'notification listener'` | the per-event lines are the PRIMARY record: first disconnect per process at WARN, the rest (and all connects) at INFO, each with a running count. `grep -c` them for the flap rate; per process, `connects − disconnects ≈ process deaths` (itself a diagnostic — a kill never logs its disconnect). The `PipelineStats` summary fields (`notifListenerConnects=`/`Disconnects=`) are corroboration ONLY — the summary emits per 50 forwarded observations, i.e. only while actively sensing, so it is blind exactly when the idle-time flap is worst |
| #159 | `grep 'downgrade averted'` / `grep 'store-chain resolved'` | monotonic backstop held / shadow resolution milestones |
| #862 | `grep -e 'Capture scrubbed:' -e 'Capture backstop:'` | the privacy layer firing, now readable IN `shareable.log` (pre-#862 these lines redacted themselves to `[scrubbed:<marker>]`). Each names the marker by **id** — first two alphanumerics + length (`Tr12` = `Transfer out`, `Tr11` = `Transfer in`, `De11` = `Deliver to `); decode against `SensitiveTextMarkers.KEYWORDS` / `CustomerTextMarkers.MARKERS` (ids are pinned collision-free). A `[scrubbed:…]` line remaining in the export is now a REAL upstream leak, not our own diagnostic |

### Odometer reconstruction from the log alone (#917)

The recorder writes its readings straight to the shareable log, whether or not the effect engine is draining:

```bash
grep -h 'Odometer \(start\|resume\|end\|beat\) ' shareable.log*
# Odometer start total_m=812345 session=session-doordash-…-0 anchor_m=812345 tracking=1 expected=1
```

- **A shift's miles** = its last reading's `total_m` minus its `anchor_m`, in meters (÷ 1609.344 for miles). Use the
  `end` line when there is one; without it (the process died, or the log rotated), the last `beat` is a lower bound.
- **Never add up overlapping shifts.** Two live shifts share one GPS total; each one's span already contains the
  miles driven while both were on. The physical miles of an overlap window are the change in `total_m` across it,
  once.
- **Flags.** `tracking=0 expected=0` is a parked pause (every live shift at an arrived task). `tracking=0 expected=1`
  is GPS that should run and does not (location permission revoked, a refused start): miles in that window were
  not measured.
- **Missing evidence is missing, not zero.** `anchor_m=missing` (a relaunched shift whose start total was never
  saved), a shift with no `start`/`resume` line, or a gap of more than a minute between `beat`s while the shift was
  live means the record is incomplete. Report the span the lines do cover and name the gap; do not fill it.
- **Engine outage.** `Effect worker stalled` WARN, `Recorder alarm raised` WARN and `Effect drain worker stopped`
  ERROR (tag `Effects`) mark the window in which `app_events` lost its writer; the readings in that window are the
  only mileage evidence the shift has (its events, and their `metadata.odometer` stamps, were not written).

## Census checks (device + server) — #1182 / #1185 / #1197 / #1200 / #1188

Added 2026-10-05. The census is the one path where data leaves the phone, so every pull reads BOTH halves: the
device's own record (logs + the developer status line) and the server's record over the WireGuard tunnel. The
server reads need no AWS login: `nmcli connection up wgcensus`, then
`curl -s --cacert ~/dashbuddy/secrets/wireguard/census-ops-root.crt -H "Authorization: Bearer $(cat ~/dashbuddy/secrets/census-operator-token)" https://10.8.0.1:8443/ops/<path>`
(call it `ops GET <path>` below). Run the device greps from `"$D"`; `*.log logs/*.log` includes the pulled firehose rotations.
Grep strings are copied from `CensusUploadWorker`, `PersistentCensusEnvelopeSink`,
`CensusUploadStats.summary()` and `PipelineStats` on 2026-10-05 — verify against the code if a grep is empty.

| Item | Device read (`shareable.log` unless noted) | Server read | Expect |
|---|---|---|---|
| #1182 uploads | `grep -h 'census uploaded=' *.log logs/*.log` (one INFO per accepted batch, `uploaded=n duplicate=n rejected=n`); `grep -h 'census batch rejected reasons=' *.log logs/*.log` (WARN) | `ops GET /ops/ledger` → `installs[].accepted/duplicate/rejected/batches/bytes` for the phone's 8-char prefix (today only) | every dash day has ≥1 uploaded line; server `accepted` ≈ Σ device `uploaded`; `rejected` empty |
| #1210 deferrals | `grep -h 'census deferred cause=' *.log logs/*.log` (INFO) | — | every DEFERRED status has a line: `cause=budget` / `upload_rate_limit` / `enrol_rate_limit` / `health_rate_limit` / `health_budget` with clamped `seconds=1…86400`, or `cause=stored_deadline remaining=<s>` on a recheck (skeleton stage AND the pending-enrolment stage). A `deferred n` status line with NO `census deferred cause=` line is a bug, not a quiet run |
| #1185 identity | `grep -h -e 'census enrolled installs=1' -e 'census unusable' -e 'census revoked' -e 'census unauthorized' *.log logs/*.log` | `ops GET /ops/installs` → the phone's prefix `trusted:true revoked:false lastSeenDay = today` | exactly ONE install for the phone unless a reset was deliberate; `lastAppVersion` is the version at the last identity op, not the current build |
| #1197 health | `grep -h -e 'census health rejected' -e 'census health oversized' -e 'census health flush failures' -e 'census health load failed' *.log logs/*.log`; the `PipelineStats` census summary carries `healthPosted=n` / `healthRejected=n` | `ops GET /ops/health` → `fleet[]` has a row for EACH dash day (UTC) × platform × app version with `installsReporting ≥ 1`, `admitted`/`unknown` plausible against the device's own `PipelineStats` counts, `ruleCounts` naming the rules that fired | a dash day missing from `fleet` = the first run after UTC midnight has not happened yet (phone asleep) — re-check next morning before calling it a bug |
| #1200 envelopes | `grep -h -e 'census envelopes rejected' -e 'census envelopes not_trusted' -e 'census envelope dropped markerId=' -e 'census envelope cleanup failed' *.log logs/*.log`; `PipelineStats` `census{… envelopesPaired=n,envelopesUnpaired=n …}` and `CensusUploadStats` `envelopesHeld/Spooled/Posted/Rejected/NotTrusted` | `ops GET /ops/clusters?platform=<p>&limit=200` → clusters with `lastSeenDay` = the dash day and `seenByTrusted:true`; the cluster JSON `/ops/clusters/<fp>` carries no envelope body (by design) — the wireframe is on `/ops/clusters/<fp>/view` only | `envelopesPosted > 0` on a dash with UNKNOWN screens; ZERO `not_trusted` (else the install id changed — re-trust it); `envelopesSensitiveDropped` is the local marker scan firing — read its `markerId` like the `#862` row |
| #1188 drafting | — (server-only) | `ops GET /ops/clusters/<fp>` → `screenClass`, `hasDraft`; `GET /ops/clusters/<fp>/draft.json5` for the stored draft | a classified cluster shows its class chip on the list pages; a draft, pasted into the surface file, passes `AllMatchersSuite` |

**Privacy reads that come with the census:** the envelope the phone uploads is the SAME redacted `uinode.v1` capture
that lands in `captures/` — so the dasher-banking sweep below also covers what was uploaded; additionally grep the pull for
`"deviceFingerprint"` values (#1206: the committed corpus still carries real ones; the transport projection strips it before
upload, verify with `grep -c deviceFingerprint` on a few `captures/**/UNKNOWN/**` envelopes = present on disk, and confirm the
server's stored envelope lacks it via the wireframe page's facts line, which shows app version and day only).

## Capture-tree checks

- **#501 items 1-2:** multi-order dropoff confirm frames sort into
  `captures/**/dropoff_multi_order_confirm/`, none in `**/UNKNOWN/`; envelope JSON shows the
  customer line masked `[redacted:xxxx]`, store + item count kept.
- **#501 item 3:** zone-arrival frames in `captures/**/pickup_zone_arrival/`, not UNKNOWN;
  spot-check labeled frames are REAL zone screens (over-match check); exactly ONE
  `PICKUP_ARRIVED` per warehouse visit in `app_events` (the rule is recognize-only and must
  not steal the bin-scan anchor).

### Dasher-banking sweep over the pull (#794 / #884)

Run this on EVERY pull — the Pledge check that no dasher banking text reached disk. Deliberately
outside the table above: these are raw copy-paste greps, and a `|` alternation inside a Markdown
table cell has to be escaped, which silently corrupts the copied command (the #870 lesson). Use
repeated `-e` instead of alternations, and run from the pull dir:

```bash
grep -rli -e 'available balance' -e 'dasherdirect' -e 'crimson' -e 'routing number' captures/
grep -rli -e 'transfer out' -e 'transfer in' -e 'cash out' -e 'instant pay' captures/
grep -rliE 'transfer +\$[0-9]' captures/      # the #884 amount-bearing button class
```

Expect **zero** hits in `captures/`. Hits in `shareable.log`/`app.log` are a different read: a
`[scrubbed:Transfer out]` placeholder there is the sink DOING its job (the marker name is our own
constant, not leaked text) — see the `#862` row above for how to tell that apart from a real leak.
`Transfer $<amt>` and `Transfer in` are the shapes that evaded the sweep before #884 — the class
leaks on the **click** path (the button node is serialized in isolation, so the window-level
sensitive rule never fires), so check `captures/**/click/**` specifically, not just screen frames.

## Known non-desk residuals

- **#722** (bubble gas control): no durable trace — dev-eyes only.
- Render halves of #315 H5 / #693 / #691-qualifier / #688A dialog / #438 B3 card visuals:
  inherently dev-eyes.
- **#588**: the persisted learned mean lives in the strategy DataStore (not pulled); the
  `→ learned` INFO suffix is the desk window into it.
