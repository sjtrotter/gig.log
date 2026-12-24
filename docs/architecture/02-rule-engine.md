> **Detailed architecture reference** (moved out of `CLAUDE.md` by trim v3, 2026-09-07; trim v4, 2026-11-06,
> moved the rest of the summary detail here). This file is the full, receipt-level narrative for this layer: every
> rule, its issue/PR receipt, and the reasoning that produced it. `CLAUDE.md` keeps only the invariants that break
> silently, plus a pointer here. When a PR changes an invariant described below, or adds or retires a rule, update
> this file in the same PR; change a `CLAUDE.md` line only when the PR makes it wrong.
> A `§N` reference below means the sibling numbered file here.

# JSON Rule Engine (`core/pipeline/.../rules/` + generated `assets/rules/`)

`state.offerSurface` and `state.idleSurface` carry rule-declared surface evidence through compilation,
branch overrides, match results, classification, and the observation journal. `idleSurface: no_orders`
is a load-validated vocabulary (`StateMachineContract.IDLE_SURFACES`) and requires resolved `flow: idle`;
unknown values and incompatible flows reject the whole file. The flow check runs once, per compiled branch,
on the resolved surface and flow (#1335); `parseStateBlock` only rejects an unknown value. Only DoorDash's `waiting_for_offer`
Finding-offers screen declares it. Navigation and offline idle screens do not prove that no order
survives. The abandon edge also requires `modeHint: online` (#1312). Both editor schemas share the
main schema's `stateBlock` definition via references, and census drafts use the same vocabulary.

Recognition is **data, not code**. The rule SOURCE is per-platform **JSON5** under `matchers/rules/` (and the
unbound scope `matchers/rules-unbound/`, see "Rule source scopes" below)
(spec in ADR-0001, editor schema `docs/rules.schema.json`), owned by the included `matchers` Gradle
build (#635/#192; ADR-0009) — see the `matchers/` bullet under Module Structure for the flat-file vs
surface-directory layout and the merge. Sub-files reference `docs/rules.fragment.schema.json` (a
`required`-free fragment schema whose `screens`/`clicks`/`notifications` `$ref` the main schema's
`$defs`, so a partial file shows no false "missing format_version" error); the manifest,
`uber.json5`, and the merged output keep the strict full schema. Rule ORDER within a file is
behaviorally inert — every rule has a unique priority within its section, so `matchFirst`'s
stable-sort tie-break is never exercised — which is what made the doordash split a pure repartition
(#639: canonicalizing the pre-split flat file vs the post-split directory yields byte-identical
output once each rule array is sorted by `id`, so `ParseOutputGoldenTest` stayed green with no
regen). `:core:pipeline:importMatchersRules` imports the canonical output into **generated**
`assets/rules/*.json` (`build/generated/assets/importMatchersRules/rules/`), which both the APK (AGP
Variant-API asset merge) and the unit tests (`:app:testDebugUnitTest dependsOn` it;
`TestRulesetFactory` reads the generated dir) consume — the app loader/tests/runtime are unchanged,
still ONE file per platform. There are **no committed** `assets/rules/*.json`, so editing a JSON5
value flows straight into recognition tests with no publish step. The corpus↔rules SHA version pin
is deferred to N5/#638. The canonical files are compiled by `RuleCompiler` and matched by
`ObservationClassifier`.

DoorDash's `additional_tip` notification rule (#1002) accepts both the timestamped
`added $<amount> tip on a past <store> order delivered at <M/D, h:mm AM>` form and the short
`added $<amount> tip on a past <store> order.` form through `require.any`. Both extract the same
`amount` and `storeName`; `deliveredAt` remains nullable and is null for the short form. Store
names are parsed data, never recognition keys. The rule has no effect `dedupeKey`; notification
content hashing includes the full text, and `NotificationFields.dedupeHash` includes amount and
store. A missing timestamp therefore does not collapse tips with different amounts or stores.

`presentationIdentity` is a load-validated literal (`StateMachineContract.SUPPORTED_PRESENTATION_IDENTITIES`); `assignmentId` is an optional offer field hashed at the factory (#1069).
Which WINDOW a frame is read from is the sensor layer's decision (§1), never a rule's: platform
offer overlays (a11y `TYPE_SYSTEM`, `Platform.offerOverlay`) are candidates by size + package
(#1152) — the recognized `uber.screen.offer` rule is unchanged whichever path delivered the frame.
Rules carry a `priority` and an `overrideable` flag. `matchFirst` evaluates the **non-overrideable
partition first** (priority-ordered), then the overrideable partition (priority-ordered), so an
`overrideable: false` classification can never be pre-empted by a lower-priority-number rule from
any other/later source (#419); priority only orders *within* a partition. The high-confidence
sensitive block (`sensitive.known`) is priority 0 + `overrideable: false` — structurally first,
blocking all further processing of banking/identity screens — while the low-confidence
`sensitive.catchall` net stays `overrideable: true` (priority 999) so specific recognition still
wins over it. Since #1568 a generation's bundled `overrideable: false` rules form a guard evaluated
before both partitions, so no remote rule can precede them (see the batch loader section below). A CLICK rule may also carry `screenIs`, the screen-context gate: the branch matches only when the
observing platform's LAST ADMITTED screen target is the value it names — or, since #1104, one of the
values its **array** form enumerates (`CompiledBranch.screenIs: Set<String>?`; the compiler accepts a
bare string or a non-empty array of strings and fails LOUD on an empty array, a non-string member, or
a non-string non-array value — untrusted rule JSON must never degrade a screen-scoped actuation
target to an unconstrained one). The array exists because the click and window sub-pipelines are
independent: DoorDash's confirm-decline tap is dispatched 24–229 ms BEFORE the confirm sheet's own
frame is admitted, so the classifier still held `offer_popup` as the target, the fielded decline fell
to UNKNOWN, and the offer expired with no decline recorded (#1104, fielded 09-10 and 09-12). The
widening is declared per rule and is only safe where the clicked NODE is unambiguous on every target
listed — here the exact label `Decline offer` (#734), which only the confirm sheet renders, while the
card's own bare `Decline` is claimed by `initial_decline` on its `secondary_action_button_dash_plus`
id. It closes the FIELDED shape only; the general click-vs-window ordering race stays open on #1104.

**The 8.97.8 Compose offer card (#1114, fielded 2026-09-18).** DoorDash replaced the View-based offer
card server-side, on the same app build, with an id-less Compose tree: `ComposeView` → `ScrollView`
holding a standalone currency figure, `incl. tips`, ONE route summary of the shape
`2 stops (8.5 mi) • 45 min`, per-store rows rendered as a `ViewFactoryHolder` wrapping the merchant name
immediately FOLLOWED by an address-shaped sibling, an optional clickable `Shop for N items (…)` row after
a shop store, a `Customer dropoff` holder, the `Guaranteed earnings for completing the offer.` disclaimer,
and a clickable footer View whose subtree is `Accept` + the countdown; `Decline` is a clickable View
top-right whose subtree is its label alone. Every legacy anchor (`accept_button`,
`accept_decline_footer_container`, `display_name`, `work_unit_type`, `display_name_secondary`,
`text_field`, `Deliver by`) is gone, so 36 offer frames across two dashing days fell to UNKNOWN or were
claimed by `side_nav_drawer` (the side-nav Compose tree coexists with the card in one hierarchy) and
`app_events` recorded no offer at all. `doordash.screen.offer_popup` has three branches (#1121): branch 0
is the legacy body moved verbatim (byte-identical accept binding, so its capability key and consent are
unchanged); branch 1 anchors on the card's own chrome only — ComposeView + exact `Decline` + exact
`Accept` + the route-summary SHAPE + a standalone currency figure + the disclaimer prefix + at least one
merchant holder followed by an address-shaped sibling — parses pay (the figure whose next sibling is
`incl. tips`, else the first currency figure inside the body), `distance` and `timeToCompleteMinutes`
from the route summary (a route ESTIMATE, never a deadline; the new `parseTotalMinutes` transform sums
`N hr N min` into minutes, where `parseMinutes` would read only the trailing minutes), and `orders` per
merchant holder (`storeName` from the holder, the item count from `sibling(2)`'s `Shop for N items`
row). Since #1598 branch 1 also parses `dropoffCount` from the dropoff holder (`Customer dropoff` = 1,
`Multiple dropoffs (N stops)` = N: drop STOPS, so a one-customer two-store card reads 1), a receipt-proof
input that never feeds `offerHash` or the presentation key; branch 2 does not parse it, because the add-on
card's holder describes the whole route, owned order included, and branch 0 (the legacy card) has no
count. The helper binding `offerBody` (the body ScrollView, anchored on the disclaimer PREFIX through the new
`hasAnyTextStartsWith` predicate — the subtree form of `hasAnyText` — because the dropoff holder reads
`Customer dropoff` on a single drop but `Multiple dropoffs (2 stops)` on a stack, and the Accept footer is
the ScrollView's SIBLING, not a child) is **mandatory** and every economic read is scoped to it
(`from: offerBody` on both pay arms, the route summary and the `orders` walk), so a frame with no body
never parses and a background figure or store row outside the card can never become this offer's
economics (Astra round 1, PR #1115). `orderType` is PER STORE: the merchant holder's `sibling(2)` is the
shop row for a shop merchant (`holder → address → Shop for N items …`) and the NEXT holder for a pickup
merchant, so a regex on that node's `allText` yields `SHOP_FOR_ITEMS` or falls to the `literal`
`PICKUP` — verified on the fielded mixed stack (Smoothie King PICKUP + Target SHOP_FOR_ITEMS, fixture
`…073fcb`). The shop row reads both `Shop for N items (…)` and, for a multi-order shop,
`Shop for N orders (M items, …)` (#1528): both forms give `SHOP_FOR_ITEMS` and the items figure as the item count;
the order count N is not read. Only the badges (Red Card / alcohol / large order) resolve at offer level. Merchant
legs are identified by
EXCLUSION (every holder in the body that is not the route-summary holder — a SIBLING of the store rows,
excluded by its text shape through the new `hasAnyTextMatchesRegex` predicate — the dropoff/handoff holder, or
the disclaimer; the address is never a key, so a no-ZIP
address keeps its leg) and judged by CONTENT: the branch
carries the new `collectionNonBlank` validator (`orders` non-empty AND every `storeName` non-blank,
`onFail: skip`) — `fieldNotNull` accepts an empty list and blank names, exactly the #595/#1063 nameless
ghost-offer shape a structurally present holder could render; a synthetic blank-merchant negative pins
it. It is not a `RuleAction` target, so `offerBody` enumerates no capability. `side_nav_drawer`
REJECTS the card's signature (ComposeView + `Decline` + route shape + currency — deliberately without
`Accept`, so a partial card stops qualifying as a drawer and stays UNKNOWN), and the accept /
initial_decline / decline_offer click rules carry label-only arms (exact `Accept` / `Decline` / `Decline offer` or
`Decline & pause store` in the clicked node's subtree, scoped by `screenIs`) — the Compose click SOURCE
shape is unobserved, so no clickable/no-id assumption is made; the confirm sheet's `confirmDeclineButton`
binds the Compose `Decline offer` View directly and deliberately NOT the Gold `Decline & pause store`
variant (it pauses the store — a side effect quick-decline consent never covered). Partial inflation frames
(no Accept / no disclaimer / no merchant row) stay UNKNOWN by design (two negatives committed). The merchant-row anchor is a named holder by the same EXCLUSION as the `orders` walk, never an address: until #1734 it
required a ZIP-bearing address sibling, and a 2026-11-30 card (8.109.11) whose store line had no address fell to UNKNOWN. The same rollout moved the offer PUSH to a new channel
(`dasher-notification-channel-nexus-new-offer-no-sound-haptics`), added to `new_order`. Residuals
on #1114: badges resolve at OFFER level, and — the field finding that matters most — Compose taps produced NO click envelopes, so an
accept was inferred from the pickup-phase exit and a decline resolved as `OFFER_TIMEOUT`; since #1119 S2 the
Compose accept is linked by the offer pool (a pickup frame naming the card's store) and the confirm sheet only
demotes a pool entry.
**Compose add-on (#1121, 8.98.5).** Branch 2 requires paired `+$N.NN` and
`+N stop(s) (N mi|ft) • +N min` lines, Compose Accept/Decline chrome, the disclaimer,
a destination, and branch 1's merchant/address guard. Its mandatory ScrollView binding contains
both delta lines and the disclaimer; all economics and the merchant walk are body-scoped.
The delta-route holder is excluded from merchants. Repeated stores remain separate shop orders
(95 + 32 items = 127 in the programmatic test); only display stores deduplicate. Countdown reads
from the Accept footer. Missing/blank merchants and incomplete cards never mint offers; the drawer
rejects the paired delta signature even before Accept/disclaimer/merchant inflation completes.
`side_nav_drawer`'s give-up is ComposeView + `Decline` + ANY of the four card signatures (two total, two delta); the delta pair is byte-pinned to branch 1's reject by `DrawerOfferSignaturePinTest`.
**The drawer needs its open scrim (#1342).** `side_nav_content_container` and the ratings / promos / preferences
words are in the DoorDash main window with the drawer closed (the 10-18 pull: every `offer_popup`, `idle_map`,
`waiting_for_offer` and `on_dash_map` capture satisfied the old require), so the priority-200 drawer claimed every
main-window frame no earlier rule took and `FrameGate` deduped the rest as one parse-less screen (`01-sensor-pipelines.md`).
The require now needs that same node to take a click, `isClickable` or `hasClickAction`: an open drawer makes the
content container its tap-to-close scrim. A clickable node elsewhere does not count. Bounds were rejected as the
signal (a layout artifact). The Compose-offer give-up and the menu words are unchanged. A closed or mid-slide frame is
now UNKNOWN; so is the online zone-switch sheet (`Avg. offer wait`, below) unless the drawer is open over it. Residual:
the scrim signal also shows on frames earlier rules win (idle_map, ratings, offer_popup in the 10-18 pull), so it is
not a general "drawer open" test, and the shopping list over a Compose offer card (a separate report, unreproduced,
suspected `offer_popup` claim) is not addressed here. `SideNavDrawerRecognitionTest` pins the open and closed
shapes with synthetic trees.
A `+$N.NN` whose immediately preceding sibling is a "Very busy" label is a boost badge, not an add-on delta (#1343):
the `+$` arm of both rejects carries `not hasPrecedingSiblingText "Very busy"`, so a boosted TOTAL card parses its
own pay and never the badge (`DoorDashBoostBadgeOfferTest`).
A total card can show its pay as one node with a trailing plus, `$27.35+` above `incl. tips` (#1604, 8.106.9): branch
1's pay anchor and both pay reads, and the drawer's total-pay give-up twin, take `^\$\d+(?:,\d{3})*\.\d{2}\+?$`, and
`parseCurrency` already drops the plus. The leading-plus `+$N.NN` stays the add-on delta (`DoorDashTrailingPlusPayTest`).
Uber's offer card (`uber.screen.offer`) can draw round pay without cents, `$10` (#1701, Uber 4.606): the require's pay
arm is `\$\d+\.\d{2}|^\$[1-9]\d{0,3}$`, the second branch anchored to the whole node so a figure inside a line never
satisfies it, and `parseCurrency` reads `$10` as 10.0. The arm is rule-local; `CurrencyShape` keeps its two decimals. A
sparse frame of that card (pay and chips, no Accept, no trip line, no store) stays UNKNOWN by the Accept/Match arm and
sits in the negative corpus. The card's chips above the store line ("Must verify ID", the Trip Radar board audit's
other chip texts, the `N-N bags` count) are skipped by both lockstep `storeName` lists, anchored `^…$` (#1700): the
chip had been the display store and, through `orders[].storeName`, the `presentationKey`
(`UberOfferChipAndWholeDollarTest`).
Branch 2 also parses `stopCount` from the delta route (optional, not a hash input, #1304).
`quoteBasis: incremental` is a load-validated declaration, mirrored in census authoring.
It requires `offerScope: add_on` in the same resolved parse block; a violation isolates the rule at compile time.
`offerScope: add_on` (#1119 slice 1) is the sibling lifecycle declaration: it says the card joins the live job;
the default `standalone` says an accept starts a job and closes a stale live one. The factory
prefixes only incremental hash inputs, leaving TOTAL bytes unchanged and Compose presentation keys
null. The structural test is programmatic; real-capture intake and golden regeneration remain separate.


**The 8.106.9 offline home (#1527, fielded 2026-11-05).** `doordash.screen.idle_map` used to require the
earnings-mode control described `Earnings Mode Switcher`. DoorDash 8.106.9 renamed it `Earn by time`, dropped the
`Time mode on` / `Time mode off` descriptions, and shows the control on the online home too, so `idle_map` matched
nothing and a shift with no summary screen never ended. The new `offline_screen` / `offline_view_primary_action`
ids are also on both homes. What tells them apart is the main button's whole label: `Dash` offline, `Return to
Dash` online, with `You're dashing now` above it. `idle_map` now requires the side menu plus either the exact `Dash`
label or the old `Earnings Mode Switcher` (offline-only before 8.106.9), and rejects `You're dashing now` beside
`Return to dash`. The earnings mode is read when shown and is otherwise null; nothing requires it, since some zones
have no such mode. An offline-home frame still drawing, without its button, stayed UNKNOWN until #1668 (below): one
recognised frame ends the shift. `on_dash_map` and `waiting_for_offer` keep their `Earnings Mode Switcher` reject,
inert on 8.106.9; adding `Earn by time` there would reject the online home.

**DoorDash 8.107.10 re-anchors (#1668, #1669, #1670; fielded 2026-11-15/16).**
- `idle_map` (#1668). 8.107.10 often draws the offline home without its `Dash` button, so the #1527 anchor missed it.
  A third alternative is the hero stat `Avg. offer wait` inside `offline_screen`, as one node (the host whose own
  subtree carries the label). That is positive offline evidence (#857): in that slot the online home draws `You're
  dashing now` / `Return to Dash`. It must stay scoped to `offline_screen`, because the online zone-switch sheet
  (filed as `side_nav_drawer` until #1342, UNKNOWN since) also reads `Avg. offer wait`. A rule-level reject on `legacy_lfo_screen` keeps the
  start-of-shift frame that draws both hosts UNKNOWN (negative corpus). `sessionType` stays null on 8.107.10: no
  replacement for the `Time mode on/off` descriptions exists. **Not fixed:** the frames right after End dash carry
  only chrome the online home shares (no stat, no button), so they stay UNKNOWN and the shift end can still land
  about 10 s late; #1668 stays open for that.
- `waiting_for_offer` (#1669). 8.107.10 often draws the screen without its `Finding offers` card. The rule now has
  two branches. Branch 0 is the old require verbatim and the only one that declares `idleSurface: no_orders` (moved
  off the rule level, since a branch inherits a rule-level surface and cannot null it). Branch 1 requires one node,
  `legacy_lfo_screen` whose subtree carries `Dash Preferences`, and rejects `offline_screen` (the start-of-shift
  frame) and `side_nav_compose_view` (the open drawer). Both inherit `flow: idle`, `modeHint: online` and the one
  rule-level parse, so the `sessionPay` read (and its `This dash` conjunct) has one definition. `waitTimeEstimate`
  gained a third arm, `textAfterLabel: "Zone offer wait"` through an anchored wait-shape regex, because 8.107.10
  puts a text-less clickable info View between the label and its value; on branch 1 every wait arm resolves null.
  The shadow check candidate (`shadow-check.json5`) stays a copy of the pre-#1669 rule; only its `redact` is pinned
  to the live twin.
- `earnings` (#1670), recognize-only. 8.107.10 redrew the pages (`Earnings history`, `Weekly goal`), and the old
  require needed `past weeks`, `balance` or `crimson`. The `balance` and `crimson` alternatives are removed (they could
  claim a banking frame `sensitive.known` misses). Four branches: the old page, the weekly page (`earnings_screen` +
  `Earnings history`), the week detail (`earnings_recycler_view` + `Completed deliveries`) and the shift detail
  (`Start Time`, `End Time`, `Dash time`, `Deliveries` and an earnings-mode label). The rule (93) runs before
  `sensitive.catchall` (999, overrideable), and DoorDash scrolls banking-shaped text onto the weekly page, so its
  first rule-level reject is a copy of the catchall's `allTextContainsAny` list: such a frame falls through and is
  blocked. The list exists twice; `EarningsCatchallParityTest` pins the copy byte for byte and in order, and checks
  that a weekly page with any catchall term added classifies sensitive. A second reject keeps `Dash summary` and
  `This dash so far` with their own rules (`dash_summary` is the sole reported-earnings source).

`DoorDashHome8107ReanchorTest` pins the state the two home rules claim (branch 1 never declares `no_orders`). The
`waiting_for_offer/` and `idle_map/` corpus folders are past the pruner's 15-variant cap, so their 8.107.10 fixtures
were placed by hand (the PR #1038 precedent).

**The Compose End dash confirm sheet (#1823; fielded 2026-12-16 on 8.111.12, unchanged on 8.112.10).** DoorDash
rebuilt the sheet that confirms ending a dash in Compose (window `prism.compose.bottomsheet.DialogWrapper`), with no
view ids, and changed it server-side, so `end_dash_confirm` went silent with no app update. The rule now matches two
shapes in an `any`: the old sheet verbatim (`prism_sheet` plus `End your current dash`), which staged rollouts may
still serve, and the Compose sheet (a node starting `Are you sure you want to end your dash` plus a `Close sheet`
description). `Close sheet` alone also sits on other Compose sheets (the wait-time explainer is a negative fixture),
so the title is required. The busy-area line varies, and a mid-animation frame does not show `End dash` yet, so
neither is an anchor. No click event arrives for a tap on the Compose sheet, so recognizing it does not restore the
#1668 end-shift tap (#1140); `doordash.click.end_dash_confirm` now also refuses a source holding `Keep dashing`.

**Node predicates over the #1147 fields** (the TalkBack-study node semantics; see
`01-sensor-pipelines.md` "Node model fields"): `hasPaneTitle`/`hasPaneTitleContaining`,
`hasRoleDescription`, `hasClickActionLabel`/`hasClickActionLabelContaining`,
`hasHintText`/`hasHintTextContaining` (exact forms case-insensitive, like `hasText`; NO regex forms,
so the RE2J surface is unchanged) and the boolean flags `isVisibleToUser`, `isSelected`,
`isCheckable`, `isHeading`, `hasClickAction` (both values honoured), plus `isScreenReaderFocusable` (#1730, first used by
`instacart.screen.order_chat_thread`'s redact on post-#1147 corpus) and `isEditable` (#1228, the DoorDash chat rules'
input entry). They are enumerated in
`PredicateCompiler.compileNodePred` and `docs/rules.schema.json` `$defs/nodePredicate`; the fields
are NOT in `allText`, so `hasAnyText*` never sees them — a rule opts in through these keys only. There
is deliberately NO predicate for `uniqueId`, tooltip, error, live region or collection indices
(unverified or reorder-unstable identity); naming one is the ordinary unknown-key reject. No shipped
rule uses them yet — each adoption is a corpus-gated follow-up per surface. **The flags default to
their dominant value on deserialization** (`isVisibleToUser` true; `hasClickAction`, `isSelected`,
`isCheckable`, `isHeading` false), so every pre-#1147 fixture is INDISTINGUISHABLE from an observed
node with that value: a rule adopting `isVisibleToUser`/`hasClickAction`/`isSelected`/`isCheckable`/
`isHeading` must ship post-#1147 corpus behind it (the parse-golden discipline for new intents
applies), or the old corpus "passes" on a default it never observed (review W5).
`hasClickActionLabel` is also bind-safe: the click-action label is a LABEL on both sides of the
#1149 label horizon (`UiLabelNode` / `ownLabelsOf`), so a text-less control bound by it carries a
provable fingerprint (review W3). **Value types are strict (review X3):** a string predicate takes
only a JSON string and a flag only an unquoted JSON boolean — `null`, a number or `"true"` fails
the load, for every predicate old and new.
Rules also carry `require` predicates, `bind` blocks, `parse`
blocks that produce typed fields via `ParsedFieldsFactory`, and an optional `redact` block
(#598) — node predicates whose matched text is masked in the capture envelope (a screen rule
that hashes PII via the `sha256` transform MUST declare a non-empty `redact`, enforced at compile;
the mask keeps a `keepPrefix` marker so recognition on replay is unchanged).
A branch-level `redact` is rejected at compile time (#624); it belongs at the rule level.
A rule-level `reject` is compiled once and hoisted into every branch, prepended to its own rejects (#1222).
An effect's `dedupeKey`
interpolates `{field}` against the branch's RAW parse plus two DERIVED reserved tokens resolved
post-factory by the classifier (`DedupeTokens`, the lint's SSOT): `{parsedHash}` = the parse's
CONTENT identity (#427) and `{presentationHash}` = its PRESENTATION identity (#859,
`ParsedFields.presentationHash` — for an offer, #830's `presentationKey`, fail-closed to
`offerHash`), so a surface that live-re-quotes itself fires its effects once per showing rather
than once per quote. There are no Kotlin matcher classes —
changing recognition means editing rule JSON plus corpus tests. **Rules cannot declare actuation**
(#425): the compiler rejects `click`/gesture effect verbs; rules instead expose well-known *target
bindings* (`acceptButton`, `declineButton`, `confirmDeclineButton`, `expandButton`) that the app-owned
`RuleAction` registry (`:domain`) consumes — see `docs/design/rule-capability-consent.md`. **#1167:** a
screen rule binding any of them declares the enabled actions at its top level (`"enables": ["accept_offer",
"decline_offer"]`), load-validated both ways (a bound-but-undeclared or declared-but-unbound action is a
compile reject); the consent unit is ONE key per (rule, action), pinned to the sorted set of every
branch's binding definition — the two-branch `offer_popup` yields one Accept and one Decline capability
(`layoutCount = 2`), not two of each.

**Rule-authored regexes run on a linear-time engine (#1053, ADR-0010).** Every rule pattern —
predicate, parse `find`, redact `match`, `nextSiblingMatchingRegex` — funnels through the ONE
`RegexSafety.compileRegex` → `BoundedRegex` seam, which now compiles onto **RE2J** (pure Java,
BSD-3): an NFA simulation that cannot backtrack, so match time is linear in `input × pattern` and
"accepted ⇒ bounded" is a property of the engine rather than a promise about a timer. It replaces
two controls that were both unsound. The #418 compile-time ReDoS heuristic rejected the
nested-unbounded family but could never be complete (`(a|aa)+$`, `(a?)*b`, `(.*a){20}` all passed
it); the #590 200 ms watchdog could not fire **on Android at all** — `Matcher.reset(CharSequence)`
stringifies its input and hands the match to native ICU, so the `InterruptibleCharSequence` the
interrupt depended on was never consulted again, and `java.util.regex` reaches no ICU timeout API.
The budget held only on the host, i.e. only where it was not needed: the #909 class of defect, one
layer down. Both are DELETED — the heuristic, the watchdog executor, `InterruptibleCharSequence` and
`RegexBudgetExceeded` — and `(a+)+$` is now a legal, safe, microsecond pattern. (The
`StackOverflowError` catch was deleted with them and then RESTORED in round 2: it is retained today
as `BoundedRegex.evaluating`, which no longer swallows the failure into a default but raises
`RegexEvaluationFailed` — see below.) **The program size is MEASURED, not estimated.** Linear MATCH time says nothing about COMPILE cost,
and RE2J 1.8 has no program-size ceiling (the C++ `max_mem` has no equivalent in the port), so
`(a{1000}){1000}` is 15 chars and 1 002 002 instructions and rule load runs on the DEVICE once per
rule. Round 2 bounded that with a structural walk over the pattern text and the round-3 review
defeated the estimate THREE ways — a standalone `(?i)` introduces no atom so the quantifier after it
applies to the PRECEDING expression (the walk forgot its cost: `x{200}(?i){200}` scored 200, emitted
40 002); `{0,}` means `*` so its factor is 1, not 0; and a 187-char literal inside nested repeats
packs **1 548 418 instructions (~88 MiB, ~131 ms)** into 200 chars at a product of exactly 8 192 —
plus `\Q…\E` quoting, which hid structure from the scan entirely. The lesson is structural: a walk
over pattern TEXT cannot predict what a compiler EMITS. So `compileRegex` is two gates: (1) a
**coarse pre-compile guard** — `MAX_REGEX_LENGTH` 200, `MAX_REPEAT` 200 on any single written bound,
`MAX_GROUP_DEPTH` 16, `\Q…\E` and leading-zero bounds (`a{0201}`, which RE2J reads as LITERAL TEXT)
rejected, `(?i:…)` scoped flag groups accepted, and a cost estimate capped at
`MAX_ESTIMATED_INSTRUCTIONS`=200 000 whose ONLY job is to keep the compile from exhausting memory
(approximate, may under-count, nothing trusts its number); (2) the compile wrapped in
`catch (Throwable)` so an OOM/SOE is a loud `RuleCompileException` — recovery is BEST-EFFORT
(building the message can itself fail), it over-classifies unrelated VM errors as bad patterns, and
the outcome is WHOLE-FILE rejection (`isolable = false`), which is the repo's existing policy for
resource limits;
(3) **the bound** — `Pattern.programSize()` ≤ `MAX_PROGRAM_SIZE`=**1 000**. The corpus's largest
MEASURED program is **240** instructions (the #885 name shape) — a 4× margin, re-measured and
printed by `RuleCorpusCompileBudgetTest` every run. **Round 5 lowered that from 20 000 for a
match-time reason, not a memory one:** `^((.?){100}){40}$` is 17 chars, estimates 28 244, compiles to
16 084 — both gates accepted it — and matching a FIVE-char input overflows RE2J's `Machine.add` on
256 KiB, 512 KiB AND 1 MiB stacks (ART's coroutine threads are ~1 MiB). **Round 6 lowered it again to
1 000 and struck the "threshold instruction count" claim:** recursion depth in `Machine.add` grows
with NULLABLE NESTING, not with instruction count alone — a 20-char `^((((a?)?)?)?){150}$` is 1 954
instructions and recurses ~45 % deeper than a 1 644-instruction shape that does NOT overflow — so the
cap bounds EXPOSURE and `RegexEvaluationFailed` is the backstop for whatever remains inside it. **And an evaluation
failure no longer has a single default** — `BoundedRegex` raises `RegexEvaluationFailed` (pattern
LENGTH only, one WARN per pattern per process) and each boundary answers it: recognition
(`Ruleset.matchFirst`) treats the rule as no-match and moves on, parse yields null (#745), and
**redaction masks the WHOLE node/field** with plain `[redacted]`. That last one is the defect: a
`false` default read as "no redact entry matched" and shipped the node RAW — fail-closed for a
positive predicate is fail-OPEN for a redaction selector. The catch is deliberately NOT in
`PredicateCompiler`, because a redact `find` compiles through the same `compileNodePred` and
swallowing it there would reproduce the fail-open one layer down; each CONSUMER catches, the
predicate propagates. A product-of-all-bounds estimate was rejected on
measurement: it scores that 240-instruction shape at 109 363 200, higher than the 1.5M attack, so no
ceiling separates them. The class scanner also handles a leading `]` (a MEMBER, not the terminator —
`[]\s]` was being rewritten into something that matched space-then-bracket) and opaque POSIX
`[:alpha:]` classes. The `StackOverflowError` catch is kept (`BoundedRegex.evaluating`) and is
**load-bearing**: round 2 said a match-time overflow
could not be reproduced and that was wrong — `((a?){200}){40}` against `""` overflows in RE2J's
`Machine.add` at a 256 KiB stack.
The price is the pattern **language**: rule regexes are RE2 syntax — no lookaround, no
backreferences, no possessive/atomic groups — which is exactly the language an untrusted CDN rule
source (#192/#640) needs, one whose worst case is known. The corpus cost was a single pattern:
uber's `^Going to (?!\d)` → `^Going to (?:\D|$)` (same language, verified identical over 2 842
corpus strings; it is a boolean predicate, so the zero-width-vs-consuming difference is
unobservable). **The Perl classes are TRANSLATED toward ART's Unicode classes at that same seam** (a Pledge fix):
Android's `java.util.regex` is ICU-backed and ICU's `\d`/`\s`/`\w` are UNICODE (`\d` is `\p{Nd}`,
`\s` includes `\p{Z}`, `\w` includes combining marks) while RE2's are ASCII — so moving to RE2J
silently NARROWED every rule on the device while the host stayed green, and two redacts regressed:
the #885 name shape's `\s{1,4}` stops matching a name rendered with a non-breaking space (the
customer-name mask never fires), and an Uber `Going to <non-ASCII digits>` address falls from the
address-masking dropoff rule to the redact-LESS pickup rule, which `CustomerTextMarkers` deliberately
excludes. So `RegexSafety` emits `\d`→`\p{Nd}`, `\D`→`\P{Nd}`, `\s`→`[\s\p{Z}\x{0B}\x{85}]`,
`\S`→the negation, `\w`→`[\p{L}\p{M}\p{N}\p{Pc}]`, `\W`→the negation, with join controls `\x{200C}\x{200D}` in `\w` (Android's `\w` has
`Join_Control`, and the shipped merchant-pair shape was matching ZWJ on device) (escape- and class-aware;
inside a class the un-bracketed forms, and `\S`/`\W` there are REJECTED — a negated union isn't a
class member and leaving it ASCII would reopen the gap), authors keep writing `\d`, and the
byte-SSOT pins are pins on a shape's SOURCE BYTES, not on engine semantics, so they are unchanged as
written. The length cap is measured on the pattern AS WRITTEN, before translation. **It is an
APPROXIMATION, not parity** — RE2J 1.8 and ART's ICU ship different Unicode TABLE versions, so
identical property names disagree at the edges, and the residuals are stated rather than claimed
away: RE2J's `\p{Nd}` lags ICU (U+1E951 Adlam), its `\p{Z}` still has U+180E, the `\w` form admits
superscript `²` (deliberate — over-matching `\w` widens a match while under-matching DROPS a redact),
`\b` cannot be translated at all (ASCII-only, no Unicode form — and naming the ASCII word on ONE
side is not enough, since the character on the other side decides too: the shipped distance finder
takes `17 mié` under RE2J and not under ICU), and RE2J's `\p{L}`/`\p{Nd}` LAG Android's Unicode
tables by a version so an Adlam letter/digit is a letter/digit to ART and not here — which an explicit class COULD
close one character at a time (`[\p{Nd}\x{1E951}]`) but which we decline to hand-maintain against a
moving ICU version (#1086), and which can drop the #885 name redact or send an Adlam-digit address to
the redact-less uber pickup rule, and case folding is SIMPLE where ICU's is FULL (`straße`/`STRASSE`). One consequence
that looks like a regression and is not: `CurrencyShape`'s `\d` become Unicode so a mixed-script
`$16.٧٠` now satisfies the money SCAN (its leading `[1-9]` is a literal ASCII range), and #1052's
code-point rejection in `parseGlyphCurrency` then reads it as NULL — fail-null, never a fabricated
figure. Because RE2J is pure Java the SAME engine runs on host and ART — one engine on both, modulo those
Unicode table versions — so a host regex test is a faithful device test for structure and for
everything but those edges; one instrumented spot-check (`RuleRegexIsLinearTimeTest`) runs the
headline exploit on ART for provenance, wired into `instrumented-nightly.yml` as
`:core:pipeline:connectedAndroidTest`. Kotlin
`MatchResult` no longer escapes the seam — `find` returns a `BoundedMatch` mirroring Kotlin's
conventions (`groupValues` `""`/`groups` null for a non-participating group) and `groupCount()`
replaced the compile-time `toPattern()` — and `RuleRegexEngineGuardTest` source-scans the rule
package (no `java.util.regex` — neither the package name nor `Pattern.compile(…)`/`.toPattern()`;
every `Regex(…)`/`.toRegex()`/`Regex.fromLiteral(…)` takes a string LITERAL, never a value from rule
JSON — a literal with no `$` interpolation and no non-constant concatenation, since `Regex("$pat")`
opens with a quote too; the app-authored constants sit in a frozen count ledger that only burns
down), and `RuleCorpusCompileBudgetTest` compiles every shipped pattern under `MAX_PROGRAM_SIZE`,
printing both corpus maxima. Its 50 ms load budget, like every millisecond budget in the regex and
`each` tests (`RegexReDoSTest`, `RegexBudgetPropertyTest`, `EachAmplificationBoundedTest`), is measured
on every run but enforced only in the nightly `-Dgiglog.propExplore=true` run (`NightlyTiming`, #1783):
`RegexReDoSTest` once turned master red on a slow runner with no code change. PR CI asserts the
deterministic half: the pattern compiles through the rule seam, its measured program is under the
cap, the match returns with the expected answer, and the `each` leaf count holds. Known semantic
deltas, all toward one consistent behaviour and none exercised by the corpus: RE2's `$` is
end-of-text (it does not match before a final newline — a tightening `CurrencyShape` wants), `\b` is
ASCII (the layer already assumes an English device), `\p{L}` and `(?i)` follow Unicode simple rules.

**Collapsed receipt recognition (#935):** `delivery_summary_collapsed` requires both `This offer`
and `This dash so far` (or an existing `final_value` id for rollback renders). The coordinator's
census of ~250 fielded receipts from
2026-07-03 through 2026-10-11, plus the corpus, found both texts on every genuine receipt, including
the #1029 id-less money surfaces; legacy money ids disappeared after 2026-08-02 and no capture
contained `delivery complete`, so #935 r2 removes that dead alternative. The four #910 live-sheet
misclassifications on July 28 had `This offer` but no `This dash so far`.
Top-level rejects for `drop_off_bottom_sheet_container`
and `complete_delivery_steps_button` also exclude combined frames carrying receipt text and a live
customer card. The seven existing rejects remain: `post:task` is a lifecycle flow, and a false
receipt claim previously fabricated a $0 completion (#564).

**Two primitives exist for reading an id-less render (#1029), both bounded.** DoorDash 8.93.7
shipped its money surfaces with NO view ids, so the parse vocabulary needed shape anchors where it
had only id and position anchors. (1) The **`parseGlyphCurrency` transform** reads an animated
digit-wheel — a figure rendered as per-glyph id-less `TextView`s beside a label, which `read:
allText` fuses into one string (`"This dash so far$16.70"`, or `"$3.10This dash"` when the label
trails). It first **rejects** any non-ASCII digit and any `-`/`−`/`(` (#1052 — a keep-filter
DELETES what it does not know, so a stripped Arabic-Indic digit or minus sign leaves a remainder
that still full-matches: an unreadable figure read confidently and wrong), keeps only the
`$`/digit/`.`/`,` characters, then **full-matches** a settled shape (`$` + 1–4 digits, or a single
`[1-9],\d{3}` thousands group — #1052 tightened the comma arm, which had admitted six figures
through a branch the shape's own ceiling caps at four — plus exactly 2 decimals) or returns
**null** — bounded input (256 chars), fail-closed, and that strictness is the point: ~1 in 5
fielded reads is mid-animation (`$70103.030`, `$016.603`), and a fabricated figure is strictly
worse than none. `parseCurrency` is not merely useless on that shape but WRONG — it splits on space
and takes the first token, so a space-separated wheel reads `$1.00`. (2) The
**`nextSiblingMatchingRegex(<pattern>)` navigate spec** scans up to `MAX_SIBLING_SCAN`=8 FOLLOWING
siblings and returns the first whose own text full-matches, so a rule states the SHAPE it expects
instead of a positional `sibling(N)`. The pattern compiles through `RegexSafety` at rule-LOAD time
(length cap + fail-loud RE2 parsing, a loud `RuleCompileException`, never a hot-path hang) and
matches through `BoundedRegex.matches` (the whole-input sibling of `containsMatchIn`, same
linear-time engine, fail-closed to no-match). Its receipt: 8.93.7 flattened the pay breakdown into id-less siblings
`'Customer tips', '799', '$7.00'`, where `799` is a DoorDash type CODE older builds render in the
`pay_line_item_title` slot — so `sibling(1)` + `parseCurrency` reported a **$799.00 tip on a $16.70
delivery**. No offset is right on both layouts; "the next money-shaped node" is. The spec
takes an **optional scan cap** (`nextSiblingMatchingRegex(<pattern>, <n>)`, default and ceiling
`MAX_SIBLING_SCAN`=8; a cap outside 1..8 — or present but unparsable, #1052 — isolates the rule at
load, and the default applies only when no cap was written), and the three DoorDash money scans
declare `2`: a CORRECTNESS control, not merely a bound — on a row whose value is simply absent
(`['Customer tips','799','Peak pay','$1.00']`) an unbounded scan returns the NEXT row's money AS
this one's, fail-WRONG and invisible to `sumApproxEquals` since `appPay` is null on 8.93.7. The
sibling walk itself has ONE owner, `UiNode.followingSiblings()`/`precedingSibling()`, resolved by
REFERENTIAL identity and shared with the #860/#886 mask predicates — `UiNode.equals` ignores
children, so a flattened row's twin wrappers make a structural `indexOf` start the scan from the
wrong node; positional `sibling(N)` keeps its old structural semantics. And "a well-formed currency
figure" is ONE definition, `CurrencyShape` (`:core:pipeline`), from which both `parseGlyphCurrency`
and the rules' scan patterns derive — byte-pinned by `CurrencyShapePinTest` over the generated
assets, the `FIRST_LAST_INITIAL_PATTERN` precedent. It is TIGHTER than either hand-written
predecessor: no leading-zero integer (`$016.70`, one settled digit from the fielded mid-spin
`$016.603`) and no malformed thousands group (`$1234,567.00`, which the old Kotlin shape folded to
1234567.0; the old rule-side `^\$[\d,]+\.\d{2}$` also took `$,.00` → 0.0). Neither primitive can
catch a mid-spin read that is well-FORMED but wrong — that is the settle gate's job (§3).

## Rule source scopes (#1712)

The rule source has two roots in the `matchers` build: the **baseline** `matchers/rules/` (DoorDash, Uber: the
registry's bound platforms) and the **unbound** `matchers/rules-unbound/` (rulesets for registry platforms with
`bound = false`; Instacart Shopper's first ruleset). Both go through one canonicalizer, schema check, shadow split
and collision check, and a platform with sources in both scopes fails the build, so neither scope's file can
replace the other's in a merged asset tree. Each scope is its own outgoing artifact.

- **Who bundles what.** `:core:pipeline:importMatchersRules` adds the baseline to every variant's assets, as before.
  `:app` adds `:core:pipeline:importUnboundMatchersRules`'s output to a variant only when its `distribution` row
  says `readsUnboundPlatforms` (today the debug build). The library never inspects its consumer and no build-type
  name gates the import. Release and sideload therefore neither bundle the Instacart rules nor read Instacart.
- **`Platform.bound` means baseline membership**, not "has rules": read by every build, rules in every build.
  Whether a platform is recognized is decided by the rules that loaded; the loader enumerates `assets/rules/`
  without reading `bound`, and the load-time "screen rules need a sensitive rule" check (#432) groups by the
  registry-resolved platform, so it holds the unbound scope to the same bar with no production change.
- **Proof.** `AccessibilityPackageParityTest`: baseline rule platforms == `Platform.boundPlatforms`; unbound rule
  platforms are registry platforms with a package that are not bound; the scopes do not intersect; per build, the
  bundled set is the baseline plus the unbound scope when the row reads it, within what the build reads (debug
  still reads Walmart Spark, which has no rules). `:app:verify<Variant>BundledRules` checks each variant's MERGED
  assets (`SingleArtifact.ASSETS`), shadow paths included, and PR CI runs `:app:verifyBundledRules`; the release
  workflow checks the three APKs' `assets/rules/instacart.json` entries.
- **The full test corpus.** `:core:pipeline:rulesTestCorpus` writes baseline + unbound to
  `core/pipeline/build/generated/rules-test-corpus/rules/`. `TestRulesetFactory.rulesDir` and the `:core:pipeline`
  whole-corpus readers (`RuleCorpusCompileBudgetTest`, `BundledGenerationTest`, `FeedRulesPayloadBoundsTest`,
  `LiveMatchBenchmarkTest`, `RuleAuthoringVocabularyGuardTest`) read it; `CaptureRedactionCorpusTest`'s exhaustive
  unit-number scan lists that directory instead of naming two files. `reviewRuleWords` and its
  `ReviewWordCoverPropertyTest` read the baseline only, so the unbound scope's words never widen the review list.

**The first Instacart ruleset (#1712).** `instacart.screen.online` claims `modeHint: online` on the
`eyebrow_title` "Looking for batches..." or on "Looking for a batch" (the first frames after a Go online tap), and
rejects the "Offline — Unable to look for batches" eyebrow, which claims no mode. `instacart.screen.offline` claims
`modeHint: offline` on positive evidence only (#857): `lfw_go_online_button` plus a Button whose text matches
`^\s*Go online\s*$` (padded with spaces in the render), rejecting both online anchors because the button stays
drawn for about a second after the tap. `instacart.click.go_online` is the shopper's own tap (an id-less padded
Button, `screenIs: offline`); it records intent and moves no mode. There is no go_offline click: the go-offline
control is a slider that emits no click, so the offline screen ends the shift through the default graced offline
edge (no `GraceConfig` entry; `InstacartShiftEdgeReplayTest` covers the go-online race and a stray online frame
inside the go-offline sequence). The sensitive rules are conservative text anchors that are all
`SensitiveTextMarkers` keywords, since no Instacart payout or banking frame has been captured; `selfie_check_view`
(on every Shop frame, holding one invisible child) and the physical-card promo are not anchors.

**The Instacart batch offer (#1712).** `instacart.screen.batch_offer` (`offer:presented`, `modeHint: online`,
`offerSurface: card`) is a batch's detail sheet: `batch_acceptance_sheet` with "Accept" inside it, because the empty
sheet container outlives the visit on later list and offline frames. Every parse field reads from the bound sheet:
pay is the first id-less TextView in `CurrencyShape.RULE_PATTERN`'s figure with the cents optional (the total; a
round total renders `$15`, #1732, and the hash joins the parsed value so `$15` and `$15.00` hash alike; the "Extra
Earnings: +$N" badge is inside it and is never parsed), distance is `N mi`, and each type row is one order (`Shop & deliver` →
`SHOP_FOR_ITEMS` with the leading items number of `7 items (13 units)`, `Deliver only` → `PICKUP` with no count).
It parses no time, no store and no customer field, binds no target and enables nothing (Accept emits no click), so
an accepted batch still ends the shift `OFFER_NOT_TAKEN` until a work-edge rule exists. Identity is the economics
default (null `presentationKey`), with a rule-declared `offerHash` (`join` + `sha256`) of total, miles, type text and
size text, so a visit's first and settled frames are one offer and a pay rise replaces and re-evaluates.
`redact: [{find: {hasDescContaining: ""}}]` masks every description, the map marker's store street included. Two
id-only `sensitive.known` branches block the payment card page (`payment_cards_page_topBar`) and the Transaction
History payout ledger (`transaction_history_nav` / `transaction_history_recyclerView`); id-only branches are exempt
from the marker-keyword rule. `InstacartBatchOfferRecognitionTest`, `InstacartBatchOfferReplayTest`.

**Instacart order screens (#1730).** Three more `sensitive.known` branches block an order's checkout payment step and
its receipt camera, OCR review and barcode scanner (the shopper's own card purchase; Instacart's receipt camera is
blocked where DoorDash's receipt scan is recognize-and-redact, `01-sensor-pipelines.md`). Seven recognize-only rules,
`instacart.screen.order_*` at priority 40-46 (after the batch sheet, ahead of the online/offline rules so a combined
frame lands on a masking rule), recognize head to store, the Messages list, a chat thread, the chat camera, the
delivery intro, the delivery page and gather bags on fixed chrome only (the gather title by its `Gather ` prefix,
never the name's shape). Each declares no `state`, no parse and a two-entry
blanket redact, both `plainMask`: first the rule's anchor nodes with `keepExact: [<anchor labels>]`, then every node
(`{any: [{isLeaf: true}, {isLeaf: false}]}`). `keepExact` keeps a FIELD, not a node: a field whose whole value is one
of the labels stays, every other field of that node masks, so a customer value riding a companion field (a `state`
beside the anchor's `desc`) cannot pass with the anchor, and the masked envelope still re-classifies. The chat thread
keeps its picker labels only on a TextView that is not screen-reader focusable (`isScreenReaderFocusable: false`, the
label merged into its clickable row), so a message whose text equals a picker label still masks. Before `keepExact` an
anchor exemption kept the whole node (Sol round 1 on PR #1765). The negative-corpus frame `…__c1778e.json` (the checkout's sparse first
frame) is the documented unblocked residual. `InstacartOrderPrivacyTest`, `InstacartOrderScreensReplayTest`.

**Redact suffix strip (#1217, contract 4 re-pinned).** A screen redact entry's `stripSuffixRegex` is a non-blank
string compiled once through `RegexSafety` (a malformed, oversized or non-string value fails the load) and
compile-rejected beside `plainMask`. `CompiledRedact.mask` removes a trailing match from the token after the
`keepPrefix` strip and trim and before `normalize`; a match that does not reach the end is ignored. Only the hash
preimage changes: the whole remainder still masks. A `RegexEvaluationFailed` or an empty result masks to plain
`[redacted]`. `pickup_order_picker` declares the ` by <h:mm>` due time, so a first-name-only row keys on the name
(`PickerCustomerMaskTest`, `RedactStripSuffixTest`). An older compiler ignores the key and hashes the whole
remainder (the pre-#1217 key, still a mask), so the contract stays 4. `RuleCorpusCompileBudgetTest` counts the key
as a regex.

**Rules contract 5 (#1228): redact subtree ownership and `isEditable`.** A screen redact entry's `maskSubtree` is a
strict boolean, default false, compiled only beside `plainMask: true` and without `keepPrefix`, `keepExact`,
`normalize` or `stripSuffixRegex` (each combination fails the load). A node it selects owns its subtree in
`CompiledRedact.maskNode`: the node and every descendant mask every present field plain, no entry is evaluated below
it, and a selector that cannot be evaluated at or before the last `maskSubtree` entry masks the whole subtree. Entries
stay first-match-wins, so an input entry sits ahead of any entry that could claim the input. `isEditable` is a strict
boolean node predicate beside the #1147 flags. A rule using the predicate fails to load on a contract-4 compiler, which
would also ignore `maskSubtree` and mask only the selected node, so `RuleEngineConstants.RULES_CONTRACT` is 5.
`01-sensor-pipelines.md` #1228 has the rules that use them.

**Rules contract 4 (#1049).** A named parse field may carry `optional: true` (a strict boolean, never on a nested
expression or a shape-required field; `01-sensor-pipelines.md` #1036/#1049 has the shortfall semantics). A contract-3
compiler ignores the key, but a contract-3 `RemoteRuleAdmission` refuses a hashed notification customer field that
carries it (the key is outside its `NOTIFICATION_KEYS`), so `RuleEngineConstants.RULES_CONTRACT` is 4.

**Rules contract 3 (#1730).** The `isScreenReaderFocusable` node predicate and the redact entry's `keepExact` list
joined the vocabulary. A rule using the predicate fails to load on a contract-2 compiler, so
`RuleEngineConstants.RULES_CONTRACT` is 3. An older compiler ignores `keepExact` and masks the labels too (fail
closed).

**An offer's platform time is optional (rules contract 2, #1712).** The `offer` shape required one of
`deliveryTimeText` / `timeToCompleteMinutes` (`ParsedFieldsFactory.REQUIRED_ONE_OF_BY_SHAPE`, the authoring
vocabulary and both schema `offer` blocks). The evaluator never read it (it estimates minutes from distance and
handling, `04-side-effect-engine.md`), and Instacart's batch shows none, so the requirement only blocked a whole
offer. It is gone; `payAmount` and `distance` stay required. A timeless rule now loads where a contract-1 compiler
rejects it, so `RuleEngineConstants.RULES_CONTRACT` is 2 and the rules feed's stager accepts contract 2 only (a
contract-1 or contract-3 generation keeps the last good one, `RulesFeedTest`). A feed rule may now omit both time
fields, which can drop a deadline and the time input of the default offer hash; it could already declare a time
selector that never resolves (the compiler checks names, not extraction), and the sensitive, customer-hash and
action gates are unchanged. `OfferTimeDeclarationGuardTest` keeps the bundled baseline rules declaring a time on every
effective offer parse and extracting it on every corpus offer frame.

**Click intents are a closed vocabulary (#1322).** A click rule's resolved `intent` (its own, or the name derived
from its id) must be in `StateMachineContract.CLICK_INTENTS`, or `RuleCompiler` rejects the whole file; the error is
not isolable. A bundled platform then loads nothing behind the #432 gate, and a remote generation is refused while the
live one stays (`RulesFeedTest`). Five intents are read by the state layer (`STATE_CLICK_INTENTS`:
`OfferIntent.ACCEPT` / `DECLINE`, `TaskIntent.COMPLETE_DELIVERY`, `SessionIntent.END_SHIFT_CONFIRM` / `GO_OFFLINE`);
the other 14 are informational literals. Before this, a rename such as `complete_delivery_steps` compiled clean and the
stepper stopped reacting to the tap. The editor schema enumerates the set on both click `intent` properties
(`ClickIntentSchemaEnumPinTest`), and `RulesContractPinTest` fingerprints it. The check only narrows what loads, and
every baseline and unbound rule already used a listed intent, so the fingerprint was re-pinned under contract 2: a
rule valid here loads on every contract-2 app. A contract-2 generation that uses an unlisted click intent is refused
by this build. Adding an intent later bumps the contract, because a rule that uses it fails on an app built before.
Screen and notification intents stay open; an unlisted notification intent is informational (`EFFECT_INTENTS`).
`ClickIntentContractTest` holds the shipped corpus to the set and prints, without failing, the state-consumed intents
each platform has no click rule for.

## Distance basis and the store address (#1729)

- **`distanceBasis`** is a declaration literal on the `offer` shape (`StateMachineContract.SUPPORTED_DISTANCE_BASES`,
  one entry in `PARSE_DECLARATION_LITERALS`): `whole_trip` (also the undeclared default) or `delivery_leg`, which
  says the platform's miles leave out the drive to the store. `RuleCompiler` validates it at load with no new hook;
  the census draft tool offers it as an enum (`RuleAuthoringVocabulary.DISTANCE_BASES`, pinned equal).
- **`pickupAddress`** is a `findAll` of the titled map pins, read as `contentDescription`, scoped to the map by an
  OPTIONAL bind (`storeMap`, `lfw_map`; optional so a frame whose map has not drawn is still the offer). An absent
  optional bind makes a `findAll`'s `from` fall back to the whole tree (`ParseExpressionCompiler.compileFindAll`), so
  `from` alone is not fail-closed: the rule also parses `pickupMapPresent` (a `presence` of the same map node), and
  the factory keeps the address only when it is true (the declared scope was found). The factory
  (`ParsedFieldsFactory.buildOffer`, `PickupLeg.fromCandidates`) builds a leg only when the basis is `delivery_leg`,
  and gives it an address only when exactly one distinct value has an address's shape (`PickupAddress.parse`: 5-80
  chars, a house number first); none or two-plus is null (`AMBIGUOUS_ADDRESS` for two), so the lookup fails closed.
  The batch rule's `redact` masks every description, the pin included; redaction is envelope-only, so parse still
  reads the original.
- **Kept out of storage.** The leg rides `ParsedFields.OfferFields.pickupLeg` (`@Transient`), never `ParsedOffer` and
  never `toFieldMap()`: `offerHash`, the parse golden and the census golden are byte-identical. `dedupeHash()` adds
  one bit once the address is present, so the frame that first draws the pin passes `FrameGate`.
- **Bundled only.** `RemoteRuleAdmission` refuses a downloaded rule that declares `pickupAddress` in any shape or
  nesting (`BUNDLED_ONLY_FIELDS`): the field is sent off the phone, so only reviewed bundled rules may point it.
  `pickupAddress` and `pickupMapPresent` are not in the census authoring vocabulary (neither is an `f.*` scalar read),
  so the draft tool cannot author them.
- **Contract.** Rules contract stays 3: a rule declaring `distanceBasis` and a `findAll` address loads on an older
  app, which ignores both. `RulesContractPinTest` was re-pinned under 3.

## Uber Trip Details: recognized, not parsed (#1726)

`uber.screen.trip_details` shows a trip's real pay (total, fare, tip), its distance and duration and the offer's
estimate, but declares no `parse`. The receipt shape, `post_task`, is not inert without a `state` block: a flow-less
observation keeps the region's flow, and `updateSessionFields` still turns its `PostTaskFields` into receipt evidence
and the cached receipt for the region's receipt subject (`receiptSubjectTaskId`, the active drop or the last
completed one). A Trip Details page opened after a later trip would place one trip's pay on another. `PostTaskFields`
also has no distance, duration or start time to match on. Wiring it needs a design decision, issue #1726's second
step: a trip-receipt shape (or fields) carrying total, tip, distance, duration and start time through
`REQUIRED_FIELDS_BY_SHAPE`, a proof rule that matches the page to one recorded Uber delivery (`ReceiptCoverage`),
and #826 so an Uber delivery exists to match. Until then the rule only recognizes the page and masks it.

## Drafting from the census (#1188)

The Apache-2.0 `census-contract/authoring` package shares `RuleAuthoringVocabulary`, the bounded
`EnvelopeWalk` (`PathRef` child-index paths), and the pure `RuleDraft` generator with the census dashboard.
App guards pin its vocabulary to the domain enums, factory scalar reads and required-field maps,
the schema, and the compiler's plain-transform dispatch. No app or Android dependency enters the
contract build. Drafts are fragment envelopes with deterministic JSON5 and platform/version/day
provenance; capture identifiers and fingerprints are never copied.

Generation refuses unknown classes/shapes/fields/transforms/bind targets, invalid header metadata,
intent/priority/mode/surface, unresolved paths, absent anchors, missing required fields, unreadable
fields, ambiguous parse selectors, and binds without a click-taking node or ancestor. Click ownership
uses `takesClick = isClickable || hasClickAction`, including Compose actions. Walks mirror
`TreeLimits` (4,000 nodes, depth 60) and refuse truncated envelopes instead of judging uniqueness
on a prefix. Raw text/desc values are retained for exact selectors; trimmed display values decide
whether a slot is usable, so blank text falls through to desc.

Every flow permits its default shape or `none`; `task:active` permits only `none`. Phase/subFlow
constants require one of the four phased task classes. Sensitive/noise permit only their matching shape,
omit state, and forbid fields/binds. Sensitive emits `overrideable: false`. Flow-less `paused`,
`ratings`, and `timeline` shapes are not draftable in this slice. Constants are limited to booleans,
integers, and the declared phase/subFlow/sessionType enums; dynamic money and free strings cannot
be substituted with constants. `offerHash` is computed, never authored. `expandButtonId` reads
`viewIdResourceName` without requiring a text slot.

Literal anchors/labels refuse blanks, more than 80 characters, any Unicode decimal digit or currency
symbol, redaction markers, sensitive markers, customer lead-ins, and matches of the authoring mirror
of `PiiShapes.FIRST_LAST_INITIAL_EMBEDDED` with `IGNORE_CASE` (letter boundaries and a case-sensitive
initial preserve multi-word chrome). The name-like warning checks two consecutive
Capitalized words of at least three letters. Comments use the same guard with digits allowed and a
200-character limit. `stripPrefix` must exactly match an approved lead-in, optionally followed by
lowercase letters and spaces ending in a space; it also retains the structural and sensitive-marker
checks. It prepends `stripPrefixes`, and hash redaction preserves it with `keepPrefix`. Hash fields
always use their fixed chains and warn when an operator transform is ignored. Empty plain transform
lists resolve to the field default. The terminal transform must yield the field type, as declared in
`TRANSFORM_RESULT_TYPE`; guards pin registry return types and the factory widening of the two Int
minute-count transforms into LONG fields.

IDs emit their resource boundary (`:id/<suffix>`). Peer checks mirror compiler case-insensitive
suffix comparisons for IDs/classes and raw, case-insensitive equality for sibling labels. Value
shapes use `\z` and `[^\n]*` for JVM/RE2 agreement. They disambiguate only same-id/class peers and
warn that identity needs checking on more frames;
id-less global shape selection is refused. An id-less field after a desc-only immediate sibling
emits `siblingOf` with offset 1; unsafe or ambiguous labels refuse. Hash fields still need a stable
redact predicate, while text labels use `hasPrecedingSiblingText`. Redaction intentionally uses the
broad id (or class plus label) predicate to mask every matching peer; ambiguity is safe for redaction.

`RuleAuthoringSemanticParityTest` (app, #1207) executes `RuleCompiler.compileNodePred` against
synthetic case, whitespace, prefix/suffix/substring, null, and resource-boundary variants for all
six emitted predicates. Private peer helpers are exercised through public draft acceptance and
exact ambiguity refusals, with competing nodes under separate parents. `hasText` has no peer
counter: its raw emitted anchor and compiler equality are pinned directly, as are desc anchors.
Currency/distance shapes include carriage-return and final-newline cases. Compiled `find` parsing
is checked against `EnvelopeWalk` pre-order, including root-before-child and deep-before-sibling.
Two existing discrepancies are pinned separately: `EnvelopeWalk` trims IDs/classes, so a peer with
a trailing space collides in the draft but fails the compiler's raw suffix comparison. This test-only
gate documents that conservative competitor exception; selected nodes with padded IDs/classes are refused outright.

`CensusDraftRoundTripTest` compiles all three drafts alone, recognises their sources, asserts parsed
values/binds, checks every DoorDash negative frame, and compares draft-only and production redaction
with the exact `CompiledRedact.apply` step used by `CaptureWriter`. Before constructing the coverage
tree it restores every corpus mask in text/desc to deterministic synthetic plaintext. At every path
and slot, plaintext tokens left by the draft must be a subset of those left by production, and every
production-masked slot must be masked by the draft. Removing each declared dropoff redact, including
the automatic name entry, must fail coverage; the empty second address line is omitted from selections.
The merged draft uses the largest free priority at most 998 and must leave the production winner
unchanged. Only the overrideable sensitive catchall at 999 may rank below the draft.

The receipt drafts through the unique Collapse desc sibling and reads 40.57. The legacy offer drafts
through same-id money/distance/time shapes: the money shape permits a trailing qualifier, and
`parseCurrency` reads 8.30 from the fused amount; distance is 3.8 and both offer actions bind. Dropoff
accepts its approved `Deliver to ` prefix, normalizes and hashes the bare name, and masks the name,
arrival address, populated sheet address, and instructions. The selected paths and coverage behavior
are pinned in the gate KDoc.

## Remote rule sources: signature before compile (#416)

Moved from `CLAUDE.md` principle 6 by trim v4. Third-party UI and any remote rule source are untrusted input. Both get
bounded ingestion (size/depth/node/regex caps; for a rule regex that means length 200, repeat/depth caps, and the
compiled program measured at `programSize()` ≤ 1 000, since a linear-time match says nothing about compile cost or
match-time stack depth and RE2J has no program-size ceiling), a linear-time regex engine so an accepted pattern's
match time is bounded by construction rather than by a watchdog, an evaluation failure that is a distinguishable
exception each boundary answers safely (redaction masks the whole node, never ships it raw), the Perl classes
translated at compile so device class semantics are approximated rather than silently narrowed to ASCII (residual
differences listed in #1053 / ADR-0010), fail-closed validation, and, for any remote rule source, signature and
integrity verification before compile. The loader (`JsonRuleInterpreter.prepareGeneration`, `load`) accepts only a
`VerifiedRulesetBytes`, and since #640 its one mint is `VerifiedRulesetBytes.fromFeedFile(file)`: a `VerifiedFeedFile`
exists only after the feed contract verified its manifest (ECDSA P-256/SHA-256, no new crypto dependency) against the
epoch pinned for gig.log's rules feed and its bytes matched that manifest, and the mint takes only `feed == rules`,
only from gig.log in v1 (custom rules sources are #1570), named for a platform through `Platform.fromWire` (never
`Unknown`), strict UTF-8 and under the compiler's file cap. A file whose `platform_id` names another platform than its
name rejects the generation. Compiling remote bytes is therefore structurally unreachable without verification
against gig.log's pinned key. Bundled assets are exempt (the APK signature covers them). Signing tooling:
`matchers/tools/`. History: #416 built `RulesetVerifier` (`verify`, `fromConfig`, per-source pinned keys) and its
comments still said `asset:` sources auto-grant; neither call ever had a production caller, auto-grant ended with #843,
and #640 deleted both with the stale comments, keeping only `VerifiedRulesetBytes`.

The signed feed format the rules feed delivers through, and its one verifier, live in the Apache-2.0
`feed-contract/` included build (#1563, ADR-0013 §9). It owns the 1 MB rules file cap,
`FeedLimits.MAX_RULES_FILE_BYTES`; the compiler's `MAX_RULE_FILE_BYTES` references it. A rules payload keeps the compiler's bounds (`parseBoundedJson`, depth 64), not the feed reader's depth-4 bound,
and `FeedRulesPayloadBoundsTest` holds the shipped rules to the feed's per-file and per-generation caps.


## The batch loader: one generation, checked whole, swapped in one step (#1568)

Before #1568, `loadDefaults` merged the bundled files and `load` swapped in one verified file, each with its own
checks, and `CaptureWriter` fetched a recognized rule's `redact` block from the live rules by rule id. A swap between
classification and capture would have masked a frame with another rule set's block. Now every load goes through one
path, `RuleGenerationAssembler.assemble(bundled, remote)`, and goes live in one step. `loadDefaults` assembles the
bundled `assets/rules/` files; when that generation goes live its files become the **bundled floor**.
`prepareGeneration(remote)` and `load(verified)` take remote files only and assemble them on that floor, so a caller
cannot leave the bundled blocks out, and both refuse until the floor exists. Preparing, capability reconciliation and
publishing run under one `Mutex`, so a load suspended in reconciliation cannot be overtaken by another and leave one
generation live with the other's capabilities (`ActivationSerializationTest`). A `Prepared` carries its interpreter,
the floor it was built on and the activation revision it saw; `activate` refuses it (false, with a WARN, live
generation untouched) when any of them is no longer current, so a candidate prepared on an older floor, or before
another generation went live, cannot replace a newer one. The rules client (below, #640) fetches rules through the
feed channel and goes through `prepareGeneration` and `activate`.

- **Generation.** `RuleGeneration` is one immutable set of screen, click and notification rulesets, and it is the
  redaction source (`ScreenRedactionSource`). `ObservationClassifier.classifyFrame` reads the live generation once
  per frame and returns it with the observation (`Classified`); the pipelines hand it to `CaptureWriter`, which no
  longer holds a redaction source of its own. A click carries the generation that classified its screen, stored
  with the per-platform screen context, so the #910 click-envelope inheritance masks with the same block the screen
  envelope used. `GenerationSwapCaptureTest` forces a swap between classify and capture on all three paths.
- **Every file is all or nothing**, bundled or remote: a file that fails to compile or has any rule the compiler
  isolated (#293) rejects the generation, and the live one stays. A bundled rejection at startup leaves nothing live,
  so the #432 readiness gate stays closed (fail closed); `BundledGenerationTest` holds the shipped set to zero
  failed files and zero isolated rules so that cannot ship. A remote file that names no known platform
  (`Platform.fromWire`, never `Unknown`) or carries a refused rule rejects it too.
- **Protected rules** are the bundled rules whose every compiled branch has the sensitive shape (`isSensitiveShape`),
  decided by shape and never by an id substring. This supersedes the design-r3 round-3 amendment that let a remote
  rule replace a bundled `.sensitive.` catch-all by id. A remote rule with a protected id is dropped with a WARN and
  the bundled rule stays, so a published copy of the canonical rule set (which carries `sensitive.known` and the
  catch-alls) loads cleanly with the bundled blocks in force.
- **Evaluation groups**, in order: (1) the bundled guard, every bundled `overrideable: false` rule
  (`Ruleset(rules, guard)`); (2) the remote `overrideable: false` rules; (3) the overrideable rules, remote for each
  platform a remote file carries and bundled for the rest, plus that platform's protected bundled rules. Groups 2
  and 3 are the #419 two-partition order; a ruleset with no guard is exactly that order, so the bundled-only
  generation evaluates as before. `TestRulesetFactory` builds the corpus suites' rulesets through `loadDefaults`,
  so the golden and parse-output suites read this path.
- **Admission**, one rule at a time: a protected id is dropped; `priority < 0` is refused by the compiler for every
  source (`requirePriority`, isolable, so a bundled non-sensitive rule is skipped and a sensitive one rejects its
  file); a remote `overrideable: false` rule needs the sensitive shape on every branch (`RemoteRuleAdmission`).
- **Customer fields.** `ParsedFieldsFactory.CUSTOMER_FIELDS_BY_SHAPE` (task `customerNameHash` and
  `customerAddressHash`, timeline `tasks[].nameHash`) sits beside `REQUIRED_FIELDS_BY_SHAPE`. A remote rule that
  parses one must end its transform chain in `sha256` (a `coalesce` on every arm) and declare a non-empty `redact`.
  Discovery walks every sub-expression (`extract` blocks, `coalesce` arms, `join` parts), so a field hidden under a
  `coalesce` is still found. The hash check judges the expression the compiler selects, using
  `ParseExpressionCompiler.SCREEN_SELECTORS` (its dispatch order, pinned by `ParseSelectorOrderPinTest`), and a
  customer field naming two selectors (a raw `find` beside a hashed `coalesce`) is refused. A notification rule is
  judged on the notification compiler's semantics instead: a `from` read whose `transform` ends in `sha256`, with no
  key outside `ParseExpressionCompiler.NOTIFICATION_KEYS` (that compiler ignores the rest, such as a `coalesce`;
  pinned by the same test).
  This stops a customer field being parsed unhashed. It cannot stop a signed hostile rule routing a customer's text
  into a field stored as-is, such as `storeName`, because the rule chooses what each field means (ADR-0013 X2).
- **Catch-all rules (ADR-0013 X5).** "A remote set can add blocks but never remove or pre-empt one" holds for the
  protected group 1, `sensitive.known`. The `sensitive.catchall` rules are protected from removal, but they are
  overrideable at priority 999 and 998 by design, so any more specific rule, bundled or remote, can pre-empt them.
  Review is the control there.
- **Effective checks.** The #633 id and #438 priority checks run per rule (`dropCollidingRules`, formerly
  `acceptNonCollidingFiles`, which skipped the whole later file and so could take a sensitive guard with one
  duplicate): a bundled rule that collides with an earlier bundled file's rule, or a remote rule that collides with a
  kept bundled rule, is dropped with a WARN and the rest of its file loads. The coverage check follows: a platform
  whose screens include remote rules and no sensitive rule rejects the generation (#419); a bundled-only platform
  without one has its screen rules excluded (#432). The #432 frame gate is unchanged: nothing classifies until a
  generation is live. `isLoaded` reads `JsonRuleInterpreter.loaded`, a `StateFlow` set after `publish` makes the
  generation live, so a reader can wait for readiness instead of polling (the notification intake, #1714). Capabilities are enumerated from the live rules, stamped with their file's source, and land
  undecided (#843).
- **Contract.** `RuleEngineConstants.RULES_CONTRACT` is the rules feed's `contract` number, the version of the
  vocabulary the compiler accepts. `RulesContractPinTest` fingerprints that vocabulary (both editor schemas without
  their prose, the contract tables, the per-file caps) and pins it to the number, so a vocabulary change fails CI
  until it bumps the contract or re-pins it on purpose. The 1 MB per-file limit (`MAX_RULE_FILE_BYTES`) and
  `MAX_RULES_PER_FILE` hold for every source.

## Shadow rules: the shadow set (#1630)

A shadow rule (candidate) is a screen rule that will be evaluated beside the live rules without its result reaching
anything live. This layer holds the authoring, the file, the compile, the identifiers and the candidate engine; the
seam, the worker thread, visits and the health report are in `01-sensor-pipelines.md` (#1630).

- **The flag.** `shadow: true` at rule level in the JSON5 source is the only marker (`docs/rules.schema.json`). Any
  other value, or the key on a click or notification rule, fails the matchers build, and so do two candidates with
  one id. A candidate keeps the id it will have when live and may share it with a live rule, so the directory
  merge's duplicate-id check skips marked rules. Candidates may sit in any sub-file; the flag alone routes them.
- **The `_shadow` file.** The canonicalizer moves every candidate of a platform into its own generated asset,
  `<platform>_shadow.json` (`{format_version, platform_id, screens}`), and returns the live element untouched when a
  platform has none, so the live assets stay byte-identical. `liveShadowErrors` fails the build if a live asset
  carries a `shadow` key, and the compiler refuses the key in a live file anyway (it is not a known rule key, so the
  rule isolates and the generation is rejected). A source named `<x>_shadow` is reserved.
  `importMatchersRules` puts shadow files in `assets/rules/shadow/`, so every reader of `assets/rules/*.json` (the
  review-word list, the parity and bounds tests) sees live files only; `loadDefaults` reads that directory in its own
  try, so a shadow read failure leaves the live load untouched.
- **The version gate.** The file declares `RuleEngineConstants.SHADOW_FORMAT_VERSION`
  (`MAX_SUPPORTED_FORMAT_VERSION + 1`; the matchers build writes the same number, pinned by
  `ShadowFormatVersionPinTest`), so `RulesetLoader.validate` refuses it and a reader built before shadow files never
  runs its rules. `ShadowSetCompiler` accepts exactly that version, for `_shadow` files only. Remote shadow files are
  not read: `RulesFeedStager.readsFile` and `VerifiedRulesetBytes.fromFeedFile` take only registered platform names.
- **Compile and isolation.** `RuleGenerationAssembler` sets `_shadow` files aside before anything compiles, builds
  the live generation and its id without them, then `ShadowSetCompiler.build` compiles each candidate alone through
  `RuleCompiler.compileRules` (state, binds, enables, effects and transition overrides validated) with the `shadow`
  key stripped, inside `ShadowFuel.compileMetered`. A platform keeps its first `ShadowSet.MAX_CANDIDATES_PER_PLATFORM`
  (16) candidates in file order; the rest drop alone. The `ShadowSet` hangs off the `RuleGeneration` it was validated against (`RuleGeneration.shadow`,
  carrying that `generationId`), so a frame reads both from one reference. It is never in `evalOrder`, priority,
  sensitive coverage, bundled protection, `CapabilityEnumerator`, `ruleCount`, `ParseRotTracker`, incidents, alarms
  or matched skeletons, and nothing materializes its effects, targets or capability keys. A shadow file that fails a
  file-level check (size, JSON, keys, version, a platform that matches its name and has live screen rules) adds no
  candidates; an invalid candidate, or two with one id, is dropped alone (DEBUG line, `droppedCandidates`); no
  candidate left means no set. Every failure is caught there, so no shadow input can fail the live generation or
  change which one loads.
- **Identifiers** (`RuleIdentifiers`, full sha256 hex on the phone, the first 16 on the wire):
  - candidate digest: sha256 of the RFC 8785 (JCS, `Jcs`) form of the candidate object as the canonicalizer emitted
    it, `shadow` key included. Two candidates sharing a 16-hex prefix reject the whole set.
  - generation id (`RuleGeneration.id`): sha256 of the JCS array, in assembly order, of
    `{"role": "bundled"|"remote", "name": <logical name>, "sha256": <file digest>}` over the live files (shadow files
    excluded), so a shadow change never moves it and swapping two files' roles does. The generation had no id
    before; `CapabilityEnumerator`'s canonical form is not JCS, so `Jcs` is a separate owner.
- **One per-rule evaluation.** `RuleEvaluation.firstSurvivingBranch` holds phases 1-5 (bindings, rejects, require,
  parse, validators) for live `Ruleset.matchFirst` and the candidate path alike. Each caller supplies its own answer
  to a thrown parse (live: an empty map and a WARN, as before; candidate: rethrow) and its own use of each
  predicate-matched branch (live: the #1036 shortfall sink; candidate: remember the first). `matchFirst` builds its
  result, effects and targets exactly as before; `AllMatchersSuite`, the golden corpus, the approved parse output and
  the census golden are unchanged.
- **Candidate outcome** (`ShadowCandidateEngine`). A branch predicate-matches when its bindings resolve, no reject
  fires and its require holds. Evaluation stops at the first predicate-matched branch that does not Skip, as live
  does; if every predicate-matched branch Skips, the first of them is the diagnostic branch. The outcome is `NoMatch`
  (no branch predicate-matched), `Matched(shape, requiredOk, maskScan)` or `Unevaluated(BUDGET | FAILED)`. `requiredOk`
  is null when the diagnostic branch's shape declares no required fields, else whether `RuleEvaluation
  .nullRequiredFields` of that branch's own raw parse is empty, so a healthy branch never inherits a skipped sibling's
  shortfall. A parse exception, a rule regex that could not be evaluated (`BoundedRegex.evaluationFailed` marks the
  meter even where a fail-null field swallows it) and a stack overflow are `FAILED`. The engine never builds a
  `RuleMatchResult`: no effects, overrides, targets, node references or capability keys, no `onParseShortfall`,
  `ParseRotTracker`, `RecognitionHealth` or incident book, no log line. It takes the shadow set of the generation that
  classified the frame and the frame's `TransformClock` as parameters; `TransformRegistry.withClock` restores an
  enclosing scope when it ends.
- **Work budget** (`ShadowFuel`, `FuelMeter`). Metering is chosen when a rule compiles: inside `compileMetered`,
  `PredicateCompiler`, `ParseExpressionCompiler` and `compileNavigation` wrap each closure they build so it charges
  the thread's installed meter first; outside it each wrapper returns the closure it was given (or the plain one live
  always built), so a live closure does the work it did before metering existed (`ShadowFuelTest` pins that a
  live-compiled rule charges nothing with a meter installed). Prices, about 2.5 ns of JVM time per unit: a dispatch 6;
  a character a string predicate reads 1; a read of a subtree's text (`allText`, `allTextLowerJoined`, `read:
  "allText"`) 2 per node plus 2 per string and 1 per character (both times the regex weight under a regex), charged
  node by node before the lazy cache is read, so a nearly spent candidate stops part way through a cold tree instead
  of building its cache; a joined-text scan 1 per 4 characters on top; a regex character `1 + programSize / 16`; a
  transform step a dispatch plus its input's characters (at the regex weight for a `regex` step, whose `then` is
  metered step by step too), 8 000 per sha256 digest (the hex formatting costs more than the hash), and its worst-case
  output (a `replace` is `n + (n + 1) × replacement length`), admitted before the step allocates it, so a chain that
  grows its value runs out of fuel, not memory; a navigation a unit per node it walks (`findChild`, `findDescendant`,
  and `ancestor` and an `each` scope, which stop at the root); a parse result its size. A charge is admitted before
  the work, so `used` never passes the limit. Exhaustion is sticky and is `Unevaluated(BUDGET)`, never `NoMatch`. A
  rule regex that fails during the mask phase (a redact `find`) is `Unevaluated(FAILED)`, as during matching.
  `ShadowFrameRunner` gives each candidate `min(PER_CANDIDATE_FUEL, what the frame has left)` of `PER_FRAME_FUEL`;
  when the frame's fuel starved a candidate, the first one starved opens the next frame, otherwise the start moves one
  place, per platform. The runner is not thread-safe.
- **Mask scan** (`ShadowMaskScan`, `Matched` only, same meter). The candidate's `CompiledRedact` is applied to the
  tree (no `CaptureWriter`, file or bus), then every `scrubbableStrings` value of the copy is read by the
  rules-independent backstops on whole values, each in its own mode: a `CustomerTextMarkers.MARKERS` lead-in is a hit
  unless everything after it is masked; a value of an `ID_MARKERS` node is a hit when any text outside its complete
  masks is not blank, so a trailing mask never covers raw text before it;
  `PiiShapes.VALUE_SHAPES` (each shape's mode) and the anchored `FIRST_LAST_INITIAL` run on values up to 256
  characters, and a longer one is `INCOMPLETE` for that check, never sliced. Only a complete mask token
  (`MaskTokens.maskLengthAt`) is masked; a value splits at its complete masks and each segment is read whole, so text
  around a mask stays inspectable. `HIT` outweighs `INCOMPLETE`; `CLEAN` needs every check finished; running out of
  fuel mid-scan is `INCOMPLETE`. Masking is priced before it runs: each node, its characters, and a digest per value
  an entry will hash (found by evaluating the entries' metered `find`s once). A shape pass is 80 units per character.
  It is a sampled diagnostic, never proof of redaction.
- **Benchmark and caps** (`LiveMatchBenchmarkTest`, `ShadowEngineBenchmarkTest`, run with
  `-Dgiglog.shadowBench=true`; tables land in `core/pipeline/build/shadow-bench/`). JVM numbers on the dev laptop, a
  proxy: the on-device check is the field checklist item `1630-shadow-mode-reports-daily.md`.

  | measure (largest corpus trees, 227-327 nodes) | median | p95 |
  |---|---:|---:|
  | live `matchFirst` per frame, master (two runs) | 890 / 874 µs | 1 111 / 1 086 µs |
  | live `matchFirst` per frame, this engine (three runs) | 875 / 881 / 873 µs | 1 097 / 1 089 / 1 088 µs |
  | a shipped screen rule as a candidate (129 rules), fuel | 5 610 | 43 885 (p99 156 742, max 280 012) |
  | the 16 costliest shipped rules as one frame, fuel | 763 377 | 1 230 325 |
  | the same frame, time | 0.9-1.5 ms | 1.6-2.2 ms |

  Worst-case legal candidates (a 999-instruction regex on every subtree, `any` of 200 of them, 64 branches of it,
  maximum nesting, 200 joined-text scans of 40 phrases, 40 parse fields reading every node) cost 1.7 M to over 2 G
  units unbounded (up to 6.0 s on the synthetic 4 000-node, depth-60 tree); every one ends `Unevaluated(BUDGET)` at
  the candidate cap in at most 0.9 ms, on a reused tree and on a fresh one whose text caches were never built alike.
  Regex-heavy work runs at 2.5-3.0 ns per unit; text scans, joined text and hashing run cheaper than priced. Chosen:
  `PER_CANDIDATE_FUEL` 400 000 (about 1 ms; every shipped rule finishes alone, the costliest at 280 012),
  `PER_FRAME_FUEL` 800 000 (a frame of 16 worst-case candidates measured 1.0 ms median and 2.0 ms at most, fresh trees
  included, about twice live `matchFirst`'s p95), and 16 candidates per platform, as proposed (the frame cap bounds the
  time; the count bounds how long the rotation takes to come round). Pricing the cold-tree walk, transform output and
  navigation moved the numbers by under 5 %; the caps stand.

## The feed channel: transport, cache and consent (#1565)

One layer fetches, keeps and swaps every signed feed (fuel, constants, rules): `FeedClient` in `:core:network`
(`network.feed`) and `FeedRepository` in `:core:data` (`data.feed`). Every check of the bytes is `feed-contract`'s;
this layer re-implements none. Its consumers are the rules client (#640) and the fuel client (#1566), both below;
constants are #695. gig.log's pin file holds the fuel key and no rules key yet (#641 pins it), so of gig.log's own
feeds only fuel can be fetched today.

- **Transport.** `FeedClient` GETs `<feedsUrl><feed>/envelope.json`, then each payload at `<feed>/<sha256>.json`,
  built from the signed hash under the envelope's own feed directory (a non-hex name is refused before any request).
  https only for every source, checked before every request. Redirects off (`followRedirects`, `followSslRedirects`),
  no cookie jar, no cache, and no header of ours but the fixed `User-Agent: gig.log-feeds/1`. `If-None-Match` goes
  only to gig.log's own source (`FeedSource.GigLog`). A custom source gets no conditional request, and its ETag is
  never handed back or stored, because an operator-chosen ETag could follow a phone across IP addresses (security
  X8). A 404, 408, 429, 5xx or transport failure is retried twice, a minute apart (`RETRY_DELAY_MS`, injected in
  tests), which covers an edge cache that holds the new envelope before its payloads. A 3xx or any other status is
  final. OkHttp makes no retry of its own: a network interceptor reads the gate's non-blocking snapshot
  (`FeedGate.isOpen`) at every exchange, fail closed, and drops `Retry-After`, which
  OkHttp otherwise follows on a `503 Retry-After: 0` without asking anyone. The suspending check (`FeedGate.allows`)
  runs only on the caller's coroutine, before each request. Bodies are
  read bounded (`FeedLimits.readBounded`). The feed client has no HTTP logging in any build (`ClientProfile.Feed`),
  since a request line carries the source's URL.
- **Consent.** `FeedPolicy` gives each feed's switch and source as `StateFlow`s (`AppFeedPolicy`: fuel follows
  `FuelFeedSwitch`, rules follow `RulesFeedSwitch`, each off until its stored value is read; constants stay off until
  their own switch exists; every feed reads gig.log's site until #1567). One `RefreshGate` per refresh reads their current values, so the
  check before every request (retries included), the one inside every network exchange, and the ones before staging,
  committing and activating never disagree and never wait for a watcher. A watcher cancels the work as soon as the switch turns off or the source changes.
  Each feed has its own switch: the fuel switch never gates rules or constants, and the rules switch (#640, below)
  gates the rules feed only. Both turn off at the instant the dasher turns them off, before the store write lands; neither
  mirrors the store through a collector: each is read once at start, and a choice made before that read wins over it.
  The fuel switch, `FuelFeedSwitch`, keeps "Auto gas price" as its stored value (`is_gas_price_auto`; manual mode is
  that flag off). Every write of that key goes through `AppPreferencesRepository`, which routes it through
  `FuelFeedSwitch.write`: a write that may turn auto off closes the switch before anything suspends, and the switch
  opens again only once the stored flag reads on and no later write or close came in. The phone wipe closes both
  switches just before Android's clear. (History: until #1566 the fuel switch was a `StateFlow` collected from
  DataStore, so between the stored flag turning off and that collector running one request could still start.) A `OneShotGrant` (an explicit user act, such as "Resume auto") is one call's parameter, bound to its feed and source
  id. It is dead from the moment the coroutine that minted it starts cancelling: the refresh holds a child job of
  that owner, which is cancelled at the onset, before the owner finishes. One call spends it, so a cancelled act,
  another feed, another source or a second use is refused before any request. It is never stored, so a background
  refresh cannot start from one.
- **Cache.** Under `noBackupFilesDir/feeds/<source>/<feed>/`, a generation is written to `stage-<sequence>-<random>/`
  (payloads named by sha256). Committing writes and fsyncs its `meta.json` (the envelope, so start-up re-verifies the
  signed manifest; the digest; the high-water with the digest that set it; the consumer's carry, such as fuel
  anchors or retained constant years; gig.log's ETag), renames the stage to `gen-<sequence>/`, then replaces
  `CURRENT`, which holds the pointer pair (current, previous), through an fsynced temp file and an atomic rename. A
  `gen-` directory therefore exists only once committed, and a `stage-` directory is never committed state. The
  commit point is that rename, synced into its parent: any failure before it aborts and leaves no `gen-` directory;
  a failure of the pointer's write, rename or sync after it is a WARN, and the commit stands (the next load
  activates the newest generation). Every commit re-syncs the whole directory chain from `feeds/` down into its
  parents (`DirectorySync`), so a parent sync that failed on an earlier try is retried. The high-water and the
  carry live only in `meta.json`, never in DataStore. One mutex per (source, feed) serializes start-up and every
  refresh.
- **The disk decides the high-water.** Before every acceptance decision the repository reads it fresh from disk: the
  largest sequence that any `gen-` directory name (evidence even when its `meta.json` is unreadable), any readable
  `meta.json` or the pointer pair names, with a digest only when a readable `meta.json` records one for it. A
  generation committed but never activated (a revocation or a crash after the commit) therefore still counts, and
  the next refresh loads it before deciding. Pruning runs after the commit, keeps the new generation and the one it
  replaced, and never removes the newest generation on disk.
- **Stage, commit, activate.** The consumer's `FeedStager` checks the staged files (fuel and constants bounds; for
  rules, the batch loader's `prepareGeneration`) and returns the value and the carry to commit, without activating.
  Activation publishes `StateFlow<FeedState<T>>`, which holds anchors only (`value`, `period`, `issuedAt`,
  `lastError`); the UI derives "current" or "old" from `FeedFreshness` and `rememberNow()`. A file a committed
  generation already holds with the same sha256 is re-verified against the new manifest and not downloaded again.
- **Start-up** (`start`) deletes every stage, then walks the `gen-` directories newest first and activates the first
  that re-verifies through `VerifiedManifest.verify` and `VerifiedFeedFile.verify`, whose `contract` this build's
  stager reads, and (rules) that the bundled `FEED_SEQUENCE` does not supersede; else no feed value (the consumer's
  bundled baseline, or no feed price for fuel). A pointer that names a missing or invalid generation is only
  high-water evidence. The high-water never drops. A crash after the stage's rename activates that generation at the
  next start; a crash before it leaves the old generation live. `FeedRepositoryTest` holds the issue's acceptance
  list and these edges against an HTTPS fake server that answers for the real host names, with feeds signed by
  generated keys as custom sources (gig.log's pins come only from the shipped pin file, so no test seam widens
  `FeedTrust`).
- **Logging** (tag `Feeds`): INFO only for an accepted generation (feed, sequence, source id); WARN when last-good
  is kept for a refusal, a stage rejection or a storage failure, for a start-up fallback, and for a commit whose
  final directory sync failed; DEBUG for a fetch failure, a denial or a cancellation. No `Feeds` line carries a URL,
  an address, a header or a body.

## The rules client (#640)

`RulesFeed` (`:app` `feed/`) is the rules feed's consumer: a `FeedRepository<RulesCandidate>` for `Feed.RULES` with
`RulesFeedStager`, cached under `noBackupFilesDir/feeds` (`RulesFeedModule`). Before #640 the bundled rules were the
only rules and nothing fetched; ADR-0013, design-r3 § App client and plan-r7 § Track C (C2) record the design.

- **Stage, commit, activate.** The stager mints each fetched file through `VerifiedRulesetBytes.fromFeedFile` and
  prepares the whole generation with `prepareGeneration` on the bundled floor, without activating; a rejected
  generation is `FeedError.Stage("generation_rejected")` and nothing changes. After the channel commits, `RulesFeed`
  hands the prepared generation to `activate`; one prepared on a generation that is no longer live is prepared again
  on the current one. A file named for no platform this build carries is never fetched (`readsFile`). A refused or
  rejected generation, or a crash, keeps the rules in use: the last good generation, else the bundled rules.
  Start-up runs after `loadDefaults` (the floor), re-verifies the cache and activates it with no network. The APK's
  own generation mark (`FEED_SEQUENCE`, `FEED_DIGEST`) comes with the publishing half (#641); until then
  `FeedRepository` has no bundled mark for rules.
- **When it checks.** When the dasher opens or returns to a delivery app (`PlatformForegrounds`, `:core:pipeline`):
  the first accessibility event from a platform the dasher turned on (the enabled set read as it is now, packages
  through the platform registry) after at least 10 minutes with no event from that platform, by elapsed time
  (`ElapsedRealtime`, which counts sleep). Active use never re-triggers; a return after a break does; a platform
  that is off never does. It reads no window and no tree: on the event stream's hot path it costs a set lookup, a
  clock read and one compare. Then at most once an hour (`RulesFeedSwitch.claimForegroundCheck`): within a process
  by elapsed time, which no wall-clock correction moves; across restarts from the stored wall time of the last
  check, where a time in the future (the clock was set back) counts as a check just now. Only with the switch on,
  and on the dasher's tap. The foreground stream is conflated so a running check never holds back the accessibility
  event stream. There is no worker and no other caller of `refresh`. History: the first cut counted every
  `TYPE_WINDOW_STATE_CHANGED`; the next read the active window's package on topology events and on a 30 s probe to
  see a leave, which called `rootInActiveWindow` (a tree prefetch from any app), ran once and missed a later leave,
  and did not check the enabled set (Sol round 1, S3 to S5), so the gap rule replaced it.
- **Off the main thread.** `RulesFeed` runs every check and its start-up on the injected default dispatcher
  (`withContext`), a child of the caller's coroutine, so a tap on Main never verifies, compiles or stages there, and
  cancelling the tap still cancels the check and its one-shot grant.
- **The switch.** "Keep recognition rules up to date" (`RulesFeedSwitch`, `:core:data`, stored in
  `datastore/rules_feed.preferences_pb`, excluded from backup and transfer), off by default in every build;
  `AppFeedPolicy` gives it to the rules feed only. Its in-memory `StateFlow` is the value every `RefreshGate` check
  reads, and it turns off at the instant the switch is saved: `set(false)` sets it before anything suspends, then
  saves, on every path that saves the switch (Settings > Recognition rules, the setup wizard's question and the phone
  wipe, which calls `forgetNow` just before Android clears storage). No collector mirrors the
  store: it is read once at start, and a choice made before that read lands wins. Turning on counts once saved, and an
  "off" that lands while an "on" is saving stays off. `RulesFeedSwitchTest` turns it off with the store's write held
  back and shows the next exchange refused with no request at the server. This closes the #1565 consent window for
  rules; `FuelFeedSwitch` closes fuel's the same way.
- **Taps.** "Check now" (Settings) and the notice's "Check for new rules" run `checkNow`: with the switch off, on a
  `OneShotGrant` minted in the tap's coroutine (the Settings screen's scope, or one application-scope coroutine per
  notice tap), so a tap allows one fetch and is its own consent; with it on, a plain refresh that skips the hourly
  limit. The notice's "Keep rules up to date" never saves the network consent: it deep-links to Settings > Recognition
  rules (`MainActivity.routeIntent`, route `settings/rules`), where the dasher turns the switch on beside its timing
  disclosure.
- **The notice actions** (`RecognitionHealthNotifier`, `RulesNoticeActionReceiver`, `RulesNoticeActionHandler`). Every
  recognition notice carries "Check for new rules", plus "Keep rules up to date" while the switch is off, but only in
  a build whose pin file trusts a gig.log rules key; before #641 a check could only fail, so no button is shown. The
  answer replaces the notice under its platform tag while the incident it was posted for is still open: "New
  recognition rules in use", "Couldn't check for new rules", or "No update yet for <platform>", which posts at most
  once per incident (the incident's wire and `openedAt`, in memory, as incidents are).
- **Capabilities.** A remote rule's capabilities are stamped `feed:gig.log/<wire>` and reconciled before the generation
  goes live; like every capability they land undecided (#843).
- **Tests.** Gig.log's pins come only from the shipped pin file, which holds no rules key, and `FeedTrust` takes no key
  from outside. So the root task `feedTestPins` generates a test-only gig.log rules epoch (`feed-pins.json`) and its
  private keys into the root build directory, once per clean build and never committed, and the unit-test tasks of
  `:core:pipeline` and `:app` put it first on their classpath: the tests sign with those keys and verify through
  `FeedTrust.shipped()` and the real verifier. `TestRulesFeed` (`:core:pipeline` test fixtures) builds signed rules
  feeds. `RulesFeedTest` holds the #640 acceptance list against an HTTPS fake server answering for gig.log's host.
- **Logging** (tag `Feeds`): INFO when a rules generation goes live (sequence, file count), when the switch is saved
  and for a notice check's outcome; WARN when a generation cannot go live, a rules file is refused (tag `Rules`) or the
  switch cannot be read or saved. No line carries a URL, an address or file content.

## The fuel client (#1566)

`FuelPriceRepository` (`:core:data` `fuel/`) is the fuel feed's consumer: a `FeedRepository<FuelPrices>` for
`Feed.FUEL` with `FuelFeedStager`, cached under `noBackupFilesDir/feeds` (`FuelFeedModule`, `:app`), no bundled
generation. Before #1566 the app called the EIA's API with a key compiled from `local.properties`, for the state
Android's `Geocoder` resolved from a rounded location; that client, the key, the `Geocoder` lookup and
`UserLocation` are gone, and `HttpsEndpointGuardTest` fails on any `EIA_API_KEY` or `api.eia.gov` in shipped source or
a module build file.

- **Area.** The dasher picks one of the feed's 29 areas in Settings > Costs (`fuel_price_area`; `FuelArea`, the one
  owner of the codes; `FuelAreaParityTest` pins them to the publisher's `AREAS`), or leaves it on Automatic (below,
  the default; Automatic prices with the U.S. until a fix places). The area never
  leaves the phone: every phone downloads the same file, and `FuelPriceResolution` walks the chosen area, then its
  parents (city, state, sub-PADD, PADD, U.S.), to the first area with a price for the fuel. Texas diesel is the Gulf
  Coast's: EIA publishes diesel for California alone among states and cities (`DIESEL_AREAS`). INFO logs say
  whether a price fell back, never the area.
- **Automatic area (#1687).** `AppPreferencesDataSource.fuelPriceAreaChoice` is `FuelAreaChoice.Automatic(detected)`
  or `Picked(area)` (`fuel_price_area_auto`; absent on an install from before Automatic, where a stored area other
  than the U.S. reads as picked and the U.S. default as Automatic). `fuelPriceArea`, the one flow the fuel client
  reads, is the choice's `effective` area, so `FuelPriceRepository` did not change. `FuelAreaDetector` (`:core:data`,
  started at app start) collects `OdometerRepository.acceptedFixes` (the fixes `OdometerFixPolicy` took as the
  reference or accepted; in memory, no replay) only while Auto gas price is on and the choice is Automatic, and looks
  up the first fix after it (re)subscribes, then at most one per 10 minutes of fix time (`FuelAreaThrottle`, the
  monotonic clock first). `FuelAreaLocator` (`:domain`, pure) answers a city within its radius of one of the 10 EIA
  city centres (a table in the file, approximations of the metro areas), else the state from `StateOutlines`
  (even-odd ray casting over every ring of a state after a bounding-box check), mapped to its state series
  (`FuelArea.statePostal`) or its deepest region by `memberStates`; a state no region lists (Puerto Rico) is the U.S.,
  and a fix outside every state changes nothing. The outlines are `:domain`'s `fuel/state-outlines.bin` (52 records,
  ~50 KB), generated by `tools/fuel-areas/gen_state_outlines.py` from the Census Bureau's 2024 1:20,000,000
  cartographic boundary file (public domain; source, sha256 and regeneration in that folder's README); the
  simplification can misplace a fix within a few km of a state line. **Only the detected code is stored**
  (`fuel_price_area_detected`), never a coordinate; no coordinate is logged at any level, the code only at DEBUG,
  and INFO says only that the area changed. An unreadable outlines file logs one WARN and stops detection for the
  process. No location request, no geocoder, and nothing new is sent: the download is the same for every phone.
- **Bounds.** `FuelPriceAcceptance` (`:domain`) applies the publisher's rules on the phone: 0.50 to 15.00 a gallon,
  and a move of at most 40 % from the pair's anchor (an earlier week's price, dropped after 8 weeks); corrections of a
  week all compare to the same anchor. The anchors ride in the generation's carry (`meta.json`).
- **The follow.** While auto is on, one collector in the application scope keeps the stored `gas_price` and its
  stamp (`gas_price_period`, `gas_price_issued_at`, one edit) equal to the resolved price (`FuelPriceFollow.next`, a
  pure function). A new generation, an area change, a fuel type change (a vehicle switch) and auto turning on all
  apply from the cache through it, with no request. `updateGasPrice` writes only while auto is still on, so a price
  that arrives after a typed one never replaces it.
- **When it fetches.** `DailyGasPriceWorker` once a day and the bubble's refresh call `refresh()`, which the channel
  sends only with the switch on (`FuelRefreshOutcome.Failed(retry)` asks WorkManager for a retry on a transport, 5xx
  or 404 failure). Two acts mint a `OneShotGrant` in the caller's coroutine while the switch is off: the bubble's
  "Use auto price" (`resumeAuto`; auto turns on with the price in one write only when the fetch returned `Accepted`
  or `Unchanged`, a price resolves and no other write of the auto flag started during the download, checked under
  `FuelFeedSwitch`'s write lock by `writeIfUnchanged`; else nothing is written and the price stays manual) and
  setup's lookup (`lookUp`, when the dasher turns automatic updates on or taps Retry; one lookup, shared by a fuel
  change while it runs, resolves every fuel type, from the cache even when the fetch failed, and turning auto off or
  typing a price cancels it). Setup also looks up once when it opens with auto saved on, with no grant.
- **The switch.** "Auto gas price" (`FuelFeedSwitch`, § The feed channel) gates fuel only, and turns off at the
  instant a write that may turn auto off starts.
- **Labels.** The anchors are stored, never a formatted string. Settings > Costs, the bubble's gas row and setup derive
  "EIA, week of <Monday>" from the stamp and `rememberNow(60_000)`, and "Older price" once `FuelPriceAge.isOlder`
  (the generation is past `FeedFreshness`'s 21 days, or the week started more than 14 days ago); the Monday is the
  UTC date, so U.S. zones never show the Sunday before. The copy is `:core:designsystem`'s `fuelPriceSourceText`.
  Settings also says "Using the <area> price" when the price came from an area above the chosen one, and that the
  phone clock is behind when the channel's last refusal was `FeedRefusal.ClockBehind`.
