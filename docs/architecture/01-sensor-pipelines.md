> **Detailed architecture reference** (moved out of `CLAUDE.md` by trim v3, 2026-09-07; trim v4, 2026-11-06,
> moved the rest of the summary detail here). This file is the full, receipt-level narrative for this layer: every
> rule, its issue/PR receipt, and the reasoning that produced it. `CLAUDE.md` keeps only the invariants that break
> silently, plus a pointer here. When a PR changes an invariant described below, or adds or retires a rule, update
> this file in the same PR; change a `CLAUDE.md` line only when the PR makes it wrong.
> A `§N` reference below means the sibling numbered file here.

# Sensor Pipelines (`core/pipeline/`)

`AccessibilityListener` / `AccessibilitySource` capture raw Android `AccessibilityEvent`s;
`AccessibilityNodeMapper` normalizes window content into an immutable `UiNode` tree (defined in
`:domain`). Per-event-type sub-pipelines (`ContentChangedPipeline` — coalesced as one burst, #1148,
`StateChangedPipeline`, `WindowsChangedPipeline`, plus click handling in `AccessibilityPipeline`)
and a parallel `NotificationPipeline` (informational notification rules such as the #1090 paused-dash push carry no state and emit a DEBUG `Rule LOG` line only — see §3; `NotificationListener` → `NotificationIntake` → `NotificationFilter` →
`NotificationMapper`) emit `PipelineEvent`s. `AccessibilityPipeline.output()` drops in stages:
a fail-closed **rulesets-not-loaded** gate (#432), then **sensitive**/**noise** (the shared content
gate, #399), then **disabled-platform** (defense-in-depth), then **UNKNOWN** (captured to disk for
triage, never forwarded to the state machine). Snapshots are attributed to the window's *real*
package (not the event's), so our own overlay is dropped (#4 / PR #334). Frame admission is
`FrameGate` (identity dedup + content-hash rolling suppression of UNKNOWN frames, #360). **Readmission (#1056):** `AccessibilityPipeline` implements `:domain`'s
`ScreenReadmission`; the effect engine calls it on a same-session resume with the resume instant (the park's re-based
`since`). It marks the gate (`FrameGate.readmitAfter(platform, after)`) and asks `AccessibilitySource.requestResample()`
for a re-read: one package-less `TYPE_WINDOW_STATE_CHANGED` envelope carrying `resampleAfter` (the requesting resume's
instant), which `StateChangedPipeline` resolves like any event (an event's window and package are log fields only;
`PlatformForegrounds` ignores it) and tags `Trigger.Reason.RESAMPLE` with the same instant. The first recognized frame of that platform READ strictly after the mark is admitted even if
identical, and spends the mark; a frame read at or before it (in flight from before the resume) is deduped as usual and
never spends it. Strict on both sides, so the gate never spends the mark on a frame the settle gate would refuse
(`seenAt > since`), and the re-read's stamp is floored at its OWN request's `after + 1` so it always clears both. The
floor rides the snapshot, never a shared field: an older re-read that finishes after a newer resume keeps its lower floor
and cannot spend the newer mark. Read time is `PipelineEvent.Screen.timestamp`, stamped on each
sub-pipeline's coroutine right after its tree read and before the merge buffer, and carried onto the observation as
`Observation.Screen.acquiredAt`. UNKNOWN suppression and the notification pipeline's gate are untouched. Its UNKNOWN suppressor
(`UnknownSuppressor`: a 32-hash LRU, 200 frames per burst across every platform, re-armed after 30 quiet minutes,
#597) gates the diagnostic stream: recognition health, the shadow worker, the parse-shortfall count, the census
publisher and its boundary read, and the census envelope hold. What a debug build SAVES to disk has its own limit
(#1722): `CaptureWriter`'s `UnknownCaptureLimiter`, keyed by `Platform`, with a 32-layout `stableHash` LRU, 300
saves per burst and a 30-minute quiet re-arm per platform, so one platform's flood never hides another platform's
new screens. A frame `FrameGate` refuses still reaches `captureUnadmittedScreen` (UNKNOWN screens with the bus
enabled only) and `CaptureBus.offerDiskOnly`, which never holds a census envelope and dedups apart from `offer`, so
a later admitted sighting is written and held exactly as before. An admitted frame is never refused by the limiter,
but every file it writes spends a slot, a remembered layout included (a layout saved disk-only can be written again
on admission), so the cap counts files on both paths. The limiter runs after the sensitive vetoes, so a dropped frame
spends no slot, and a disk-only write the bus dedups gives its slot back. Logs (tag `Pipeline`): one WARN per platform per burst at the cap, one DEBUG per
distinct skipped layout (its hash hex, as in the file name; at most 512 per platform per burst), one DEBUG at re-arm;
`PipelineStats` reports `unknownCaptureSkipped{dup,cap}`. Capture file names end `__<hash hex>__<captureId prefix>`
(`CaptureFileNames`). **A parse-less rule whose anchors outlive its surface hides new screens (#1342).** A parse-less
rule's identity is its target alone, so `FrameGate` suppresses every later frame it claims, however different. The
DoorDash side-nav drawer rule required only `side_nav_content_container` and the words ratings / promos / preferences,
which stay in the main window's tree with the drawer closed; every main-window frame no earlier rule took filed as the
drawer, and a new surface there (the 10-18 "Pause offers from this store" flow) never reached UNKNOWN, capture or the
census. The rule now also requires the open drawer's scrim: the content container itself takes a click (`isClickable`,
or ACTION_CLICK without it). A closed or mid-slide frame is UNKNOWN, captured and published under the UNKNOWN gates
above. `FrameGate` and `Observation.identity()` are unchanged (a tree discriminator on recognized identity was the
other direction #1342 named, a hot-path change left undone). One consequence: a closed-drawer frame no longer moves
`lastIdentity`, so a known screen redrawn unchanged after it stays suppressed, as across any UNKNOWN interlude.
`AccessibilityPipelineDedupTest` pins the drawer → distinct UNKNOWN surfaces → capture and census path. Envelope
assembly is the shared `CaptureWriter` (#361), which also applies **rule-declared capture
redaction** (#598): a recognized rule's `redact` block masks customer name/address/gate-code node
text in the serialized envelope only, so recognized captures are PII-hashed-at-edge on disk. The
block is read from the rule generation that classified the frame, carried from the classifier
(`Classified`), never from the live rules, so a rules swap between classify and capture cannot
change a frame's mask (#1568; `02-rule-engine.md`, batch loader). The
mask is `[redacted:<4hex>]` (#623) — the first 4 hex of the sha256 of the stripped/trimmed (and,
for a customer-NAME entry flagged `normalize: customerName`, canonical-key-**normalized**, #733)
customer token, so two customers redact distinctly (per-customer replay fidelity) without
persisting raw PII; fail-closed to plain `[redacted]`. The mask token derives by the SAME canonical
form as the parse's `customerNameHash` chain (`normalizeCustomerName` before `sha256`,
`CustomerNameKey` = first token + second-token initial), so a customer's mask/hash is stable across
the name FORMS a surface renders ("Brandy S" vs "Brandy Smith"). Two bounded-secret defenses
compose with the hash mask: `plainMask` (#795) — a redact entry opts into a hash-less plain
`[redacted]` when the value's ALPHABET is bounded (a 4-digit PIN on the four dropoff surfaces whose
id-less digit-shape entries can catch a keypad echo — `dropoff_pin_entry`/`_handoff`/`_pre_arrival`/
`_pre_arrival_completion`, #889 F1; a subpremise/unit number #986/#934; a length-bounded customer
note #920), since 4 hex over a small space is
brute-recoverable; compile-rejects `plainMask`+`normalize` together; **#987 gives the flat-string
notification path the same flag** (`NotifFieldMask.Whole.plainMask`, compile-rejected beside a
capture `match`, which has no keepPrefix and its own fail-closed path) for the earnings-deposit
push, whose masked remainder is a FIXED clause with the dasher's own banking amount as its only
variable — 4 hex over a bounded money space is an inversion oracle, and a deposit is nobody's join
key — and the rule-INDEPENDENT
**short-token floor** (#889), which degrades any sub-4-char token's suffix to plain `[redacted]`
(the floor bounds LENGTH where `plainMask` bounds alphabet). `normalize: customerName` entries are
EXEMPT from the floor: their hex must stay equal to the first 4 hex of the `customerNameHash` the
parse already persists (#623/#733). A screen redact entry may declare `stripSuffixRegex` (#1217): a trailing match
(it must reach the token's end) is removed from the hash preimage after the prefix strip and trim and before
`normalize`. It changes only which part of the masked remainder is hashed, never what masks; an unevaluable pattern
or an empty result masks plain `[redacted]` (keepPrefix still honoured). Compile-rejected beside `plainMask`.
`dropoff_reminder`'s `Deliver to door of` slot plain-masks.
The subpremise family (`Apt <n>` fused or `Apt/Suite: <n>`
label-split) is ratcheted by a **structural scan** over both platforms' generated assets — any
redact entry whose own predicate/keepPrefix strings name `Apt` or a `subpremise_line` id
(`address_subpremise_line`/`bottom_sheet_subpremise_line`) must declare `plainMask` (#986/#934) — but a scan can only ratchet entries that EXIST, so the VALUE
spelling stayed open until #1039 anchored the split form's value on its `Apt/Suite` **label
sibling** (`hasPrecedingSiblingText`, BOTH label spellings enumerated — the predicate is an exact
un-trimmed equality — whole-node `plainMask`). That entry and the fused `Apt/Suite` one are
declared **blanket** (every screen rule in `dropoff.json5` plus `navigation_generic`, #993's
combined-frame doctrine) and sit **ahead of every generic shape entry**, because `maskNode` is
first-match-wins and a digit-leading value (`101 B`) would otherwise be claimed and HASHED by the
id-less street shape; a derived parity test reads the rule list out of the source file.
(`camera_capture`'s `bottom_instruction` is deliberately excluded: it masks a whole fused name+apt
line, unbounded alphabet, so the hash form is correct there.) Coverage spans the recognized
offer/pickup/dropoff/chat/nav/camera **screen** surfaces AND **notification** envelopes (#620 —
chat title/body, order-ready customer name via a per-field notif `redact`; store names kept; #987
adds the earnings-deposit push, whose `text`/`bigText`/`tickerText`/`title` all mask to
`Your Dasher earnings for [redacted]` — the FIGURE is the dasher's own banking amount and the
account clause is the #599 Crimson marker text, so both go, while the arrival itself stays a
recognized lifecycle signal. The `crimson_balance` BALANCE push remains a priority-0 sensitive
BLOCK; this rule only ever sees the deposit shape).
Hard-won enumeration rules baked into the ruleset (receipts in #885/#886/#992–#995/#985/#1309): a
recognized rule that forgets to redact had NO backstop (`ID_MARKERS` was UNKNOWN-only until the #1320 belt below),
which is why #992's `pickup_wait_survey` and its recurrence #1031 (`pickup_issue_menu`, whose four
`For <customer> • <store>` sub-flow siblings all carried one) are fixed by copying the sibling
entry verbatim so the mask hex stays equal across the sub-flow; the shared id-less **name shape**
separates its tokens with `\s{1,4}`, never a literal space (#885 — a double-space render silently
missed; the shape string is byte-SSOT with `SnapshotRedactor.FIRST_LAST_INITIAL_PATTERN`, so every
doordash/uber copy moves together); the embedded Google-Nav **maneuver cluster** is masked on the
dropoff-phase nav rules AND `navigation_generic`, while `pickup_navigation`'s MERCHANT address
stays raw by design (#886); id-less address/venue blocks anchor via sibling predicates
(`hasPrecedingSiblingText` #860, `hasFollowingSiblingTextMatchesRegex` #886) and a phase-ambiguous
slot over-masks toward privacy (#985's timeline order-detail sheet,
`doordash.screen.timeline_task_detail`, is anchored on its own chrome — `Copy address` text AND
`Close sheet` contentDescription, BOTH required — and masks the merchant render too; store NAMES
stay raw); a receipt-scan camera is NOT in the blocked document-image family — recognize-and-redact
like the #463 ID-CHECK screens (dev ruling, #995) — **except Instacart's (#1730)**: there the shopper pays at the
store with Instacart's card, so the receipt camera, its OCR review (the receipt's date and total) and the receipt
barcode scanner are the shopper's own purchase record and a document-image surface, and
`instacart.screen.sensitive.known` blocks them with the checkout's payment step (`1. Select payment`); DoorDash's
receipt scan photographs the store's order receipt and stays recognize-and-redact; the **combined-frame class** means a redact only
protects the frames its OWN rule wins, so a banner that can inflate over another rule's frame
(`arriving_at_title`) is declared by EVERY rule in `dropoff.json5` plus `navigation_generic`, pinned
by a parity test (#993); and a name entry enumerates every conjugation a surface renders —
`timeline`'s fourth is `Return <name> to <store>` (#994, whole-remainder keepPrefix, so the store
tail masks too while the #623 mask↔hash invariant survives because `customerNameKey` discards the
tail) — with `timeline`'s redact/parse prefix lists diverging only **by documented exclusion** (a
guard test fails on any undocumented divergence in either direction; `"Return "` is listed against
#998, which owns the return-task design question). **Recognize-only is NOT state-inert** — ruling a
previously-UNKNOWN surface makes its frames reach the state machine and moves
`FrameGate.lastIdentity`; what "no `state` block" buys is *lifecycle neutrality*, asserted
end-to-end by `FlowlessRecognitionNeutralityTest` (four surfaces now: `pickup_receipt_scan` #995,
`timeline_task_detail` #985, `dropoff_workflow_sheet` #1058, and **#1107's
`dropoff_step_instructions`** — DoorDash 8.97.8's "Drop off steps" WRAPPER activity, whose
`description_text_view` shipped a customer gate code raw to UNKNOWN capture. The rule anchors on
the activity's own `drop_off_step_instructions_activity_host_fragment` id plus the nav title, sits
at priority 144 BEHIND every other rule in the section so it can never pre-empt a lifecycle
classification, and plain-masks the instruction body whole — customer-AUTHORED text, the #803/#920
class, unbounded alphabet but bounded length. Residual, the combined-frame class inverted: a future
rule that OUTRANKS it on a `description_text_view`-bearing frame would need the entry itself, and
only the UNKNOWN path is structurally covered). **The 8.98.5 drop-off sheet (#1122/#1123, fielded
2026-09-20) is the #1116 class twice over.** (a) `dropoff_pre_arrival` (priority 73) out-ranks
`dropoff_workflow_sheet` (143) on the sheet's header-BEARING render, and its customer-name mask was
anchored only on the id-bearing `user_name` node — 8.98.5 also renders the name as an id-LESS
first-name + last-initial node in the bottom bar, and one of 14 envelopes shipped it raw while every
other slot masked. The sheet's id-less name entry is now copied VERBATIM into `dropoff_pre_arrival`
(the #992/#1031 sibling doctrine — same bytes, same 4 hex; `normalize: customerName`, `hasNoId`),
ordered after the #1039 subpremise entries and pinned by the FIX 1c SSOT list plus a mask-parity
proof (`DropoffSheetRedactionParityTest`, ALL-CAPS names included — the shape already matched them).
#1314 adds the 8.101.8 gift render to `dropoff_pre_arrival` via a `group_gift_banner` + `drop_off_bottom_sheet_container` + `gift_recipient_name` id arm and a normalized-name redact entry: the sender (`user_name`) is the ordering customer and supplies the fallback customer hash; the recipient is masked, never parsed; every DoorDash screen rule that redacts `user_name` must carry the identical (ignoring comments), ungated `gift_recipient_name` redact entry.
(b) The sheet renders in more shapes than the 08-30 pair the original `Continue` AND `Directions`
anchor was cut from: a header-less render (no `Deliver to`, no `Continue`), its twin with the
Call/Message row scrolled off, and an `Apt/Suite`-only partial — all fell UNKNOWN and shipped the
street, city/ST/ZIP, unit, the quoted note (a gate code) and the name raw. The anchor is now the
host fragment plus ANY stable sheet row (either prism CTA title on its own `textView_prism_button_title`
node, the id-less `Apt/Suite` row in any spelling, or the Call/Message pair); recognize-only at
priority 143 with the same rejects, so the wider anchor moves no lifecycle classification — what it
DOES move is `FrameGate.lastIdentity`, capture routing (the frame files under the rule, not UNKNOWN)
and, with that, the `ID_MARKERS` backstop, which was then UNKNOWN-only (#1320 added the recognized belt): so the review added
`dropoff_pre_arrival`'s id-anchored entries to the sheet's block as a belt (an id-bearing render
this rule wins keeps every deliberate decision), and ordered pre-arrival's fused `Apt ` plain entry
AHEAD of the new name shape (`Apt B` is `<word> <capital>` too — a 26-value alphabet must not hash)
and made its quoted-note entry `plainMask` like the sheet's; round 2 plain-masked `address_line_2`
(city/ST/ZIP, a bounded alphabet) and a NUMERIC Building Name value (a bare-code-shaped plain entry
ahead of the #860 distinctness hash, which an alphabetic complex name keeps) on both rules, and
added the corpus-attested handoff options (`Leave it at the door`, `Hand it to recipient`, id-less)
as a fourth anchor arm. The other dropoff rules carrying the hash-grade `address_line_2` / Building
Name entries are a follow-up (#1126). No committed negative carries the host id, so
`NegativeCorpusStaysUnknownTest` guards future negatives only. Residuals, documented on the rule: a
render whose only stable line is a handoff option outside that vocabulary; the `Apt/Suite`-only
partial is recognized on the device but its envelope loses the label to the #1039 fused entry's
collateral and replays UNKNOWN (intake nuisance, not a leak). Candidate text markers are vetted against the
corpus before joining the runtime set — chrome-ambiguous prefixes ("Return ", "Focus on ",
"Heading to ") are REJECTED because `CaptureBackstopCorpusTest` goes red on a clean corpus,
reasoning recorded in the `CustomerTextMarkers` KDoc; the rule redact is the primary control (#806). Intake-side prefix lists (`SnapshotRedactor.NAME_PREFIXES`;
the intake PII-id list is the `ID_MARKER_TABLE` itself since #1160, its NEVER rows intake-only) are deliberately ASYMMETRIC with the runtime markers — an over-scrub at intake
costs triage text, a runtime false positive scrubs a live envelope — **but that asymmetry has a
floor (#1064): an intake over-scrub that eats a rule's own recognition ANCHOR costs the fixture,
not triage text.** `"Return "` was the receipt (added unconditionally by #994, it masked DoorDash's
`"Return to dash"` button — a `hasText` anchor on four rules — so the 09-05 intake's `on_dash_map`
fixtures re-classified and were set aside), so a chrome-ambiguous intake prefix now carries a
predicate over its tail (`SnapshotRedactor.GATED_NAME_PREFIXES`; `"Return "`'s tests the segment
ahead of the conjugation's own `" to "` against `FIRST_LAST_INITIAL_PATTERN`, the same byte-SSOT
the rule side shares) and `SnapshotRedactor.customerLeadIn` is the ONE owner of "is this a customer
lead-in with a raw tail", shared by the scrubber and the committed-corpus guard.
Longest match wins (#1021) across unconditional and passing gated prefixes: `Deliver to door of ` keeps its full anchor, with a structural guard against shadowing any rule's `keepPrefix`.
The committed-corpus guard checks name shape + `ID_MARKERS` ids + lead-in prefixes, with hand-written fixture pseudonyms
exempted by the byte-exact `CorpusDecoys` enumeration rather than by loosening the guard; a
per-folder assertion that a fixture carries a raw pseudonym is pinned to the hand-authored files
BY VALUE, never applied folder-wide, or the folder becomes CLOSED to device captures (which arrive
already edge-masked) — the #995 `pickup_receipt_scan` case, fixed by #1064. Sensitive
rules prefer **view-id anchors** (locale-immune, #938) — e.g. `sensitive.dasher_direct`'s
`dxdr_nav_host_fragment` arm closes DasherDirect's text-free pre-render skeleton at the door (#924).
#1059 blocks three more of the dasher's OWN surfaces on the same id-first pattern, all fielded
2026-08-27/28 reaching UNKNOWN capture: the embedded **Persona selfie / ID-verification** flow
(`sensitive.selfie_verification` — `persona_container` / `personaComposeView` /
`pi2_back_stack_screen_runner`; the camera steps are almost text-free, so the ids are the whole
defence), the **Red Card wallet** screen (`sensitive.red_card` — `virtual_red_card_image` +
the activate/request buttons; its headline "Your Red Card" is deliberately NOT an anchor, since
ordinary shopping-order pickup copy says "pay with your Red Card"), and the **passport** variant of
the ID-scan camera (`id_type_selector` joined `sensitive.id_verification`, whose anchors were all
driver's-licence specific). `SensitiveSurfaceBlockTest` pins the stronger bar the SENSITIVE golden
arm does not — claimed BY THE RULE, `sensitive.known`, and dropped at the content gate before
`CaptureWriter`.
A rules-independent customer-PII **marker backstop** (`CustomerTextMarkers`, #624/#632/#666/#806 —
distinct from `SensitiveTextMarkers`, which drops the dasher's banking screens) scrubs a node
(screen tree) or whole field (notification, incl. `actionLabels` #666) that ships a customer-PII
marker — on the **recognized** path (a rule forgot to redact) AND, since #806, on the **UNKNOWN
screen / notification / click** envelopes too (fail toward privacy) — before the envelope hits
disk. The marker SSOT is cross-platform DATA ("Deliver to "/"Pickup for "/"Message from " for
DoorDash, "Leave the order at "/"Meet at door for " for Uber pushes, #585), with a documented
residual for shapes a prefix scan can't own (a name-at-start body, store-ambiguous prefixes like
Uber's "Going to ") where the rule-declared `redact` is the primary control. The compiler rejects
branch-level `redact` and skips a file with duplicate rule ids (#624); the multi-file loader skips a
later file that re-declares an id an earlier file already claimed (#633, fail-closed — hardens the
#192/#639 multi-file + CDN path). Field-enumeration SSOTs keep a new model field from silently
missing a scrub site: `RawNotificationData.textFields()` (#666) enumerates the 5 flat notif text
fields (title/text/bigText/tickerText/subText) for
`toFullString`/`contentHash`/`CompiledNotifRedact`/`CustomerTextMarkers`; its screen-node edition is
`UiNodeTextField` + `UiNode.scrubbableStrings()`/`mapScrubbableStrings()`/`allScrubbableText()`
(#835 — `stateDescription` is captured on SDK ≥ R and serialized as `"state"`), iterated by
`CompiledRedact.maskNode`, `CustomerTextMarkers`, `SensitiveTextMarkers.findMarker(tree)`, and the
corpus `SnapshotSecurityScanner`/`SnapshotRedactor`. Recognition is deliberately untouched by #835:
`UiNode.allText` (what rules match on) still excludes `stateDescription` — widening a scrub layer
must never be able to move a classification. #1309 — `pickup_picked_up` (8.101.8's confirm-pickup sheet, recognized for the first time in the field on 2026-10-10) shipped the node raw the same way. The invariant is pinned for the DoorDash ruleset (the Uber ruleset renders no such ids; its arrived rules are not swept) — every DoorDash rule declaring `task:pickup:arrived` carries the reference entry for every `IdentityKind.NAME` id in `ID_MARKER_TABLE` (`customer_name`, `order_cx_name` today) (`PickupArrivedRedactParityTest`: static parity on the generated asset + a corpus sweep of every committed frame carrying a NAME id (incl. `UNKNOWN/negative`, which must stay unclaimed; `SENSITIVE/` excluded — those frames are dropped before any envelope exists) + the two fielded shapes masked to the card's hex + the bin-scan shape masked to the order-picker's hex). The fielded 10-10 capture was purged, so the fixture is synthetic until the next intake.

**Document-image block + 8.99.20 customer-name surfaces (#1022 / #1127 / #1128 / #1139).** #1022 adds the fourth document-image surface on the same pattern: the **store-employee signature pad**
of the return-order flow (`sensitive.store_signature` — the pad's four widget ids (`signature_clear_button` / `signature_drawing_view` /
`signature_drawing_line` / `signature_clear_img`) first, the `Submit signature` + `Store Employee signature` labels as the belt; both labels are also
`SensitiveTextMarkers` keywords, so the rules-independent backstop covers the pad as well). A signature pad
is blocked outright regardless of whose signature (#463), and the ordinary return-instruction screens that
merely mention a signature carry none of its anchors. Three customer-PII surfaces fielded on DoorDash
8.99.20 reaching UNKNOWN capture are now recognize-only rules with a `redact` (#806 direction 1):
`dropoff_customer_unavailable` (#1127 — the "Can't hand order to customer" steps page; anchored on the
`textView_navBar_title` id + the apostrophe-free `hand order to customer` substring so the U+2019 render
cannot break it and the help sheet's same-worded menu row cannot claim it; the `Contact <name>` `step_title`
masks with `keepPrefix: ["Contact "]` + `normalize: customerName`, `Contact support` excluded; priority 161,
behind every other dropoff rule), `pickup_order_picker` (#1139 — the stacked-job "Select an Order" picker,
`header` id + text AND an `instructions` row; each row's `For <name> by <h:mm>` masks whole behind the
kept `For `, keyed to the customer's hash (#1217: the entry's `stripSuffixRegex` drops the ` by <h:mm>` due time
from the hash preimage, so a first-name-only `For John by 12:28` keys to the pickup card's `john`, not `john b`;
`PickerCustomerMaskTest`); `instructions` is deliberately NOT added to `ID_MARKERS` — generic
id — so an UNKNOWN render is the recorded residual), and the `pickup_resolution_options` anchor widened to
the 8.99.20 sheet (#1128 — `What do you want to do next?` header + the `Ask the store to place the order` /
`Order not found in system` options; the existing `For ` redact masks the fused line). All three are
flow-less (`FlowlessRecognitionNeutralityTest`); each ships its pseudonymized fixture with the pseudonym
registered in `CorpusDecoys`.

**Uber Trip Radar board (#856).** The board (the request-card list behind the `Trip Radar` toolbar) matched
no rule, so its frames took the UNKNOWN capture path, where no rule `redact` applies, and each card's
prefix-less dropoff line (`<StreetA> & <StreetB>, <City>` or `<Street>, <City>`) is out of reach of the
`CustomerTextMarkers` backstop by construction. On the 2026-07-25 pull, 34/114 UNKNOWN window frames and
8/24 UNKNOWN click frames carried a raw cross-street line, while the recognized `uber.screen.offer`
leaked 0/102. `uber.screen.trip_radar_board` (priority 141, behind every other Uber screen rule) is
recognize-only (no `state`/`parse`/`bind`; the board's multi-offer meaning is #251's) and is anchored on two
chrome ids (`driver_offers_job_board_toolbar` + `driver_offers_job_board_content_container`). Its
`redact` is `uber.screen.offer`'s `, <City>` tail entry verbatim plus a punctuation-tolerant city tail.
Option B adopted 2026-10-07: expiry-overlay frames (`image_message_text`) are recognized recognize-only;
#858 safety is the absent `state` block, pinned by `UberOfferExpiryOverlayTest` and `FlowlessRecognitionNeutralityTest`.
The board cards carry no `primary_touch_area`, so it can never take a card from the offer rule.
Re-classifying the same pull before option B: 55 window frames were the board (9 others were claimed
by rules added since the pull, 50 stayed UNKNOWN), and frames with a raw cross-street went from 34 to 7.
Those 7 residual frames were 6 carrying the overlay (now covered by option B) and 1 home-screen "Trip
Radar" browse-pill frame with a half-rendered offer card (still a residual). The 8 click frames mask to 0 under the board's
redact. A prefix-less UNKNOWN-path SHAPE scrub (hypothesis 2) was REJECTED: the cross-street shape
matches a committed non-customer node, the `shopping_wrong_item` item name "Max & Miles Potted Premium
Succulent, Each". `UberTripRadarBoardRedactTest` pins the redact over the committed
fixtures, and `FlowlessRecognitionNeutralityTest` pins that the rule is flow-less.
**The Uber trip belt (#1727, #1726).** Uber draws the trip view, the Earnings pages and the idle map in one window
(`rootView`), so any Uber screen rule can win a frame that carries another surface's nodes. Three recognized
`active_trip` frames of 2026-11-29 shipped customer text raw: the navigation line (`ub__nav_maneuver_text`, a house
number and street on the drop-off leg), the on-job card's id-less `Customer note: <note>` line, and the drop-off line
of an add-on offer card drawn inside the trip view before its Accept button rendered (so `offer` did not win). The
belt is twelve redact entries that EVERY non-sensitive Uber screen rule declares byte-for-byte, comments aside: the
Trip Details static-map URL (`lat%3A…`, plain mask, text or description), `Customer note: ` (label kept, note plain),
`ub__nav_maneuver_text`, `ub__current_street_name_tv` (the street the dasher is on; masked as `splash` already masked
it, because on a drop-off it is the customer's street), and the Trip Radar board's cross-street entry and the offer
card's `, <City>` tail entry, verbatim, plus `active_trip`'s own destination entries (the nav destination views, `key_info_label`, the `map_marker_pin_head` description, the id-less first-name + last-initial, and a new id-less street line, digit-led with a capitalized or numbered (`5th`) street word after an optional compass letter, case-sensitive inside `(?-i:)` so trip times, point counts and `2 X Cheeseburger` item lines stay), so a rule that wins a frame over the on-job card masks what `active_trip` masks. The plain entries sit first in each block and the rest last, so a rule's own
entries keep their precedence. Accepted over-mask: on a pickup leg the navigation line and current street name the
route to the store (on `pickup_verification_items` also the nav destination, which #825 had left raw), and the tail entry also masks the card's bare `City, ST` line, which `active_trip` used to keep.
`UberTripBeltRedactTest` reads `uber.screen.trip_details`' redact as the belt, fails on any member missing an entry,
runs every member's compiled redact over the trip view's nodes, and checks the envelope the real `CaptureWriter`
writes for the 11-29 frames and for the add-on card once Accept draws (`offer` wins and masks the trip view).
**Uber Trip Details and Activity Feed (#1726).** Both Earnings pages were UNKNOWN, and Trip Details carries the
drop-off street and city on one line and a static-map image whose text is a URL with the pickup and drop-off
coordinates. `uber.screen.trip_details` (priority 142) and `uber.screen.activity_feed` (143) are recognize-only (no
`state`, `parse` or `bind`) and carry the belt. Anchors: the page's own header node (text `Trip Details`, description
`Trip Details Header`) beside `trip_details_container`, and `webview_root_layout` beside the `Uber | Activity Feed`
title, so neither id alone is an anchor. Trip Details also requires a rendered web view (a WebView with children):
the header-only loading frame stays UNKNOWN, because the committed negative frame d50161, filed as a home-dashboard
partial, is exactly that loading frame and carries nothing but chrome. Like `doordash.screen.earnings` (#1670), both pages and
`uber.screen.earnings_activity` reject a copy of `uber.screen.sensitive.catchall`'s term list, so a banking term on
an Earnings page falls through to the block (`UberTripDetailsRecognitionTest` pins the copy). Trip Details is not
parsed: see `02-rule-engine.md` § Uber Trip Details. One fielded frame (the page with the bottom navigation drawn)
lives under `fixtures/uber_trip_details/`, not the golden corpus: its `Inbox, 8 new notifications` description makes
the unpartitioned golden classifier pick `doordash.screen.notifications_view`; production partitions by platform.
**8.95.6 id-less sheets, round 2 (#1079).** Two more recognize-only rules (no `state`/`parse`/`bind`;
both in `FlowlessRecognitionNeutralityTest`) take frames off the UNKNOWN path where the #910 `ID_MARKERS`
backstop was the primary control: `dropoff_alcohol_warning_sheet` (priority 162 — behind every dropoff sibling, so a combined frame that also carries `dropoff_customer_unavailable`'s (161) chrome stays with that rule and its redact (Astra r1 of PR #1245) — the alcohol-flow "Scan
customer's ID and collect signature…" warning; anchored on the `alcoholWarningBottomSheet` container id +
its title/message id; an instruction sheet, NOT a document-image surface, so recognized, not blocked; it
carries the COMPLETE customer belt — every `ID_MARKERS` suffix with the family posture plus the two label-anchored Apt/Suite belts and the id-less name shape — because a bottom sheet over the dropoff flow can carry the arrival card's `user_name`, and a recognized frame has no backstop; pinned by the recognize-only-carries-every-id check) and `pickup_going_to_store_sheet` (priority
163 — behind every pickup sibling; the going-to-store sheet caught before its merchant row renders, so `pickup_pre_arrival`'s
`Pickup from` anchor misses; anchored on DoorDash chrome only — `address_instructions_view` +
`lblOrderIncludes`="Order includes" + `going_to_store_map`, the last excluding `dropoff_geofence_warning`;
redact = `pickup_order_picker`'s whole `ID_MARKERS` belt FIRST (so a bounded plain-mask field such as `message_input` is claimed before any prefix entry can hash a brute-forceable value), then a fused `Delivery for ` keepPrefix entry, and
`pickup_receipt_scan`'s bare-name entry, all verbatim and parity-pinned). Both priorities sit behind every
sibling, so they claim only frames no other rule wants. **Subpremise ruling (decision pass 2026-10-05):**
`address_subpremise_line` on the PICKUP surfaces is the MERCHANT's suite (exposure nil) but is masked
`plainMask` anyway, for consistency with its `ID_MARKERS` classification — `pickup_pre_arrival` gains the
entry, and `pickup_navigation` gets its first redact block (`address_subpremise_line` + the fielded
`bottom_sheet_subpremise_line` twin; its fixtures render no customer node, so nothing else is declared). Note (fable review of PR #1247): a parse-less recognized screen has a constant `Observation.identity()`, so `FrameGate` suppresses consecutive board re-renders — the live pipeline stores about one board envelope per visit; the before/after counts above describe the stored 07-25 captures re-classified, not device behaviour. Precision (Astra review of PR #1249): the board frame itself cannot mint an offer (no `state`), but like every recognized frame it moves `FrameGate.lastIdentity`, so an offer card re-rendered byte-identically AFTER a board frame is admitted as a new presentation instead of being identity-suppressed — the general dedup rule (§1), not an #858 regression: an expired card is not redrawn by Uber, and an identical NEW offer should be admitted.

**Pickup sheet: merchant instructions and the store name (#1397, #1396).** The merchant's pickup instructions (`instructions_line_2_expanded` and its `_collapsed` twin) are free text the merchant writes, and a fielded one named the customer. Every pickup-section screen rule, plus `waiting_for_offer` and the recognize-only belt rules, masks both ids whole-node `plainMask` as the FIRST entry of its `redact`; the ids are `CONTENT` rows in `ID_MARKERS`, so UNKNOWN frames are scrubbed too. `instructions_title` (the merchant name) stays raw. Pinned by `PickupInstructionBodyRedactTest`. Separately, `pickup_pre_arrival` parses `storeName` only from the `user_name` whose preceding sibling is the `Pickup from` label: a mid-render frame that drew the customer card first had stored the customer's name as the store (`PickupPreArrivalStoreNameTest`).

**Instacart order screens: block and blanket mask (#1730, debug build).** An accepted batch's screens reached
UNKNOWN capture with customer text the UNKNOWN backstops cannot see: a bare first name (chat header), `First L.`
without a lead-in, a city line without a comma, `Message <name>` / `Call <name>` descriptions and free chat text. Two
controls. (1) The checkout's payment step and the receipt camera, its OCR review and its barcode scanner are
`instacart.screen.sensitive.known` branches (`sensitive.checkout_payment`, `sensitive.receipt_capture`, the id-only
`sensitive.receipt_scan`); the four text anchors are `SensitiveMarkerData.KEYWORDS`, so the rules-independent scan
drops them with no rule loaded (no `FILTER_REV` bump: adding keywords only withholds more). The checkout's sparse
first frame (Close / Chat / More Options + Done) has no Instacart-specific anchor and is the documented residual,
pinned in `UNKNOWN/negative/`. (2) Seven recognize-only rules (`instacart.screen.order_*`, priority 40-46, no
`state`, no parse) each carry a blanket redact, both entries `plainMask`: the anchor nodes with `keepExact` (a field
whose whole value is one of the rule's anchor labels stays; every other field of that node masks), then every node, so
every string on the frame masks except the anchor labels themselves (gather bags keeps its `Gather ` and `Check for
these items` prefixes through `keepPrefix` entries ahead of them) and the masked envelope re-classifies. The keep is
per field, never per node: a `state` or hint beside an anchor's label masks. The chat thread keeps its picker labels
only on a TextView that is not screen-reader focusable, so a message reading `Take photo` masks. A redact `find` is a
per-node predicate, so selecting a container (`android:id/content`) would mask that node only; the match-all second
entry is what reaches every node. The Messages list's `list_communication_row_title_textview` /
`list_communication_row_message_textview` are `ID_MARKER_TABLE` rows (EXACT, like `tvTitle` / `tvLastMessage`) for
an UNKNOWN render, which also put them in the DoorDash recognize-only belts. Residual: a tap on a blocked receipt or
checkout window is classified against the last NON-sensitive screen (`ObservationClassifier` never caches a
sensitive frame as click context), so the click envelope (debug only) is written with that screen's redact and the
node-level marker scans, not dropped. Pinned by `InstacartOrderPrivacyTest` (real `CaptureWriter` envelopes),
`InstacartOrderScreensReplayTest` and `FlowlessRecognitionNeutralityTest`.


**Notification intake: already-showing notifications and removals (#1714).** `NotificationListener` is the Android
shell; `NotificationIntake` (a singleton, so its state outlives a rebind) decides what reaches `NotificationSource`.
A live post of an enabled platform is relayed as before. On every connect the intake starts one job, cancelled on
disconnect and on `onDestroy`, that waits for a pipeline subscriber (`NotificationSource.awaitSubscriber`) and a live
rule generation (`ObservationClassifier.awaitReady`, backed by `JsonRuleInterpreter.loaded`, set in `publish`), then
collects `PlatformPreferences.enabledPackages`: the first value reads `getActiveNotifications()` for every enabled
package, a later value reads it only for the packages just added, and a removal from the set reads nothing. The
package check reads the current enabled set before anything reads extras: per notification in the intake, after
the active-set query returns, and again at the head of `NotificationPipeline` (`NotificationFilter.isRelevant`). A read failure logs a `Pipeline` WARN with the exception class only.
**An already-showing notification is effect-inert.** It is emitted as `NotificationPost(alreadyShowing = true)` and
`NotificationPipeline` runs it through the rules-loaded, relevance, content (sensitive/noise), disabled-platform and
UNKNOWN gates, capture and the census publisher like any post, then drops it with a DEBUG `Notification already
showing: recognized <target>, not relayed` line: it never reaches `PipelineV2`, so it cannot create an offer, speak,
tap or move the lifecycle. An old offer push read on connect is recognition evidence only. It also neither reads nor
moves `FrameGate`, so it cannot suppress the next live post. Versions are stamped in memory (notification key and
`postTime`): a live post stamps its version when it can reach the pipeline (a subscriber and live rules), and a read of
the active set emits only versions not stamped yet, so a listener that rebinds 100+ times a day classifies each
showing notification once; a changed `postTime` is a new version. A live post is always relayed, even when the active
set read its version first (it was posted as the listener connected). Stamps are pruned on removal, when a package
is disabled, and for keys a read no longer finds showing. **Removals are diagnostic only:**
`onNotificationRemoved(sbn, rankingMap, reason)` writes one `Pipeline` DEBUG line for an enabled package (package,
an 8-hex sha256 prefix of the key, clearable/ongoing flags, channel id and the numeric `REASON_*` code) and reads no
extras or text; it emits no observation, mode hint or event, and no shift end may rest on a removal until its life is
measured. Pinned by `NotificationListenerTest` (the intake against the real classifier) and
`NotificationPipelineSensitiveOrderingTest`; `NotificationNeutralityTest` is unchanged.

**Mapper linkage backstop (#1164, #909 family):** both `AccessibilitySource` snapshot paths AND the click path share ONE seam, `mapNodeOrNull`. It drops a frame on an API-MISMATCH `LinkageError` only (`IncompatibleClassChangeError` — `NoSuchMethodError`/`NoSuchFieldError`/`AbstractMethodError` — and `NoClassDefFoundError`), counts every refusal (`mapperLinkageRefusals`, summary only when non-zero), and WARNs once per process under `Pipeline` with the error CLASS simple name only (a message is not PII-safe by construction); every other `Error` (`VerifyError`, `ExceptionInInitializerError`, `VirtualMachineError`) still propagates to the supervisor. An ordinary mapping `Exception` at the same seam is counted under `mappingFailures` and logged at DEBUG only (class name only; this WIDENED the counter to the window paths, which never counted before #1293 — the click path's count was restored) (review follow-up, PR #1303: #1293 had routed the click path through the seam and silently dropped the counter it used to get from the click path's own catch).

**Node model fields (#1147, the 2026-09-21 TalkBack study win 3).** The mapper now also reads what
TalkBack reads, all optional with the DOMINANT value as the default so `UiNodeSchema`'s
`encodeDefaults = false` omits them on a typical node (every committed fixture re-serializes
byte-identically; a pre-#1147 envelope deserializes to the defaults). Strings — each
`capText()`-bounded (`UiTextBounds.MAX_TEXT_LENGTH`), each a `UiNodeTextField` entry (so
`CompiledRedact.maskNode`, both `CustomerTextMarkers` scans, `SensitiveTextMarkers.findMarker`, the
corpus `SnapshotRedactor`/`SnapshotSecurityScanner` cover it with no edit to those classes), and each
EXCLUDED from `UiNode.allText` and from every content/structural/stable hash: `paneTitle` (wire
`pane`, `getPaneTitle()` — the named scope an id-less sheet carries), `roleDescription` (`role`, the
AndroidX `AccessibilityNodeInfo.roleDescription` extra read off `getExtras()` by key, no androidx
dependency; `getExtras()` allocates/unparcels a Bundle, so it is read ONLY on a node that takes a
click or is focusable/screen-reader-focusable — every other node maps a null role (review W1); an
`Exception` from a hostile Bundle costs only this field, while a fatal `Error` propagates to the
supervised restart like every other read, W7), `hintText` (`hint`), `tooltipText`
(`tooltip`), `errorText` (`error`, `getError()`), `clickActionLabel` (`clickLabel`, the label on the
`ACTION_CLICK` entry of `getActionList()` — materialized ONLY when the `getActions()` bitmask already
says a click action exists, keeping #1149 P6's per-node cost off the common path) and `uniqueId`
(`uid`, API 33+; execution evidence only — no predicate, no rule may name it). Non-strings (not in
the scrub contract; no text): `isVisibleToUser` (`visible`, default true), `isFocusable`,
`isScreenReaderFocusable`, `isCheckable`, `isSelected`, `isHeading`, `liveRegion` (`live`, 0), and
`collectionRows`/`collectionCols`/`itemRow`/`itemCol` (`collRows`/`collCols`/`itemRow`/`itemCol`,
-1 = not a collection/item). `hasClickAction`/`foreignPackage`/`unreadableChildren` predate this
(#1149). Rules reach the new fields only through their own node predicates (see
`02-rule-engine.md`). Two whole-node masks — `CompiledRedact`'s `RegexEvaluationFailed` fallback and
`CustomerTextMarkers.scrubUnknown`'s id hit — now leave an ABSENT (null) field absent instead of
stamping `[redacted]` into it (nothing to leak; no phantom `pane`/`uid`/… keys); every present value
is still masked whole. **Scan order is frozen (review X1):** `allScrubbableText()` returns the PRE-#1147
projection (`UiNodeTextField.LEGACY_SCAN_ORDER` = text, desc, state — every node, DFS) FIRST and the
new fields AFTER it, because `SensitiveTextMarkers` joins the stream and relies on sibling adjacency
(`"Transfer"` | `"$45.66"`); interleaving a role between them split the transfer shape and offered the
capture. **Recognized clicks are text-marker scrubbed too (review X2):** the old premise "a
rule-matched click is an app-vocabulary button whose labels carry no PII" held for text/desc, not for
a Compose button's click-action label / hint / tooltip, so `CaptureWriter.captureClick` now runs the
`CustomerTextMarkers` text scrub on EVERY click envelope (byte-identical unless a marker hits;
`ID_MARKERS` then stayed UNKNOWN-only; #1320 adds it to recognized clicks), and — review Z1 — the `SensitiveTextMarkers` dasher-banking DROP
too: both backstops now run on every click, recognized included (a click can be classified during
the #1104 stale-screen window on a DasherDirect sheet whose Compose button reads "Transfer $… to
bank" in its action label). A recognized SCREEN is still not dropped on that scan. Both decisions
have one owner each in `CaptureWriter` (`droppedOnSensitiveMarker`, `scrubCustomerPii`, review Z3);
their WARNs (tag `Pipeline`) carry the marker's `MarkerLogId` + the rule id only. **The sensitive-drop WARN is one
per run, not per frame (#1778; a banking screen left open 78 minutes wrote 1,681):** `SensitiveDropRun` keys a run by
(`what`, marker id, rule id), WARNs its first drop (`… — entering a drop run`) and every 100th, logs the rest at DEBUG,
and ends it with one INFO (`Capture drop run ended: <what>, marker id '<id>', N frames over S s`, observation
timestamps) on a different-key drop or a clean call for the same `what` (a recognized screen passes the screen
checks). Every frame is still dropped and counted. **The click label is a bind label (review W3):** `UiLabelNode` and
the fire-time `ownLabelsOf` both add it (one live read, `NodeClick.clickActionLabelOrNull`, no IPC).
The corpus-wide additive claim is pinned by `CorpusNodeFieldsAdditiveTest` (X4). The TalkBack receipt the fields rest on: **no hidden Compose identifier
exists** — TalkBack has no `AndroidComposeView`/`testTag` handling; the best anchors for an id-less
render are a named scope (pane title) + a label/action label + the semantic owner.

**#919 — text inputs on UNKNOWN envelopes:** `isEditable` carries the live editable flag, and
`UiNode.isTextInput` owns the predicate (editable OR an `EditText` class). Every scrubbable string on
such a node is plain-masked whole on UNKNOWN screen + click envelopes only; `message_input` also
moves from NEVER→ALWAYS in the id table, covering the known instance if editable semantics disappear.
Recognized frames keep rule authority: `chat`, `chat_conversation`, and the two recognize-only
privacy belts (`pickup_order_picker`, `dropoff_customer_unavailable`) each declare a `message_input`
plain-mask entry. Accepted recall cost: an UNKNOWN input's hint/placeholder is lost to triage;
id, class and structure remain. A text input OWNS its subtree (a composite input renders the draft in a
child TextView — Astra P2), and the already-masked skip is `MaskTokens.endsWithMask` — a value ENDING in a
mask token (a rule's own output shape), never "contains `[redacted`" (a literal the dasher typed must still
scrub — Astra P1; the id scan shares the rule). The backstop WARN reports a FIXED token
(`input=editable` | `input=edittext-class`), never the class name, which is app-controlled text (Astra P1).
On the recognized chat surfaces the box also masks id-less through a `hasClassNameEndsWith: EditText` entry.
Fable review additions: the HIT keys on user-authored fields only (text / description / state / error — a
placeholder-only empty box is benign: no WARN, no counter, hint kept); a RECOGNIZED click with NO screen rule
(`screenRuleId == null`) masks its text-input subtrees too (`CustomerTextMarkers.scrubInputs`, counted as a
recognized-path backstop scrub — a click rule vets one label, nothing vetted the input); and the census
`FrameFilter` withholds every field of a text input or any node under one, exactly like a PII id row, so the
skeleton never ships as word slots what the envelope masked. The class half also accepts `AutoCompleteTextView`
(the chat rules declare that class too); on-device the live flag is the authority. Astra r2: an INPUT's value is
"already masked" only when it IS a mask token (`MaskTokens.isMask` — a typed trailing "[redacted]" is user text),
and the two recognized-path scrubs compose (a marker hit never switches the unvetted-input scrub off).
An id-row node showing only its placeholder (`message_input` with a hint) still trips the id scan — the documented
fail-closed id posture (#1160 ZZ1), an over-scrub, not a leak.

**#1228 — text inputs on RECOGNIZED frames own their subtree.** The #919 residuals: a composite input (the hint on
an id-less input, the draft in a child TextView) masked only the parent, and a rule could not select the editable
flag. A screen redact entry may now declare `maskSubtree: true` (with `plainMask: true` and no keep or hash-shaping
option), and `isEditable` is a node predicate. In `CompiledRedact.maskNode` a node selected by a `maskSubtree` entry
owns its subtree: it and every descendant mask every present scrubbable field to plain `[redacted]` (absent fields stay
absent; ids, classes and structure stay), and no entry is evaluated inside it, so a later `keepExact` cannot reopen a
descendant. A selector that throws `RegexEvaluationFailed` at or before the last `maskSubtree` entry masks the node's
whole subtree plain. `chat` and `chat_conversation` list their input entries FIRST, all `maskSubtree`: `isEditable`,
`message_input`, the `EditText` class and the `AutoCompleteTextView` class. The four recognize-only belts
(`pickup_order_picker`, `pickup_going_to_store_sheet`, `dropoff_alcohol_warning_sheet`,
`dropoff_customer_unavailable`) carry their `message_input` entry `maskSubtree`, second after the instruction-body
entry so no id-less entry can claim the box first. The click envelope inherits the screen redact as before, so a tap
whose node contains the input masks the subtree too; a tapped child serialized without its input ancestor is outside
this mechanism. Every reader of the mask agrees by construction: `RuleRedactionFields.of` (the matched skeleton's
rule-withheld fields) and `ShadowMaskScan` both read `CompiledRedact.apply`, and the shadow pricing reads the same `CompiledRedact.select`
decision, so it evaluates no `find` and charges no digest under an owned node, a failure-owned one included. Other recognized surfaces with composite `EditText`s in the corpus (delivery and task
feedback, shopping item, barcode-scan issue) keep their existing redacts; Instacart's order chat already masks every
node. Pinned by `RedactMaskSubtreeTest`, `ChatComposeRedactionTest`, `RichNodePredicateTest`, `ShadowMaskScanTest`.

**#1320 — the recognized-frame belt.** Only the `redact` of the rule that wins a frame runs, so an overlay inflated over
a surface whose rule out-ranks the overlay's own (a combined frame) lost the overlay's masks: `dropoff_pre_arrival`
(73) winning a frame under `pickup_issue_menu` (113), `dropoff_issue_resolution` (114) or `dropoff_help_menu` (133)
shipped their `For <customer> • <store>` header raw. Copying every overlay's entries into every rule that can out-rank
it was the per-rule-memory pattern review loops kept rediscovering, so the fix is rule-independent and capture-time
only: recognition precedence, lifecycle and parse output are unchanged. `CaptureWriter.scrubCustomerPii` runs
`CustomerTextMarkers.scrubRecognized(original, envelope)` on every recognized screen envelope and on every click
envelope whose click or screen a rule recognized (an UNKNOWN tap on a recognized screen included), AFTER the winning
rule's redact and the text-marker scrub. Per node, on the envelope: a runtime `ID_MARKERS` id, or a venue pair (the
id-less line directly above a city/ZIP line, and that city line), has every non-empty field that does not already end with a mask token
(`MaskTokens.endsWithMask`) replaced by plain `[redacted]` — a rule's hash or kept-prefix output stays byte-for-byte
and a raw companion field beside it masks; an `ID_MARKER_TABLE` row with `ownsSubtree` (`message_input`) masks its node
and every descendant, #1228's `maskSubtree` semantics, keeping only exact mask tokens (`MaskTokens.isMask`; a typed
trailing `[redacted]` is user text) and absent fields absent, because a composite box draws its draft in a child that
a winner without an input entry (73, 64, 61) never selected; any other field that is a structured attribution
(`domain.privacy.CustomerAttribution`: `For <non-blank customer> • <non-blank store>` or `For <customer> by <h:mm>`,
never a bare `For `, and not when the customer slot is already a mask) keeps `For ` and masks the rest; and a
`Contact <First L>` title (`PiiShapes.isContactNameTail`, the #1127 intake gate) keeps `Contact ` and masks the rest
(`Contact support` / `Contact Customer` stay). The venue line is selected on the ORIGINAL tree and paired by preorder
index (redaction rewrites fields, never structure), because the winner may already have masked the city line it is
anchored on (the state-less `Sampleton,  78200` render `dropoff_pre_arrival`'s state-requiring venue entry misses);
its anchor regex is `dropoff_workflow_sheet`'s own bytes (`CustomerTextMarkers.VENUE_CITY_LINE_PATTERN`, pinned by
`DropoffSheetRedactionParityTest`). The city line is masked too, failing closed: `dropoff_navigation` (61), whose city
mask needs an id, kept an id-less `Sampleton, 78200` raw while 73 and 64 hid the gap with their own ZIP entries. The
accepted cost: the same shape matches a store's address on an offer card, a store number such as `Taco Bell - 031131`
and the notifications list's event line, and those lose their debug triage text the way a merchant under `user_name`
does. Text inputs without a table id are not judged (a rule keeps authority over an input; #1228's input subtrees are
already all masks). A hit counts `recognizedBeltScrubs` (summary suffix,
absent at zero) and logs one line under `Pipeline` with fixed reason tokens and the rule id only (`name-id`, `id`,
`attribution`, `contact`, `venue`): WARN when a reason is a customer slot by construction, DEBUG when only reused ids
fired. Accepted cost: a reused id's non-customer value (the merchant in a pickup `user_name`, the dasher's greeting,
`description_text_view` chrome, `pickup_navigation`'s merchant address, #886) is masked in debug captures too; there is
no raw-value opt-out. A fixture committed from such an envelope can lose that text, and a rule anchored on it would
then replay differently (an intake nuisance, not a leak). The doctrine change: a slot the belt owns no longer has to be
copied into every out-ranking rule; the copies already in the ruleset stay, because they keep the normalized customer
hash (`dropoff_pre_arrival`'s `Contact` entries mask to the customer's hex, the belt to plain `[redacted]`). Slots
outside the belt (an id-less name with no lead-in, a quoted note, a unit line) still follow the #993 doctrine.
Residuals: UNKNOWN screen envelopes do not run the attribution, `Contact` or venue checks (an UNKNOWN click runs the
first two through the #1703 tapped-name scan below); a
first-name-only `Contact <name>` under a winner without a `Contact` entry; a tapped node captured without the sibling
its venue line is anchored on. The same `CustomerAttribution` detector closes #1217's intake companion gap:
`PiiShapes.customerLeadIn` returns `For ` for a structured attribution (after the unconditional and gated prefixes;
deliberately not a `GATED_NAME_PREFIXES` key, whose keys the census authoring vocabulary mirrors and refuses as anchor
text), so intake masks it, the committed-corpus guard (FIX 4) flags it, and the census withholds it (one golden slot
moved, the picker's `For John by 12:28`, from `mixed` to `withheld`). Every committed `For ` value was audited: the
promo `For the next N days` and the produce `For loose produce, …` chrome stay outside. Pinned by
`RecognizedCaptureBeltTest`, `CombinedRecognizedCaptureTest` (`dropoff_navigation`, `dropoff_pre_arrival` and `dropoff_handoff` winners ×
the issue's overlay shapes, through the production ruleset and the real `CaptureWriter`, screen plus recognized and
UNKNOWN click envelopes, winner and parse unchanged), `CaptureBackstopCorpusTest` (raw-tree hits audited by file and
preorder index, production hits a subset, an injected overlay masked in every recognized tree with every original node
byte-identical) and `CustomerAttributionTest`.

**#1116 — the UNKNOWN address-block backstop (`UnknownAddressBackstop`, `:core:pipeline`):** DoorDash's
Timeline order-detail sheet on 8.97.8 / 8.99.20 renders without `Copy address`, so it falls UNKNOWN, and its
id-less street line, `City, ST ZIP` line, quoted note and bare door code carry no lead-in and no id: none of
the text-marker, id or input scans can see them. PR #1265 widened `timeline_task_detail` to own the frame
and was closed after three review rounds kept finding frames whose recognition the wider anchor moved
(picker/workflow ownership, task-prefix hashes, id precedence); recognition ownership and privacy coverage
must be independent. The backstop reads text shapes only (no rule, platform, id, `Close sheet` or task
line), on UNKNOWN screen + click envelopes only (dispatch in `CaptureWriter.scrubCustomerPii`; release
never reaches it, `NoOpCaptureBus.isEnabled` is false). It builds a temporary PROJECTION of the tree
(branches with no non-blank `scrubbableStrings()` dropped, field-less single-child wrappers collapsed)
and, within each projected sibling list, pairs a street line (`PiiShapes.isStreetLine`: `STREET` at offset
zero or a whole `BARE_STREET`) with a following `City, ST ZIP` line (`PiiShapes.isCityStateZipLine`), with
only quote-led notes (`isQuoteLeading`: opening `"`/`“`, no length floor, unlike `QUOTED_NOTE`) and 1–6
digit codes (`isShortCode`) allowed between; street-then-city lines inside one field also pair. The pair's
scope is its projected parent, extended once to the grandparent when the parent holds only the block; every
address-shaped and quote/code node in scope is selected wherever it sits (the July three-branch layout). A
quote/code directly above a city line is a weaker cluster: both are masked, the code is never read as a
street. Selected nodes plain-mask every non-empty field to `[redacted]` (never hashed: a short code, ZIP or
note is a bounded alphabet), applied in the same `CustomerTextMarkers.scrubUnknown` traversal ahead of the
already-masked skips, by PREORDER index (never `UiNode.equals`). The contextual predicates are NOT
`VALUE_SHAPES` members and never census filters: `000` is chrome outside an address block. Cost: O(N)
linear passes (flatten + flag, reverse subtree pass, projection, per-list scan with the "only the block"
count taken once per list, scopes marked as preorder intervals through one difference array);
`Selection.steps` pins ≤ 6 visits per node in `UnknownAddressBackstopTest`. `CaptureBackstopCorpusTest`
runs a separate recursive UNKNOWN simulation over the committed corpus (sessions + `UNKNOWN/negative/`
included) with an audited per-node hit list (every hit is a real address block on a recognized fixture —
production never runs the detector there) and injects a synthetic block into every tree for recall.
Residuals (not claimed): unquoted free text outside a block, a lone city line, a city line ahead
of its street, the note or code of a tapped node captured without its block, and — confirmed by the
PR #1277 review — a separate unit line (`Apt 4B`) between the street and the city (it breaks the pair, so
the unit and city lines stay raw; the street line itself is masked as a lone address line since #1671), a unit line or an UNQUOTED note inside a qualifying block (only street, city,
quote-led and short-code nodes are selected), and a field-bearing wrapper (a city wrapper with its own
`Address` description is not a city line, so no pair forms). Review r1 also fixed: a pair carried by the
projected root itself (one node with `street\ncity`, or such a tapped node) is selected, and the scope never
widens past a parent that carries its own non-block text (a `Stop 1` header) or a branching sibling
container (review r2: `box("Delivery details", "Hand it to me")` beside the pair). A merchant address
or a numeric label inside a qualifying UNKNOWN block may be masked: an accepted privacy bias.

**#1671, #1703 — an address on its own line, and a tapped name.** A lone street line (the drop-off pin's label over
the offer card's map right after an accept, with no `City, ST ZIP` line after it) persisted raw on an UNKNOWN frame,
while the census already withheld the same value as `STREET`/`BARE_STREET`. `UnknownAddressBackstop.select` now also
selects every node with a field that `PiiShapes.isLoneAddressLine` reads as an address on its own: a street line
(`isStreetLine`), a value carrying a one-line `FULL_ADDRESS`, `<street>, <city>, <state>, USA` with no house number
(Uber's Trip Details drop-off line) and `<A> & <B>, <City>` (the offer card's cross-street drop-off line, the Trip Radar
board's ` & ` + `, ` structure with the offer card's city tail), wherever it sits, plain-masked like a block node. The
two new patterns are contextual helpers, never `VALUE_SHAPES` members or census filters. Accepted collateral, debug
triage text on UNKNOWN frames only: a store's address (offer cards, pickup navigation, Instacart's batch-offer map pin,
so a fixture committed from such a capture loses the store address its replay would parse), a product line that opens
with a count and a suffix word (`2 ct …`, `1 X Dr. Pepper`), an ETA such as `15 min Drive` and an item name of the
`<A> & <B>, <Word>` shape; `12 min (3.4 mi)`, `9 items`, `Shop & Deliver` and `Terms & Conditions` stay. No rule
anchor is digit-led or of the cross-street shape, so recognition is untouched. An UNKNOWN click (its screen
recognized or not) also runs the tapped-name scan over the tapped node's subtree (`CustomerTextMarkers.maskTappedName`,
after the return-line mask): a `For <customer> • <store>` / `For <customer> by <h:mm>` attribution keeps `For ` and a
`Contact <First L>` title keeps `Contact ` (the belt's own helper), and any other field carrying the census name shape
(`PiiShapes.hasNameShape`: whole-value first name + last initial, or the embedded form, so `Riley S. (1A2B3C)` on an
order-card button) becomes `[redacted]`. It is click-only because on a whole screen the same shape matches chrome
(`Circle K`, `Section A7`, `I arrived`); on a tap the collateral is a label ending in a capital letter (`Plan B`) and
the dasher's own greeting name. The UNKNOWN WARN gains `tappedName=<bool>`. Residuals: a street with no house number
and no country or city tail (`Main St` alone, `Main St & Elm St` with no city); a bare first name on a tap; the name
shape on an UNKNOWN screen. Pinned by `UnknownAddressBackstopTest`, `TappedNameBackstopTest` and
`CaptureBackstopCorpusTest` (the audited lone-line hits on the committed corpus, the injected lone lines, and a
zero-hit pin plus an injected name over every committed click envelope).
The same PR closes the UNKNOWN half of the #994 return task line: the bare `Return ` prefix stays out of
`MARKERS` (it is DoorDash's `Return to dash` chrome, #1064), and a GATED runtime lead-in
(`ReturnTaskLine`) masks only the NAME between `Return ` and ` to <store>` to plain `[redacted]` on
UNKNOWN screen + click envelopes; the store stays raw (#886). It is a hand-written single pass per `\n` line
(PR #1277 review r1: the first regex form went cubic on `"Return"` + 4,090 spaces and its backtracking
whitespace let `Return   to dash` through): skip leading whitespace, the literal `Return`, one whole
whitespace run, then reject a name slot opening with the word `to`; the separator is the FIRST
whitespace-`to`-whitespace followed by non-blank text (review r2: store names contain ` to `, "Farm to
Table"; customer names do not), and the name must be non-blank and not already a mask.
Every line of a merged field is parsed, so two task lines mask both names. Steps are counted, ≤ 4 per
character (`CaptureScrubTest`). The runtime gate is deliberately wider than the intake gate
(`PiiShapes.GATED_NAME_PREFIXES`, which also requires the first-name + last-initial shape; `customerLeadIn`
stays the intake's one owner). `CaptureBackstopCorpusTest` asserts no recognized fixture trips it after its
rule's redact and audits its raw-tree hits (one: the #994 decoy on a recognized timeline fixture).

**A sensitive screen blocks its platform's click context (#1693).** `ObservationClassifier` keeps one
screen context per platform for that platform's clicks (#438 item 2): the last recognized screen's target, rule
and generation. A screen classified sensitive used to leave the previous screen's context in place, so a tap on
the dasher's own banking sheet classified as if it landed on the screen it was opened from: a `screenIs` click
rule for that screen could match a same-id button and send its intent to the state machine, and the click
envelope inherited that screen's `redact` and target. Now a sensitive frame writes `ScreenContext.Blocked` for its
platform, and until the next screen of that platform the content gate admits replaces it, the platform's clicks
read NO context: `screenTarget`/`screenRuleId` are null, a `screenIs` rule cannot match, and the click's redaction
source is `RuleGeneration.EMPTY`. An UNKNOWN frame does not lift the block (UNKNOWN never wrote context), and only
a frame passing `passesContentGates` writes one, so a noise frame leaves whatever was there, the block included. Clicks
are not dropped and context-free click rules classify as before (whether every tap on a sensitive screen should be
dropped is #1402's open question). The capture side is unchanged code: `CaptureWriter.captureClick` still runs the
`SensitiveTextMarkers` drop on every click first, and with a null `screenRuleId` it inherits no screen redact and
treats the click as having no screen authority (a recognized click masks its text inputs, #919; an UNKNOWN click
gets the full UNKNOWN scrub). Census click evidence (#1634) is unaffected: it classifies the tap's own window with
`clickGeneration` and never reads the cached context; a tap that used to match the stale `screenIs` rule is now
UNKNOWN and reaches `publishClick`, which refuses a sensitive window as `BLOCKED`. Other platforms' contexts are
untouched. Pinned by `SensitiveScreenClickContextTest`.

**Two #910 additions close the SPLIT-NODE class**
(marker and PII in different nodes — a `user_name_label` reading `"Delivery for"` beside a BARE
`user_name`): (1) a **click envelope inherits the SCREEN rule's `redact`** —
`Observation.Click.screenRuleId` (stamped from the classifier's per-platform screen-context cache)
drives the same `redactFor` lookup, in the rule generation that classified that screen (#1568, kept
in the same cache entry, never the live rules), applied to recognized AND UNKNOWN clicks, envelope-only (the
dedup `contentHash` stays on the original node), fail-OPEN; (2) `CustomerTextMarkers.ID_MARKERS` —
an enumerated, cross-platform-DATA list of view-id suffixes whose node VALUE is customer PII
(`customer_name`/`user_name`/`address_line_1`/`address_line_2`, + `arriving_at_title` #993 and
#1058's `address_subpremise_line`/`dasher_instruction_content_{collapsed,expanded}`, and #1107's
`description_text_view` — the 8.97.8 "Drop off steps" wrapper's instruction body, a GENERIC id that
carries app chrome on other surfaces, so listing it is a deliberate UNKNOWN-path over-scrub, and
#1397's `instructions_line_2_{expanded,collapsed}`, the merchant's free-text pickup instructions),
`hasIdSuffix` semantics, scrubbed
on the **UNKNOWN screen + click envelopes** (and, since #1320, on recognized ones after the winning rule's redact — the belt below; before it a recognized frame kept its rule's deliberate
decisions — #886 leaves `pickup_navigation`'s MERCHANT address raw — so an id scan there would
fight the ruleset; scrubbing the dasher's own `user_name` greeting on an UNKNOWN frame is the
accepted fail-toward-privacy cost). UNKNOWN frames and UNKNOWN clicks remain the documented
debug-only exception (behind the non-debug builds' `NoOpCaptureBus` #346 + the `SensitiveTextMarkers` drop
backstop + the #806 scrub + the #910 id scan); the residual (a name-at-start body, an id-less
gate-code line with no customer lead-in outside an address block, #1116) persists on UNKNOWN frames until the surface is
recognized (#806 direction 1). The on-disk `captures/` directory is excluded from every Android backup channel in BOTH storage domains (`external` and `file`, since `DiskCaptureBus` falls back to `filesDir`) — legacy full backup, cloud backup and device transfer — so a plaintext debug envelope cannot ride a backup or a device transfer (#1202, pinned by `CensusVariantBindingTest`). The UNKNOWN-notification diagnostic in `ObservationClassifier` is DEBUG only when the push carries text; a text-less push (the ~1 Hz ongoing-dash notification) logs at VERBOSE (#1001, principle 7). `PipelineV2.events` is a HOT `shareIn` stream — one upstream pass recognized (#806 direction 1). Family-wide bounded-alphabet hygiene (#1126): EVERY id-anchored `address_line_2` / `bottom_sheet_address_line_2` redact entry in `dropoff.json5` is `plainMask` (city/ST/ZIP is a bounded alphabet — the #1122 grade), and every `Building Name` label-sibling HASH entry is preceded by the digit-bearing plain entry; `DropoffSheetRedactionParityTest` scans the generated dropoff family for both. Every DoorDash rule that carries the #1039 `Apt/Suite` subpremise entries also carries the Building Name pair after them, digit plain mask before the hash, pinned by the same parity test (#1650). `PipelineV2.events` is a HOT `shareIn` stream — one upstream pass
feeds all collectors, so side effects (captures, dedup state) can never double-run (#361). The
merged upstream is supervised — a crash logs + counts a restart and resubscribes with backoff
instead of silencing all sensing (#430) — and `PipelineStats` counts every gate decision, mapping
failure, and restart (periodic summary log line). **Every build identifies itself (PR #1066):**
`app/build.gradle.kts` computes `versionName = "<base>+<8-hex git sha>[.dirty]"` at configuration
time (fail-safe to `nogit`; `.dirty` ignores only `.idea/`, so PR CI writes its logs and summaries to `$RUNNER_TEMP`, outside the checkout: logs teed into the checkout root once marked every CI APK dirty, #1465; `versionCode` stays a hand-bumped constant because Android refuses a
lower one on install), and that string rides `BuildConfig.GIT_SHA`/`BUILD_TIME_MS`, one INFO
startup line (`gig.log <version> starting (built <ISO-8601>)`, tag `App`), and the **head of the
periodic `PipelineStats` summary** as `app=<versionName>` — injected through the same
`@Named("appVersionName")` seam `ReplayMetadataProviderImpl` uses, so `:core:pipeline` never sees
`:app`'s `BuildConfig`. A field-data pull reads the build off any log line instead of inferring it
from which lines are absent.

**Ingestion: envelope, coalescer, window-specific snapshots (#1148).** Receipt: the 2026-09-21
TalkBack study (`~/dashbuddy/research/talkback-study/ASTRA-REPORT.md`, wins 4 + 5 — the first
filing from that study), reworked by review round 1 on PR #1150. Four decisions decide *which
frames the pipeline ever sees*:

- **D1 — immutable event envelope.** The framework owns the `AccessibilityEvent` handed to
  `onAccessibilityEvent` and may reuse it after the callback returns, while our shared flow is
  BUFFERED (`extraBufferCapacity = 64`) and read later. `AccessibilitySource.emit` therefore copies
  the scalars into an `AccEvent` (`type`, `windowId`, `packageName`, `className`,
  `contentChangeTypes`, `eventTimeMs`) at the callback — `AccEvent.from` is the one construction
  site — and `AccessibilitySource.events` is a `SharedFlow<AccEvent>`. A `TYPE_VIEW_CLICKED`
  envelope carries a `SourceNodeRef` holding an OWNED COPY of the event (`AccessibilityEvent(event)`
  on API 33+, `obtain` below), never the resolved node: `event.source` is a binder fetch that can
  block for seconds on an unresponsive target, so the click pipeline calls `resolve()` on its
  collector and `release()` in a `finally` (review F3, `AccEventTest` pins that the callback never
  calls `getSource()`). Every other type carries `source = null`.
- **D2 — listener gate.** `ListenerGate.admit` (pure, unit-tested) admits `TYPE_WINDOWS_CHANGED`
  with ANY package, including null — the system fires the topology event with no package, so the
  old event-package gate meant the windows pipeline never saw it — but only while at least one
  platform is enabled (review G6). Every other handled type keeps the enabled-package gate. Package
  scope for the windows path is enforced on the FETCHED roots (D4); the #4 guard is unchanged.
  **Reach (#1151):** the framework filters by `packageNames` BEFORE `onAccessibilityEvent`, so a
  package-less `WINDOWS_CHANGED` reaches the gate ONLY while the dasher's **event-receipt consent**
  is ALLOWED. `AccessibilityListener` applies the pure `ServiceInfoPolicy.packageNamesFor(consent,
  Platform.watchedPackages)` in `onServiceConnected` and on every change of
  `EventReceiptPreferences.consent` (a service-scoped collector, cancelled in `onUnbind`/`onDestroy`):
  ALLOWED ⇒ `null` (all packages), UNDECIDED/DECLINED ⇒ exactly the watched registry (the XML's
  cold-start default; the pre-load value is UNDECIDED, so the footprint is filtered until the store
  says otherwise). Debug and release are identical since #1151 — the old unconditional debug
  `packageNames = null` is gone; debug still widens `eventTypes` to every type for unhandled-type
  logging. One INFO per apply: `Pipeline` / `Event receipt: wide=<bool>`. `ListenerGate` itself is
  unchanged. **Known limitation — Android 11 (API 30, #1151 review MM2):** the framework may treat
  the dynamically-set package filter as additive, so clearing `packageNames` can leave the manifest
  filter in force (Allow logs `wide=true` but `WINDOWS_CHANGED` may never arrive). The app cannot
  verify enforcement from its side: it still applies, logs one `Pipeline` WARN per process ("wide
  event receipt may not take effect on Android 11"), and the Settings switch carries the caveat.
  The rule has one owner, `EventReceiptConsent.isWideReceiptReliable(sdkInt)` (`:domain`).
  **Debug decline disables the service (#1151, dev re-sequencing 2026-09-30):** the consent is asked
  as the first permission-chain step, BEFORE the accessibility grant; on a DEBUG build that declines,
  the listener calls `disableSelf()` once (`ServiceInfoPolicy.shouldDisableSelf`, INFO "event receipt
  declined on a debug build — disabling the accessibility service"), so recognition and the HUD stop
  even when the service had been granted earlier. A non-debug build (Play, sideload) never disables itself.
  **Offered per build (#1414):** whether a build offers Screen events at all is a build-table fact
  (`app/build.gradle.kts` `distribution`, `BuildConfig.WIDE_EVENT_RECEIPT_OFFERED`, injected as the `:domain`
  qualifier `@WideEventReceiptOffered`): true in debug and sideload, false in the Play build (`release`), which also
  declares `isAccessibilityTool="false"` (main's XML; the debug and sideload builds take the
  `src/accessibilityTool/res` copy that says true, pinned by `AccessibilityToolFlagGuardTest` and PR CI's aapt2
  check). The ONE rule is `EventReceiptConsent.enforced(stored, offered)`: not offered ⇒ DECLINED whatever the
  store holds, offered ⇒ the stored value. The listener and the permission flow read through it; Settings hides the
  section on `offered` directly. The stored decision is never rewritten. Debug-only behaviour (event types, the
  self-disable, capture sharing) stays keyed on `BuildConfig.DEBUG`, never on `offered`; the census runs in every
  build (#1620).
  **Bound and readable platforms (#170, #1413):** `Platform.bound` says the platform is in the baseline set (DoorDash,
  Uber): read by every build, its ruleset in every build. An unbound platform may still have rules in the unbound
  scope (`matchers/rules-unbound/`, Instacart since #1712), bundled only where the build reads unbound platforms
  (§2 "Rule source scopes"); recognition follows the rules that loaded, never `bound`. Which platforms a build
  READS is `Platform.readable(includeUnbound)`, keyed by the build table's
  `readsUnboundPlatforms` (`BuildConfig.READS_UNBOUND_PLATFORMS`, injected as `@ReadsUnboundPlatforms`): false in the
  Play and sideload builds (the bound two), true in debug only (every registry platform with a package, so a tester
  driving Instacart Shopper or Walmart Spark feeds their UNKNOWN screens to the census). The listener's filtered
  footprint (`Platform.readablePackages`), `PlatformPreferencesRepository` (the enabled preference is intersected
  with the readable set, so a saved unbound wire is ignored outside debug; installed-app detection too) and the
  platform settings list all derive from that one function; unbound registry entries stay (other code keys on them).
  Config wiring: main's XML (Play) and the `accessibilityTool` overlay (sideload) list the bound two; debug carries
  its own `src/debug/res/xml` copy listing all four and does NOT get the overlay dir, because that dir joins the
  debug source set at the same priority and two copies there would collide; `src/debug/AndroidManifest.xml` adds the
  two extra `<queries>`. Guards: `AccessibilityPackageParityTest` (per build: merged config `packageNames` == merged
  `<queries>` == `readablePackages(row)`; the platforms with a generated rules asset == `Platform.boundPlatforms`)
  and `AccessibilityToolFlagGuardTest` (one config per build, the table's flag, debug differs from the overlay only
  in `packageNames`). Adding a platform means its ruleset plus `bound = true`; the test fails on either alone. The
  screen reading card names the readable platforms from the registry; the service description cannot be formatted,
  so it carries the names as static text, pinned per build by `AccessibilityDescriptionGuardTest` (which also pins
  that only a build offering Screen events says so). **Content reads stay on enabled windows (#1413
  step 3):** `FrontWindowWalk` / `FrameWindowResolver` read a non-enabled window's root for its package name only;
  `mapNative` / `mapWindow` (the only content reads) run on enabled-package roots alone, emitted frame or not, pinned
  by `FrameWindowsPledgePropertyTest` (every map call, not just the emitted one) and `PreMapPackageSkipTest`.
- **D3 — per-key coalescer.** `coalesceByKey(quietMs, maxWaitMs, keyOf, merge, maxKeys,
  leadingEdge)` (`event/coalesce/CoalesceByKey.kt`) replaced `debounceWithTimeout`. Per key, a
  burst opens on the first event, folds every event into an accumulator, and emits when EITHER the
  quiet gap elapses OR the max-wait since the burst OPENED elapses — a SCHEDULED timer that fires
  with no arrival. After a close the next event opens a new burst, so a continuing flood emits at
  most every max-wait and the final quiet always yields a trailing frame. Timing is coroutine
  `delay` only (monotonic, virtual-time tested); the open-burst map is capped at 64 keys, flushing
  (never dropping) the least-recently-touched burst with one WARN. **Backpressure (review F2):** a
  timer takes one of `maxKeys` emission permits BEFORE it removes its burst and holds it through
  `send`, so a stalled consumer leaves bursts OPEN and MERGING instead of spawning fresh timers —
  live coroutines ≤ 4 × `maxKeys`, and the merged burst carries every event once the consumer
  resumes. Each burst has ONE long-lived quiet job (review H8): an event bumps a generation and
  pokes a conflated channel, and the job waits for a poke or the quiet timeout — no coroutine is
  cancelled and relaunched per raw event (a map pan is hundreds a second), and the emission still
  lands exactly quiet-ms after the burst's last event. **Leading edge (review F5/G3/G4/H7, opt-in):** a burst opening on a key with no EMISSION in
  the last max-wait emits its opening event immediately — sent by a launched sender HOLDING an
  emission permit, never on the collector (H7: a collector suspended in `send` stops collection
  and the hot DROP_OLDEST source drops raw events; no free permit → no lead, the burst merges);
  the burst's accumulator then restarts
  empty, so its later flush carries only the post-lead events and emits only if there are any (a
  lone event is ONE frame, and the emitted counts sum to the raw event count). The cooldown is
  anchored on the key's last emission (a lead, an emitting flush, an emitting eviction) — a silent
  close starts none, so a transition 300 ms after a lone lead leads again, as the old operator
  did. **`ContentChangedPipeline` runs ONE burst across all windows** (a constant key, review G2 —
  the resolver reads one window per frame whatever fired, so a per-window key only multiplied maps
  of the same root; the operator stays generic), quiet 150 ms / max 300 ms, leading edge on —
  without it the first frame of every transition was delayed 150–300 ms, widening the #1104
  click-before-screen race and shifting `presentedAt`. Its `CoalescedChange` accumulator owns the
  OR of the `contentChangeTypes` bits (the old `pendingChangeTypes` AtomicInteger logged and
  discarded them); its `windowId` is the last event's window, for the DRIP log only.
  `WindowsChangedPipeline` uses the same shape on one key without a leading edge (quiet 100 ms /
  max 300 ms), replacing `debounce(100)`, which could starve under a continuous topology flood.
  **Correction of the record about the old operator:** its max-wait was checked only when the NEXT
  event arrived (arrival-driven, not scheduled), it read the wall clock
  (`System.currentTimeMillis()`), and it coalesced globally across windows — but its trailing
  emission was NOT lost (the `collectLatest` delay completed after the burst stopped); an earlier
  claim that a stopped burst lost its trailing frame was wrong.
- **D4 — the foreground policy (review F1/G5/G6, narrowed by H1–H6).** The event is a TRIGGER only;
  its window is never the snapshot source (a hidden activity under a watched modal sheet keeps
  firing content changes with ITS window id — snapshotting it interleaved obscured frames with the
  sheet's and flapped R0 `decline_confirm` ↔ `offer_popup`). "Watched" here means the **ENABLED**
  platform packages (`PlatformPreferences.enabledPackages`, injected into all three window
  pipelines), never the static registry alone. One resolver (`snapshotForEvent`) owns the order for
  the content and state pipelines and returns `Resolved(snapshot)` or `Skipped(reason)`:
  (1) ONE `getLiveNativeRoot()` — null → `NO_ACTIVE_ROOT`, never enumerate as a fallback; (2) its
  package enabled → map THAT already-fetched root (`getCurrentRootSnapshot(root)`): the active
  enabled window is the ground truth, a sheet over its activity included; (3) otherwise (our bubble,
  the launcher, system UI active) → `AccessibilitySource.foregroundWindow`,
  **readable-top-or-refuse** over **`TYPE_APPLICATION` windows only** (H1 — a platform's own
  transient system-layer toast would otherwise hijack frames, and every SystemUI window would cost a
  root fetch per frame; system-layer windows are never candidates and never have their root
  fetched), skipping our OWN package and **picture-in-picture** windows (H2 — a Google Maps PiP
  above DoorDash would otherwise refuse every bubble-active frame). The FIRST candidate by `layer`
  decides: a null root → `FRONT_UNREADABLE` (never fall through to a lower readable window); a
  non-enabled package → `FRONT_NOT_ENABLED`; else that window is mapped with
  `getWindowSnapshot(window, root, total)` (one enumeration, one root fetch per inspected window);
  no candidate → `NO_CANDIDATE`; a map failure → `MAP_FAILED`. Platform offer overlays that surface
  as accessibility `TYPE_SYSTEM` are candidates too since **#1152** (next paragraph). (4) A post-map check of the snapshot's package against the
  enabled set stays as a belt-and-braces INVARIANT (H5): both builders derive the package from the
  same already-fetched root, so it cannot catch a read-to-read swap and only fires on a programming
  error — which is why it has its OWN reason, `POST_MAP_MISMATCH`, plus a `Pipeline` WARN (review
  round 4), never the legitimate `FRONT_NOT_ENABLED` count. **Every skip is counted** (H3): both pipelines call `PipelineStats.onForegroundSkip(reason)`,
  rendered as `foregroundSkip{…}` (enum names + counts) on the periodic summary — a disabled
  platform's active frame now dies here, before `disabledPlatformDropped` could see it.
  Accepted residuals (round 4): a TRANSIENT null-root application window on top (our bubble
  finishing, an app's starting window) refuses frames for its few milliseconds, counted
  `FRONT_UNREADABLE`; and downstream ORDER between a burst's flush and the next event's leading
  emission is not guaranteed across a burst boundary (two senders) — harmless, since every
  snapshot re-reads the live tree, but `firstEventTimeMs` is not monotonic across DRIP lines.
  Every log site in the ingestion path is tagged `Pipeline` (principle 7); the windows-list DEBUG
  line logs the title's LENGTH only.
  **The windows pipeline emits true overlays only** (G6/H6): enabled-package `TYPE_APPLICATION`
  (non-PiP) windows above a cutoff, never one beneath it. The cutoff is the ACTIVE window's layer
  when the active window is not ours; when OUR bubble is active (its layer would suppress
  everything), the window `foregroundWindow` reads is emitted itself, and nothing if the foreground
  is refused. No active window → nothing (accepted — the event-driven pipelines cover that case).
  It maps through the same builder (F6). `TreeSnapshot.WindowContext` is filled only where the
  window object is already in hand — the foreground and windows paths (one private builder,
  `contextOf`); the active-root path carries none (H4: locating it cost a `service.windows`
  enumeration per frame for metadata nothing persists). `TreeSnapshot.trigger` records the reason
  (`CONTENT`/`STATE`/`WINDOWS`), OR-ed change bits, coalesced-event count and span — consumed by
  the `💧 DRIP` DEBUG log and available to the census (#1138); it is deliberately NOT in the capture
  envelope. The envelope `windowContext` title is **never persisted** (written null on every path —
  review G1: a name- or address-shaped title passes every marker scan); the hashed form arrives
  with #1145. The one kept control: an UNKNOWN frame whose title carries a sensitive marker is
  dropped (`WindowTitleScrubTest`).

**Frame-window ownership (#1422 slice B).** Both `snapshotForEvent` and
`WindowsChangedPipeline` delegate acquisition and selection to `FrameWindowResolver<W, R>` in
`accessibility/input/`. Its `FrameWindowAccess<W, R>` port passes window/root handles unchanged;
`LiveFrameWindowAccess` owns Android frame I/O, and the test-only `MemoryFrameWindowAccess` uses
scalar windows and scripted roots on the JVM. The resolver owns the scalar `WindowVerdictCache`
and generic `FrontWindowWalk`; `FramePolicy.kt` contains the pure event/topology tables. The older
`AccessibilitySource.foregroundWindow` / `resolveActive` / `overlayProbe` references below describe
those responsibilities, now housed in the resolver and walk. `AccessibilitySource` retains service
events, raw/tap roots, active-flag extraction, mapping, and the context builder; taps retain their
own ambiguity rule. Every generation is explicit and captured before its enumeration. Overlay
scanning precedes active-root acquisition, except the native-by-id fallback needed when no single
active flag exists. One display lazy is shared by all walks and active-overlay classification in a
resolution; it is allocated only after the native fast-path decision (or when that path needs a
foreground enumeration). The accepted slice-B change is that a display resize within one resolution
no longer changes the area used by a later check. The cheap generation read still precedes the
overlay-enabled check. With an enabled or null native root and no overlay platform enabled, the
fast path enumerates no windows and fetches only the native root; a non-enabled native root retains
the existing foreground enumeration.

**Platform offer overlays (#1152) — the one system-layer window that is read.** Ground truth (the
#248 record, verified on-device 2026-05-15): the Uber offer "popup" is a `SYSTEM_ALERT_WINDOW` from
`com.ubercab.driver`, reported to accessibility services as `AccessibilityWindowInfo.TYPE_SYSTEM` —
the same type as the status bar, nav bar, notification shade, heads-up notifications and custom
toasts. It covers ~full screen below the status bar (`Rect(0,136 – 1080,2347)` on the Pixel 7); the
same package keeps a persistent 142×142 `TYPE_SYSTEM` puck. The overlay can have focus (the six
committed `offer/*__uber__*` fixtures came through the ACTIVE-ROOT path) or not (its content events
then fired, and were answered with the window beneath). The shipped rules:
- **D1 — registry data, not a `when`.** `Platform.offerOverlay` (Uber `true`, every other entry
  `false`) and the derived `Platform.overlayPackages`. `:core:pipeline` names no platform; adding an
  overlay platform is flipping one flag (principle 8).
- **D2 — candidacy is TYPE → SIZE → PACKAGE, cheapest first** (`AccessibilitySource.overlayProbe`, the
  ONE seam — the Boolean `isOverlayCandidate` was deleted, review CC11, since it lost the
  unreadable distinction): `TYPE_SYSTEM` and not PiP; bounds ≥ `MIN_OVERLAY_AREA_FRACTION` (0.25) of
  the display area — the service's display metrics ONLY (review BB4: no window-bounds fallback — the
  largest application window can be a small PiP, which would make the puck "half the display"),
  read once per RESOLUTION (review DD5 replaced CC9's per-generation memo: a rotation need not fire a
  topology event, and release never bumps the generation until #1151); an unknown area admits NOTHING (`NO_DISPLAY_AREA`,
  checked before any memo). The puck (~0.8 %), status bar (~5 %), heads-up notifications and toasts
  fail on size WITHOUT a root fetch; then the root's package ∈ `overlayPackages` — the expanded shade
  passes on size and fails here. The outcome is sealed (review BB1/CC5): `Candidate` /
  `NotCandidate` / `Unreadable` (a LARGE system window whose root cannot be read — its owner is
  unverifiable, and it may be an offer overlay) / `BudgetExhausted` / `NoDisplayArea` (review DD8: an
  unknown display is INCONCLUSIVE, never "not a candidate" — the bubble path refuses
  `NO_DISPLAY_AREA` rather than walk past a possibly-full-screen overlay; the event path reads the
  active root, the pre-#1152 behaviour, counted once per resolution). Refusals are counted once per
  DECISION, by first failed check,
  `overlayRejected{NO_DISPLAY_AREA,TOO_SMALL,UNREADABLE,NOT_OVERLAY_PLATFORM,PACKAGE_CHANGED}`. A
  candidate is READ only if its package is ENABLED, and the package is re-verified on the
  freshly-fetched root that is mapped; a memoized CANDIDATE whose fresh root names another package is
  CORRECTED in the memo and counted `PACKAGE_CHANGED` (review CC10; a fresh root with NO package
  counts `UNREADABLE`, review FF4) — never a `FRONT_NOT_ENABLED`
  refusal — and USED at once when the fresh package is itself an enabled overlay platform's (review
  DD10: never read beneath a live overlay). A **DISABLED** overlay platform's overlay is NOT a candidate (review BB6) — skipped on
  every path, so an ignored platform's offer never blanks the enabled window beneath it.
- **D3 — `WindowVerdictCache`** (review BB7/CC1; `windowId → (packageName?, verdict, bounds)`, LRU 64,
  package names, enums and four ints only — never a node): the package is filled on every root fetch
  that resolves one (application AND system windows); a DECIDED system-window verdict (`CANDIDATE`,
  `TOO_SMALL`, `NOT_OVERLAY_PLATFORM`) is memoized so each status bar / nav bar / puck costs no root
  fetch and is counted ONCE per window id; `UNREADABLE`, `NO_DISPLAY_AREA` and budget exhaustion are
  never memoized (retried). The memo is **geometry- and generation-checked** (review CC1/DD5): EVERY
  memoized verdict stores the bounds AND the display area it was decided on and is honoured only while
  the window's CURRENT bounds and the CURRENT display area are both equal (a resized window keeps its
  id — a puck that grew into a card is re-probed; a rotated display re-probes everything); `AccessibilitySource.emit` CLEARS the cache on every `TYPE_WINDOWS_CHANGED` and bumps a
  topology generation, and every write carries the generation its caller read BEFORE probing — a
  collector paused in a root fetch (or iterating an older window list) across a clear has its write
  DISCARDED. `foregroundWindow` reads it before fetching a root (a cached own/non-enabled application
  window decides without a fetch), and both paths classify the active window through ONE owner —
  `AccessibilitySource.resolveActive` (a fresh `rootOf` the enumerated window) and `classify` (which
  records the package; review KK3) — never through a memoized package (reviews GG1/HH1). Every caller
  reads the generation BEFORE its enumeration and passes it to every walk, probe and fetch, so a clear
  landing between `getWindows()` and the walk discards the verdicts decided on the old list (review
  KK1). Since #1422 no walk, probe or fetch defaults its `gen` (a defaulted generation was read after
  the caller's enumeration, silently breaking KK1), and the no-active-flag fallback that reuses an
  enumeration passes the caller's generation instead of re-reading it. Declined (review DD2): revalidating a memoized
  `NOT_OVERLAY_PLATFORM` against an owner change under a live id — window ids are allocated per
  accessibility connection and a connection belongs to ONE package, so `windowId → package` is
  stable by framework construction; only geometry moves under a live id, which the bounds check
  covers. **Release note (review DD12):** in release the verdict cache NEVER clears (no
  `TYPE_WINDOWS_CHANGED` reaches the service until #1151), so the refusal-without-fetch paths — a cached
  own / non-enabled application window deciding without a root fetch, a memoized
  `NOT_OVERLAY_PLATFORM` / `TOO_SMALL` — rely on that same id → package stability (a window id is
  allocated per accessibility connection); geometry and display area are re-checked every frame, and
  a probe writes under its WALK's generation (review DD9), so a probe on a window from an older list
  after a mid-walk clear never writes under the new generation. Area has ONE definition,
  `WindowVerdictCache.Bounds.area()`, used by the size rule and the `area%` log (review DD11); the
  display is read at most once per resolution and passed down.
- **D4 — the front window: ONE walk, reported as data** (`FrontWindowWalk.walk` → `WalkStop`: the
  window it stopped at — application or system candidate, readable or not, its package/root — or
  `Exhausted` / `NoDisplayArea` / `NoCandidate` / `Failed`; review JJ10). Each caller applies its one-line
  policy over it: `foreground` (readable-top-or-refuse, behind `foregroundWindow` and `frontAbove`) and
  `overlayFront` (only an overlay winner) — no policy flag in, no reason-sniffing out. Candidates are the application windows (as shipped, own and PiP skipped) ∪ ENABLED
  overlay candidates, over EVERY window type by `layer`; the first decides. A LARGE unreadable system
  window refuses `FRONT_UNREADABLE` (review BB1 — never read the window beneath what may be an offer
  overlay; a small one is skipped without a fetch); a cached overlay whose root vanished →
  `FRONT_UNREADABLE`. **Root-fetch budget** (review CC5/DD4): at most `MAX_SCAN_ROOT_FETCHES` = 8 root
  fetches per walk — EVERY fetch is charged, including a memoized CANDIDATE's revalidation fetch; exhaustion refuses `SCAN_BUDGET`, never falls through — dozens of large readable non-overlay system
  windows cannot make every frame fetch them all and thrash the 64-entry cache. On the overlay walk a
  CACHED enabled application window decides "no overlay in front" without a root fetch (review FF3 —
  its root would never be mapped). A
  DoorDash toast is never a candidate (DoorDash has no `offerOverlay`); an Uber toast/puck fails size.
- **D5 — an enabled overlay on top IS the frame (review BB5).** **ONE three-valued active resolution**
  (review HH1, replacing the FF1/GG1 clauses; the #1149 N3/U2 pattern): when any overlay platform is
  enabled, `snapshotForEvent` calls `getWindows()` ONCE (a THROWING enumeration is no enumeration —
  review HH4 — not an empty list) and `AccessibilitySource.resolveActive` — shared VERBATIM with the
  topology path — answers over that one list: **Enabled / NotEnabled** — the single flagged window
  (`activeFromEnumeration`, review FF2, the ONE owner of "which window is active") whose FRESH root
  (`rootOf`, never a memoized package) is readable with a non-null package, split by enablement;
  **Unknown(window)** — flagged but its root is unreadable or package-less (never "not enabled");
  **Unknown(none)** — none flagged, or ≥ 2 mid-transition. The overlay scan runs off the active
  WINDOW's layer — it never needs the root — so it runs for Enabled AND Unknown(window): an enabled
  overlay in front is the frame either way. When it finds none: Enabled → the active window is mapped
  through the one window builder (`getWindowSnapshot` — a focused overlay, the card IS the active
  window, is therefore counted and carries its `WindowContext`, review HH5); Unknown(window) → ONE
  `rootInActiveWindow` read stands in only if it provably IS that window (same non-negative window id)
  and then follows EXACTLY the resolution its package calls for — enabled → mapped through the one
  window builder, not enabled (our bubble touched while its enumerated root is null) → the front-window
  read (reviews II1/JJ1: the frames the pre-#1152 code read); a null, negative or mismatched id → the
  frame is SKIPPED `FRONT_UNREADABLE` (the topology path
  emits nothing for Unknown(window), `topologySkip{FRONT_UNREADABLE}`); Unknown(none) (zero or ≥ 2 flagged — e.g. an overlay taking focus mid-touch) → the
  native root's OWN window is located in the list BY ITS ID and resolved as the active one, overlay
  scan included (review JJ2); only a native root not provably in the list (negative id, absent) takes
  the pre-#1152 read (the topology path emits nothing for Unknown(none)); NotEnabled → the front-window read (D4) over the same list. With no overlay
  platform enabled the #1148 path is unchanged (no enumeration, H4). **Taps keep #1149 U2's fail-closed
  rule** (review HH2): ≥ 2 flagged active windows give `getLiveWindowRoots` NO active root (keep-all
  scoping), never a trusted `rootInActiveWindow`. A root fetch that THROWS on a size-passing system
  window is a possible overlay exactly like a null root (review HH3). The walk covers the windows ABOVE
  the active one (`FrontWindowWalk.overlayFront` → `frontAbove`, every window type —
  review CC4: an application window, not ours and not PiP, above the overlay means the overlay is not
  frontmost and the active root is read) — whichever window fired. While an enabled overlay is the
  front, EVERY content/state resolution reads it: the covered window's bursts and the overlay's can
  never alternate and flap R0 offer ↔ map (the #1148 F1 class); `FrameGate`'s identity dedup
  collapses the repeats. On THIS path only an unreadable window that may BE an overlay refuses the
  frame `FRONT_UNREADABLE` — a LARGE system window, or a selected overlay whose root vanished (review
  CC7 as narrowed by DD6; otherwise the covered window would interleave with the overlay across its
  animate-in / tear-down frames). An unreadable APPLICATION window above (our bubble tearing down, a
  platform popup, a foreign panel) cannot be an offer overlay and is no barrier here — the active
  enabled root stays the ground truth (#1148); the bubble path keeps refusing on ANY unreadable window
  on top. An exception during the scan means "no overlay" (review DD7). Budget exhaustion refuses
  `SCAN_BUDGET`. Safe by construction: the overlay is ON TOP, so this is never the hidden-activity
  shape F1 removed. (Review EE1's refusal on an unreconciled active identity was SUPERSEDED by FF1:
  refusing whenever two unsynchronised reads disagree dropped every frame while the list was empty or
  stale — service just bound, a window transition, a finger on the bubble.)
  An overlay that IS the active window is the Enabled active window (HH5, mapped through the window
  builder). A SELECTED overlay that fails
  to map is skipped `MAP_FAILED`, retried on the next frame (review DD1, reversing BB9: a map failure
  does not prove the overlay left, and reading the covered window re-opens the interleave) — only "no
  overlay selected" reads the active root. When the active
  window is NOT enabled (our bubble, the launcher), the overlay is reached by step 3's
  `foregroundWindow` (D4). Every overlay frame is counted, `overlaySnapshots=n`, in ONE place — the
  shared `getWindowSnapshot` builder (review FF6) — and the count MEANS "an offer overlay was read": a
  mapped `TYPE_SYSTEM` window counts only when it passes the overlay probe (review JJ3, memoized — no
  fetch for the walk's own candidates); an active system window that is not one (a dragged puck) is
  still mapped, as before #1152, but not counted; every scan is counted,
  `overlayScans=n` (review CC9). **Cost, accepted (CC9):** with an overlay platform enabled, every
  event-path resolution pays one `getWindows()` enumeration (memoized verdicts keep root fetches
  out of it). There is no safe pre-gate: in release the verdict cache never clears until #1151 lands
  the topology stream, so a cached "no overlay above" verdict could hide a new card. The content
  coalescer stays ONE burst (review CC8 reverted BB3's per-platform key: the resolver never reads
  the burst's package/window, so a second key only mapped the same overlay twice per burst pair).
  **State-machine consequence, accepted (review CC12):** while an enabled CROSS-platform overlay is
  on top (an Uber card over a DoorDash dash), R0 follows the overlay's platform — the covered dash's
  transitions are unobserved for the card's lifetime and its settle park (§3) is dropped when R0
  leaves its surface. Two platforms visible at once is the multiplatform problem tracked in
  [#251](https://github.com/sjtrotter/gig.log/issues/251) /
  [#826](https://github.com/sjtrotter/gig.log/issues/826), deliberately not solved here.
- **D6 — topology emits at most ONE window, by the event path's rules** (review CC2/CC3/DD3). With the
  active window ENABLED, the event path owns it and never reads a non-active application window above
  it, so `WindowsChangedPipeline` emits ONLY an overlay winner — via `AccessibilitySource.overlayFront`,
  the SAME helper the event path calls (activity 2 / overlay 5 / non-active DoorDash sheet 9 → the event
  path reads the activity and the topology path emits nothing; a non-active sheet above its activity
  is no longer emitted either — that was the #1148 G6 shape, and it interleaved with the activity).
  With the active window NOT enabled (and not ours) it emits `frontAbove`'s single winner. Either way
  an unreadable window above is a BARRIER (nothing beneath it is emitted) and a foreign application
  window on top emits nothing; an overlay over a covered sheet emits the overlay only. The bubble-active branch emits the
  `foregroundWindow` result. The topology path takes its active window from the SAME enumeration
  through the SAME `resolveActive` (review HH1): Unknown(none) → nothing (`topologySkip{NO_ACTIVE_ROOT}`);
  Unknown(window) → the overlay scan, and nothing (`topologySkip{FRONT_UNREADABLE}`) when no overlay is
  in front; Enabled → an overlay winner only; NotEnabled → our bubble's front window or `frontAbove`'s
  single winner. A null package is never "not enabled"; a memoized package never bypasses the fresh-root
  check. (Declined, review HH8: a `windowId → root` memo to save the one per-burst `rootOf` — a cached
  node handle across bursts is a staleness hazard, for a one-fetch saving on a debug-only path, #1151.) Its refusals are counted in their OWN census, `topologySkip{…}` (review FF4 —
  `foregroundSkip{…}`'s contract is event-path frame loss). The DEBUG window-list line
  adds `area%=<int>` (the window's share of the display; `-1` when unknown) beside `titleLen` — no
  text.
- **Not in #1152:** release `packageNames` consent (#1151 — the topology path stays debug-only until it
  lands; D5 works in release because the overlay's own package is on the framework list);
  state-machine acceptance of a background-platform offer (#251/#826); any rule change. Nothing new
  is persisted — the window title stays unpersisted.

Not in #1148: `notificationTimeout` (stays 100 ms), TalkBack's subtree-only / focus-gated filters
(they discard observer evidence), `TYPE_ANNOUNCEMENT`/text events, and any change to `FrameGate`,
`Observation.identity()`, the classifier or the capture envelope schema.

**Census skeleton (M1a, #1145; hardened over four review rounds of PR #1160) — wired behind a NoOp sink (M1b, #1146).**
The UNKNOWN screen/notification census (Epic #1138, #1189) is specified by ADR-0011; this layer builds hash-only skeletons and publishes them to the opt-in debug uploader (#1182).
ADR-0011's 2026-11-13 amendment (§12 to §21, #1618, epic #1617) records the decided next design: skeletons from the
Play and sideload builds, opt-in; shape templates and click flags; the contributor tier and its word gate; probes in
place of fragment hashes; shadow mode, canary and rollback; click evidence (built by #1634); no region data; and the dasher-privacy
model (sampling, a daily upload window, Wi-Fi by default, HTTPS only, keyed storage, epoch pseudonyms, deletion). §13
(shape templates and click flags) is built by #1619 as the v2 wire schemas, sent only once the server accepts them
(*Wire versions* below); §13's local "this slot varied" flag is not: it needs per-variant state across frames, which
arrives with #1620's once-per-variant-per-UTC-day sampling, so #1620 owns it (and the wire field it needs). The rest
is not built yet; the bullets below describe what runs today, and each issue that builds a piece updates them.

- *Publisher stage* — `census.SkeletonPublisher`, injected into `AccessibilityPipeline` and `NotificationPipeline`, runs post-admission/dedup after capture and before the UNKNOWN rejection on UNKNOWN platform screens and notifications when `CensusSink.isEnabled`; hands the sink `CensusRecord(platform, fingerprint, skeletonJson, itemBytes, captureId?)`; `PipelineStats` counts skeletons / hashed / withheld / sink refusals / failures / `refused{reason}` under `census{…}` (rendered only when non-zero); the day is the observation timestamp's UTC calendar date (ADR-0011 §21, #1619; it was the device-local date before).
- *Matched skeletons (#1573, ADR-0011 §18)* — the publisher also builds, for every admitted screen carrying rot of a
  rule in an open parse-rot incident (`ParseRotTracker.rotRuleIds` ∩ `RecognitionIncidents.open`), that rule's
  `uinode.matched.v1` skeleton: the same builder and filters over the raw tree, plus the rule's own `redact` fields
  withheld (`RuleRedactionFields`, from the generation that classified the frame; a generation without the rule refuses
  `MATCHED_RULE_NOT_IN_GENERATION`). It is held (`MatchedSkeletonHold`, one per platform and rule, at most 16, no time
  expiry) until `RecognitionHealthMonitor` reports the visit confirmed (`RotVisitConfirmations`), so a pre-render
  frame is never sent. `AccessibilityPipeline` reads the census clear boundary once per admitted screen, before capture,
  and the held record is offered with it (`CensusSink.offer(record, boundary)`). `HttpCensusSink` admits it through
  the daily sample, then `CensusMatchedCap` (1 per rule, 10 a day), and lists the matched schema to the publisher only
  under a consent receipt of revision 32 or later. The worker's one batch id helper keys a matched batch, and each 413
  split half, on its items' bytes, which carry the rule id, under an `m-` prefix (`CensusApi.skeletonBatchId`; #1709,
  it was fingerprint and rule id before). Counts under `matched{…}`.
  **Invariant:** a matched frame never leaves without its `ruleId` and never under a v1/v2 id.
- *Click evidence (#1634, ADR-0011 §19)* — UNKNOWN taps only (`obs.target == UNKNOWN_TARGET`); a recognized tap sends
  nothing. **Acquisition:** `ClickEvidenceArming` (the sink's `clickEvidenceArmed`: census on, `uinode.clicked.v1` in
  the accepted ids, which `HttpCensusSink` drops below consent revision 33) is read once per tap in
  `AccessibilityPipeline.clickEvents()`; unarmed, nothing else is read (`UNARMED` counted). Armed, before
  `ref.release()`, the clear boundary is read, then `AccessibilitySource.clickWindow`: the source's own
  `getWindow().getRoot()` (never a parent climb: a failed `getParent()` would make a container the root and hide the
  screen above it), window id, root window id and package checked, mapped by the marking mapper
  (`toMarkedUiNode`), which compares each live node with the source BEFORE it is recycled and records its path over
  the MAPPED children. Not found → `SOURCE_GONE`; found twice, a cap hit (depth, node budget or the child-index
  limit: every breadth cut sets `TreeBudget.truncated`, so the screen path's truncation WARN now also names them) or a
  failed check → `NO_WINDOW`; a throw →
  `ACQUIRE_FAILED` in its own catch, so the click goes on. The window rides `PipelineEvent.Click.window`.
  **Classification:** `classifyClick` reads `interpreter.generation` once and returns it as
  `Classified.clickGeneration` (the click capture still masks with the cached screen's generation). The publisher
  (`publishClick`, after the content and platform gates and BEFORE `FrameGate`, whose UNKNOWN suppressor keys a tap
  on its detached node and cached screen target and would keep only the first of two taps on different windows or
  owners) matches the window with that generation's screens directly
  (`Ruleset.matchFirst`; no `lastScreenContexts`, `FrameGate`, health or shadow write); sensitive or noise
  (`passesContentGates(parsed)`) → `BLOCKED`; a recognized window is masked with that rule's `redact` from the same
  generation; an UNKNOWN window builds as an UNKNOWN frame. The owner is `actionOwner(node, UiOwnerShape)` on the
  node inside the window tree. `SkeletonBuilder.clickedOutcome` builds the v2 body and the `tap` (`ownerPath`,
  `tapPath` when the tapped node is not the owner, `generation` = `RuleIdentifiers.wire(id)`), paths found by identity
  in the pass-1 tree. **Selection (D7):** `HttpCensusSink` routes a clicked item to `CensusClickCandidates`, never the
  daily sample, the matched cap or the FIFO spool (a first-come rule would make the kept tap depend on order): per
  open UTC day at most 64 candidates by smallest `ClickedIdentity.selectionKey`, the body with the smallest sha256 per
  key; after the day ends the worker freezes the 10 smallest keys, in key order, into one immutable file and closes
  the day; retryable answers resend the same bytes and batch id (`CensusApi.clickedBatchId`, "c-"), final answers
  delete it, a 413 splits it in key order. Everything is deleted after seven days by observation day. Every change
  runs under the skeleton spool's lock with its boundary (`CensusSpool.underClearLock`), and `CensusSpool.clear`
  deletes the click files under that lock and bump, so evidence read before a deletion or identity reset is never
  written behind it. Counts under `clicked{offered,refused{…},build{…}}` and the upload stats' `clicked*`.
  **Invariant:** nothing from a window its own generation blocks, and no tap time or order on the wire or in the
  selection.
- *Wire versions (#1619, ADR-0011 §13)* — `SkeletonVersion` (contract) names `V1` (`uinode.skeleton.v1` /
  `notification.skeleton.v1`) and `V2` (`uinode.skeleton.v2` / `notification.skeleton.v2`). The publisher builds each
  kind in the NEWEST version the cached server policy lists in `acceptedSchemaIds`
  (`SkeletonVersion.newestScreen` / `newestNotification`); none listed counts `POLICY_UNSUPPORTED_SCHEMA` as before.
  So the debug build keeps sending v1 to a server that does not accept v2 yet (census#78 ships the server half first),
  and enrolment declares the v2 ids only when the policy lists them (`CensusEnrolSchemas.declared` filters
  `SUPPORTED_SCHEMA_IDS`: the four ladder ids, v1 first, then `uinode.matched.v1`, #1573, and `uinode.clicked.v1`, #1634). Both builders always build v2 and project to v1 with
  the DTO's `toV1()`: a shape reads `mixed`, the node flags take their defaults, notification actions drop. That is
  byte-for-byte what v1 emitted before #1619 (checked against the pre-#1619 golden when the golden moved to v2).
  The builders' `version` parameter defaults to `V1`, the one every server accepts; the publisher always passes it.
- *Shape slots (v2)* — a field no withholding step caught whose grammar kind is `mixed` and whose canonical value
  fits the closed `ShapeTemplate` list as a WHOLE value goes out as `{kind: "shape", shape: "<template>"}`, never a
  hash: money (`$#.##`, `$#`, signed `±$#.##`, `±$#`), the 12-hour clock (`#:## AM/PM` and its no-space and
  lowercase forms: one class for AM and PM), distance (`# mi`, `#.# mi`, `#.## mi`, the same in `km`), minutes
  (`# min(s)`, `# minute(s)`) and item counts (`# item(s)`). `#` is an integer with its digit count dropped (bounded:
  ≤ 3 digits for counts, the CurrencyShape ceiling for money); the sign's direction and a unit's plural are folded.
  `ShapeClassifier` (contract) is the only producer: it refuses anything over 16 characters, any non-printable-ASCII
  character (so a Unicode digit fits nothing and the JVM/ICU `\d` split cannot matter; fullwidth digits arrive as
  ASCII through NFKC) and any value with no ASCII digit, then full-matches one pattern per template. Its money figure
  is `CurrencyShape.FIGURE_CORE` byte for byte (`ShapeClassifierCurrencyPinTest`, `:core:pipeline`), so the census has
  no second currency definition. Because every PII step runs first, a caught value (`Apt 12`, a phone number, a
  PII id's text) stays `withheld`; a value outside the list keeps its v1 kind. `SkeletonShapePropertyTest` pins that
  no generated customer name, address, phone number or code, and none of the dasher's own name, greeting, account
  identifier or location-bearing label, becomes a shape in any text position.
- *Node flags (v2)* — `hasClickAction` (the node advertises `ACTION_CLICK`; Compose often does without
  `isClickable`) and `isVisibleToUser`, defaulting to `false` / `true` so a typical node serializes nothing new. A
  click rule binds through `UiNode.takesClick` (either flag), which is why both travel.
- *Notifications (#1189, ADR-0011 §10)* — `NotificationSkeletonBuilder` validates the platform via
  `Platform.fromPackage` and the original channel against the contract grammar. Its independent
  `SensitiveMarkerScan` scans all five original fields and actions, individually and whitespace-joined,
  before `CustomerTextMarkers.scrubNotif` and the shared two-pass `FrameFilter`; absent/blank, customer,
  mask and over-40-character fields emit constant `withheld`. `notification.skeleton.v1` carries five enum-ordered
  slots and a domain-separated fingerprint, and actions participate only in refusal. `notification.skeleton.v2`
  (#1619) adds `actions`: each non-blank scrubbed label, in order, cut at `NotificationSkeletonDto.MAX_ACTIONS` (8),
  judged by the same filter as the five fields and emitted as a slot of the same kinds (a hash, a coarse kind, a
  shape, or `withheld`); never the label. The labels are judged in a SECOND `FrameFilter` that first sees the five
  fields: a value caught in a field withholds the same label, but a label never seeds the fields' frame, so it cannot
  change their slots, the v1 bytes or the fingerprint (#1619 review S1, pinned by `SkeletonShapeTest`). The fingerprint
  ignores the actions and writes a shape slot's kind as `mixed`, so a notification keeps its cluster across versions.
  Both kinds are published only when the cached server policy advertises their schema (before the first
  policy, screens only); unsupported kinds count `POLICY_UNSUPPORTED_SCHEMA` per kind and never enter
  the spool. Batches are per schema, so a notification `422 batch_quality` cannot delete valid screens (#1252).
  Capture disabled/refused cannot bypass this publication gate. Publisher failures are fail-open to
  recognition; cancellation propagates. Notification publishing never calls `CensusEnvelopeSink.pair`.
  `census{…}` retains aggregate counts and adds nonzero `notifications` / `notificationRefused{REASON=n}`;
  INFO contains counts and rule/kind names only, never channel ids or payload text. CLICK skeletons stay
  OUT until clicks reliably carry their screen fingerprint. There are currently no committed field
  notification fixtures; seven explicitly synthetic envelopes exercise the builder. Export excludes
  click-context rows and reports an empty field corpus without failing; independent contract vectors remain.
- *Classify & draft (#1188, server v0.11.0 + the `census-contract/authoring/` package)* — on the census dashboard a
  trusted operator opens a cluster's wireframe, classifies the screen in the `Flow` vocabulary (+ `sensitive`/`noise`),
  marks anchors / parse fields / bind targets / redacts on numbered nodes, and the shared Apache-2.0 generator
  (`RuleDraft`) emits a fragment-schema JSON5 rule or REFUSES (weak anchors, PII-shaped literals, ambiguous ids, missing
  required fields, illegal class⇄shape, unsafe prefixes). The app owns the correctness gate (`CensusDraftRoundTripTest`,
  §2 of `02-rule-engine.md`); the server only renders a forms-only (no-JS) UI over the same generator, pins the trusted
  capture by its immutable row id, and stores one replaceable draft per cluster (deleted with its capture on
  withdrawal/retention; the operator's classification survives). Server-side details: `dashbuddy-census/docs/OPERATOR.md`.
- *Trusted-envelope uploader (#1200, S7c-B)* — only debug builds with census consent and the separate default-off
  “Share UNKNOWN captures” switch can send screen text to `/v1/envelopes`, which requires a trusted install.
  The capture bus holds at most 16 UNKNOWN screen envelopes, and the publisher pairs the same frame's capture ID to
  its accepted skeleton fingerprint; only paired envelopes are projected (device fingerprint and ruleset signature removed,
  timestamp coarsened to the hour), scanned locally across every JSON key/string, and spooled in `census/envelopes`.
  UNKNOWN screens get no rule redaction — only the marker backstops — so a capture can still contain customer details,
  and the server operator can read them. Trusted installs are the operator's own device today.
  Envelopes follow a drained skeleton spool; pairing only queues work, and projection/scanning run on IO.
  Sharing off or an identity boundary forgets held, queued, and spooled envelopes, serialized against the writer.
  A `not_trusted` response turns sharing off and invalidates the sink; every non-debug build (Play, sideload) binds
  `NoOpCensusEnvelopeSink`.
- *Consent (#1621)* — the census turns on only through the disclosure on Settings > Data & privacy > Census, in every
  build; the developer switch is gone. Accept writes the switch, a `CensusConsentReceipt` (a `ConsentReceipt` plus the
  census endpoint it was given for) and the platform and Wi-Fi choices in one `dev_settings` edit; Not now and the
  switch turned off write a declined receipt. `CensusConsent.of` (`:domain`) is the one rule: ON only with the switch
  on and a granted receipt for exactly the current `censusBaseUrl`; no receipt (an install from before the disclosure)
  is OFF, another endpoint is `ENDPOINT_CHANGED`, which is off until the dasher accepts again. Every upload stage reads
  `DevSettingsRepository.censusUploadEnabled` (ON, in every build since #1620), the worker's admission check included,
  so a changed endpoint stops uploads. A server revoke turns the switch off and keeps the receipt. The choices are read
  by the uploads (#1620, below).
- *Uploader (#1182; every build since #1620)* — every build binds `HttpCensusSink` (`:core:data` main
  `CensusSinkModule`) behind the census consent (#1621); the capture bus and the envelope sink stay per build
  (`NoOpCaptureBus`, `NoOpCensusEnvelopeSink` in the release variant the Play and sideload builds both resolve), so no
  screen text leaves those phones. `NoOpCensusSink` is gone. `offer` only calls `trySend` on a
  256-item drop-oldest channel; one IO consumer queues a record only for a platform the census choices cover
  (`CensusChoices.platformsAmong`, else `platformNotChosen`) and only the UTC day's first skeleton of its variant
  (`CensusDailySample` over `CensusSampleKey`, `:domain`; a repeat counts `sampledRepeat`), then writes atomically to
  `filesDir/census/spool/`. **The sample key never reads words (#1620, ADR-0011 §8):** schema, platform, platform app
  version, then for a screen the structural fingerprint, per-node flags and text-field names, and for a notification
  the channel, kind and slot layout (never its fingerprint, which covers slot hashes and kinds), with per-slot
  `shape:<template>` or `text`; a
  hash, a `words:N` count, `digits`/`mixed` and `withheld` all read `text`, because each depends on the text on screen
  (often a customer's or a store's) and would sample per customer. The per-day presence and a local count live in
  `filesDir/census/sampled.json` (two days kept, never uploaded, inside the backup-excluded `census/`).
  Both skeleton schemas decode through `CensusSkeletonSchema` in the same spool; rejection codes derive from
  the contract enum. **Enrolment declares what the policy accepts (#1522):** a pending identity first reads
  `GET /v1/policy` and declares `SUPPORTED_SCHEMA_IDS` filtered to the policy's `acceptedSchemaIds`, in
  `SUPPORTED_SCHEMA_IDS` order (`CensusEnrolSchemas.declared`, `:core:data`, the one owner; the stored policy's
  accepted-id parse is the same object's `acceptedIn`). A fetched policy is stored as the enrolled refresh stores
  it; a failed read declares screens only and never writes the stored policy. Both attempts of the
  install-exists re-mint declare the same list. An empty intersection (the server accepts nothing this app
  builds) does not call enrol and records `enrol_rejected unsupported_schema`, with no HTTP status. Before
  #1522 a new identity always declared both schemas and a screens-only server refused it with 422 forever. Screens and notifications share the
  server-authoritative 300/day ledger and common 429 deferral; no client daily counter is introduced.
  The spool retains at most 2,000 records / 20 MiB, dropping oldest first; corrupt and oversized
  records are deleted and counted. **The daily window (#1620, ADR-0011 §21):** queueing never requests work (the
  five-minute and every-50/100 triggers are gone, and `CensusUploadScheduler` has only `enqueueNow`, `scheduleDaily`,
  `cancelManual` and #1622's `enqueueDeletion`, a run that sends no census data). `CensusUploadPlanner` (`:core:data`) draws `CensusUploadWindow.next` (a uniform `SecureRandom`
  time in the next UTC day), stores it (`census_next_run_at_millis`), and schedules the unique periodic work
  `census_daily` (24 h, `setNextScheduleTimeOverride`, UPDATE, tag `census_daily`) from the app's start, re-applying the
  stored time when Wi-Fi only changes (`UNMETERED` when on, `CONNECTED` when off; battery-not-low either way) and
  cancelling a waiting manual run, whose constraint is stale. The drawn time is a target: `beginDailyRun` (the start
  of a tagged run) redraws and lets the run send only if it started between the stored target and `LATE_LIMIT_MILLIS`
  (1 h) after it; a run held back longer by the network or battery constraint, one before its target (work a failed
  schedule update left in place) or one with no target sends nothing that day. Within the hour a send can still start
  when the phone reaches Wi-Fi or a charge, so the hour bounds, not removes, how far the send follows a shift's end
  (a skip logs INFO `census skipped cause=off_schedule`). The target is stored only after the work is scheduled for
  it, so a failed update never stores a target no work matches. A run consumes its target (removes it from the store)
  before it may send, and sends nothing if the next day's time fails to schedule, so a WorkManager retry of a failed
  upload inside the hour finds no target and sends nothing. Every run, manual included, then checks the current Wi-Fi only choice against
  `CensusNetwork.isMetered()` before sending (INFO `census skipped cause=metered`, no status written). The
  worker draws the next day's time at the start of a tagged run only, so the test build's Upload now (and the identity
  reset's run), which keep to Wi-Fi only too (`enqueueNow(wifiOnly)`), never move it;
  the override outranks backoff, so a failed run waits for the next day's time. The old `census_upload` (hourly) and
  `census_upload_soon` names are cancelled on every schedule. The choices are checked again when sending: health rows
  of a platform they leave out are not posted, and spooled skeletons and envelopes of an app unchecked after they were
  queued are removed unsent (`dropUncovered`, counted `platformNotChosen`); the envelope sink also refuses to queue
  them.
  **Platforms the server accepts (#1709).** The platform wire ids have one owner, the census contract's
  `CensusPlatforms` (`Platform.wire` reads its constants; `PlatformWireContractTest` pins the two sets equal), and the
  server publishes the ones it accepts as `/v1/policy`'s `acceptedPlatforms`. Each run reads that list from the policy
  it fetches (`CensusPlatformHold`); an item of any other platform is held: `CensusSpool.take` passes it over without
  counting it against the limits (an in-flight retry holding one loses its marker, so the rest go under a new batch
  id), `CensusClickCandidates.holdBack` rewrites a mixed frozen batch into its sent and held parts, and health rows of
  that platform are not posted. A held item is not sent, deleted or counted as rejected; its usual expiry still
  applies (the 7-day check by a skeleton's `day` or an envelope's own `timestamp`, `CensusPlatformHold.dayOf`, takes a
  stale held item to remove it; click evidence after seven days, health rows after eight), and so does `dropUncovered`.
  Held health rows count toward the run's held total. A missing or malformed list, or
  no policy read this run, holds everything (one WARN). One INFO line per run gives the held counts per platform wire
  (`census held instacart=4`), and a run whose only news is held items ends `held <n>`. A `bad_platform` answer for a
  policy that raced keeps the old handling. Because filtering can put one layout of two platforms, or two split halves
  of one layout, in separate batches the same UTC day, a fresh skeleton batch id is keyed on the items' bytes, not
  their fingerprints (below).
  A run selects at most three batches of 100 items / 900 KiB, preserving the builder's item bytes.
  A fresh `batchId = sha256Hex(sorted item JSON joined by "\n").take(32)` (`CensusApi.skeletonBatchId`, `m-` before a
  matched batch's; #1709, it was the sorted fingerprints before) and ordered spool IDs
  are atomically persisted in `filesDir/census/inflight.json` before sending. Retries send the same
  surviving IDs in order with the saved batch ID before taking new arrivals; removal clears the
  in-flight record. Accepted / duplicate batches are removed; batch-quality rejected batches are
  removed and counted by reason. 413 splits a batch in half recursively in the same run (at most
  seven levels); a singleton still refused is removed and counted as oversized, with one size-only
  WARN. 400 removes the batch, counts one bad request and emits one item-count-only WARN.
  Upload 401 re-signs at most once per run, across all batches and split halves, unless
  the server Date differs by more than 300 seconds; revoked credentials are wiped and consent
  switched off. 429 stores a deadline that gates the skeleton stage of every run (manual or daily);
  the daily cadence itself is never postponed, so health keeps posting. 408 / 5xx /
  transport failures use WorkManager backoff. Concurrent manual and periodic runs share a mutex.
  Enrollment persists the returned policy and retries the same pending identity after a lost reply;
  enrol 401 uses WorkManager retry.
  The complete application request data is the bearer, timestamp and signature (upload only),
  constant `User-Agent: dashbuddy-census/1`, `Content-Type: application/json`, and the body:
  protocol-required `installId` / `appVersion` / `schemaIds` on enrol, `batchId` + items on upload.
  Enrol carries the bearer without timestamp/signature; the unauthenticated, bodyless policy GET
  carries the same constant User-Agent. No other application metadata is sent. Every connection is HTTPS (#1620): the app's
  `network_security_config.xml`, referenced from the main manifest, refuses cleartext for every host with no domain
  exception, and `HttpsEndpointGuardTest` pins it and checks every quoted URL in shipped source is `https`.
  A conflicting pending ID is replaced once. An unusable Keystore key triggers a new random UUID v4
  and secret and re-enrollment: the old install is orphaned server-side, not withdrawn.
  The install secret is AES-256-GCM sealed by Android Keystore; credentials and spool are excluded
  from cloud backup and device transfer. The random install ID is a handle, not a device identifier.
  Logs contain counters / allowlisted reason codes; the settings screen shows the eight-character
  enrolled prefix and (#1185) a **Copy install id** button for the FULL id — a random handle, never the
  secret — because the server-side trust step (`POST /ops/installs/<uuid>/trust`) needs it.
  **Unknown identity (#1622):** a 401 for an enrolled ID that the clock does not explain (Date within 300 s) after
  the run's one re-sign, or a health 401 the same way, with no answer earlier in the run that proves the server
  verified this credential (`RunRecord.authorized`: health accepted / batch quality / budget, uploads accepted /
  duplicate / batch quality / budget / not trusted, across every stage), is a passing signature failure or a server
  that no longer knows the ID (a restore from a backup older than a deletion erases the install whole, census#88).
  The worker re-enrols the SAME id with the SAME key (`reenrol`; idempotent per the server contract) and sends once
  more; a refused or unanswered enrolment keeps the identity (outcome `unauthorized`, rate limits deferred) and the
  next run tries again. A 401 never mints (Sol S16): a new identity comes only from no usable credential (none, or an
  unusable Keystore key), a never-enrolled identity's 409, or the developer reset, which deletes first, so every id
  that uploaded stays deletable from the phone.
  **Sent record and deletion (#1622):** `CensusApi` hands the exact bytes of each skeleton, health or envelope body
  the server read (200, 400, 422) to `CensusSentObserver`, bound to `CensusSentLog`, which keeps only
  `CensusSentBatch.read`'s summary (kind, platform, day, node count, codes / formats / type-only / withheld counts;
  no hash, template, batch id or value) in `filesDir/census/sent.json`, `CensusSentBatch.KEEP_MILLIS` (7 days) and at
  most 60 requests; every read prunes expired entries and rewrites the file (a failed rewrite is retried by the next
  read or write until one succeeds), and the screen filters by
  `rememberNow` so rows leave while it is open. An observer failure never changes the request's result. "What
  gig.log sent" shows the stored daily target with the time left ticking. `CensusDataDeletion` (`:core:data`, the
  one entry point; #1579's wipe calls `requestHoldingLock()` under the lock it keeps) runs under `CensusUploadLock`: it stores a pending `CensusDeletion`
  in `dev_settings`, queues `enqueueDeletion` (a `census_delete` run, CONNECTED, exponential backoff from one minute)
  BEFORE the first attempt, cancels a waiting manual run, clears the skeleton spool and in-flight marker, invalidates
  the envelope sink and resets the health ledger, then sends a signed `DELETE /v1/installs/me/data` with an empty
  body with the key of the one enrolled install id the request binds at its first attempt. `CensusIdentityResetter`
  (test build only) never lets an enrolled identity go undeleted: under the lock it runs
  `requestHoldingLock()` for it and wipes only after that request is `DELETED` and resolved for the same id; otherwise
  it records `reset_refused` and keeps the identity (the developer screen says the server hasn't confirmed). A pending
  identity, or one whose key is lost, resets freely. No old key is ever kept (the retired-key store of an earlier
  round of #1622 was removed: it kept opening holes). A 401 the
  clock does not explain gets one recovery per attempt: `POST /v1/enroll` with the SAME id and key (idempotent; after
  a restore that erased the install it re-creates it), then the DELETE again; only that DELETE's 200 resolves. `CensusSpool.generation` is
  the clear boundary: `HttpCensusSink` tags each offered record with it and `append` drops a record tagged before
  a clear, so an outline in the sink's channel or consumer during a deletion is never written behind it. 200 stores
  the rows and the server's UTC day (only a parsed date); 401 (any cause: bad signature, clock, unknown id), 404/405
  (the server is not yet deployed with census#79), 429, 5xx and transport failures keep it pending with a
  `waiting` reason the screen words (unconfirmed / not yet / unreachable), the credential kept; no enrolled id stores
  `nothing_sent` ("No deletion was sent: this phone had no census ID at the time", never
  a claim about the server), which the worker clears on its next successful enrolment (`onEnrolled`); revoked switches the census off and stores `not_possible`,
  as does a bound id the phone no longer holds. A request is `resolved` only when the server answered AND the local
  clear succeeded (a failed clear is retried, uploads blocked meanwhile). Every worker run calls `resumePending()`
  first under the lock, whatever the consent: while unresolved it sends nothing else (INFO `census skipped
  cause=deletion_pending`), and a `census_delete`-tagged run never uploads. App start queues the retry run
  again for an unresolved request (`reconcile`). An unreadable stored state decodes as pending (fail closed).
  Deleting never changes consent; the switch is stop.
  **On-phone wipe (#1579):** Settings > Data & privacy > Delete everything on this phone. `WipeFlow` (`:core:data`) is
  a pure reducer, `step(state, event) -> (state, effects)`; `PhoneWipe` is its actor (one per opened confirmation, on
  the application scope) and `WipePhoneViewModel` + `WipePhoneDialog` (`:feature:settings`) render its state. States:
  Confirming, WaitingForLock, ReadingEnrollment, Asking, Choosing(reason, requestOpen), Committing, Wiping, Failed,
  Releasing, Left, Done. Every outcome (the lock, the enrollment read, the census answer, the 20 s dialog timeout, the
  commitment, Android's clear) and every choice is an event on one channel, handled in order, so a census answer that
  lands at any moment, the instant of the timeout included, is never lost, and a cancel accepted before the commitment
  is final. Rules the reducer keeps, pinned over every state and event by `WipeFlowTest`: nothing is deleted before
  the actor holds `CensusUploadLock` (a census run holding it is waited for with no deadline, with Cancel); enrollment
  is read under the lock and unknown (an unreadable store) is treated as enrolled, so `requestHoldingLock()` stores
  the request pending and queues `enqueueDeletion` before any network attempt; a confirmation (or `nothing_sent`) goes
  on, anything else is Choosing (Delete now or Wait, Cancel for `not_possible`) and a late confirmation still goes on;
  `WipeIntent` (`filesDir/wipe_committed`, excluded from backup and transfer; a synced temp file renamed into place,
  directory synced where allowed, accepted only with its exact content) must be written (CommitWritten)
  before Wiping is published or anything deleted, and a failed write is Failed with nothing deleted; the lock is never
  released while the request runs (Releasing waits for it, and so does Failed). The confirmation names the census
  request and what the server keeps (#1622's own strings) whenever one could be sent: the census on, any census
  identity stored, or a store that can't be read (`PhoneWipe.censusDisclosed`, live). `GigLogApplication.onCreate`
  calls `resumeCommitted()` right after injection and returns before the logging tree, state machine, projector and
  workers when a commitment is found: it takes the lock synchronously and clears. If Android refuses, `PhoneWipe`
  shows Failed(CLEAR) from the shell (`MainActivity` hosts `WipePhoneHost` over every screen) and keeps the lock and the
  commitment; OK drops the commitment, releases the lock and runs the deferred startup (rules unloaded until then, so
  recognition stays fail-closed). Dropping counts only when `WipeIntent.clear()` removes both files with `Files.deleteIfExists` (no `exists()` guard,
  which Android answers false on a filesystem error; any IOException or SecurityException is a failure), and the start
  reads the marker with `Files.readAllBytes` (`NoSuchFileException` = absent, any other error = UNKNOWN, held like a
  refused resume with Try again, never wiped on); on
  failure the failure stays (`Failed.commitmentStuck`, "gig.log couldn't clear its delete request. Try again.") with
  the lock held and startup paused, and the button retries. In the dialog's own flow a refused clear emits
  DROP_COMMIT -> CommitDropped / CommitDropFailed, and a stuck Failed leaves only on CommitDropped (`WipeFlowTest`). The clear deletes the census
  Keystore key (`KeystoreSealer.reset`), then calls `ActivityManager.clearApplicationUserData()` (`AppStorageClearer`):
  Android force-stops the package before it deletes the app's private and app-specific external storage (the
  commitment included) and its Keystore keys (`WipeScopeGuardTest` pins the writes outside that storage to the
  dialog's "stays" list: exports and gallery screenshots). A refused clear drops the commitment and shows Couldn't
  delete.
  **Contributor tier: eligibility, invitation, grant (#1625, ADR-0011 §15):** `ContributorEligibility` (`:domain`) is
  the one owner of the thresholds (census ON, census id enrolled ≥ 8 UTC calendar days by `CensusCredentialStore.enrolledAtMillis`, the server's own quarantine,
  a shift on ≥ 3 of the last 7 local days, ≥ 2 ended shifts, from `ContributorActivityDao` over `session_records`);
  recognition is never an input. `ContributorEligibilityReader` fails closed (any unreadable input is not eligible).
  Only a yes leaves the phone: `CensusTransport.requestContributorGrant` has no parameter and always sends
  `CensusApi.GRANT_REQUEST_BODY`, `{"eligible":true}`. `ContributorInvitation` is the invitation rule: open only when
  eligible, no shift running (`ShiftActivity`, bound in `:app` to `shiftRunning`), no live grant, no standing No thanks,
  no Not now younger than 14 days, no `grant_revoked`, no `install_too_new` younger than 2 days; it notifies only when
  not already offered since the last answer. `ContributorInvitationNotifier` asks `CensusContributor.inviteAfterShift`
  only on a running-to-ended change (never at app start), `SETTLE_MILLIS` (30 s) later so the read model has folded
  the ended shift (`collectLatest`: a shift that starts meanwhile cancels the ask), and posts on its own `census_channel`. `CensusContributor`
  (`:core:data`) holds the record (`ContributorDataSource`, `census_contributor`, backup-excluded; one JSON value,
  undecodable reads as empty, which holds no grant). Accept takes `CensusUploadLock`, runs `deletion.resumePending()`
  first and sends nothing while it is false, needs an enrolled credential, writes the granted receipt, then sends the
  one POST; 403 `install_too_new` / `not_eligible` / `grant_revoked` are stored as `GrantRefusal`, every other
  failure stores nothing. `mayUpload()` (the `ContributorGate` #1626 calls first; lock-free, so a locked upload can call
  it) and `watch()` (app start, on every consent / census id / deletion / record change) end a grant whose census
  consent is off, whose install id is not the current enrolled id, that a deletion request (`requestedAtMillis` ≥ the
  grant's `obtainedAtMillis`) followed, or whose UTC expiry day has come; `refresh()` (the state GET, #1626 calls it
  before a review session) ends it on expired / revoked / none and never creates a grant the phone does not hold.
  Every end clears `PendingContributorReviews` (the #1626 review queue) inside `NonCancellable`, and its write sets
  `reviewsClearPending`, cleared only after the clear succeeds; `watch()` re-runs an outstanding clear at start and
  `mayUpload()` runs it first and is false while it fails (Sol S5). An expired grant is re-offered after a
  later shift, never renewed silently. **Late responses (Sol S1):** a `DecisionVersion` is captured when Accept is pressed (the
  screen passes the one it showed): `ContributorRecord.generation` (moves on every answer, Stop and end),
  `census_consent_seq` (moves in the same edit as every census switch write: on, off, a decline, a server revoke), the
  endpoint, the census id and the latest deletion request time. It is checked after the deletion wait, before the POST
  (nothing is sent if it moved) and again before the answer is stored; any change gives `SUPERSEDED`. **A grant stores
  the version it was granted under (Sol S6/S7):** `ContributorGrant.standsOn(today, current)` (before its expiry day
  AND `version == ` the current `DecisionVersion`) is what `mayUpload()` and the status read, synchronously from stored
  state, so a withdrawal no watcher saw (census off then on, a decline right after the grant committed) can never leave
  a grant live; `answered()` also ends any stored grant in the same write and marks its reviews for clearing, and
  reconciliation ends a mismatched grant (cleanup, not safety). Before this: a grant the server issued after a decline is never stored, so nothing
  uploads under it, and it lapses on the server (the API has no route for a phone to drop its own grant). **Install
  revoked (S2):** `401 revoked` on the POST or the state GET ends the grant (`INSTALL_REVOKED`), clears pending reviews
  and runs `CensusInstallRevocation` (census off, envelopes invalidated, health reset, credential wiped; the contributor
  then records a `revoked` last run). That class is the one owner of the revoke steps: the upload worker and
  `CensusDataDeletion` call it too, under the upload lock they already hold (it takes none); `refresh()` takes `CensusUploadLock` for this. **Time (S3):** `watch()` also sleeps
  until the grant's expiry instant (start of its UTC expiry day, by the injected clock) and ends it then; `status`
  re-reads on a one-minute tick; the reviewer screen and the Census row derive "on" from `rememberNow()` against
  `ContributorGrant.expiryMillis`. INFO lines: `census contributor invited`, `request outcome=<token>`,
  `ended reason=<token>`; no count, id or day.
  **Contributor review (#1626, ADR-0011 §15; census#81 `docs/CLIENT.md` "Contributor tier"):** *Slot ids and the
  layout id* are `ContributorSlots` (`census-contract/contributor/`, Apache-2.0): the server's `SlotWalk` byte for byte
  (`windowTitle`, then pre-order `root/<child index>/…/<sorted text key>` over the tree as sent, wrappers included;
  the layout `L1` byte form), pinned by `ContributorSlotsTest` against vectors from an independent port of the
  server's code; `ContributorVariant` is the request scope, `ContributorRole` and `SlotClass` the closed lists (an
  answer off the class list reads `UNKNOWN`). *Words:* `CensusSink.collectsReviewWords` (HttpCensusSink: census
  enabled and `ContributorReviewIntake.wantsCandidates`, a stored grant and fewer than 3 candidates today) makes the
  publisher pass `collectWords`; `SkeletonBuilder` (v2 only) then returns `Built.reviewWords`, the canonical word of
  every slot whose emitted slot carries a hash, by slot id, kept only if `ReviewWordCover.shows`: first
  `ReviewAllowList.allows` (every NFC-lowercased letter run in `census/review-common-words.txt`, a committed, sha256-
  headed list of 5,000 lowercase words per language from orgtre/google-books-ngram-frequency, CC BY 3.0, or in the
  generated `census/review-rule-words.txt`, which `:core:pipeline:reviewRuleWords` builds from the imported rules'
  on-screen text keys and registers as a Java resource; a missing or corrupt list allows less), then the denylist
  (sensitive and customer
  markers, `ReturnTaskLine.hasRawName`, masks, the filter's own steps, digits, `@`, any colon-like character,
  greeting / account / note patterns and a case-insensitive place pattern), its node is outside
  `UnknownAddressBackstop.select`, and its canonical value is not on the frame's exclusion set: the value of every
  field (any node, the title) that is not eligible, whatever withheld it (one rule; Sol rounds 1 and 2).
  `ReviewWordCoverPropertyTest` runs the PII generators through every field position and duplicate. `ReviewWords` prints no word and is never serialized;
  `CensusRecord.reviewWords` is never spooled (the spool writes four named fields). *Queue:* `ContributorReviewQueue`
  (`:core:data`) is `PendingContributorReviews`, `ContributorReviewIntake` and `UploadedSkeletons`. `HttpCensusSink`
  offers a record after `spool.append`; `offer` checks `ContributorGate.mayUpload()` (a `dagger.Lazy`, so the grant's
  owner and its queue have no cycle) outside its own lock, then keeps a v2 screen once per layout id, at most 3 per
  skeleton day and 6 in all, dropped after 7 days; a layout sent or deleted is not taken again that UTC day. Stored
  (`filesDir/census/review/queue.json`, temp-and-rename, inside the backup-excluded `census/`): the spooled item JSON,
  its sha256, layout and days; the words and the held words are in-memory maps. `CensusUploadWorker` reports a skeleton
  batch accepted with no rejected item (`reportUploaded`, fail-open; a mixed answer or a duplicate proves no item) and the matching candidate gets `uploadedDay`;
  `readyOn(today)` is `uploadedDay < today` (the classes come from the next release). `clear()` empties both halves, moves `generation`
  and throws if the file stays; `hold` and `offer` drop an insertion made under an older generation. Expiry (7 days) is enforced on load, `candidate`, `wordsFor`, `uploaded` and in `entries`
  over a minute tick, persisting the cleanup. *Session:* `ContributorReviewer` takes `CensusUploadLock` for `open` and `send` and checks
  `mayUpload()` first and before every request; the view model runs `CensusContributor.refresh()` before `open`, never
  inside the lock. `open` retries held words, then (only for a ready candidate) POSTs `classes` with the skeleton's slot
  ids (cap 1024) and builds `ReviewRow`s: `word` only for a hashed slot the release calls `CONSTANT`. `send`: `review`
  (confirmations: only rows shown confirmable, each slot's public `h`; roles from the closed list), the candidate then
  leaves the queue, `gates` for the confirmations, `words` only for pairs answered open (`ContributorRequests.words`
  refuses a word whose `CensusHash.of` is not its slot's hash); closed or refused words are held (memory, 16 per
  variant, 6 variants). `mayUpload()` is checked again right before `review`, after the credential read. A
  `GRANT_REQUIRED` or `INSTALL_REVOKED` refusal on any request throws out of the lock; outside it the reviewer runs
  `refresh()`, then drops the screen's words and the held words. The view model clears its rows, words and choices
  when `CensusContributor.status` stops reading ON, and a later session or Send answer cannot bring them back. Bodies are built by `ContributorRequests` only, compact, keys in the documented order; the
  transport (`ContributorTransport`, `CensusApiFactory.contributor`) sends them byte for byte, signed, and returns closed
  types (`ContributorRefusal`; a slot id off `[A-Za-z0-9/]{1,512}` or a hash off 16 hex is `INVALID_RESPONSE`).
  `ContributorReviewNotifier` posts "Screens to review" (id 107, the Census channel) `SETTLE_MILLIS` after a shift ends
  when a candidate is ready and the gate stands, once a UTC day per process; it shares `afterShiftEnds` with the
  invitation. UI: `ContributorScreen` lists the queue (ready derived from `rememberNow()`, at most 3 ready rows);
  `ContributorReviewScreen` (route `settings/census/reviewer/review/{reviewId}`, not a deep-link target) renders the
  rows, Send / Delete and Ask the developer. INFO lines: `census review sent
  confirmations=<n> roles=<n>`, `census review words accepted=<n>`; DEBUG `census review candidate kept waiting=<n>`.
  **Ask the developer (#1627, census#81 "Quarantine"):** the button shows only while the review is READY (so the grant
  stands) and opens `AskDeveloperSheet` (what goes, who can open it, 3 days; an optional `QuarantineNote` from the
  contract's closed list). The view model runs `refresh()` outside the lock, then `ContributorReviewer.ask` under
  `CensusUploadLock`: `mayUpload()` first; with confirmations and held words, `mayUpload()` then `gates`; then
  `mayUpload()` and `POST /v1/contributor/quarantine` (`ContributorTransport.quarantine`, body
  `ContributorRequests.quarantine`: `{"artifact":<unpadded base64url>,"note"?}`). The artifact is
  `ContributorRequests.artifact` only: the server's canonical form (`CensusSkeletonSchema.serialize` of the stored
  skeleton, then `confirmations`, `roles`, `words`, compact, every array present); `words` come only from
  `openWords(confirmations, words, open)`, `open` being the (slot, hash) pairs `gates` answered open in this call, each
  word checked against `CensusHash.of`. `409 gate_closed` (`ContributorRefusal.GATE_CLOSED`) is answered once with an
  empty `words`; `422 bad_artifact`, `503 quarantine_unconfigured`, `paused`, `budget_exhausted` and transport failures
  keep the candidate (`AskOutcome.NotSent`); `GRANT_REQUIRED`/`INSTALL_REVOKED` stop the session through `abort`. On
  200 the candidate is removed; `sha256OrNull(artifact)` equal to `artifactSha256` is `AskOutcome.Sent(expiresDay)`,
  otherwise `Unconfirmed` (WARN `census quarantine unconfirmed cause=hash_mismatch`, never resent); the removal, hash
  check and WARN run in `NonCancellable` (Sol round 1 S2). Sol round 1 S1: the transport tells a failure to connect
  (`TRANSPORT_FAILURE`: unknown host, refused connection, TLS handshake) from one after it (`OUTCOME_UNKNOWN`: a
  timeout or reset, a 5xx with no known error); `OUTCOME_UNKNOWN`, an unreadable 200 (`INVALID_RESPONSE`) and a
  cancellation while the request is out retire the candidate (`AskOutcome.MaybeSent`, `ReceiptUnreadable`; WARN
  `census quarantine unverified cause=<token>`) instead of inviting a second copy. The screen's ASKED
  phase shows the server's `expiresDay` ("deletes it by", 00:00 UTC that day). WARN `census quarantine gate closed;
  asking again with hashes only` on a 409; INFO `census quarantine sent
  confirmations=<n> roles=<n> words=<n> note=<bool>`. `ContributorQuarantineTest` canonicalizes like the server's
  `QuarantineArtifact.parse` and asserts byte identity and the hash; the privacy test runs the real skeleton builder.
  **Identity reset + run status (#1185):** when the server no longer knows an enrolled install (alpha
  database reset, withdrawn install) uploads 401 and, since #1622, the worker re-enrols the same identity itself; the developer screen's **Reset
  census identity** action (confirmation dialog) runs `CensusIdentityResetter` (`:core:data`) on the
  APPLICATION scope (leaving the screen cannot cancel it half-done; a failure is recorded as `failure`, never
  thrown) under the shared `CensusUploadLock` (moved to `:core:data` so the resetter and the `:app` worker
  serialize) in a non-cancellable section: `CensusSpool.clear()` FIRST (in-flight marker + its temp file, every
  queued record and temp file — a failed clear leaves the identity in place and the count truthful), then the
  sealed credential is wiped, then ONE DataStore edit drops the server policy and writes the `reset` outcome.
  Consent is untouched, and so is a server-imposed deferral deadline (Retry-After / exhausted budget is server
  policy, not identity state — a fresh id must not bypass it); only if consent is still on does it enqueue an
  immediate run with `enqueueNow(replaceQueued = true)` (REPLACE, so a manual run parked in WorkManager
  backoff cannot swallow it), which mints + enrols a fresh id (the old server install is not
  withdrawn, but since #1622 an enrolled one's data is deleted, server-confirmed, before the reset). The worker WARNs once per re-enrolment ("re-enrolling the same identity"; the
  per-process latch is gone with the stuck state it rate-limited, #1622). Every run persists ONE
  `CensusLastRun(atMillis, CensusRunOutcome, detail?, envelopesPosted, reason?)` into developer settings (`:domain` vocabulary, wire
  strings `deferred|enrolled|enrol_conflict|enrol_rejected|keystore_transient|spool_empty|stale_removed|
  uploaded|duplicate|rejected|oversized|bad_request|unauthorized|clock_skew|revoked|failure|reset`, decode
  fail-closed to `unknown`), EXCEPT a consent-off no-op (`disabled`), which writes nothing so the terminal
  outcome it would overwrite (`revoked`, `enrol_rejected`…) stays readable; the last decisive site wins, an
  otherwise idle run keeps `enrolled`, accepted/duplicate/rejected/stale totals summarize at the end of a
  drain, and three exhausted batches never claim `spool_empty`; an unresigned non-skew 401 is the consent
  check short-circuiting, recorded as nothing rather than `unauthorized`. An enrol 4xx carries the server's
  `error` decoded through the closed `CensusEnrolRejectReason` (`unsupported_schema|bad_request|unauthorized`,
  anything else `unknown_reason`; a stored unknown token decodes to `unknown_reason`), so the token reads e.g.
  `enrol_rejected 422 unsupported_schema`; the raw server string is never stored or logged (#1522). The screen renders it raw as
  `Last run <ago> · <token [detail]> · Queued: <n>` beside the identity line, with the queued count observed
  from the spool's own `queued` flow (the one owner of the count, fail-open to 0 if the directory is
  unavailable); the one new log line is INFO `census identity reset`, identifier-free. Census HTTP logging is VERBOSE, headers only, with bearer and signature redacted;
  neither enrollment IDs, secrets nor skeleton bodies are logged. Pipeline INFO `census{…}` includes
  spooled / dropped / corrupt / spool-oversized / server-oversized / bad-request / uploaded /
  duplicate / rejection / upload-failure counts.
  **Health (#1197)** — the local ledger records every admitted screen regardless of upload consent,
  keyed by (UTC day, platform wire, platform app version). Wire `admitted` means recognized frames,
  `unknown` means UNKNOWN frames, and `trips` counts local alarm edges; the complete rule map is
  retained and oversized reports are refused, never truncated. Bundled rules use the `dev` tag.
  With consent, each closed day posts as a singleton to `/v1/health` (at most three per run), with
  exact-revision acknowledgements. Health is not gated by the skeleton deferral deadline. The ledger
  is generation-scoped and cleared on identity reset, and excluded from cloud backup and device
  transfer; no PII: rule ids, platform wire, version strings, counts.
- *Wire contract* — the Apache-2.0 package `cloud.trotter.census.contract` (the `census-contract/` build, #1173): `UiSkeletonDto` /
  `UiSkeletonNodeDto` / `TextSlot` + `SkeletonSchema` (`uinode.skeleton.v1` and `.v2`, ADR §1 and §13 — no plaintext slot,
  no bounds; a per-node `text` map keyed by `UiNodeTextField.wire`, each value `{h?, kind, shape?}`, `h` present
  iff `kind` is `words:1..8`, `shape` present iff `kind` is `shape` and then a `ShapeTemplate` wire; a v1 item that
  sets any v2 field is refused at construction, and a v1 item that merely CARRIES a v2 key (`hasClickAction`,
  `isVisibleToUser`, `shape`, `actions`), even at its default value, is refused at decode (`V2WireKeys`, review S2); the contract adds the `bad_shape` rejection reason for
  the server; invariants checked at construction AND on decode, incl. well-formed UTF-16
  without U+0000 for class/id/stamps (`WireStrings`) and a real calendar `day`; 64 KB item cap measured
  once by `SkeletonSchema.measure`); `CensusHash` (§3, `sha256("census.v1:" + canonical)` → 16 hex,
  fail-closed to `withheld`, where `CensusHash.canonical` — a fixed point — is the value after the census glyph
  fold `TextFold.foldForCensus` (FORMAT strip by code point, then NFKC, then dash fold; `TextFold` also
  owns the sensitive scan's boundary-preserving form `foldGlyphsPreservingSupplementary`, byte-for-byte
  the pre-#1160 normalizer; `SensitiveTextMarkers.findMarker` scans it AND the STRIPPED form — that same
  preserving output minus its supplementary-plane FORMAT code points (`TextFold.stripSupplementaryFormat`),
  never `foldForCensus`, which is census-only (WW1) — the second only when the preserving OUTPUT carries a
  supplementary FORMAT code point (judged on the emitted string, AG1), and drops on either hit, #1160
  reviews RR1/UU2/UU8/WW1), trimmed, with every
  census-whitespace run collapsed to one ASCII space; the builder hashes the judged string via
  `CensusHash.ofCanonical`); `KindClassifier` (§1's two-stage grammar, code-point based);
  `CensusFingerprint` (§8: wrapper-to-forest over a synthetic root, every string LENGTH-PREFIXED so the
  encoding is injective, digested through `sha256OrNull(ByteArray)`); and the static gates
  `ResourceIdGrammar.isStaticShape` / `ClassNameGrammar` (the DTO enforces `ResourceIdGrammar.isWireId` —
  a static shape or the reserved sentinel `~` — and `ClassNameGrammar` at construction and decode) — a
  dynamic id (a per-frame-UUID Compose test tag) or a non-static class is ABSENT (null) on the wire and in
  the fingerprint; an id `IdPathJudgement.isStaticId` rejects because its name part trips a
  frame-free customer-PII predicate (`row_Deliver_to_Sam`) is emitted as the sentinel `~` (only a
  grammar-dynamic id is null); and the frame-level containment rule likewise EMITS the sentinel `~` (`ResourceIdGrammar.FRAME_WITHHELD_ID`) in place of a static id carrying an identity
  run of the same frame (`chip_Adam` beside `customer_name` "Adam"), so the node keeps its place in the
  fingerprint's structure, and makes absent a non-wrapper class carrying a customer-name run. The golden vectors live with the
  contract's tests (never in the APK).
- *Shared vocabulary* — the anonymous-wrapper predicate (`cloud.trotter.census.contract.AnonymousWrappers`,
  owned by the contract build and imported by the core model) is the one `UiNode.stableHash`
  also uses (algorithm unchanged, pinned by `UiNodeStableHashPinTest`); the customer-PII shapes moved
  byte-for-byte from the test-only `SnapshotRedactor` to `domain.privacy.PiiShapes` (app licence;
  `SnapshotRedactor` delegates, `PiiShapesParityTest` pins it; `PiiShapesIcuGuardTest` applies the ICU
  bare-`}` rule to every compiled pattern); `CustomerTextMarkers.ID_MARKER_TABLE` is the ONE owner of
  "what kind of value an id carries" — `IdMarker(suffix, kind, runtimeScrub)`, kind NAME / ADDRESS /
  EXACT / PERSON_OR_MERCHANT / CONTENT, runtime scrub ALWAYS / NEVER — and `ID_MARKERS` is its ALWAYS
  projection: #1314 adds `gift_recipient_name` (NAME, idProtect): the 8.101.8 gift order's recipient — found by the 10-11 pull; the gift arm also carries `dropoff_customer_unavailable`'s Contact entries because 73 wins a combined frame (#993 doctrine); #1160 added `order_cx_name`, `tvTitle` and `tvLastMessage` to the runtime UNKNOWN scrub,
  all ALWAYS on the id alone (review round 11: no value-shape gate — "李明", "de la Cruz" read as chrome to
  any shape — so an UNKNOWN sheet title under `tvTitle`, "Pick up order", loses its X-Ray line, ADR residual
  11); the recognized `doordash.screen.chat` / `chat_conversation` rules
  redact `tvTitle` (customer-name normalized) and `tvLastMessage` (plain); the corpus intake's PII-id list IS the table (`ID_MARKER_SUFFIXES`, the former intake-only ids as
  CONTENT / `NEVER` rows — one list, one `endsWith` match, #1160 AL3). Intake id matching is `endsWith(ignoreCase)` against
  that one table (`CustomerTextMarkers.idMarkerFor`) — accepted cost: `rating_description_text_view`
  ("Raise to 50%", two Dasher-Rewards fixtures) is masked at their next re-intake. The frame-rule
  off-switch exists only as `census.diagnostics.DiagnosticSkeletonBuilder` in `:core:pipeline`'s TEST
  FIXTURES (`src/testFixtures`, consumed by `:app` tests via `testFixtures(project(":core:pipeline"))`) —
  never in `main`, guarded by `DiagnosticsNotInMainTest`.
- *The filter* — `core.pipeline.census.SkeletonBuilder` (typed API: `Platform`, `LocalDate`; build/outcome/
  refusals/envelope), with the per-frame state in `FrameFilter`, the run vocabulary in `LetterRuns` and the
  frame-free id judgement in `IdPathJudgement` (split by #1160 review round 12). A
  `SensitiveTextMarkers` hit on the raw tree or title yields no skeleton (a caller may pass the verdict
  it already computed, bound to that exact tree instance; a mismatched one is ignored); a FAILED marker
  scan is `BUILD_FAILED`, not a sensitive frame. Per field: step 1 is the node's own RAW id
  (`ID_MARKER_TABLE`, via `IdClass`); steps 2–8 judge the CANONICAL form (a fixed point
  or none — a value with no canonical form is withheld; the canonical form alone decides the 40-char cap,
  and a value with more than 4 × 40 non-FORMAT, non-whitespace code points is capped WITHOUT folding —
  4 is the longest canonical decomposition, checked exhaustively by `SkeletonLengthBoundTest`)
  and, when it differs and is itself within the cap, the RAW trimmed form — either hit withholds; only a
  `words:1..8` survivor hashes, on the judged canonical form. The FRAME-LEVEL duplicate rule then
  withholds (a) any field whose canonical value is a seeded EXACT value — value-judged anywhere in the
  frame, or the text/desc of a NAME, ADDRESS or EXACT id — and (b) any field containing a letter run
  (≥ 2 letters in code points, `CaseFold`-folded) of a NAME id's text (else its desc). NAME run-seeding
  is reserved for ids whose value is ONLY ever a person's name (`customer_name`, `order_cx_name`); a
  reused id that is a person or a merchant (`user_name`) is PERSON_OR_MERCHANT — exact-seeded, plus letter
  runs (≥ 3 letters) only when its value reads as a person's name (≤ 2 letter-only Capitalized tokens,
  optionally plus one trailing initial — "Riley S"; never "In-N-Out Burger", "7-Eleven" or "Jack in the
  Box") —
  and a value that may be chrome (`tvTitle`, `tvLastMessage`) is EXACT — exact-seeded only (what a kind
  seeds is the kind table's `seedsExactValue` / `maxRunSeedTokens` / `minRunLetters` /
  `personNameShapeOnly` / `runsGuardClasses`; its source is `nameRunSource` — usable text, else desc); the `idProtect` rows (`customer_name`, `order_cx_name`,
  `user_name`, `tvTitle` — not `tvLastMessage`) also add their WHOLE value (≥ 3 code-point letters, a
  single token included, no name-shape gate) as an id-only run, matched across id separators; the address ids are ADDRESS (exact only — address vocabulary
  is common English); CONTENT ids (`description_text_view`, the instruction bodies) and masks seed
  nothing. The same containment, over every contiguous join of camel segments ACROSS separators
  (`row_mc_kenna`), replaces a node's static id with the reserved sentinel `~` (`chipAdam` beside
  `customer_name` "Adam", `search_bar` beside `tvTitle` "Search") so the fingerprint's STRUCTURE never
  depends on the customer; a class carrying a customer-NAME run is absent (`com.x.RileyButton`,
  `androidx.RileyButton`) unless it is a KNOWN framework class (`FrameworkClasses.KNOWN`, exact names: the
  inventory `census/framework-classes.txt` — `android.view.View` subclasses only, 233 names under a
  `#sha256=` header (#1160 AL2) — generated from the RELEASE runtime classpath listed by
  `:app:censusReleaseClasspath` (AK4; the sideload build resolves the same library variants, #1414), diffed by `:app`'s
  `FrameworkClassInventoryTest` — regenerate with `-DupdateFrameworkClasses=true` — ∪ the corpus set). `IdPathJudgement.isStaticId` is
  memoized process-wide in a bounded LRU (512). A malformed (NUL / lone-surrogate) CLASS is emitted absent and counted
  (`Outcome.Built.malformedClass`); a malformed VIEW ID refuses the frame (`INVALID_TREE` — its identity
  classification cannot be verified, #1160 round 13). On the id path the PII judgement is stricter-to-trigger: a
  lead-in withholds only before a Capitalized token and the name shape needs an uppercase-led
  (Capitalized or all-caps) first token and an uppercase initial (`deliver_to_label`, `tabB` travel;
  `chip_RILEY_S` and — the recall cost — `TAB_B` are absent). A `uid` (test-tag) value is judged by the id path on its
  bounded CANONICAL form, after the over-cap pre-check (`IdPathJudgement.namePartCarriesPii` — `chip_Riley_S`,
  fullwidth `chip＿Riley＿S`), then as text; a hit seeds the frame-wide exact set (#1160 AK1–AK3); a value that
  canonicalizes to nothing (FORMAT-only) is dropped, never a phantom slot (#1160 round 15). Each value is
  judged once per frame (memoized). `outcome()` never throws: every failure is `Refusal.BUILD_FAILED`
  (the #909 inertness rule); refusals are reasons, never text.
- *Tests* — `SkeletonCorpusTest` asserts ADR §7 (a)–(f) over the whole committed corpus (full-tree
  redactor parity with exactly one stated exemption, plus a negative control) and a seeded property.

Nothing calls the builder at runtime yet: the publisher stage, `CensusSink` and `PipelineStats` counters
are #1146 (M1b); the opt-in debug uploader is #1182 (S7b).

**The whole recognition + text-scrub layer assumes an ENGLISH device (#938).** Rule anchors and
BOTH text-marker SSOTs (`SensitiveTextMarkers.KEYWORDS`, `CustomerTextMarkers.MARKERS`) are literal
English strings, so on a non-`en` device recognition drops toward zero (survivable — everything
falls to UNKNOWN, and every non-debug build binds `NoOpCaptureBus`) **but the Pledge layers thin**: the
sensitive-screen backstop, the UNKNOWN-capture PII scrub, and the shareable-log scrub all weaken.
`CustomerTextMarkers.ID_MARKERS` (#910) is the one **locale-immune** defence — view ids don't
localize — and is the pattern any future translation work should prefer. #938 makes the boundary
*loud, not fixed*: `RecognitionLocale` (`:domain`, pure) decides, and the `:app`
`LocaleBoundaryNotifier` (bound to the `:domain` `LocaleBoundaryReporter` contract that
`AccessibilityListener.onServiceConnected` calls — recognition's own go-live edge, fail-OPEN)
emits one WARN per sensor start (ISO-639 code only, principle 7) plus a **once-per-install**
dasher-visible notice on its own `app_notice_channel`, remembered by the `app_state` DataStore flag
`locale_boundary_notice_shown`. **Translating anchors/markers is deliberately NOT done** — it needs
a non-English corpus, and until that exists a non-`en` device is a documented degraded mode, not a
supported one. (Distinct from #428, which bounds the app's OWN copy/TTS to en/es/fr — a different
assumption; the #938 notice copy itself IS translated into `values-es` since a Spanish dasher is
exactly its audience.)

**Recognition has a liveness signal (#937)** — the fourth member of the #909 silent-death family
(effect engine #914, bubble #916, odometer #917; the offer voice joined as the fifth in #991, §4).
Two pieces, both fail-OPEN and both inert to frame processing. (1) **Version stamping:**
`PlatformAppVersions` resolves the OBSERVED app's `versionName` (`CachingPlatformAppVersions` — one
`PackageManager` lookup per package per 10-minute TTL — two concurrent misses may both resolve, harmlessly — (positive AND negative results expire together,
#1197: the stamp now keys the daily health rollup, so a stale read after an in-place update is bounded
to ten minutes; a `PACKAGE_REPLACED` receiver was rejected as a sensing-hot-path cost), a lock-free
`ConcurrentHashMap` so a hit never waits behind another package's binder call, `catch (Throwable)`;
the `PackageManager` call is a lambda injected at the `PipelineModule` DI edge so the caching logic
is a plain unit test). `ObservationClassifier` stamps it onto every observation's
`ReplayMetadata.platformAppVersion` — classification is the one point that always runs AND knows the
package, since the capture stage is skipped wholesale on a disabled bus — from where it rides into
the capture envelope for free. Additive + nullable, and `Json.encodeDefaults` is false, so an
unstamped envelope is byte-identical to a pre-#937 one: the committed corpus and the parse golden
carry no such key and no test may require it. The cache is deliberately NOT invalidated on a package
update (a `PACKAGE_REPLACED` receiver was rejected as a sensing-hot-path cost; since #1197 the stamp
keys the daily health rollup, so a screen admitted inside the TTL after an in-place update is
attributed to the previous version — an exposure the 10-minute expiry bounds, not removes). The
resolved `package@version` pairs also ride the periodic `PipelineStats`
INFO summary — platform-app facts, PII-free. (2) **UNKNOWN-rate alarm:** `RecognitionHealth` (pure,
per-platform rolling window of the last `WINDOW_SIZE`=50 **admitted** screen frames —
post-`FrameGate`, so a dasher parked on one unruled screen contributes a couple of samples, not a
thousand) trips when the window is FULL and ≥`UNKNOWN_RATIO_THRESHOLD`=0.80 of it classified
UNKNOWN. Field-derived: a healthy dash measured near 16 % UNKNOWN on that same stream, so the
threshold sits 5× clear of the noise while a real anchor break drives the ratio toward 1.0.
`RecognitionHealthMonitor` owns the edges — package→platform via the registry (an `Unknown` package
is ignored; no platform literal anywhere), one WARN per platform per **process** (per-*dash* would
need `:core:state`, which depends on `:core:pipeline` and not the reverse), and the UNKNOWN cause joins
that platform's recognition incident (#1560, below), staying until the process restarts. The `:domain`
reporter contract is #938's inversion reused: the `:app` `RecognitionHealthNotifier` posts on the
shared `app_notice_channel`, whose id + copy live in one owner (`AppNoticeChannel`, ids 102 locale /
103 recognition, posted once per platform and tagged by its wire / 105 TTS health — 104 is the
separate `weekly_plan_channel`; `AppNoticeChannel.postNotice` owns the
ensure+PendingIntent+Builder posting shape all three notifiers call).

**#1036 adds the alarm's other half: matched-but-parsed-nothing.** #937 measures rules that stopped
MATCHING; DoorDash 8.93.7 removed the view ids every money parse anchored on while the text
`require` anchors kept matching, so recognition looked healthy for weeks as every parse died, and
the frozen corpus structurally cannot see that (#1029, re-anchored in §2). `Ruleset.matchFirst`
reports a `:domain` `ParseShortfall` for every branch that MATCHED while its parse yielded nothing
usable, on **two** triggers: every **evidence** field unresolved (total rot), or any
**shape-required** field null while others parsed (partial rot —
`ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE`). "Unresolved" is judged per field by the
`ParseFieldKind` the parse compiler emits in the same dispatch that builds the extractor
(`CompiledBranch.parseEvidenceFields`): `CONSTANT` (a literal, a `presence` check, an
`else`-bearing `conditionalEnum`, any `fallback`-bearing extraction) is excluded entirely — it can
neither evidence rot nor MASK a dead extraction beside it — `NULLABLE` counts when null, and
`COLLECTION` (`each`/`findAll`) counts when the list is **empty**, which is what a plain null check
missed on exactly the money surfaces (`payLineItems`, `orders`, `tasks`). Measured pre-validate (a
`DropParsed` validator is a declared decision, not rot) and reported even when a `Skip` validator
discards the branch — the case where a lower-priority text rule claims the frame and the rot leaves
no other trace. The classifier only CARRIES the shortfalls (on `Observation.Screen`/`Notification`);
both pipelines count them **post-admission**, beside the #937 sample, so debounced duplicates and
disabled platforms never enter the census. `PipelineStats.onParseShortfall(shortfall)` owns both
grains: a per-rule count rendered as `parseShortfall{<ruleId>=n,…}` on the periodic summary (loudest
8, `+k more`, rule ids and counts only, P7) and one WARN per rule per process under the
`ParseHealth` tag. Keyed by rule id ONLY (P8), and inert. The dasher-visible notice is #1560's, which
reads the same shortfalls (next paragraph). **#1049: a named parse field may be declared `optional: true`**, a
field that is legitimately empty on some healthy frames. It is still extracted, but it is left out of
`parseEvidenceFields` whether or not it resolves (so a resolved optional field cannot hide a dead one beside it), and
a rule whose every non-constant field is optional cannot report total rot: optional-only rules give up total-rot
coverage on purpose. The flag is a strict JSON boolean, on a named `parse.fields` entry only (a nested expression
carrying it fails to load), and never on a field the branch's resolved shape requires
(`REQUIRED_FIELDS_BY_SHAPE`, branch inheritance included): the partial trigger stays. `ParseFieldOptionality` owns
the check; `ParseExpressionCompiler` strips the flag before compiling the expression, and `RemoteRuleAdmission`
judges a notification customer field the same way. The annotated sites are `waiting_for_offer.sessionPay` (the
`earnings_pill` is a CAROUSEL that alternates the dash total with a `Weekly goal` render, on which `sessionPay` is
correctly null; 180 of the 2026-09-15 census, DoorDash 8.97.8, were the field-less "Looking for offers" variant) and
`.waitTimeEstimate` (branch 1 draws no wait card), `dash_along_the_way.spotSaveDeadline` and `idle_map.sessionType`
(a `conditionalEnum` with no `else`). `set_dash_end_time.zoneName` (an empty `starting_point_name` on committed
frames) and `pickup_shopping`'s item counts (a pre-render frame, 09-06/09-07 pulls, DoorDash 8.95.6) stay unannotated:
those are skeleton frames, and their shortfall is a lead to read. So every `parseShortfall` entry is read as a
possible defect, with no rule skipped (`OptionalParseFieldCorpusTest`). The WARN stays a once-per-process
breadcrumb rather than an alarm; **#1093 added the bind half**:
`Ruleset.shortfallOf` also lists every OPTIONAL `bind` target that resolved null on the matched
branch (`ParseShortfall.unresolvedOptionalBindings`, sorted bind names — a mandatory miss already
skipped the rule), and `PipelineStats.onParseShortfall` counts those under their own
`bindShortfall{<ruleId>.<bind>=n}` suffix with one WARN per rule+bind per process, leaving the parse
count untouched (`ParseShortfall.hasParseTrigger` is the split). Two sibling censuses joined in #1149, both for
`RuleAction` target binds that DID resolve a node, computed from the returned branch only:
`bindUnprovable{<ruleId>#<bind>=n}` (`ParseShortfall.unprovableBindings` + `unprovableReasons` — unreadable
children, more than 6 labels, or no letter-bearing label: the executor's label re-find can never run) and
`bindRefused{<ruleId>#<bind>=n}` (`ParseShortfall.refusedBindings` — no clickable owner in the package, or a
foreign bound node / owner walk: no `NodeRef` is emitted, the target is withheld); one WARN per rule+bind per
process each, tag `ParseHealth`, bind names and our own reason wording only. The receipt is the receipt: DoorDash
8.93.7 removed `expandable_view`, `delivery_summary_collapsed`'s optional `expandButton` resolved
nothing, and `EffectMap.diffExpandAction` — which emits only on a bound target — went silent for
weeks with no line of any kind (the dev noticed the manual tap). The rule now carries a second,
id-less arm (a clickable `hasNoId` row whose subtree says `This offer`), and
`UiInteractionHandler.findNodeByBounds` (the only strategy that can re-find an id-less, text-less
container) accepts a clickable same-class node overlapping the ref by ≥ `RELAXED_BOUNDS_IOU` (0.5,
sharing `ClickCandidateRanker.boundsIoU`) beside the exact match, descending past it so a wrapper
cannot hide the tighter child. **Geometry is not identity** — the guards that came out of three
adversarial rounds: (1) EVERY bounds-derived candidate (exact rect or overlap) must carry the bind's
own subtree labels — `NodeRef.labelHintHashes` (sha256s of the bound node's letter-bearing
`allText` entries, ≤ 6, normalized by the one `NodeRef.hintKeyOrNull`; amounts and counts are never
hints because they repeat across a surface; HASHES because the ref rides `DeferredAction` into the
journal and snapshots and a subtree label can be anything the platform renders) and ALL of them must
appear among the candidate's live `collectLabels` (one shared label is not identity); a hint-less
pre-#1093 ref admits an exact clickable match only. Without this a row captured 400 px low
mid-animation, or a control sitting at the exact captured rect, would take a label-free tap. (2) A
zero-area ref rect skips the walk (no evidence → manual). (3) `ClickCandidateRanker` requires a
UNIQUE best overlap — a wrapper and its child at the same IoU are a tie, and a tie aborts (#734).
(4) The walk decides NOTHING about identity: every clickable same-class node at the rect or
overlapping it is a hit, an exact NON-clickable match is skipped and descended (the strict click
climbs to the nearest clickable ANCESTOR, so ranking a shell above its clickable child would tap
outside the row), the walk ALWAYS descends (pruning at an exact clickable wrapper handed the tap to
the wrapper), and each hit records the hits it is nested inside; verification then rules — an
UNVERIFIED descendant says nothing about its parent (a stray child with one label must not evict the
row), and two VERIFIED candidates nested in each other (a clickable wrapper inheriting the row's
labels) are undecidable and ABORT to manual (round 4; a max-overlap pick chose the wrapper,
supersession guessed the row) — checked AFTER the #788 active-window scoping, among the retained
candidates only, so a nested pair in a background window cannot abort an unambiguous foreground tap
(round 5; `UiInteractionHandlerTieTest` runs the two-root sequence through the real handler). (5) The `bindShortfall` census is keyed structurally by (rule, bind) —
a dotted string merged `(a.b, c)` with `(a, b.c)` — and rendered `rule#bind` with `#`/`%` escaped in
each component so the render cannot merge two pairs either. The sha256 helper lives in `census-contract/` (`cloud.trotter.census.contract.sha256OrNull`, #1173) so `NodeRef` can hash
without a second digest site; `:core:pipeline`'s `sha256OrNull` delegates to it. The
rule's id-less arm requires the chevron's `Expand` contentDescription too, since `find` visits
ancestors first and an id-less clickable ancestor containing `This offer` (the 07-17 frames) would
otherwise be bound ahead of the still-present id-bearing pay node (`ActuationBindingResolutionTest`
pins that the id-less arm never steals an id-bearing target, mirrors the walk's pruning exactly, and
replays the shifted-ref sequence). Re-anchoring changed the bind's content-pinned capability key (#422), so
consent is re-asked; the same corpus shows the real
finds (`delivery_summary_expanded`/`_collapsed`, `waiting_for_offer`, `timeline`).

**#1560: one recognition incident per platform.** A platform update can break recognition two ways —
its screens stop matching (#937's UNKNOWN rate) or its rules keep matching and read nothing (#1036's
shortfalls) — and the dasher gets one notice for both. `RecognitionHealthMonitor` is the one incident
owner per platform; the decisions are pure: `RecognitionHealth` (unchanged), `ParseRotTracker` and
`RecognitionIncidentBook`. *Causes.* (a) The UNKNOWN cause joins the incident on `RecognitionHealth`'s
once-per-process trip and leaves only with the process; it does not recover by rate because of a
**known limit**: `UnknownSuppressor` (`FrameGate.kt:104,134`) admits at most 200 distinct UNKNOWN
frames per burst and re-arms only after a 30-minute gap, so past the cap no UNKNOWN frame reaches the
monitor and a rate could not tell recovery from a live break. (b) Parse rot counts **shape-required
field** rot only (`REQUIRED_FIELDS_BY_SHAPE`: offer, post_task, session_ended); total rot of shapes
with no required fields is not counted here; #1049's `optional` cleaned the census baseline and left this rule
unchanged. Rot is
counted in **occurrences, one per visit**: a rotted offer that falls to UNKNOWN is admitted once per
countdown tick, because UNKNOWN frames dedup by content hash, so frames would over-count one card. An
occurrence of rule R starts on a rot frame whose platform's previous admitted frame ("distinct" =
post-`FrameGate` admissions, the frames the #937 sample uses) carried no rot of R, and only when R's
previous occurrence started ≥ 3 000 ms earlier, so flicking back and forth on one card counts once. It
confirms when no healthy parse of R arrives within the 3 000 ms **pre-render window**; a healthy R
inside the window discards it as a pre-render frame. `ParseRotTracker` owns that definition. R trips
after **5** confirmed occurrences with no healthy parse of R between, and **3** healthy parses of R
clear it. Confirmation needs a later admitted frame of the platform (a dasher parked on the fifth visit
trips on the next frame). *Skipped branches count:* DoorDash offer branches carry `fieldNotNull … skip`
(`offer.json5:352,712,717,1048,1053,1058`), so offer rot leaves the frame UNKNOWN and the skipped
branch's shortfall is the only trace; `Ruleset.matchFirst` now reports each shortfall after the
validators with its `shape` and `branchSkipped`, and a frame whose winner parsed healthy is healthy for
that rule even when a skipped branch of the same rule left a shortfall. A **second known limit** follows
from the same cap: only offer branches carry the skip, so offer rot is the one rot that rides UNKNOWN
frames, and once a burst has spent the cap, rotted offers do not reach the tracker until the 30-minute
gap — it fails quiet, never false, and receipt and summary rot (recognized frames) are unaffected. The
**sibling-rule limit**: a run resets only on the same rule id, so a screen pair split across two rules
(`delivery_summary_collapsed` / `_expanded`) resets neither from the other — right for a real break, a
false trip if one of the pair legitimately shows no pay (`ParseRotCorpusQuietTest`, the
`DoorDashFullDashE2ETest` replay and the field checklist are the check). *The incident.* One per
platform, the union of its open causes; it opens on the first cause and closes when the last clears.
Within one frame the trip edges apply before the clear edges, then closure is decided, so a frame that
trips one rule and clears another keeps the incident. A ruleset reload never clears an incident (only
healthy parses do). *The notice.* Posted once per incident, at most once per 24 h per platform, on id
103 tagged by the platform wire, and cancelled when the incident closes; it is not updated when causes
join. Incidents live in memory; the one persisted value is the last notice time per wire (DataStore
file `recognition_notices`, excluded from backup and device transfer), loaded once at startup (10 s
bound; notices wait for the load), written before each post (2 s bound; on failure or timeout the
notice posts anyway), and fail-open on load, save and timeouts. After the load, a notice left in the
shade for a platform with no open incident is cancelled. The startup closes are enqueued under the
monitor's lock before notices are enabled, and every later post or close is enqueued under the lock
that decided it, to one ordered consumer on the IO dispatcher — the sensing call never writes to disk
and never calls the reporter. Screens only, as #937. *The copy.* `RecognitionNoticeCopy` (`:app`) owns
it, from label maps keyed by shape and shape field (never by platform or rule id), one cause line per
cause, one closing line for every cause ("Other screens may still record."), and no percentage (the
percentage stays in the #937 WARN). Home shows one card per open incident (`RecognitionIncidentCard`,
"For 2h 5m" at minute grain from `openedAt`) in every non-loading state, the permission gate included,
so a muted or denied notice still reaches the dasher. `RecognitionHealthNotifier` carries the #640 rules
actions: "Check for new rules" (one check per tap) and "Keep rules up to date", which opens Settings > Recognition
rules (`02-rule-engine.md` § The rules client). Log lines (tag `RecognitionHealth`, PII-free): WARN on a rot
trip, INFO on a clear, a notice and a close, one WARN per process for a failed load or save.

**#1715: no UNKNOWN cause for a platform without rules.** A platform whose rules are not in the live generation
(Instacart in a build that does not bundle them) admits only UNKNOWN frames, so #937's ratio reads 100 % by design and
the notice was noise. `RecognitionHealthMonitor` now runs two `RecognitionHealth` windows. The census window samples
every admitted frame and feeds only `HealthSink.onTrip`, so the daily health report's `admitted`, `unknown` and `trips`
are as before. The incident window samples only frames whose classifying generation (`Classified.redaction`, passed by
`AccessibilityPipeline`) recognizes the platform, `Ruleset.recognizingPlatforms`: a rule-id namespace with a branch that
is neither `sensitive` nor `noise`, since those matches never reach admission. Only the incident window raises the
UNKNOWN cause, its WARN, the notice and the Home card; a census trip without one logs at DEBUG. The two windows see
the same frames and trip together only while every admission of the platform is ruled (49 unruled UNKNOWN frames then
1 ruled one trip the census window and leave one sample in the incident window). A generation that adds a platform's
rules starts its incident window empty, so the run before the rules cannot trip it. The guarantee is narrow: an unruled
frame adds no incident sample, so it never trips a NEW UNKNOWN cause. It is skipped, not a reset (ruled samples from
before a rules removal still count after the rules return), and an incident already open keeps its course on any
frame: the parse-rot tracker still steps, and a notice held back by the daily limit can post on an unruled frame. No
platform literal and no build flag decide it (P8). Fail-open: a
frame without a generation (`RuleGeneration.EMPTY`, or a caller that passes none) or a failed read counts as ruled,
because a missed real notice is the silent death #937 exists to catch. The census server's own alarms still see the
`trips` of a platform without rules; ruling them out is the server's call (its `ruleCounts` are empty for such a row).

**#1571: the parse sample in the health report.** `ParseRotTracker.step` also returns **eligible attempts**, the
visits behind the daily health report's per-rule `parseShortfall` field. Visits on both sides, so the ratio does not
follow how many frames a screen admits: a confirmed rot occurrence is one shortfall attempt (a tripped rule's later
confirmed visits included; a pre-render occurrence is none), and a healthy frame of R whose winning branch's shape
declares required fields (`Observation.Screen.matchedShape`, a diagnostic passenger set by the classifier) is one
healthy attempt when the platform's previous admitted frame was not a healthy frame of R and R's last healthy-visit
start is unset or ≥ 3 000 ms earlier, so a pre-render visit is one healthy attempt. Each attempt carries its start
frame's time and platform app version; the attempts never feed the trip or clear counts. The monitor hands them to
`HealthSink.onParseAttempt` outside its lock, fail-open like `onScreen`. `HealthLedger.attempt` keeps each rule's last
`HealthReportSchema.PARSE_SAMPLE` (20) attempts of the row as a `0`/`1` string (rule ids the contract grammar and the
96-character bound accept, at most 128 rules a row; a malformed persisted sample makes the row corrupt on load), and
`reportJson` sends `{rule: shortfalls among the last 20}` for each rule with a full sample, leaving the field off when
none has one, so such a row encodes byte for byte as before. A report too large with the field goes without it
(`HealthLedger.sendableReportJson`); only one too large without it is refused. Screens only.

**#1630: the shadow seam, worker and collector.** Bundled shadow candidates (`02-rule-engine.md` § Shadow rules) run
beside live recognition without touching it. *The seam* sits in `AccessibilityPipeline` right after
`RecognitionHealthMonitor.onScreenAdmitted`, so it sees only screen frames past the rules-loaded, sensitive/noise,
disabled-platform and `FrameGate` gates, and the frame's health row is enqueued first. It calls
`ShadowWorker.offer(generation, platform, tree, window title, timestamp, platform app version, liveWon)` with the
generation that classified the frame (`Classified.redaction`, which for a screen is that `RuleGeneration`); `offer` does
a map lookup, a volatile read of `HealthSink.resetToken` and a queue insert, and nothing else, when that generation's
`shadow` has candidates for the platform and the frame carries a platform app version (without one its health row has
no key). When a frame's generation has no candidate for the platform and the last frame queued for it had some, it
queues one boundary record (no evaluation, empty results), so the collector closes the old visits.
*The worker* is one daemon thread at minimum priority, started when the worker is built and kept for the process, so
`offer` never starts a thread (`ThreadPoolExecutor`, 1 thread, no core timeout, an `ArrayBlockingQueue` of
`QUEUE_CAPACITY` = 4); a frame that finds the queue full is dropped and counted, and changes no state. On the worker, a
frame whose tree or window title carries a `SensitiveTextMarkers` marker is discarded before any candidate sees it,
whatever the live result (the UNKNOWN capture backstops, moved off the pipeline thread so live cost stays as it was);
the rest run through `ShadowFrameRunner` on the frame's own `TransformClock`, and `HealthSink.onShadowFrame` gets a
`ShadowFrameRecord`: the frame's time, platform and version, the 16-hex generation id, each active candidate's rule id,
16-hex digest and outcome (`NoMatch`, `Matched(requiredOk, maskScan)` or `Unevaluated`), and whether a live rule won.
Never the tree, its text or a parsed value. A worker failure is counted and WARNed once per process (tag `Shadow`).
*The collector* (`PersistentHealthSink`, under its mutex) feeds each record to `ShadowVisits` (`:domain`, pure): per
(platform, generation, digest) `Idle | Open | Spent` and the last visit start; Idle + Matched opens a visit when the last
start is unset or ≥ `VisitTiming.PRE_RENDER_WINDOW_MS` (3 s, the one owner `ParseRotTracker` also reads) earlier, else
Spent; Open + Matched folds; Open + NoMatch closes to Idle; an Open visit 60 s old or from an earlier UTC day closes at
the candidate's next definite outcome and goes Spent; Spent + NoMatch rearms; `Unevaluated` changes nothing; a new
generation on the platform closes the old one's Open visits and drops its states, and so does a candidate missing from
a record's results (a boundary record has none). A visit folds `tied` (any frame had
a live winner), `onUnknown` (any frame was live UNKNOWN), `emptyParse` (applicable when a frame's shape declares
required fields; true when no applicable frame read them all) and `maskFail` (assessable when a scan was `CLEAN` or
`HIT`; true when one was `HIT`). *Counters* (`ShadowTally`): each `HealthRow` holds a roster of at most
`MAX_SHADOW_ROSTER` = 64 candidates keyed `<generation>:<digest>`; a candidate joins when the row records a shadow frame
while it is active (a full roster sets `shadowTruncated`). A closed visit credits the row it started on, once, with
checked Int increments (an overflow marks the entry unavailable and the row sends no `shadowDaily`); `evaluated`
counts each definite outcome on the frame's own row and saturates at `MAX_COUNT`; every change bumps the revision, so
a late closure re-posts its start row. `HealthLedgerStore` checks `0 <= k <= n <= visits` per family, the id grammars
and the roster bound on load; a failing row keeps its base counts and loses its shadow map for the day
(`shadowUnavailable`). *The report* (`HealthLedger.report`) turns the roster into `shadowDaily` with `ShadowLevels`,
ordered by visits level, rule, generation and digest, 32 entries at most, `shadowDailyTruncated` when the roster was
truncated or entries were cut; a row with no roster encodes as before. *Reset* (G2): census deletion and identity reset
run `PersistentHealthSink.reset()`, which clears the tracker in the same mutex step as the ledger, and a tracker that
sees a new ledger generation drops its state. Each record carries the sink's epoch as read at handoff
(`ShadowFrameRecord.resetToken`) and queues under that epoch, so an outcome evaluated across a reset is dropped with
the rest of the old identity's events, and nothing computed before the reset writes. Process death loses
Open visits and the last start times. *Stats*: the `PipelineStats` summary gains ` shadow{frames, dropped, skipped,
matched, noMatch, budget, failed, medianMs (last 256 frames), maxMs}`, counts only. The check candidate
`matchers/rules/doordash/shadow-check.json5` is a shadow copy of `waiting_for_offer` (same `redact`, pinned by
`BundledGenerationTest`).

## Carried from the CLAUDE.md summary (trim v4)

- `SensitiveTextMarkers` drops the dasher's banking screens using `cloud.trotter.census.contract.SensitiveMarkerData`
  from the `census-contract/` build (#1173).
- `census.SkeletonPublisher` runs post-admission, after `captureScreen`, before the UNKNOWN filter (#1146).
