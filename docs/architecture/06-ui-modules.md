> **Detailed architecture reference** (created by CLAUDE.md trim v4, 2026-11-06, from the module and UI
> narrative that had no other home). This file holds the full rules for the module layout and the UI features,
> with the issue or PR behind each and the reasoning. `CLAUDE.md` keeps only the invariants that break silently,
> plus a pointer here. When a PR changes something described below, update this file in the same PR; change a
> `CLAUDE.md` line only when the PR makes it wrong. A `§N` reference below means the sibling numbered file here.

# Modules and UI features

The dependency graph itself is in `CLAUDE.md` § Module Structure (it is short and every session needs it).
Min SDK 30 is guarded where it matters: `bubblePreference` (API 31) falls back to `areBubblesAllowed` below 31.

## Feature modules (`:feature:*`)

**Feature modules.** UI extracted per-feature under
`:feature:*` (`cloud.trotter.log.gig.feature.<name>` namespace), depending only DOWN the graph
(`:app → :feature:* → :domain / :core:*`); a feature module **never** depends on `:app` or on
another feature. `:app` legitimately depends on each feature for its moved `@HiltViewModel`s and
any screens/copy the app shell still hosts. Each module declares only the deps it uses (the
honest-deps doctrine — `:feature:dashboard` carries no Hilt/`:core:data`; `:feature:setup` gained
`:core:designsystem` with #1566, for the gas price source line it shares with Settings and the bubble). Residency rule: the HOST and the injections decide ownership, not the source
path — a ViewModel that injects `:app`/`:core:state` machinery (`DashboardViewModel`,
`BubbleViewModel`) stays in `:app` rather than forcing an inversion (the honest-smaller-module
doctrine), and a multi-consumer string/color is duplicated by choice into a module with the `:app`
copy authoritative, documented at both sites (`common_content_desc_back` #99, `@color/white` #854).

Shipped: `:feature:settings` (#99; Export data (`DataExportContent`) names a failed step (`ExportFailure`: reading or writing) in plain words with Retry, which opens the folder picker again, and logs only the step and the exception class (#1448); a folder that already holds an export's own file names asks once before replacing them (`ExportState.ConfirmReplace`, `LogExportState.ConfirmReplace`): the check only lists the folder, Cancel leaves every file, Replace deletes and writes only those names, and a folder without them writes with no question; a screen review's Delete asks first, and the question closes when the review stops being deletable (sent, revoked, hidden by a shift) (#1449); #640 added Settings > Recognition rules, `RulesUpdatesScreen`, whose `RulesUpdatesToggle` the `:app`-hosted wizard step `RULES_UPDATES` renders too, so the switch and its timing disclosure have one owner; the wizard keeps the answer in `WizardState.keepRulesUpToDate` and saves it through `RulesFeedSwitch` with the rest); `:feature:setup` (#98 — wizard VM/model/step cards; #1359 slice A made `wizard/vehicle/VehicleDraft` +
`VehicleDraftState` the vehicle form's one owner — the EPA lookup cascade, type/class/powertrain and EV-trim changes, and the
five vehicle-shaped user-set fields — rendered by `VehicleCard(step, draft, actions, …)`, hosted by the wizard and by the
`:app` Garage editor (`ui/main/settings/garage/`, #1359 slice B); the Garage list is an Android two-part row
(radio + name selects; divider + gear opens the details, where Retire lives) and honours the mid-dash swap lock (#1379);
before the vehicles are read it shows placeholder rows, and vehicles it cannot read show Couldn't load with Retry,
which reads them again (`GarageViewModel.retry`) and leaves Add and select off until they read (#1448);
a saved vehicle's details page is the one live editor of its costs and name, addressed by id, with fixed identity
in the heading and no Save button; its facts card lists the running costs read-only only for a retired vehicle, so
each cost shows once (#1474); Reset to estimates resets its costs, keeping name, identity and fuel economy;
unfinished fields flush before leaving or retiring, and a failed write stops the transition (#1385);
a snackbar offers Undo for the latest saved field, restoring its previous value or estimate; type and
identity change only by adding a new vehicle; the shared number inputs save when an edited field is finished; retired vehicles sit in a Retired section and can be restored (#1383);
the cost drafts stay in `WizardState` and land in the saved profile;
the gas price card's line renders from `WizardState.gasPriceSource` (`GasPriceSource`: a fuel feed lookup with its
`FuelPriceStamp`, from the stored `gas_price_period` and `gas_price_issued_at` or a fresh lookup; typed, which auto off
implies; or saved, auto on with no stamp) and the host's `rememberNow(60_000)`, passed in as `nowMillis`; the source
line ("EIA, week of <Monday>", "Older price: ..." once `FuelPriceAge.isOlder`) is `:core:designsystem`'s
`fuelPriceSourceText`, the one owner the Costs screen and the bubble's gas row share; it never names a week for a
figure no lookup returned, and a failed lookup keeps the figure, says so and offers Retry and the price input; one
`FuelPriceRepository.lookUp()` serves every fuel type; typing a price turns auto off, as the Costs screen's manual
price does (#1478, #1566); the Costs screen's Reset to estimates asks first (`CostsResetDialog`), since it clears the
Undo and unfinished edits; Cancel keeps both, and a confirmed reset that fails keeps Retry (#1449);
the completion sheet renders the save's outcome from `WizardViewModel.saveStatus` (`SaveStatus`), so nothing says
saved before the write finishes; the save writes a snapshot of the answers, so the steps take no touch or accessibility input while it runs (TalkBack reads "Saving"); a failure names what failed and offers Retry, closing it returns to the last step with
the answers intact, and Skip has its own sheet that writes nothing until Done (#1473); with a vehicle active, Save first
asks whether setup updates it (it stays active) or adds a new vehicle (which becomes active), and
`save(VehicleSaveChoice)` writes only the vehicle picked; a first run with none active adds one and makes it active, and
a Retry writes the vehicle the failed try picked or added (#1474); the goal step's two choices are a radio group
(`ChoiceRow` is `selectable` with `Role.RadioButton`) and load from the saved protect mode (#1479); the
`WizardScreen` shell + `EconomyCostsCard` stay in `:app` with the shared `ui/components/economy/*`
editor family, and the Dashboard-hosted `setup/consent/` #843 + `setup/permissions/` sheets stay in
`:app`);

`:feature:dashboard` (#97, reshaped by #977/#981/#1024 — Home's presentational composables
over the shared `DashboardRow` vocabulary, pure data-in/lambdas-out over `:domain` +
`:core:designsystem`; the week card's figures and its shift-to-check row are Recap's copy, composed in
`:app` by `HomeWeekCard` and handed to `WeekCard` as slots, so that copy keeps ONE owner, and `DashboardScreen`/
`DashboardViewModel`/`DashboardUiState` stay in `:app`; Home's recognition card (#1560,
`RecognitionIncidentCard`) lives in `:app` beside `RecognitionHealthNotifier` because
`RecognitionNoticeCopy` is the one owner of the copy both render);

and `:feature:bubble` (#96/#867, the HUD redesign #1333 — the HUD's presentational content; no Hilt/`:core:data`/
`:core:state`). Every part below is a pure data-in/lambdas-out composable over a pure mapper:

- **Frame (`hud/HudScreen`).** Four modes from `HudModeResolver`: LIVE, OFFER (only with the offer's own card to
  show), LOG and RESTING (no session, or the region offline, with no active card). The fixed chrome is the phase
  strip (`PhaseStrip`, the flow's colour, dimmed at rest or paused), the head (`HudHead`: the platform name or the
  `PlatformSwitcherRow`, a Paused label, the vehicle chip), the top row (`TopRowMapper`: Online, ticking live and
  fixed at rest, and Miles), the earnings hero (`HeroRow`, #1443: the displayed shift's `ShiftEarnings`, unlabelled,
  cash tips apart as `+$X cash`; expenses never enter it) with the goal pill (`GoalPillMapper`, app earnings across
  every app today; a tap opens the goal sheet), the body, and the dock (`DockMapper`: Cash tip, Expense, Odometer,
  Log, plus Settings at rest; first run drops Cash tip; Log shows as Now while the log is open; an offer hides the
  dock). The body takes composable slots from the host: `stateCard`, `offer`, `log`, `restingFooter`, `sheet` and
  `undo`. Live, the dash ribbon (`RibbonMapper`/`RibbonLayout`) sits under the state card while a session runs.
  `HudStateMapper` assembles `HudUiState`.
- **State cards.** `StateCardMapper` picks waiting / pickup navigating, arrived, shopping / dropoff navigating, at the
  door / receipt from the active card first, the flow second; paused wins over every snapshot and gives the paused
  card (`StateCardModel.Paused`: "Resume in <app> to get offers", the registry's `appName`, #1448); `TrackMapper` draws the
  current-timer track with the late rule; `StateHeadline`, `WaitingAnchor`, `ShopPace`. `PostTask.totalPay` is
  nullable: an unparsed receipt total is the em dash, never `$0.00`.
- **Offer card.** `OfferCardMapper` picks the standard card, the COMBINED add-on card when the job was minted from a
  known offer (a display-only `OfferEvaluator` run on the summed TOTAL quote, never persisted), or the raw-delta
  fallback; `PayBarMapper` with the two fixed in-bar pills and car = gross minus net in cents; `GaugeMapper` against
  the strategy's targets; `TripLineMapper` shape-only, capped at nine nodes. The card and the heads-up notification
  (`notification/*`, `PayBarBitmap`) render domain `OfferStory` facts without a score ring. The add-on drop-count
  rule has one owner, `domain.model.offer.AddOnStops`, which `:core:state`'s `JobAcceptFlow.appendAddOn` calls.
- **Log.** `LogMapper` over the pure `JobGrouper` (one card per job; an accepted offer joins its job by
  `jobOfferHashes` first), `CashTipFold` (amount from the delivery PROJECTION, time from the latest cash adjustment;
  a later tip moves the card to the tip time) and `LogChatFilter` (Dispatcher/System chat lines only,
  dropped by the producer-set `ChatLineKind` when it is not NOTE, never by matching text, and a fail-closed guard over `PiiShapes`: a kept line never carries a
  name shape, a customer lead-in, a mask or a hash). Expenses and fuel read the ledger projection, never a
  per-session event fold, so voids apply. `LogView` is a bottom-anchored reverse `LazyColumn` with a top fade and the
  compact hero + goal pill above it. `BubbleViewModel.logData` follows `presentation.cardSources` and only the log
  slot subscribes to it. While two or more shifts are live, `LogMapper` carries `BubbleCards.platformLabels` (card id
  to `Platform.shortName`) onto each job card (the label of any of its cards) and offer row, rendered as an `AppChip`;
  with one live shift the map is empty and no chip shows (#867, #1760). Chat lines (`chat_messages`) older than `ChatRetention.MAX_AGE` (30 days) are deleted once
  per cold start (`ChatPruner`, called from `GigLogApplication.startApp`).
- **Recorder stopped (#917).** While the effect engine is stalled or stopped (`RecorderHealth.health`, read
  straight from `SideEffectEngine.health`, never through the queue), `BubbleViewModel.recorderStopped` makes
  `BubbleScreen` pass a `RecorderAlarm` (title, body, action; the copy lives in `:app` beside the alarm
  notification's) into `HudScreen`, which renders `RecorderStoppedPanel` in place of everything else in every mode:
  no figure, offer action, log or dock stays on screen over a recorder that is not saving. Restart app calls
  `BubbleViewModel.restartApp` → `AppRelauncher` (§4). Health returning restores the normal HUD with no state
  transition.
- **Resting.** The last-shift card (`RestingCard`: ended ago, Earned/hr, deliveries, offers accepted of received,
  the time span) or the first-run card, the gas row (`GasRow`/`GasQuickEdit`) and the odometer footer
  (`MileageReconciliation`: car / tracked / other miles between the two latest readings).
- **Goal-met sequence.** `GoalMetSequence` phases and `GoalCelebrationResolver` over a persisted `app_state` mark
  `goal_met_mark` keyed by day, metric (`earned`, #1443) and goal cents, written at start; reduced motion via
  `ValueAnimator.areAnimatorsEnabled()`.
- **Sheets.** `HudSheetHost` is the fixed hero-to-dock frame the entry sheets rise into, with the undo band below.
  All four sheets register with `:app`'s one `BubbleSheetHost`, which owns exclusive open, Back delegation, the
  newest-undo band and completion routing (a save closes a sheet only while it is still open with the same
  `entryId`, #1425); each `:app` host (`OdometerHud`, `CashTipHud`, `ExpenseHud`, `GoalHud`) is a remembered
  `@Stable` object with composable slot members that collects its own sheet-local state. The money and odometer
  sheets share `hud/keypad/` (3×4 grid, an optional point key, backspace).
  - Odometer (`hud/odometer/`): `OdometerSheet` with the vehicle chip and Add vehicle (Add vehicle and the
    empty-garage Odometer block open the Garage's Add-vehicle form in the app and close the bubble);
    `OdometerReadingCheck` copy warns and never blocks; a 10 s saved notice in the undo band. The cue to log a reading
    is the dock's Odometer block lit in accent for the first ten minutes of a dash and after a dash until a reading,
    plus one "Log your odometer" line after the shift-start line in the session-start notification, one rule
    (`OdometerCue`) behind the `odometer_prompts` pref. The dock block, cue, start line and resting comparison follow
    the active vehicle's odometer capability: built in for motor vehicles, optional and off by default for e-bikes
    and bicycles, with a per-vehicle Odometer switch on its page (#1361). Readings are `ODOMETER_READING` events
    (`OdometerReadingRepository`, `sessionId` always null).
  - Cash tip (`hud/cashtip/`): the dash's latest delivery preselected, a `+`/`−` toggle and `$1 $5 $10 $20 Other`;
    the amount buttons add to the entered amount and the toggle chooses only whether the commit adds or removes it
    (#1482); Other replaces the entered amount; one button states the commit. A tip is the existing
    `DELIVERY_ADJUSTMENT` with `newCashTip = previous + entered`, written by `:app`'s `CashTipActions`; Undo is a
    second adjustment restoring the previous value; the delivery card's foot shows the tip as pending until its row
    reflects it.
  - Expense (`hud/expense/`): the compact six-tile subcard and keypad sheet, required gallons for Gas
    (`FUEL_FILLUP`), `CAR_CARE` and recent labels derived from existing expense notes; `ExpenseHud`/`ExpenseActions`
    write through `LedgerRepository` and share the cash tip's `MoneyEntry` and undo strip. An expense is logged any
    time; one with no owning dash is unassigned and still shows in the HUD log beside the dash of that day.
  - Goal (`hud/goal/GoalSheet`): writes the sticky daily goal preference (`daily_goal_dollars`, #1443: app earnings
    across every app, no cash or costs) through `GoalHud`/`GoalActions`, with whole-dollar $5 steps, presets and No
    goal.
  - The undo strip (`hud/undo/UndoStrip`): what and where, Undo on the right, a 10 s drain on the frame clock.
- **Vehicles.** Vehicles live in the `vehicles` DataStore (`GarageRepository`, one active). A `Vehicle` carries a
  typed `VehicleProfile` (identity, consumption and applicable fuel, wear and fixed-cost figures) and a retired mark;
  the economy's vehicle-shaped values are owned by the ACTIVE vehicle (#1355). The head's vehicle chip (type icon +
  capped name, also in the reading sheet) opens a swap menu with "Add vehicle…"; after any live dash passes ten
  minutes a swap shows the mid-dash lock toast (#1379). One `openInApp` route collapses the bubble when Add vehicle or
  Settings opens the app (`collapseBubble()` sends the bubble's task to the back, as Accept/Decline do; finishing the
  activity would make Android remove the bubble).
- **Font scale.** `FontScaleTier`: labels beside at 1.3, the job column drops at 1.5, the compact hero at 1.8, of
  fontScale times glance.
- **Elsewhere in the module.** `formatters/*`, `cards/*` (the per-session `FlowCardMapper` fold, `LiveCardBuilder`
  and `CardStackAssembler`) and `session/*` (the pure `BubbleSessionResolver` — follow-active + manual switcher /
  pinned / merged — plus the stateless `PlatformSwitcherRow`).

`BubbleActivity`, `BubbleScreen` (hosts `HudScreen` and maps the ViewModel's flows into `HudUiState`),
`BubbleManager` and `BubbleViewModel` (`displayedShift`, `dailyGoal`, `todayEarned`) stay in `:app`, which consumes
the moved renderers as a legal `:app → :feature` dependency.

Recap (`ui/main/analytics/*`: the week in `AnalyticsScreen` with its sections under `recap/`, the day page under
`day/`, the Shifts list under `shifts/`, Spending under `spending/`, the Month screen under `month/`, the Search screen
under `search/`, the shift page) is a separate sibling surface, left for a future extraction. Spending's Log spending
hosts the bubble's expense entry (`ui/bubble/ExpenseEntryContent`: the tiles and keypad sheet, `ExpenseActions`'
save and Undo, the owner and vehicle-chip rules) in a bottom sheet; the bubble's `ExpenseHud` renders the same
content.

**Navigation (#1447):** a Material 3 bottom bar with three icon-only tabs, Home,
Recap and Plan (`TopLevel`, enum names `ANALYTICS` and `PLAYBOOK`; each name is the icon's content description and
its long-press tooltip), over one flat graph (`mainGraph`, every `Screen.graphRoutes` entry); the tab
navigator (`TopLevel`, `RouteTarget`/`routeTarget`, `MainNavigator`'s `NavController` extensions, `MainNavActions`,
one method per intent) lives in `:app` `ui/main/navigation/`, the shell (`MainScaffold`, `MainNavHost`) in `ui/main/`;
route changes animate through `ScreenTransitions` (fade through between tabs, shared axis inside a tab, none under
reduced motion, #1524).
Tab switches, parking (`popBackStack(root, inclusive, saveState)`) and fresh clears start only at a tab root and
fail closed (WARN) elsewhere, so a parked tab is one lone root and no editor or draft is ever popped; a deep link off
a root only pushes. A screen's exits carry its own back-stack entry id: a Back tap (`MainNavActions.back(origin)`)
pops only while that entry is the current one, in any lifecycle state, so it works during the enter animation; a move
a screen runs after an awaited write (`afterWrite(origin) { … }`: Add vehicle's Done, a vehicle's retire and restore,
setup's finish, leaving Costs or a vehicle's page and their Garage, vehicle and Add vehicle links, and
`backToRecap(origin)`) runs only while that entry is the current one and RESUMED. Any other move is dropped (WARN), so a
save that finishes after a deep link pushed over its screen, or during a predictive-back gesture, never closes or
covers another screen, and its write stays written; never match an exit by route, since one route can sit on the stack
twice. An
external link waits in `MainShellViewModel`'s pending slot until the current entry is RESUMED (`PendingRouteEffect`),
because a transition or a gesture holds the entry at STARTED and a gesture's commit pops everything above the entry it
captured; `routeTarget` then places it against the settled stack (#1494). Dashboard is never a saved-state key; never
call `clearBackStack(String)` (in 2.9.7 it drops Dashboard's empty mapping and a later save then stacks another tab over Home). Recap's Earned / Est. Profit switch lives in its
`SavedStateHandle`; its week is the persisted `AnalyticsWindowSelection`. The day page (`Screen.Day`,
`analytics/day/{date}`), the Shifts list (`Screen.Shifts`, `analytics/shifts?week={week}`, an optional ISO Monday,
absent = this week; `MainNavActions.openShifts(weekStart)`, from Recap's Shifts row at Recap's week), Spending
(`Screen.Spending`, `analytics/spending?week={week}`, the same argument; `MainNavActions.openSpending(weekStart)`, from
Recap's Spending row) and the shift
page (`analytics/session/{sessionId}?row={row}`) are argument routes in `graphRoutes` only, pushed over Recap, never
deep-link targets. So is the Month screen (`Screen.Month`, `analytics/month/{month}?measure={measure}`, `yyyy-MM` and
a `RecapMeasure` name, default Earned; `MainNavActions.openMonth(month, measure)` from Recap's date picker); a Month
row writes Recap's week, then `backToRecap(origin)` pops to Recap. On Plan's stack, By weekday (`Screen.BestHoursByWeekday`,
`plan/weekday`, the picked weekday in its `SavedStateHandle`) and Stores (`Screen.Stores`, `plan/stores`) are static
routes in `graphRoutes` only, pushed by `MainNavActions.openBestHoursByWeekday()` / `openStores()` (#1513). The date picker (`RecapDatePickerButton`) has three
contexts: Recap (Cancel, Week, Month; opens on the week's Monday, or today in this week), the Shifts list (Cancel,
Week; jumps the list) and Month (Cancel, Month; moves the screen in place). The shift page and the day page have none.
**Store search (#1540)** has two scopes, one title-bar search icon each. Recap's and the Shifts list's icon ("Search
all shifts") opens the Search screen (`Screen.Search`, `analytics/search?query={query}`, an optional query;
`MainNavActions.openSearch(query)`), an argument route on Recap's stack, never a tab root or a deep-link target. Its
title bar is Back and a search field, focused with the keyboard up on open and not on a return from a result; "All
shifts" labels the results once the query has text; a job opens the shift page with `row = card.key` (its sheet up), a
passed offer with `row = offer:<seq>`, a group header at the top. The shift page's icon ("Search this shift") turns
its title into the field and filters the timeline in place under "This shift", keeping the summary, the money check,
the checks and the corrections; Back (system or the bar's) closes the search before the page, and the last row,
"Search all shifts for "…"", opens the Search screen with the query. A `row` link that lands on a passed offer
highlights its thin row once, a tint that fades over 2 s on the frame clock (`Animatable`).

## Module catalogue

- **`:domain`** — Pure Kotlin library. Domain models, state regions, evaluation logic,
  the #1194 `region` package (offline county-subdivision internal points (~36k), county→CBSA join, `RegionCell`, `PrimaryCellPolicy`;
  the cell id is the only location-shaped value that may ever leave the device),
  pipeline/provider contracts, the capture contracts (`CaptureBus`, `EnvelopeBuilder`,
  capture schemas/DTOs), the `PlatformPreferences` read interface (#355), and the
  number/money/duration formatting SSOT (`format.Formats` money/decimal/**percent** — #942 pulled
  the `(x * 100).roundToInt()` shape down off four UI call sites — + `format.TimeFormats`
  `formatDuration`/`formatCountdown` — the locale policy, #358/#456/#467; lives here so both the
  UI and the state layer route through one definition; the Compose time helpers
  `rememberNow`/`rememberTimeFormatter` stay in `:core:designsystem`). No Android
  dependencies. (Repository *implementations* and Hilt bindings live in `:core:data`.) The census wire contract now lives in the
  **`census-contract/` included build** (`cloud.trotter.census.contract`, Apache-2.0, #1173;
  `:domain` depends on it with `api`; owns `sha256OrNull`, `AnonymousWrappers`, `SensitiveMarkerData`).
  `domain.privacy.PiiShapes` stays in `:domain` (app licence), the
  promoted customer-PII pattern SSOT that the test-side `SnapshotRedactor` delegates to and the census
  filter reads.
- **`:core:pipeline`** — Accessibility pipeline, notification pipeline, JSON rule engine
  (RuleCompiler, Ruleset, JsonRuleInterpreter), observation classifier. Reads third-party UI.
- **`:core:state`** — Multi-region state machine (StateMachine, FlowRegionStepper,
  PlatformRegionStepper, CrossPlatformRegionStepper), effect map, `TransitionPolicy` (screen-
  authoritative mode resolution + commit graces; replaced the old `HealingPolicy`), crash
  recovery (StateManagerV2). Defines `EffectExecutor` and `MetadataProvider` interfaces.
- **`:core:database`**: Room entities, DAOs and database setup. The data-safety posture and the schema
  release checklist are in [05-analytics-read-model.md](05-analytics-read-model.md) § Database safety posture.
- **`:core:data`** — Repository implementations, mappers, data sources. Bridges domain interfaces to
  concrete data layers; census Keystore credentials, bounded file spool, census upload sink (#1182; every build since #1620), trusted-envelope sink + spool (debug), the identity reset + upload lock (#1185), and the signed-feed cache and consent (`FeedRepository`, #1565).
- **`:core:network`** — Retrofit clients, OkHttp interceptors, signed census transport (#1182), the signed-feed transport (`FeedClient`, #1565; the fuel and rules feeds).
- **`:core:location`** — Play Services GPS tracking.
- **`:core:datastore`** — Preferences DataStore (twelve single-concern stores behind Hilt
  qualifiers: ten in `DataStoreModule` — app prefs, strategy, dev settings, odometer, app state,
  platforms, rule-capability grants, the #1151 event-receipt consent, the #981 **weekly plan**, and
  the #1333 S2f **vehicles** store (the saved vehicles and the active one, a user artifact like the
  plan, backed up) — plus `census_credentials` and the census health store in `:core:data`'s
  `CensusCredentialsModule`, beside the Keystore sealer). The weekly-plan store is deliberately
  NOT a Room table: a saved plan is a **user artifact** (nothing in `app_events` implies it, and
  nothing can rebuild it), so it must not live in the read-model DB that a `PROJECTOR_VERSION`
  bump wipes — see §5.
- **`:core:designsystem`** — Brand system (no project deps): fixed dark/light palette (`AppColors`),
  Hanken Grotesk + Space Grotesk fonts (tabular numerals), `AppTheme` + `LocalGlance` (the public
  theme wrapper is `GigLogTheme`, named for the app; #1411 renamed the app from DashBuddy to gig.log and retired
  the last `Dash*` brand symbols), and the shared component library (`AppCard`, `AppChip`, `AppStatTile`,
  `AppGaugeRing`, `AppSegmented`, `AppSlider`, `AppBarChart`, `AppAccordion`). The design-system
  brand vocabulary is `App*`, not `Dash*` (#468) — no platform-flavoured names. No M3 dynamic
  color. Feature-specific composables stay with their feature (Package by Feature); only generic,
  data-in/lambdas-out components live here. It also owns the shared **display vocabulary** two
  modules would otherwise copy: the Compose time helpers (`time.TimeKit` — `rememberNow`,
  `rememberTimeFormatter`) and the em-dash no-value placeholder (`text.EMPTY_VALUE`, #942 — the
  `:app` analytics hub and `:feature:dashboard` each held a copy, and a feature module can never
  reach an `:app` owner).
- **`:app`** — UI (Compose + overlays), side effect handlers (SideEffectEngine, odometer, screenshots,
  TTS, tips), Hilt DI wiring, and the `GigLogApplication` entry point.
- **`matchers/`** — the recognition **ruleset** source, as a self-contained **included Gradle build**
  (`includeBuild("matchers")` in the root `settings.gradle.kts`), NOT a `:core:*` project module. Owns the
  per-platform **JSON5 rule source** and the kotlinx-serialization canonicalizer. A platform source is
  EITHER a flat `matchers/rules/<platform>.json5` file (uber) OR a `matchers/rules/<platform>/` **directory of
  human-readable surface sub-files** (doordash — `_manifest.json5` metadata (`format_version`/`platform_id`) + per-surface
  `sensitive`/`offer`/`dash-lifecycle`/`pickup`/`dropoff`/`nav-comms`/`ratings-feedback`/`chrome`
  + `notifications.json5`) that the canonicalizer **merges** (sub-files sorted by name,
  arrays concatenated) into ONE canonical `assets/rules/<platform>.json` (#639); the merge fails the build
  loud on a duplicate rule id across sub-files (the canonicalize-time analog of the runtime #624/#633 rejects).
  `:core:pipeline:importMatchersRules` imports the canonical output into generated `assets/rules/*.json` — the
  app loader/tests/runtime are unchanged, still one file per platform (there are no committed `assets/rules/*.json`).
  See [02-rule-engine.md](02-rule-engine.md) + ADR-0009. It is **licensed
  Apache-2.0** (`matchers/LICENSE`, dual-licensed against the app's PolyForm Shield) so a fork needs no
  relicensing. The ruleset stays in-tree and is developed directly from the JSON5 source: the split to a
  separate repo was deferred on 2026-07-03, and #637 (create that repo) was closed as not planned on 2026-10-04.

## Compose tests

From `CLAUDE.md` Reactive UI rule 6 (moved by trim v4). A composable reads time from `rememberNow()` (ticking values)
or `LocalNowProvider.current` (a one-off read), both `:core:designsystem`. Compose tests live in `src/testDebug` (the
test host activity is a debug dependency), provide a clock they control, set `mainClock.autoAdvance = false`, move
the clock and call `mainClock.advanceTimeBy(2_000)`: one tick of 1,000 ms rounds to whole frames and can miss the
recomposition (see `:app`'s `ComposeSmokeTest`). Motion runs on the Compose frame clock
(`mainClock.advanceTimeBy`), wall time on `LocalNowProvider`, and a one-time effect persists its mark at start, never
at its end. `performScrollTo` animates, so on the frozen frame clock it never returns: switch `autoAdvance` on for the
scroll only (`RecapDayTapTest.row`), or keep the node in view (#1515's first run hung until the job timeout).

`rememberNow()` is a `produceState` loop over `LocalNowProvider.current` that re-reads the clock every `tickMs`
(default 1,000 ms); `val now by rememberNow()` and derive from it.
