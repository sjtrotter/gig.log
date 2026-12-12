# ADR-0001: Matcher / Classifier Rule Format for OTA Updates

**Status:** Accepted (Revised)
**Issue:** #87 (sub-RFC of Epic #192)
**Date:** 2026-04-28
**Revision:** v2 — DSL redesign after exhaustive review of all 31 matchers, 17 parsers, and
utility functions. Introduces 5-phase evaluation pipeline, named bindings, first-class
rejection, validation phase, parse sub-language, engine-owned TransformRegistry, and platform
envelope header with pipeline declarations.

---

> **Implementation status (2026-07-10, #241).** The **rule format / engine** half of this ADR
> is implemented and shipping; the **distribution** half is aspirational. #241 re-verified every
> claim below against the current compiler (`RuleCompiler` + its extracted sub-compilers
> `PredicateCompiler`/`ParseExpressionCompiler`/`EffectEntryCompiler`/`TransformRegistry`,
> post-#714 split) and corrected the DSL examples throughout this document to match — the
> compiler is the source of truth; this ADR describes it, never the reverse. Read the spec below
> with this table in mind:
>
> | Area | Status |
> |---|---|
> | Compiled rule format, 5-phase evaluation (bind → reject → require → parse → validate), reject/require predicates, parse sub-language, engine-owned `TransformRegistry`/`ValidateRegistry` | **Implemented** — see `RuleCompiler` / `Ruleset` / `JsonRuleInterpreter`, `docs/rules.schema.json` |
> | Named bindings (`bind:`) | **Implemented, but narrower than this ADR originally proposed** — bindings compile only for SCREEN rules and are consumable only from the `parse` phase (`from: "$name"`). `reject`/`require` predicates operate directly on the tree/node; there is no `on: "$name"` modifier or `bound: "$name"` predicate (never implemented — see the Predicate Vocabulary sections below) |
> | Platform header: flat `format_version` (integer) + `platform_id` (string) | **Implemented** — see `RulesetLoader`, every file under `matchers/rules/**` |
> | Platform header: nested `platform: { id, display_name, packages, pipelines }` envelope object, `engine_version` | **Not implemented** — the loader reads only the two flat fields above; no rule file declares `pipelines` |
> | JSON5 authoring → canonicalized JSON | **Implemented** (ADR-0009) — rules are authored as JSON5 under `matchers/rules/` (an included Gradle build) and canonicalized to JSON consumed by the app/tests; there is no runtime JSON5 parser (the in-app interpreter still only ever sees compiled JSON, per the Security Considerations section below) |
> | Signing / integrity verification before compile | **Future** — hard prerequisite for any remote source (#416) |
> | CDN / OTA delivery, dual-running, forkable sources | **Future/deferred** — the #192 matchers split; the ruleset is deliberately kept in-tree for now (2026-07-03 decision) and rules ship bundled in-APK (generated `assets/rules/*.json`) |
>
> The DSL↔schema discrepancies this revision fixed are tracked in #241 (closed by this edit).

## Context

Screen matchers, click classifiers, and notification classifiers are currently compiled into the
APK. Any DoorDash UI change that breaks a recognizer requires an app update, a Play Store review
cycle (up to 7 days for accessibility apps), and user action. During that window the dasher fleet
is blind — the offer evaluator stops scoring and the bubble HUD goes stale.

The goal is an OTA rule format that lets us push matcher and classifier fixes without a Play Store
release, while remaining:

- **Config, not code.** Pure declarative data — no embedded scripts, no `eval`, no dynamic class
  loading. The interpreter lives in the app; only data crosses the wire. This keeps us clearly on
  the right side of Google Play's dynamic code loading policy.
- **Human-writable.** Community members who are not Kotlin developers must be able to read and
  write rules. Common operations need human-friendly vocabulary, not raw AST JSON.
- **Fast on the hot path.** Accessibility events fire on every UI change. A JSON parse per event
  is unacceptable. Rules are compiled once at startup into lambda trees; the hot path is pure
  lambda invocation.
- **Auditable and signed.** The published rule file is signed with an Ed25519 developer key.
  Custom URLs are allowed (user sovereignty), but unsigned sources show a warning in the UI.
- **Platform-agnostic.** The interpreter is not DoorDash-specific. The rule file header declares
  what platform, packages, and pipelines it targets. A future `uber.driver` or
  `instacart.shopper` rule set uses the same interpreter with a different rule file — no app
  code changes.

---

## Decision

**Rule format:** JSON5 for human authoring; converted to canonical signed JSON for distribution.
YAML was considered and rejected: the Norway problem (boolean coercion of country codes),
indentation sensitivity, and multi-document footguns all make it dangerous for community PRs.
JSON5 gives us comments and trailing commas without those risks.

**Evaluation pipeline:** Every screen rule is evaluated in five phases:
**bind -> reject -> require -> parse -> validate**. Bind finds and names nodes for later
reference. Reject is the fail-fast path — any rejection fires and the rule returns null
immediately. Require is the positive-match gate. Parse extracts typed fields. Validate
(optional) checks assertions on parsed values to confirm the match — e.g., DeliverySummary
must parse out the pay breakdown before it can check whether the amounts sum correctly. If
validate fails, the rule can fall through to the next branch or next rule. This explicit
pipeline replaces the prior `guards`/`if` model to make fail-fast semantics first-class and
support bound-node rejection and value-based match confirmation.

**Match/parse split:** The DSL has two distinct sub-languages. The *match vocabulary*
(predicates, bindings, rejection, requirements) determines IF a rule fires. The *parse
vocabulary* (find, read, transform, each, navigate, join, coalesce) determines WHAT data is
extracted. Predicates appear in `reject`/`require`; parse primitives appear in `parse`. The
vocabularies are cleanly separated.

**TransformRegistry:** Transform functions are owned by the rule engine, not external utility
classes. The engine contains a closed, enumerated `TransformRegistry` mapping DSL names to
Kotlin implementations. Rule files reference transforms by name; the registry is the
single source of truth for what's available. New transforms require an app update. This
makes the engine self-contained, its vocabulary discoverable, and prevents rule files from
invoking arbitrary code.

**Interpreter:** Compile-once approach. At startup (or when new rules are fetched), the JSON is
parsed once into an AST, then compiled into lambda trees stored in memory. Every hot-path
invocation is a pure lambda call — no parsing, no reflection.

**Dual-running during development:** While the Kotlin matchers/classifiers coexist with the
interpreter, debug builds run both and log any disagreement.

**Parsers in the DSL:** Every parser is fully expressible in the DSL. There are no native
fallbacks — any fix must be shippable OTA without a Play Store release.

---

## Rule File Structure

> **Not implemented (see the status table above).** The nested `platform: {...}` envelope and
> `engine_version` below are the *original v2 proposal* — kept here as design rationale for a
> future distribution format. What ships today is flatter: `format_version` (integer) and
> `platform_id` (string) as top-level scalar fields, read by `RulesetLoader`. There is no
> `engine_version`, no nested `platform` object, and no `pipelines` declaration anywhere in a
> shipping rule file (`matchers/rules/**/*.json5`) or in the loader.

```json5
// rules.doordash.json5 — human-authored source (PROPOSED future distribution format —
// not what matchers/rules/doordash/_manifest.json5 looks like today; see the note above)
// Tooled to produce rules.doordash.json (canonical JSON) for distribution
{
  format_version: 2,           // integer; bumped on breaking DSL changes
  engine_version: "1.0.0",    // minimum TransformRegistry version required

  // Platform envelope — declares what this rule set targets and what it consumes
  platform: {
    id: "doordash.driver",
    display_name: "DoorDash Driver",
    packages: ["com.doordash.driverapp"],
    pipelines: {
      screen:       { input: "UiNode" },
      click:        { input: "UiNode" },
      notification: { input: "RawNotificationData" },
    },
  },

  screens: [ /* ScreenRule[] */ ],
  clicks:  [ /* ClickRule[]  */ ],
  notifications: [ /* NotificationRule[] */ ],
}
```

The **platform envelope** replaces the per-rule `platform_id` field. One rule file = one
platform. The interpreter loads one rule file per configured platform.

`packages` tells the accessibility service which Android package names to filter events from.

`pipelines` declares the data contract between the rule set and the app — which pipeline
types this rule set provides rules for, and what data model it expects to receive for each.
The app owns all wiring (event sources, permissions, pipeline construction); the rule file
just states what it needs. A future `uber.driver` rule set might declare only `screen` and
`click` (no notification listener). A future version could add a
`location: { input: "GpsEvent" }` pipeline — the interpreter doesn't change, only the rule
file. The app validates that it can satisfy every declared pipeline before loading the rules;
unsatisfied pipelines cause a graceful fallback to bundled defaults.

`engine_version` is a semver string. The app's `TransformRegistry` exposes its own version.
If the rule file's `engine_version` exceeds the registry's version, the file is rejected and
bundled defaults are used.

---

## Evaluation Pipeline

Every screen rule is evaluated in five phases. If any phase fails, evaluation stops and the
next rule (or next branch within a multi-branch rule) is tried.

```
                      +-----------+
                      |   bind    |  Find nodes, assign $names.
                      |           |  Mandatory binds that miss → skip rule.
                      +-----+-----+
                            |
                      +-----v-----+
                      |  reject   |  Fail-fast negative checks.
                      |           |  ANY rejection fires → skip rule.
                      +-----+-----+
                            |
                      +-----v-----+
                      |  require  |  Positive match conditions.
                      |           |  ALL must pass → rule matches.
                      +-----+-----+
                            |
                      +-----v-----+
                      |   parse   |  Extract typed fields.
                      +-----+-----+
                            |
                      +-----v-----+
                      | validate  |  (Optional) Assert conditions on
                      |           |  parsed values. Fail → next branch
                      |           |  or next rule.
                      +-----+-----+
                            |
                         output
```

**Why this order:**

- **bind before reject** — historical/structural ordering, not a data dependency: `reject`/
  `require` predicates operate directly on the tree/node and can NEVER reference a `$name`
  binding (there is no `on: "$name"`/`bound: "$name"` modifier — never implemented, see Bind
  semantics below and the status table at the top of this document); a rule that needs to
  reject on the same node a binding found re-anchors independently with its own `hasIdSuffix`
  (e.g. PickupNavigationMatcher re-matches `bottom_sheet_task_title` in its own `reject` entry).
  Bindings are consumed only later, in `parse` (`from: "$name"`) — so the true reason bind
  precedes reject/require is simply that it's phase 1 of a fixed pipeline order, not that a
  later phase depends on its output.
- **reject before require** — fail-fast. If the tree contains a disqualifying signal
  ("Return to dash", "Earnings Mode Switcher"), we skip immediately without evaluating the
  (often more expensive) positive match conditions.
- **parse after require** — field extraction only runs on confirmed matches.
- **validate after parse** — computed value checks need parsed field values. DeliverySummary
  must parse out `doorDashPay`, `customerTips`, and `totalPay` before it can check whether
  the breakdown sums correctly. If validate fails, the match is "undone" — try the next branch
  or next rule.

---

## Screen Rules

A screen rule identifies which `Screen` enum value a given `UiNode` tree represents. Rules
are evaluated in ascending `priority` order; the first match wins.

### Shape: single-target

```json5
{
  id: "doordash.screen.pickup_navigation",
  priority: 10,
  overrideable: true,
  // No explicit "target"/"intent" field — the match name is derived from the rule id
  // by stripping the platform + rule-type prefix (RuleCompiler.deriveTargetFromId):
  // "doordash.screen.pickup_navigation" -> "pickup_navigation". Set an explicit
  // "intent" (see Shape: multi-branch below) only when a rule's branches must produce
  // DIFFERENT names than the one the shared rule id derives.

  // Phase 1: bind — find nodes and name them for the parse phase (see Bind semantics
  // below — bind is SCREEN-rule-only, and reject/require cannot reference a binding)
  bind: {
    taskTitle: { find: { hasIdSuffix: "bottom_sheet_task_title" } },
    arriveBy:  { find: { hasIdSuffix: "arrive_by_text" }, optional: true },
  },

  // Phase 2: reject — fail-fast negative checks (any fires → skip rule). Reject/require
  // predicates always run over the WHOLE tree — there is no bound-node modifier (see
  // Reject entries below); re-anchor to the same node with hasIdSuffix instead.
  reject: [
    { exists: { all: [{ hasIdSuffix: "bottom_sheet_task_title" }, { hasTextContaining: "Deliver to" }] } },
    { exists: { all: [{ hasIdSuffix: "arrive_by_text" }, { hasTextContaining: "Deliver by" }] } },
  ],

  // Phase 3: require — positive match conditions (all must pass)
  require: { exists: { hasIdSuffix: "bottom_sheet_task_title" } },

  // Phase 4: parse — extract fields
  parse: { /* see Parse Sub-Language section */ },

  // Phase 5: validate — (optional) assert conditions on parsed values
  // validate: [ { assert: "...", field: "...", onFail: "skip" } ],
}
```

**Bind semantics:** Each bind entry runs `findNode` on the tree using the given predicate.
By default bindings are mandatory — if the node is not found, the rule does not match
(skipped before reject even runs). Add `optional: true` for nodes that may or may not exist;
optional bindings resolve to null. `bind` compiles only for **SCREEN** rules, and bound names
are referenced as `$name` **only in the `parse` phase** (`from: "$name"` — see Parse
Sub-Language below). `reject`/`require` predicates operate directly over the tree/node and
cannot reference a binding by name — there is no `on`/`bound` modifier (see the next two
sections).

### Shape: multi-branch

For matchers that can return one of several screens based on tree content, use `branches`.
Each branch has its own reject/require/parse/validate. The first branch whose full pipeline
succeeds (including validate) wins. A branch's name still derives from the RULE's id by
default (branches don't have their own id) — set an explicit `intent` per branch when the
branches represent genuinely different outputs, or every branch would otherwise produce the
same derived name:

```json5
{
  id: "doordash.screen.offer",
  priority: 20,
  overrideable: true,
  branches: [
    {
      intent: "offer_popup_confirm_decline",
      require: { exists: { hasTextContaining: "sure you want to decline" } },
    },
    {
      intent: "offer_popup",
      reject: [
        { exists: { hasIdSuffix: "progress_bar" } },
      ],
      require: { all: [
        { exists: { hasText: "Decline" } },
        { exists: { any: [{ hasText: "Accept" }, { hasText: "Add to route" }] } },
      ]},
      parse: { /* ... */ },
    },
  ],
}
```

Rule-level `bind` is shared across all branches. Branch-level `bind` is scoped to that branch.

### Reject entries

A reject entry is always a **tree-level predicate** — it searches the entire tree; there is
no bound-node form.
`{ exists: { hasText: "Return to dash" } }` — "if any node has this text, reject."
`{ allTextContains: "looking for offers" }` — "if joined text contains this, reject."

Reject entries are OR — if **any** entry fires, the rule is rejected. Each entry can use the
full predicate vocabulary including `all`/`any`/`not` combinators for complex conditions.

### Anchoring a check to a specific node

There is no `on: "$name"` modifier and no `bound: "$name"` predicate in `reject`/`require` —
a proposal from the original v2 design that was never implemented (bindings only reach the
`parse` phase; see Bind semantics above). To require or reject on a *specific* node's content
(not just "this text appears somewhere"), combine `exists`/`all` to re-anchor by id, exactly
as if the node were bound:

```json5
// DropoffNavigationMatcher: REQUIRE that task title says "Deliver to"
// (the inverse of PickupNavigationMatcher's reject)
require: { any: [
  { exists: { all: [{ hasIdSuffix: "bottom_sheet_task_title" }, { hasTextContaining: "Deliver to" }] } },
  { all: [
    { exists: { all: [{ hasIdSuffix: "bottom_sheet_task_title" }, { hasTextContaining: "Heading to" }] } },
    { exists: { all: [{ hasIdSuffix: "arrive_by_text" }, { hasTextContaining: "Deliver by" }] } },
  ]},
]},
```

In `reject`, this pattern fires a NEGATIVE check (if true → skip). In `require`, the same
pattern is a POSITIVE check (must be true to match). See `matchers/rules/doordash/dropoff.json5`
(`doordash.screen.dropoff_navigation`) for the shipping version of this exact rule.

---

## Predicate Vocabulary — Tree-Level

These predicates operate on the full `UiNode` tree. Used in `reject` and `require` (there is
no bound-node scoping — see Anchoring a check to a specific node above).

| Predicate                           | Meaning                                               | Kotlin equivalent                                 |
|-------------------------------------|-------------------------------------------------------|---------------------------------------------------|
| `{ exists: <nodePred> }`            | Some node in tree satisfies predicate                 | `tree.findNode { ... } != null`                   |
| `{ notExists: <nodePred> }`         | No node in tree satisfies predicate                   | `tree.findNode { ... } == null`                   |
| `{ allTextContains: "s" }`          | Joined lowercase text contains `s` (case-insensitive) | `tree.allTextLowerJoined.contains(s.lowercase())` |
| `{ allTextContainsAll: ["a","b"] }` | All strings present in joined text                    | AND of `allTextContains`                          |
| `{ allTextContainsAny: ["a","b"] }` | Any string present in joined text                     | OR of `allTextContains`                           |
| `{ all: [ pred, ... ] }`            | All child predicates must pass                        | logical AND                                       |
| `{ any: [ pred, ... ] }`            | At least one child predicate must pass                | logical OR                                        |
| `{ not: pred }`                     | Negate                                                | logical NOT                                       |

There is no `{ bound: "$name" }` predicate — bindings are consumed only by the `parse` phase
(see Bind semantics above); a tree/node predicate has no way to test binding resolution.

---

## Predicate Vocabulary — Node-Level

These predicates operate on a single `UiNode`. Used inside `exists`/`notExists`, or combined
with `all`/`any`/`not` at the node level. Every predicate object carries exactly one key.

> **Regex pattern language (ADR-0010 / #1053).** Every `…MatchesRegex` predicate, every parse
> `find`/`regex` pattern, every `redact` `match`, and `nextSiblingMatchingRegex`'s argument compile
> through the one `RegexSafety.compileRegex` seam onto **RE2J**, a non-backtracking engine — so an
> accepted pattern's match time is linear in `input × pattern` by construction. The cost is
> **RE2 syntax**: no lookaround (`(?!…)`, `(?=…)`, `(?<…)`), no backreferences, no possessive or
> atomic groups. Everything the rulesets use is supported — character classes, `\d\s\w\S`, `\b`,
> `\p{L}`, lazy quantifiers, `(?:…)`, numbered capture groups, anchors.
>
> `\d`, `\D`, `\s`, `\S`, `\w` and `\W` are **translated at compile toward Android's Unicode
> classes** (`\d` → `\p{Nd}`, `\s` → `[\s\p{Z}\x{0B}\x{85}]`, `\w` → `[\p{L}\p{M}\p{N}\p{Pc}]`, …),
> so they keep roughly the meaning Android's ICU-backed engine always gave them — write them as you
> always have. An **approximation, not parity**: RE2J and ART's ICU ship different Unicode table
> versions, and the residual differences are listed in ADR-0010. `$` is end-of-**text** (it does not
> match before a trailing newline), `\b` is ASCII-only (no Unicode form to translate it to), and case
> folding is *simple* where ICU's is *full*. `\S`/`\W` **inside** a character class are rejected: a
> negated union is not a class member.
>
> Patterns are case-**insensitive** and bounded at LOAD — 200 chars (`MAX_REGEX_LENGTH`, #418), no
> single repeat bound over `MAX_REPEAT` = 200, at most `MAX_GROUP_DEPTH` = 16 nested groups, no
> `\Q…\E` quoting, no leading-zero repeat bounds (`a{0201}`, which RE2 reads as literal text), and
> — the real bound — the **compiled program** at most `MAX_PROGRAM_SIZE` = 1 000 instructions,
> measured after compiling (the corpus maximum is 240). That bound is about match-time stack DEPTH,
> not compile cost: `^((.?){100}){40}$` is seventeen characters and 16 084 instructions, and matching
> a five-character input with it overflows the stack on threads up to 1 MiB. Depth grows with
> **nullable nesting**, not with instruction count alone, so the cap bounds exposure rather than
> proving safety — a pattern inside it that still cannot be evaluated is caught at the match
> (recognition: no match; a parse field: null; redaction: the whole node masked). A separate pre-compile
> estimate keeps compilation itself affordable, approximately. Anything over-long, over-sized, too
> deep, or unsupported fails the rule LOAD loudly — and the whole FILE is rejected, per the repo's
> existing policy for resource limits.

| Predicate                                | Meaning                                                                  | Kotlin equivalent                   |
|------------------------------------------|--------------------------------------------------------------------------|-------------------------------------|
| `{ hasIdSuffix: "s" }`                   | `viewIdResourceName` ends with `s`, case-insensitive (Android fully-qualifies IDs with package) | `.endsWith(s, ignoreCase=true)`     |
| `{ hasIdExact: "s" }`                    | Full `viewIdResourceName` equals `s` (rare — includes package prefix)    | `== "s"`                            |
| `{ hasIdContaining: "s" }`               | `viewIdResourceName` contains `s`                                        | `.contains("s")`                    |
| `{ hasNoId: true }`                      | `viewIdResourceName` is null or blank (`false` inverts: node HAS an id)  | `isNullOrBlank() == want`           |
| `{ hasText: "s" }`                       | `text` equals `s` **(case-insensitive)**                                 | `.equals("s", ignoreCase=true)`     |
| `{ hasTextCaseSensitive: "s" }`          | `text` exactly equals `s`                                                | `== "s"`                            |
| `{ hasTextContaining: "s" }`             | `text` contains `s` (case-insensitive)                                   | `.contains("s", ignoreCase=true)`   |
| `{ hasTextStartsWith: "s" }`             | `text` starts with `s` (case-insensitive)                                | `.startsWith("s", ignoreCase=true)` |
| `{ hasAnyTextMatchesRegex: "p" }`       | ANY text node in the subtree contains a match of `p` (bounded RE2, same seam as `hasTextMatchesRegex`) (#1114) | `allText.any { BoundedRegex(p).containsMatchIn(it) }` |
| `{ hasAnyTextStartsWith: "s" }`          | ANY text node in the subtree (self + descendants' text/contentDescription) starts with `s` (case-insensitive) — the prefix form of `hasAnyText` (#1114) | `allText.any { it.startsWith("s", ignoreCase=true) }` |
| `{ hasTextMatchesRegex: "p" }`           | `text` matches regex pattern `p` (bounded — max 200 chars, #418)         | `BoundedRegex(p).containsMatchIn(text)` |
| `{ hasPrecedingSiblingText: "s" }`       | The node's IMMEDIATELY PRECEDING sibling's `text` equals `s` (case-insensitive) — the label→value predicate for id-less `<label><value>` pairs (#860); resolved by referential identity, so a structural twin can't shift the index | `node.parent.children[idx-1].text.equals(s, ignoreCase=true)` |
| `{ hasFollowingSiblingTextMatchesRegex: "p" }` | The node's IMMEDIATELY FOLLOWING sibling's `text` matches `p` (case-insensitive, bounded like `hasTextMatchesRegex`) — the mirror of the above for a block whose PII value comes FIRST: an id-less address line 1 (street line **or** venue name) anchored on the stable city/ST/ZIP line beneath it (#886); same referential-identity walk | `BoundedRegex(p).containsMatchIn(node.parent.children[idx+1].text)` |
| `{ hasAnyText: "s" }`                    | Some text anywhere in this subtree (node or any descendant's text/contentDescription) equals `s` (case-insensitive) — for buttons whose visible label lives in a nested child | `node.allText.any { it.equals(s, ignoreCase=true) }` |
| `{ hasDesc: "s" }`                       | `contentDescription` equals `s` (case-insensitive)                       | `.equals("s", ignoreCase=true)`     |
| `{ hasDescContaining: "s" }`             | `contentDescription` contains `s` (case-insensitive)                     | `.contains("s", ignoreCase=true)`   |
| `{ hasStateDescription: "s" }`           | `stateDescription` equals `s` (case-insensitive)                         | `.equals("s", ignoreCase=true)`     |
| `{ hasStateDescriptionContaining: "s" }` | `stateDescription` contains `s` (case-insensitive)                       | `.contains("s", ignoreCase=true)`   |
| `{ hasClassName: "s" }`                  | `className` exactly equals `s`                                           | `== "s"`                            |
| `{ hasClassNameEndsWith: "s" }`          | `className` ends with `s` (case-insensitive)                             | `.endsWith("s", ignoreCase=true)`   |
| `{ isClickable: true }`                  | node's clickable state equals the given boolean (`false` matches NON-clickable nodes) | `node.isClickable == want`          |
| `{ isEnabled: true }`                    | node's enabled state equals the given boolean                            | `node.isEnabled == want`            |
| `{ isChecked: true }`                    | node's checked state equals the given boolean                            | `(node.isChecked != 0) == want`     |
| `{ hasChildren: true }`                  | node has children iff the given boolean (`false` matches childless nodes)| `node.children.isNotEmpty() == want`|
| `{ isLeaf: true }`                       | node has no children iff the given boolean                               | `node.children.isEmpty() == want`   |
| `{ hasPaneTitle: "s" }` | `paneTitle` equals `s` (case-insensitive) — the named scope an id-less sheet/dialog carries (#1147) | `.equals("s", ignoreCase=true)` |
| `{ hasPaneTitleContaining: "s" }` | `paneTitle` contains `s` (case-insensitive) (#1147) | `.contains("s", ignoreCase=true)` |
| `{ hasRoleDescription: "s" }` | `roleDescription` (the AndroidX role extra, e.g. "Button") equals `s` (case-insensitive) (#1147) | `.equals("s", ignoreCase=true)` |
| `{ hasClickActionLabel: "s" }` | the label on the node's `ACTION_CLICK` action equals `s` (case-insensitive) (#1147); also a LABEL on both sides of the bind/fire label horizon, so a text-less control bound by it has a provable fingerprint | `.equals("s", ignoreCase=true)` |
| `{ hasClickActionLabelContaining: "s" }` | the `ACTION_CLICK` label contains `s` (case-insensitive) (#1147) | `.contains("s", ignoreCase=true)` |
| `{ hasHintText: "s" }` | `hintText` equals `s` (case-insensitive) (#1147) | `.equals("s", ignoreCase=true)` |
| `{ hasHintTextContaining: "s" }` | `hintText` contains `s` (case-insensitive) (#1147) | `.contains("s", ignoreCase=true)` |
| `{ isVisibleToUser: true }` | node's `isVisibleToUser` equals the given boolean (#1147) | `node.isVisibleToUser == want` |
| `{ isSelected: true }` | node's selected state equals the given boolean (#1147) | `node.isSelected == want` |
| `{ isCheckable: true }` | node's checkable state equals the given boolean (#1147) | `node.isCheckable == want` |
| `{ isHeading: true }` | node's heading flag equals the given boolean (#1147) | `node.isHeading == want` |
| `{ isScreenReaderFocusable: false }` | node's screen-reader-focusable flag equals the given boolean; a Compose control's label merged into its clickable row is false (#1730) | `node.isScreenReaderFocusable == want` |
| `{ hasClickAction: true }` | node advertises `ACTION_CLICK` iff the given boolean — Compose controls often do without `isClickable` (#1149/#1147) | `node.hasClickAction == want` |
| `{ isEditable: true }` | node's editable flag equals the given boolean: a text input, including a Compose field with a generic class (#1228) | `node.isEditable == want` |
| `{ all: [ nodePred, ... ] }`             | All node predicates must pass                                            | logical AND within a node           |
| `{ any: [ nodePred, ... ] }`             | At least one node predicate must pass                                    | logical OR within a node            |
| `{ not: nodePred }`                      | Negate a node predicate                                                  | logical NOT within a node           |

All thirteen boolean predicates (`hasNoId`/`isClickable`/`isEnabled`/`isChecked`/`hasChildren`/
`isLeaf`/`isVisibleToUser`/`isSelected`/`isCheckable`/`isHeading`/`isScreenReaderFocusable`/`hasClickAction`/`isEditable`) require an
explicit, UNQUOTED JSON boolean value — `{ isClickable }` with no value is invalid JSON, and
`"true"`, `null` or a number is a compile error (#1147 review X3). The value is honored both ways
(`false` is a meaningful, different assertion from omitting the predicate), never silently coerced
to `true`. Likewise every string predicate accepts ONLY a JSON string — `null`, a number or a
boolean is a compile error, never coerced to `"null"`/`"123"`.

The #1147 fields (`paneTitle`, `roleDescription`, `clickActionLabel`, `hintText`, the flags) are
NOT in `allText`, so the subtree `hasAnyText*` predicates never see them. Their flags default to
the dominant value on deserialization (`isVisibleToUser` true, the rest false), so a pre-#1147
fixture is indistinguishable from an observed node — a rule adopting one needs post-#1147 corpus.

The table covers every captured `UiNode` field a rule may anchor on. Captured fields that are
deliberately NOT addressable — `uniqueId` (execution evidence, unverified), `tooltipText`,
`errorText`, the live region and the collection row/column indices (reorder-unstable identity) —
are listed in `docs/architecture/01-sensor-pipelines.md`; naming one is an unknown-key reject.

---

## Parse Sub-Language

The parse block extracts typed fields from a matched tree. It has its own vocabulary, distinct
from the match predicates. The match sub-language answers "does this rule fire?"; the parse
sub-language answers "what data do we extract?"

### Design principles

1. **Matchers as the first validation line.** The `require` predicate should encode as many
   screen invariants as possible. A parser only runs when the matcher has already confirmed the
   screen is structurally correct.

2. **Structural sources over positional where possible.** `find` by ID is more robust than
   `textAfterLabel` when a reliable `viewIdResourceName` exists. Use `textAfterLabel` only
   when no viewId is available and the label-value adjacency is a design invariant of the
   target platform's screen (e.g., DoorDash always renders "This dash" immediately before its
   dollar amount).

3. **The engine owns all computation.** Parse fields specify WHAT to find and HOW to transform
   it, but all actual computation is dispatched through the TransformRegistry. Rule files
   cannot define new functions.

### Field extraction primitives

Each field in the `parse` block is an extraction expression built from these primitives:

| Primitive         | Purpose                                        | Example                                                        |
|-------------------|------------------------------------------------|----------------------------------------------------------------|
| `find`            | Locate a node by predicate                     | `{ find: { hasIdSuffix: "store_name" } }`                               |
| `findAll`         | Locate all matching nodes                      | `{ findAll: { hasTextStartsWith: "Pickup for " } }`            |
| `read`            | Read a field from the found node               | `read: "text"` / `read: "contentDescription"`                  |
| `transform`       | Apply named function(s) from TransformRegistry | `transform: "parseCurrency"` / `transform: ["trim", "sha256"]` |
| `textAfterLabel`  | Positional lookup in `allText` DFS list        | `{ textAfterLabel: "This dash", offset: 1 }`                   |
| `navigate`        | Tree-walk from current node                    | `navigate: "sibling(1)"` / `navigate: "ancestor(2)"`           |
| `each`            | Iterate and extract structured objects         | See collection extraction below                                |
| `join`            | Concatenate multiple sources                   | `{ join: [src, src], separator: ", " }`                        |
| `coalesce`        | First non-null of multiple sources             | `{ coalesce: [src1, src2] }`                                   |
| `presence`        | Boolean: does a tree predicate pass?           | `{ presence: { exists: { hasText: "..." } } }`                 |
| `conditionalEnum` | First-matching enum value                      | `{ conditionalEnum: [{ if: <pred>, then: "VALUE" }] }`         |
| `fallback`        | Default value when result is null              | `fallback: "unknown"`                                          |
| `rejectIf`        | Null out if found node matches predicate       | `rejectIf: { hasTextContaining: "instructions" }`              |

### Simple field extraction

```json5
// Find node by ID suffix, read its text, apply transform
storeName: {
find: {hasIdSuffix: "store_name"},
read: "text",
}

// Find node by ID, read text, transform to typed value
deadline: {
find: { hasIdSuffix: "deadline_text"},
read: "text",
transform: "parseDeadline",
}

// Hash PII
customerNameHash: {
find: { hasIdSuffix: "customer_name"},
read: "text",
transform: "sha256",
}

// allText positional lookup — label immediately precedes value in DFS order
dashEarnings: {
textAfterLabel: "This dash",
offset: 1,
transform: "parseCurrency",
}

// Parse leading integer from "4 items" text
itemCount: {
find: {hasIdSuffix: "items_title_v2"},
read: "text",
transform: "parseLeadingInt",
}
```

### Navigate primitive

Navigate walks the tree from a found node. Every form is a single **string** — including
`findChild`/`findDescendant`, which take their id-suffix argument inside the string, not as a
nested predicate object:

| Expression                        | Meaning                                                      |
|-----------------------------------|--------------------------------------------------------------|
| `"parent"`                        | `node.parent`                                                |
| `"ancestor(N)"`                   | `node.ancestor(N)` — walk N levels up                        |
| `"sibling(N)"`                    | `node.sibling(N)` — sibling at offset N in parent's children |
| `"findChild(s)"`                  | First direct child whose id ends with `s`                    |
| `"findDescendant(s)"`             | First descendant whose id ends with `s`                      |
| `"nextSiblingMatchingRegex(p[, n])"` | First FOLLOWING sibling whose own text full-matches `p` (#1029). Identity-based walk; optional cap `n` (default/max 8) bounds the scan to the row's own width — an uncapped scan on a row missing its value returns the NEXT row's; pattern compiled through `RegexSafety` at load (RE2 syntax, ADR-0010) |

```json5
// WaitingForOfferParser: find button, then read its child's text
waitTime: {
find: {hasIdSuffix: "wait_time_button"},
navigate: "findChild(textView_prism_button_title)",
read: "text",
transform: {
replace: { pattern: "est. ", replacement: "" } },
}

// TimelineViewParser: each task node's deadline is the next sibling
deadline: {
navigate: "sibling(1)",
read: "text",
transform: [{extractBefore: " \u2022 "}, "parseDeadline"],
}
```

### Coalesce (layout variant fallbacks)

Screens with multiple layout variants use `coalesce` to try sources in order, taking the
first non-null result. A top-level `transform` directly on `coalesce` is rejected at compile
time (a PII transform there would silently drop instead of running, leaking a raw value) —
put the transform inside each branch instead:

```json5
// WaitingForOffer: new layout uses label/value pair; legacy uses button child
waitTimeEstimate: {
coalesce: [
// New layout — "Zone offer wait" label is immediately before the estimate in allText
{textAfterLabel: "Zone offer wait", offset: 1},
// Legacy — button with child text node
{
find: {hasIdSuffix: "wait_time_button"},
navigate: "findChild(textView_prism_button_title)",
read: "text",
transform: {
replace: { pattern: "est. ", replacement: "" } },
},
],
}
```

### Join (address construction)

`join` is an **array of parse expressions** whose stringified results are concatenated —
`separator`/`skipNulls` sit as sibling keys, not nested inside a `parts` object:

```json5
address: {
join: [
{ find: { hasIdSuffix: "store_address_line1" }, read: "text" },
{ find: { hasIdSuffix: "store_address_line2" }, read: "text" },
],
separator: ", ",
skipNulls: true,
transform: "sha256",
}
```

### Presence and conditionalEnum (boolean and enum fields)

```json5
// Boolean: is a specific node present?
hasRedCard: {
  presence: { exists: { all: [{ hasIdSuffix: "tag" }, { hasTextContaining: "Red Card" }] } },
}

// Enum: first matching condition determines value
dashType: {
  conditionalEnum: [
    { if: { exists: { hasDesc: "Time mode off" } }, then: "PER_OFFER" },
    { else: "TIME" },
  ],
}

// Status from button text
status: {
  conditionalEnum: [
    { if: { exists: { all: [{ hasIdSuffix: "primary_action_button" }, { hasTextContaining: "Confirm" }] } }, then: "CONFIRMING" },
    { if: { exists: { all: [{ hasIdSuffix: "primary_action_button" }, { hasTextContaining: "Continue" }] } }, then: "CONTINUING" },
    { else: "UNKNOWN" },
  ],
}
```

### RejectIf (conditional field nulling)

```json5
// PickupArrivalParser: instructions_title is sometimes "Parking instructions" — reject those
storeName: {
  find: { hasIdSuffix: "instructions_title" },
  read: "text",
  rejectIf: { any: [{ hasTextContaining: "instructions" }, { hasTextContaining: "notes" }] },
}
```

### Collection extraction with `each`

`each` takes the ITERATION predicate directly — not wrapped in a `findAll` key — and iterates
over all tree nodes matching it, extracting one structured object per matched node. The
result is a typed list. Capped at 50 matches (#590 DoS bound).

`scope` is a **string**, `"ancestor(N)"` — not a nested object — and optionally walks up from
the matched node to a container. Sources in the `extract` block then search within that
container, not the whole tree.

```json5
// OfferParser: each display_name node is inside a per-order card 2 levels up
orders: {
  each: { hasIdSuffix: "display_name" },
  scope: "ancestor(2)",
  exclude: { any: [{ hasText: "Customer dropoff" }, { hasText: "Business handoff" }] },
  extract: {
    storeName: { read: "text" },
    orderType: {
      conditionalEnum: [
        { if: { exists: { all: [{ hasIdSuffix: "work_unit_type" }, { hasTextContaining: "Shop" }] } }, then: "SHOP_FOR_ITEMS" },
        { else: "PICKUP" },
      ],
    },
    itemCount: {
      find: { hasIdSuffix: "display_name_secondary" },
      read: "text",
      transform: "parseItemCount",
      fallback: 1,
    },
    hasRedCard: {
      presence: { exists: { all: [{ hasIdSuffix: "tag" }, { hasTextContaining: "Red Card" }] } },
    },
  },
}
```

```json5
// TimelineViewParser: task chain extraction
tasks: {
  each: { any: [
    { hasTextStartsWith: "Pickup for " },
    { hasTextStartsWith: "Deliver to " },
    { hasTextStartsWith: "Pickup from " },
  ]},
  extract: {
    // No "extractMatchingPrefix" transform exists — derive the enum with conditionalEnum
    // instead, the same pattern "orderType" uses above.
    taskType: {
      conditionalEnum: [
        { if: { allTextContains: "pickup for" }, then: "PICKUP" },
        { if: { allTextContains: "pickup from" }, then: "PICKUP" },
        { else: "DROPOFF" },
      ],
    },
    nameHash: {
      read: "text",
      transform: [{ stripPrefixes: ["Pickup for ", "Deliver to ", "Pickup from "] }, "trim", "sha256"],
    },
    deadline: {
      navigate: "sibling(1)",
      read: "text",
      transform: [{ extractBefore: " \u2022 " }, "parseDeadline"],
    },
    storeHint: {
      navigate: "sibling(1)",
      read: "text",
      transform: { extractAfter: " \u2022 " },
    },
    isCurrent: {
      presence: { exists: { hasText: "Current task" } },
    },
  },
}
```

```json5
// RatingsViewParser: pair-walking — find all title nodes, each paired with its next sibling
metrics: {
  each: { hasIdSuffix: "textView_title" },
  extract: {
    label: { read: "text" },
    value: {
      navigate: "sibling(1)",
      read: "text",
      // Only read if the sibling is actually a description node (skip section headers)
      rejectIf: { not: { hasIdSuffix: "textView_description" } },
    },
  },
}
```

### Regex group extraction

```json5
// PickupShoppingParser: extract item count from "To shop (N)" tab label
itemCount: {
  find: { hasTextMatchesRegex: "To shop \\(\\d+\\)" },
  read: "text",
  transform: { regex: "To shop \\((\\d+)\\)", group: 1, then: "toInt" },
}
```

### Bound-node references in parse

Parse fields can reference nodes from the `bind` phase via `$name`:

```json5
{
  bind: {
    taskTitle: { find: { hasIdSuffix: "bottom_sheet_task_title" } },
  },
  parse: {
    fields: {
      storeName: {
        from: "$taskTitle",
        read: "text",
        transform: { stripPrefix: "Pick up from " },
      },
    },
  },
}
```

---

## Validate (Phase 5)

`validate` is an optional top-level block that runs **after parse**. It checks assertions on
parsed field values — confirming that the extracted data is consistent before the rule commits
to its result. Validate needs parsed values to work with, which is why it comes after parse
rather than before.

If an assertion fails, the behavior depends on `onFail` (only two values exist — there is no
`"simple"`):

- `"skip"` (default) — try the next candidate. In a multi-branch rule, this means the next
  branch; if no branches remain (or the rule is single-target), it means the next rule. The
  engine knows the context — rule authors just say "skip."
- `"dropParsed"` — accept the match (the rule still identifies the screen) but discard the
  parsed fields, so the emitted observation carries no field data. Use when the screen
  identity is certain but the parsed data failed its consistency check.

Each branch in a multi-branch rule can have its own `validate`. If branch 1's validate fails,
branch 2 gets its turn with its own parse and validate.

Assertion arguments are **flat keys at the entry level** — there is no nested `args: {...}`
wrapper, and each assertion has its own fixed key names (`sumApproxEquals` takes
`fields`/`target`; `fieldsLe`/`fieldsGe` take `field`/`le`/`ge` — see the Validate assertion
catalog below):

```json5
// DashSummaryParser: dash total must not exceed weekly total (data quality gate)
{
  // id/priority omitted for brevity — see Representative Examples for full rules
  require: { /* ... */ },
  parse: {
    fields: {
      totalEarnings:  { /* ... */ },
      weeklyEarnings: { /* ... */ },
    },
  },
  validate: [
    {
      assert: "fieldsLe",
      field: "totalEarnings",
      le: "weeklyEarnings",
      onFail: "dropParsed",
    },
  ],
}

// DeliverySummary EXPANDED: pay breakdown must sum to headline total.
// If validate fails, the screen may not be fully loaded — try COLLAPSED branch.
{
  branches: [
    {
      intent: "delivery_summary_expanded",
      require: { all: [
        { exists: { hasIdSuffix: "final_value" } },
        { allTextContainsAll: ["doordash pay", "customer tips"] },
      ]},
      parse: {
        fields: {
          totalPay:    { find: { hasIdSuffix: "final_value" }, read: "text", transform: "parseCurrency" },
          doorDashPay: { textAfterLabel: "DoorDash pay", offset: 1, transform: "parseCurrency" },
          customerTips:{ textAfterLabel: "Customer tips", offset: 1, transform: "parseCurrency" },
        },
      },
      validate: [
        {
          assert: "sumApproxEquals",
          fields: ["doorDashPay", "customerTips"],
          target: "totalPay",
          tolerance: 0.02,
          onFail: "skip",
        },
      ],
    },
    {
      intent: "delivery_summary_collapsed",
      require: { all: [
        { exists: { hasIdSuffix: "final_value" } },
        { not: { allTextContains: "doordash pay" } },
      ]},
      parse: {
        fields: {
          totalPay: { find: { hasIdSuffix: "final_value" }, read: "text", transform: "parseCurrency" },
        },
      },
      // no validate — COLLAPSED has no breakdown to check
    },
  ],
}
```

Validate assertion functions are registered in their own closed, engine-owned `ValidateRegistry`
(a sibling of `TransformRegistry` — they dispatch independently and share no state). They are a
closed, auditable set — new assertions require an app update.

---

## TransformRegistry

The engine owns all computation. Transform functions are registered in a
`TransformRegistry` singleton, not scattered across utility classes or parser-private methods.
This makes the engine self-contained and the vocabulary discoverable.

### Design principles

1. **Closed set.** Rule files can only invoke registered transforms. Unknown names fail at
   compile time with `RuleCompileException`.
2. **Versioned (not yet implemented — see the status table above).** The original design calls
   for the registry to expose a version string and rule files to declare `engine_version` in
   their header, rejecting a file whose declared version exceeds the registry's. Today
   `TransformRegistry` has no version property and `RulesetLoader` never reads `engine_version`
   — unknown transform NAMES still fail closed at compile time (principle 1), just not via a
   version gate.
3. **Testable.** Each transform is unit-testable in isolation through the registry API.
4. **No external dependencies.** The registry depends only on the Kotlin stdlib and
   `java.security.MessageDigest` (for SHA-256). No Android framework, no third-party libraries.

### Transform catalog

| Transform               | Input -> Output                                                   | Notes                                                   |
|-------------------------|-------------------------------------------------------------------|---------------------------------------------------------|
| `parseCurrency`         | `"$5.00"`, `"+$4.00"`, `"$7.75+ Total"` -> `Double?`               | Strips `$`, `+`, `,`; takes first space-delimited token |
| `parseGlyphCurrency`    | `"This dash so far$16.70"`, `"$ 1 6 . 7 0"` -> `Double?`           | Animated digit-wheel reader (#1029): keeps only `$`/digits/`.`/`,` from a ≤256-char input, then full-matches `CurrencyShape`; a mid-spin join yields null, never a guess |
| `parseDistance`         | `"3.2 mi"`, `"500 ft"`, `"Additional 2.6 mi"` -> `Double?` (miles) | Regex extracts number; converts ft to mi                |
| `parseItemCount`        | `"(2 items)"`, `"(3 items • 4 units)"` -> `Int?`                   | Regex extracts leading count                            |
| `parseDeadline`         | `"Pick up by 17:39"`, `"by 6:10 PM"` -> `Long?` (epoch ms)         | Strips known prefixes, parses time, rolls to tomorrow if far enough past (#343) |
| `parseTime`             | `"5:30 PM"`, `"17:30"` -> `Long?` (epoch ms)                       | 12h or 24h format, rolls to next day if far enough past |
| `parseDuration`         | `"35:00"` (MM:SS) -> `Long?` (ms)                                  | Minutes:seconds to milliseconds; falls back to `parseHrMin` |
| `parseHrMin`            | `"2 hr 15 min"` -> `Long?` (ms)                                    | Hours-and-minutes to milliseconds                       |
| `parseLeadingInt`       | `"4 items"` -> `Int?`                                              | Split on space, first token to Int                      |
| `parsePercent`          | `"85.7%"` -> `Double?`                                             | Strip `%` suffix, parse to Double                        |
| `sha256`                | `String` -> `String?` (hex)                                        | SHA-256 hash for PII redaction; fails closed (never echoes plaintext) |
| `trim`                  | strip whitespace                                                  |                                                          |
| `lower`                 | to lowercase (`Locale.ROOT`)                                       |                                                          |
| `upper`                 | to uppercase (`Locale.ROOT`)                                       |                                                          |
| `toDouble`              | `String` -> `Double?`                                              |                                                          |
| `toInt`                 | `String` -> `Int?`                                                 |                                                          |
| `stripDeadlinePrefix`   | `"Pick up by 17:39"` -> `"17:39"`                                  | Strips known deadline prefixes                          |

There is no `parseOffers` or `addressBetweenAnchors` transform — both were proposed in the
original v2 design but never implemented; `TransformRegistry.knownPlainTransforms` is the
closed, authoritative list above.

**Parameterized transforms** use object syntax — every parameter lives inside the transform's
own nested object, never as a sibling key of the transform name:

| Transform               | Syntax                                                        | Meaning                             |
|-------------------------|-----------------------------------------------------------------|-------------------------------------|
| `stripPrefix`           | `{ stripPrefix: "Pick up from " }`                              | Remove prefix if present            |
| `stripSuffix`           | `{ stripSuffix: "%" }`                                          | Remove suffix if present            |
| `stripPrefixes`         | `{ stripPrefixes: ["Pickup for ", "Deliver to "] }`             | Remove first matching prefix        |
| `extractBefore`         | `{ extractBefore: " • " }`                                      | Substring before first delimiter    |
| `extractAfter`          | `{ extractAfter: " • " }`                                       | Substring after first delimiter     |
| `replace`               | `{ replace: { pattern: "est. ", replacement: "" } }`            | String replacement (`replacement` defaults to `""`) |
| `split`                 | `{ split: { separator: " • ", index: 0 } }`                     | Split on delimiter, return Nth part |
| `regex`                 | `{ regex: { pattern: "pattern", group: 1 } }`                   | Regex capture group extraction (bounded — max 200 chars, #418) |
| `regex`                 | `{ regex: { pattern: "pattern", group: 1, then: "toInt" } }`    | Capture group + chained transform   |

There is no `extractMatchingPrefix` transform — it was proposed but never implemented; derive
an equivalent enum value with `conditionalEnum` instead (see Collection extraction above).

**Transform chaining** — array syntax applies transforms left to right:

```json5
transform: ["stripDeadlinePrefix", "parseTime"]
transform: [{ stripPrefixes: ["Pickup for ", "Deliver to "] }, "trim", "sha256"]
transform: [{ replace: { pattern: "est. ", replacement: "" } }, "trim"]
```

### Validate assertion catalog

| Assertion         | Args                                                             | Meaning                                              |
|-------------------|--------------------------------------------------------------------|------------------------------------------------------|
| `fieldsLe`        | `{ field: "fieldA", le: "fieldB", tolerance: 0.0 }`                | Parsed value of `fieldA` <= parsed value of `fieldB` (+ tolerance) |
| `fieldsGe`        | `{ field: "fieldA", ge: "fieldB", tolerance: 0.0 }`                | `fieldA` >= `fieldB` (- tolerance)                    |
| `sumApproxEquals` | `{ fields: ["f1","f2"], target: "f3", tolerance: 0.02 }`           | `abs(sum(fields) - target) <= tolerance`              |
| `fieldNotNull`    | `{ field: "fieldName" }`                                           | Parsed field is not null                              |
| `fieldEquals`     | `{ field: "fieldName", value: <string, number, or boolean> }`      | Parsed field equals the given literal value           |
| `collectionNonBlank` | `{ field: "orders", subField: "storeName" }`                    | Collection is non-empty AND every item's `subField` is a non-blank string (#1114) |

### Registry implementation sketch

```kotlin
@Singleton
class TransformRegistry @Inject constructor() {

    val version: String = "1.0.0"

    private val transforms: Map<String, (String?) -> Any?> = mapOf(
        "parseCurrency" to { parseCurrency(it) },
        "parseDistance" to { parseDistance(it) },
        "sha256" to { generateSha256(it.orEmpty()) },
        "trim" to { it?.trim() },
        "toInt" to { it?.toIntOrNull() },
        "toDouble" to { it?.toDoubleOrNull() },
        // ... all registered transforms
    )

    private val parameterized: Map<String, (String?, Map<String, Any>) -> Any?> = mapOf(
        "stripPrefix" to { v, args -> v?.removePrefix(args["prefix"] as String) },
        "replace" to { v, args -> v?.replace(args["pattern"] as String, args["with"] as String) },
        "split" to { v, args ->
            v?.split(args["delimiter"] as String)?.getOrNull((args["index"] as Number).toInt())
        },
        "regex" to { v, args ->
            val match = Regex(args["pattern"] as String).find(v.orEmpty())
            match?.groupValues?.getOrNull((args["group"] as Number).toInt())
        },
        // ... all parameterized transforms
    )

    fun apply(name: String, value: String?): Any? =
        transforms[name]?.invoke(value)
            ?: throw RuleCompileException("Unknown transform: $name")

    fun apply(spec: Map<String, Any>, value: String?): Any? {
        val name = spec.keys.first()  // "replace", "split", etc.
        return parameterized[name]?.invoke(value, spec)
            ?: throw RuleCompileException("Unknown parameterized transform: $name")
    }

    // --- Transform implementations (extracted from UtilityFunctions + parsers) ---

    private fun parseCurrency(text: String?): Double? { /* ... */ }
    private fun parseDistance(text: String?): Double? { /* ... */ }
    private fun generateSha256(input: String): String { /* ... */ }
    // ... all implementations live here, not in UtilityFunctions
}
```

---

## Representative Examples

### DashPausedMatcher (simple: require + parse)

```json5
{
  id: "doordash.screen.dash_paused",
  priority: 10,
  overrideable: true,
  // Derived name: "dash_paused" (from the id, via deriveTargetFromId)
  require: { all: [
    { exists: { hasText: "Dash Paused" } },
    { exists: { all: [{ hasIdSuffix: "resumeButton" }, { hasDesc: "Resume dash" }] } },
    { exists: { hasIdSuffix: "progress_number" } },
  ]},
  parse: {
    fields: {
      timeRemaining: {
        find: { hasIdSuffix: "progress_number" },
        read: "text",
        transform: "parseDuration",
        fallback: "35:00",
      },
    },
  },
}
```

### SensitiveScreenMatcher (overrideable: false — CI hard gate)

```json5
{
  id: "doordash.screen.sensitive",
  priority: 0,
  overrideable: false,
  // Derived name: "sensitive"
  require: { allTextContainsAny: [
    "Bank Account", "Routing Number", "Verify Identity", "Social Security",
    "Crimson", "Biometric", "Available Balance", "View card details",
    "Linked accounts", "Debit card", "Account number", "Statements & documents",
    "Card status", "Lock card", "Emergency contact details", "Withdraw",
    "Expiry", "Enter the code we sent", "t=completed_view",
  ]},
}
```

### IdleMapMatcher (reject + require + conditional enum parse)

```json5
{
  id: "doordash.screen.idle_map",
  priority: 1,
  overrideable: true,
  // Derived name: "idle_map"
  reject: [
    { exists: { hasText: "Return to dash" } },
    { exists: { any: [
      { hasTextContaining: "looking for offers" },
      { hasTextContaining: "finding offers" },
    ]}},
  ],
  require: { all: [
    { exists: { hasDesc: "Earnings Mode Switcher" } },
    { exists: { any: [
      { hasIdSuffix: "side_nav_compose_view" },
      { hasDesc: "Side Menu" },
    ]}},
  ]},
  parse: {
    fields: {
      dashType: {
        conditionalEnum: [
          { if: { exists: { hasDesc: "Time mode off" } }, then: "PER_OFFER" },
          { else: "TIME" },
        ],
      },
    },
  },
}
```

### PickupNavigationMatcher (bind used for parse; reject anchored by id)

```json5
{
  id: "doordash.screen.pickup_navigation",
  priority: 10,
  overrideable: true,
  // Derived name: "pickup_navigation"
  bind: {
    taskTitle: { find: { hasIdSuffix: "bottom_sheet_task_title" } },
    arriveBy:  { find: { hasIdSuffix: "arrive_by_text" }, optional: true },
  },
  // No "on: $name" modifier — reject re-anchors by the same id the bind used
  reject: [
    { exists: { all: [{ hasIdSuffix: "bottom_sheet_task_title" }, { hasTextContaining: "Deliver to" }] } },
    { exists: { all: [{ hasIdSuffix: "arrive_by_text" }, { hasTextContaining: "Deliver by" }] } },
  ],
  parse: {
    fields: {
      storeName: {
        from: "$taskTitle",
        read: "text",
        transform: { stripPrefix: "Pick up from " },
      },
      address: {
        join: [
          { find: { hasIdSuffix: "contact_action_address_first_line" }, read: "text" },
          { find: { hasIdSuffix: "contact_action_address_second_line" }, read: "text" },
        ],
        separator: ", ",
        skipNulls: true,
        transform: "sha256",
      },
      deadline: {
        find: { hasIdSuffix: "arrive_by_text" },
        read: "text",
        transform: "parseDeadline",
      },
    },
  },
}
```

### DeliverySummary (multi-rule + validate)

Two separate rules handle expanded vs collapsed states. The matcher encodes the structural
invariant; validate confirms the pay breakdown is numerically consistent before committing
to EXPANDED. If validate fails, the next rule (COLLAPSED) is tried.

```json5
// Rule 1: Expanded (pay breakdown visible — validate confirms consistency)
// Derived name: "delivery_summary.expanded"
{
  id: "doordash.screen.delivery_summary.expanded",
  priority: 15,
  overrideable: true,
  reject: [
    { allTextContains: "pause orders" },
  ],
  require: { all: [
    { exists: { hasIdSuffix: "final_value" } },
    { allTextContainsAll: ["doordash pay", "customer tips"] },
    { any: [
      { allTextContains: "This offer" },
      { allTextContains: "Delivery Complete" },
    ]},
  ]},
  parse: {
    fields: {
      totalPay:       { find: { hasIdSuffix: "final_value" },     read: "text", transform: "parseCurrency" },
      sessionEarnings:{ find: { hasIdSuffix: "earnings_ticker" },  read: "text", transform: "parseCurrency" },
      doorDashPay:    { textAfterLabel: "DoorDash pay",   offset: 1,    transform: "parseCurrency" },
      customerTips:   { textAfterLabel: "Customer tips",  offset: 1,    transform: "parseCurrency" },
    },
  },
  validate: [
    {
      assert: "sumApproxEquals",
      fields: ["doorDashPay", "customerTips"],
      target: "totalPay",
      tolerance: 0.02,
      onFail: "skip",  // try next rule (COLLAPSED)
    },
  ],
},
// Rule 2: Collapsed (pay breakdown not yet tapped open — no validate needed)
// Derived name: "delivery_summary.collapsed"
{
  id: "doordash.screen.delivery_summary.collapsed",
  priority: 16,
  overrideable: true,
  reject: [
    { allTextContains: "pause orders" },
  ],
  require: { all: [
    { exists: { hasIdSuffix: "final_value" } },
    { not: { allTextContains: "doordash pay" } },
    { any: [
      { allTextContains: "This offer" },
      { allTextContains: "Delivery Complete" },
    ]},
  ]},
  parse: {
    fields: {
      totalPay:       { find: { hasIdSuffix: "final_value" },     read: "text", transform: "parseCurrency" },
      sessionEarnings:{ find: { hasIdSuffix: "earnings_ticker" },  read: "text", transform: "parseCurrency" },
    },
  },
}
```

### RatingsViewParser (pair-walking with each)

```json5
{
  id: "doordash.screen.ratings",
  priority: 25,
  overrideable: true,
  // Derived name: "ratings"
  require: { allTextContainsAll: ["acceptance rate", "completion rate", "on-time rate", "customer rating"] },
  parse: {
    fields: {
      // Pair-walk: each textView_title paired with its sibling textView_description
      metrics: {
        each: { hasIdSuffix: "textView_title" },
        extract: {
          label: { read: "text" },
          value: {
            navigate: "sibling(1)",
            rejectIf: { not: { hasIdSuffix: "textView_description" } },
            read: "text",
          },
        },
      },
      // Individual metrics extracted from the pair-walk by label lookup
      acceptanceRate:    { textAfterLabel: "Acceptance rate",    offset: 1, transform: "parsePercent" },
      completionRate:    { textAfterLabel: "Completion rate",    offset: 1, transform: "parsePercent" },
      onTimeRate:        { textAfterLabel: "On-time rate",       offset: 1, transform: "parsePercent" },
      customerRating:    { textAfterLabel: "Customer rating",    offset: 1, transform: "toDouble" },
      lifetimeDeliveries:{ textAfterLabel: "Lifetime deliveries",offset: 1, transform: "toInt" },
    },
  },
}
```

---

## Click Rules

A click rule classifies a single clicked `UiNode`. There is no `ClickInfo` type anywhere in the
source — a match compiles to the same `RuleMatchResult` every rule context produces (`ruleId`,
`intent`, `flow`/`modeHint`, `targets`, `effects`, `transitionOverrides`), which
`ObservationClassifier.classifyClick` wraps into an `Observation.Click`. Rules are evaluated in
ascending `priority` order; the first match wins.

Clicks operate on a **single node** — the element that was tapped. There is no tree to traverse,
so `exists`/`notExists`/`allTextContains*` are not available. Node predicates apply directly.
The `require` block contains a node-level predicate (not tree-level). `reject` IS available for
click rules — same node-level predicate vocabulary, evaluated before `require` — the single-node
context just means there's nothing to "search" (no `exists`). `bind` and `parse` are both
compiler-tolerated (accepted by `RuleCompiler`'s known-key check) but inert on a click rule —
bindings compile for SCREEN rules only, and `RuleCompiler`'s CLICK branch always compiles the
parser to an empty field map — so both were removed from `docs/rules.schema.json`'s
`clickRule`/`clickBranchObject` `$defs` by #241 (the schema no longer advertises either as a
legal property, even though the compiler would silently no-op rather than reject them). There is
no extracted parse data on a click match beyond what `ObservationClassifier` fills in for the
UNKNOWN fallback itself: `ParsedFields.ClickFields(intent = "unknown", nodeId, nodeText)`.

```json5
{
  id: "doordash.click.accept_offer",
  priority: 10,
  overrideable: true,
  // Derived name: "accept_offer"
  require: { hasIdSuffix: "accept_button" },
}

{
  id: "doordash.click.decline_offer",
  priority: 20,
  overrideable: true,
  // Derived name: "decline_offer"
  require: { hasText: "Decline offer" },
}

{
  id: "doordash.click.arrived_at_store",
  priority: 30,
  overrideable: true,
  // Derived name: "arrived_at_store"
  require: { all: [
    { hasIdSuffix: "primary_action_button" },
    { any: [{ hasText: "Arrived at store" }, { hasText: "Arrived" }] },
  ]},
}

{
  id: "doordash.click.sensitive",
  priority: 1,
  overrideable: false,
  // Derived name: "sensitive"
  require: { any: [
    { hasTextContaining: "Bank Account" },
    { hasTextContaining: "Withdraw" },
    { hasIdContaining: "bank" },
    { hasIdContaining: "payment_method" },
  ]},
}
```

### Special Click Types

| Target       | Behavior                                                                        |
|--------------|---------------------------------------------------------------------------------|
| `Sensitive`  | Click is suppressed; no `ClickEvent` emitted. `overrideable: false`.            |
| `Irrelevant` | Click acknowledged but no `ClickEvent` emitted.                                 |
| `Unknown`    | Implicit fallback — no rule matched; `ObservationClassifier.classifyClick` emits an `Observation.Click` with `parsed = ParsedFields.ClickFields(intent = "unknown", nodeId, nodeText)` for analysis. |

---

## Notification Rules

A notification rule classifies a `RawNotificationData` payload into a `NotificationInfo`
subtype. Rules are evaluated in ascending `priority` order; the first match wins.

Notifications have flat scalar fields (`title`, `text`, `bigText`, `tickerText`). Predicates
operate on those fields directly — no tree traversal, no bind/reject phases.

```json5
{
  id: "doordash.notification.additional_tip",
  priority: 10,
  overrideable: true,
  // Derived name: "additional_tip"
  require: { anyFieldMatchesRegex: "added \\$([\\d.]+) tip on a past (.+?) order delivered at (.+)" },
  // Each field independently selects a source field + its OWN regex/group — a parse field
  // does NOT reuse capture groups from the require regex (there is no "fromGroup" shorthand).
  parse: {
    fields: {
      amount:      { from: "fullString", find: "added \\$([\\d.]+) tip", group: 1, transform: "toDouble" },
      storeName:   { from: "fullString", find: "on a past (.+?) order", group: 1, transform: "trim" },
      deliveredAt: { from: "fullString", find: "delivered at (.+)", group: 1, transform: "trim" },
    },
  },
}

{
  id: "doordash.notification.new_order",
  priority: 20,
  overrideable: true,
  // Derived name: "new_order"
  require: { titleContains: "new order" },
}

{
  id: "doordash.notification.scheduled_expired",
  priority: 30,
  overrideable: true,
  // Derived name: "scheduled_expired"
  require: { all: [
    { anyFieldContains: "scheduled" },
    { anyFieldContains: "expired" },
  ]},
}

{
  id: "doordash.notification.sensitive",
  priority: 1,
  overrideable: false,
  // Derived name: "sensitive"
  require: { anyFieldContainsAny: [
    "Bank Account", "Routing Number", "Social Security",
    "Verify Identity", "Biometric", "Account number",
  ]},
}
```

### Notification Predicate Vocabulary

| Predicate                            | Field         | Meaning                                            |
|--------------------------------------|---------------|----------------------------------------------------|
| `{ titleEquals: "s" }`               | `title`       | case-insensitive equals                            |
| `{ titleContains: "s" }`             | `title`       | case-insensitive contains                          |
| `{ titleMatchesRegex: "p" }`         | `title`       | regex match (bounded — max 200 chars)              |
| `{ textEquals: "s" }`                | `text`        | case-insensitive equals                            |
| `{ textContains: "s" }`              | `text`        | case-insensitive contains                          |
| `{ textMatchesRegex: "p" }`          | `text`        | regex match                                        |
| `{ bigTextContains: "s" }`           | `bigText`     | case-insensitive contains                          |
| `{ bigTextMatchesRegex: "p" }`       | `bigText`     | regex match                                        |
| `{ tickerTextContains: "s" }`        | `tickerText`  | case-insensitive contains                          |
| `{ tickerTextMatchesRegex: "p" }`    | `tickerText`  | regex match                                        |
| `{ isClearable: true }`              | `isClearable` | equals the given boolean (persistent vs transient) |
| `{ isOngoing: true }`                | `isOngoing`   | equals the given boolean (ongoing/foreground-service notification vs not) |
| `{ channelIdEquals: "s" }`           | `channelId`   | exact channel id match                             |
| `{ channelIdContains: "s" }`         | `channelId`   | case-insensitive contains                          |
| `{ categoryEquals: "s" }`            | `category`    | exact `Notification.category` match                |
| `{ hasAction: "s" }`                 | `actionLabels`| Some action button's label contains `s` (case-insensitive) |
| `{ anyFieldContains: "s" }`          | all           | Any field contains `s`                             |
| `{ anyFieldContainsAll: ["a","b"] }` | all           | All strings present somewhere across fields        |
| `{ anyFieldContainsAny: ["a","b"] }` | all           | At least one string present                        |
| `{ anyFieldMatchesRegex: "p" }`      | all           | Regex against `toFullString()` (all fields joined) |
| `{ all: [ pred, ... ] }`             | ---           | AND                                                |
| `{ any: [ pred, ... ] }`             | ---           | OR                                                 |
| `{ not: pred }`                      | ---           | NOT                                                |

`isClearable`/`isOngoing` require an explicit boolean value (same rule as the node-level
booleans above) — `false` is honored, not silently ignored.

### Special Notification Types

| Target       | Behavior                                                              |
|--------------|-----------------------------------------------------------------------|
| `Sensitive`  | Notification dropped. `overrideable: false`.                          |
| `Irrelevant` | Acknowledged but no `NotificationEvent` emitted.                      |
| `Unknown`    | Implicit fallback — `NotificationInfo.Unknown(rawText)` for analysis. |

---

## Special Screen Types

| Target       | Behavior                                                                                 |
|--------------|------------------------------------------------------------------------------------------|
| `SENSITIVE`  | Blocks all further processing; event is dropped. `overrideable: false` enforced by CI.   |
| `IRRELEVANT` | Matcher fires but no `ScreenEvent` is emitted. For loading screens, splash screens, etc. |
| `UNKNOWN`    | Implicit fallback — no rule matched. Captured in debug builds for inbox review.          |

---

## Interpreter Design

### Compile-Once, Lambda Hot Path

```
App startup / rules refresh
  |
  v
Parse JSON -> AST (RuleNode / NodePredicate / ParseField sealed classes)
  |
  v
Compile each rule's phases -> lambda trees
  - bind:     List<BindEntry>          (each = findNode lambda + name)
  - reject:   List<(UiNode) -> Boolean>   (any true -> skip)
  - require:  (UiNode) -> Boolean     (must be true)
  - parse:    (UiNode, Bindings) -> Map<String, Any?>  (field extractors)
  - validate: List<(Map<String, Any?>) -> Boolean>    (optional post-parse checks)
  |
  v
Store ScreenRuleset, ClickRuleset, NotificationRuleset in memory
  |
  v (hot path -- every accessibility event)

ruleset.matchFirst(tree) -> RuleMatchResult? (same shape for screen/click/notification)
  = iterate sorted rules, invoke pre-compiled lambdas, return on first match
  ObservationClassifier then wraps the result into Observation.Screen / Observation.Click /
  Observation.Notification (there is no ClickInfo/NotificationInfo type — one result shape)
```

Compile time is ~10-50ms for a typical rule file. The hot path invokes pre-compiled JVM
lambdas; no JSON parsing, no reflection. The JVM inlines small lambdas aggressively.

### Data Model Enrichment

To keep the interpreter lean, several helpers are added to the data models. These internalize
patterns that appear across many matchers and parsers, so the interpreter dispatches to them
rather than reimplementing the logic.

**`UiNode` additions** (already present from Phase A2):

```kotlin
// Walk N levels up the parent chain; null if fewer than N ancestors exist
fun ancestor(n: Int): UiNode?

// Return the sibling at (this.indexInParent + offset); null if out of bounds
fun sibling(offset: Int): UiNode?

// Find label in allText DFS list and return the string at label+offset
fun textAfterLabel(label: String, offset: Int = 1): String?

// True when viewIdResourceName is non-null and non-blank
val hasViewId: Boolean
```

**`UiNode` additions** (proposed for v2 — performance):

> **Partially implemented (see the status table above).** `allTextLowerJoined` IS real — it ships
> on `UiNode` (`domain/.../accessibility/UiNode.kt`, a memoized `by lazy` val) and is exactly what
> `allTextContains`/`allTextContainsAll`/`allTextContainsAny` read (`PredicateCompiler`,
> `ParseExpressionCompiler`). `idIndex` is **not implemented** — there is no such property
> anywhere in the current source. Every `find`/`findAll` predicate — including
> `hasIdSuffix`/`hasIdExact`/`hasIdContaining` — compiles to a plain recursive DFS tree walk
> (`UiNode.findNode`/`findNodes`, O(n) per lookup, invoked from
> `ParseExpressionCompiler`/`PredicateCompiler`/`RuleCompiler`). The `idIndex` block below is the
> *original v2 performance proposal*, kept as design rationale for a future optimization pass, not
> a description of what ships today (#241).

```kotlin
// O(1) ID lookup: maps viewIdResourceName suffix to all matching nodes
// Lazy — computed on first access, cached for the tree's lifetime
val idIndex: Map<String, List<UiNode>> by lazy {
    val map = mutableMapOf<String, MutableList<UiNode>>()
    fun index(node: UiNode) {
        node.viewIdResourceName?.substringAfterLast("/")?.let { suffix ->
            map.getOrPut(suffix) { mutableListOf() }.add(node)
        }
        node.children.forEach { index(it) }
    }
    index(this)
    map
}

// O(1) allText membership check: pre-joined, pre-lowercased
// Replaces repeated allText.joinToString().lowercase().contains() in matchers
val allTextLowerJoined: String by lazy {
    allText.joinToString(" | ").lowercase()
}
```

If built, the `idIndex` would turn `findNode { it.matchesId("store_name") }` (O(n) tree walk)
into `idIndex["store_name"]?.firstOrNull()` (O(1) map lookup) — that part of the proposal never
landed. `allTextLowerJoined` (memoized once per tree, reused across all `allTextContains*`
predicates) already shipped as described. See the DSL-to-Interpreter Mapping table below for the
ACTUAL dispatch of each construct.

**`RawNotificationData` additions:**

```kotlin
// Lazy — computed once, used by anyFieldContains/anyFieldMatchesRegex predicates
val fullText: String by lazy { toFullString() }
```

### DSL-to-Interpreter Mapping

The right column is the ACTUAL dispatch (verified against `ParseExpressionCompiler`/
`PredicateCompiler`/`RuleCompiler`, #241) — there is no `idIndex`; `find`/`findAll` compile a
predicate and hand it to a plain recursive tree walk. `allTextLowerJoined` is the one performance
helper from the proposal above that DID ship.

| DSL construct                | Interpreter call                                                    |
|------------------------------|-----------------------------------------------------------------------|
| `find: { hasIdSuffix: "s" }`          | `startNode.findNode(compiledPredicate)` — recursive DFS, O(n)  |
| `findAll: { hasIdSuffix: "s" }`       | `startNode.findNodes(compiledPredicate)` — recursive DFS, O(n) |
| `navigate: "sibling(N)"`     | `currentNode.sibling(N)`                                             |
| `navigate: "ancestor(N)"`    | `currentNode.ancestor(N)`                                            |
| `textAfterLabel: "label"`    | `tree.textAfterLabel("label", offset)`                               |
| `allTextContains: "s"`       | `tree.allTextLowerJoined.contains(s.lowercase())`                    |
| `transform: "parseCurrency"` | `TransformRegistry.apply("parseCurrency", value)`                    |
| `{ hasNoId: true }`          | `node.viewIdResourceName.isNullOrBlank() == want`                    |
| `presence: <pred>`           | compiled predicate returns `Boolean` directly                        |

### Dual-Running Validation (historical — migration completed)

> This section describes the Phase A3 migration mechanism, not the current state: there are no
> Kotlin matcher classes left to dual-run against (per the JSON Rule Engine architecture — rules
> are the only recognition implementation today). Kept for historical rationale.

While both Kotlin matchers and JSON-interpreted rules are active, every event is classified by
both. Disagreements are logged at WARN level. Agreement is logged at VERBOSE. Release builds
use the JSON interpreter exclusively once parity is confirmed via issue #213
(`JsonVsKotlinAgreementTest` — all 710+ snapshots must agree).

```kotlin
// Debug-only dual-runner (conceptual — already implemented in classifiers)
if (BuildConfig.DEBUG && jsonRuleset != null) {
    val jsonResult = jsonRuleset.matchFirst(node)
    if (jsonResult != kotlinResult) {
        Timber.w("MATCHER_DISAGREE — kotlin=$kotlinResult json=$jsonResult")
    }
}
```

---

## Security Considerations

The interpreter is the trust boundary between the signed rule file and the app. A malicious or
malformed rule file must not crash the app, exhaust memory, cause runaway CPU usage, or bypass
`overrideable: false` protections.

### 1. Signature before parse

The Ed25519 signature is verified **before the JSON is parsed**. A file that fails verification
is discarded immediately — its bytes never reach the JSON deserializer.

### 2. File size cap (1 MB)

The fetched payload is rejected if its byte length exceeds 1 MB. Legitimate rule files are
expected to be well under 100 KB.

### 3. AST depth cap (20 levels)

The compiler tracks nesting depth and throws `RuleCompileException` if it exceeds 20 levels.
The deepest current rule is 5 levels.

### 4. ReDoS mitigation (regex length + timeout)

Every regex pattern is validated at compile time:

- **Max pattern length: 200 characters.**
- **Compile-time timeout: 50 ms.** Regex construction inside a coroutine deadline.
- **Match-time timeout: 5 ms per invocation.** Returns `false` and logs on timeout.

### 5. `each` result cap (50 nodes)

The `each` source caps the collected list at 50 entries. Legitimate `each` results are 1-12
nodes (OfferParser: 1-3 orders; TimelineViewParser: 1-6 tasks; RatingsViewParser: ~12 metrics).

### 6. `ancestor()` depth cap (100)

Any `ancestor` or `scope.ancestor` value greater than 100 is rejected at compile time.

### 7. `overrideable: false` enforcement

`overrideable: false` is a **CI hard gate** (no community PR can merge changes to these rules)
**and** an in-app enforcement point. At startup, the interpreter:

1. Records the `id`, `target`, and `require` of every `overrideable: false` rule from the
   bundled defaults.
2. When loading a fetched rule file, verifies every `overrideable: false` rule is present
   with the same `target` and equivalent `require` (deep AST equality).
3. If any `overrideable: false` rule is missing or changed, the fetched file is rejected.

### 8. JSON5 is server-side only

The canonical `rules.json` is always plain JSON. The in-app interpreter has no JSON5 parser.

### 9. TransformRegistry is closed

Rule files can only invoke transforms registered in the `TransformRegistry`. Unknown transform
names fail at compile time. The registry contains no `eval`, no reflection, no dynamic dispatch
beyond the registered map. This prevents rule files from expanding the code execution surface.

---

## Versioning Strategy

| Field            | Purpose                                                                                                                                   |
|------------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| `format_version` | Integer. Increments on breaking DSL changes (new predicate types, changed field semantics). App refuses `format_version > MAX_SUPPORTED`. |
| `engine_version` | Semver. Minimum `TransformRegistry` version required. App rejects if its registry is older.                                               |

Rules are signed with an Ed25519 developer key checked into the app. The detached signature
ships as `rules.json.sig` beside `rules.json`. Custom user-configured URLs may be unsigned
(warning displayed) or configured with a trusted public key.

---

## Fallback Behavior

1. App launches -> checks DataStore for cached rules (last-known-good).
2. Cached rules valid (signature OK, `engine_version` met, `format_version` supported)? -> Use.
3. Otherwise -> fall back to bundled `rules.default.json` (ships in APK assets).
4. Background: WorkManager checks for updates daily + on DoorDash foreground.
5. Fetch fails -> continue with current cached rules; no session interruption.
6. New rules fetched and verified -> update cache; interpreter recompiles in background.

---

## Server-Side Requirements

Static file hosting only. No server-side compute.

- **Distribution URL:** `raw.githubusercontent.com/sjtrotter/giglog-matchers/main/rules.json`
- **Signature:** `rules.json.sig` (Ed25519 detached)
- **Cost:** $0 (CDN-cached GitHub raw)
- **Latency to publish a fix:** push to `main` -> CDN propagates within minutes -> apps pick
  up on next DoorDash foreground event or daily WorkManager tick
- **Branch pinning:** for beta/canary, the rules URL can point to a specific branch or SHA

---

## Migration from v1

The shipped `rules.default.json` (Phase A2, PR #210) uses v1 vocabulary (`guards`, `if`,
flat `parse.fields` with `source` objects). The v2 DSL is a superset:

| v1 concept                                       | v2 equivalent                           |
|--------------------------------------------------|-----------------------------------------|
| `guards: [...]`                                  | `reject: [...]`                         |
| `if: { ... }`                                    | `require: { ... }`                      |
| `source: { nodeByIdSuffix: "s", field: "text" }` | `find: { hasIdSuffix: "s" }, read: "text"`       |
| `source: { allTextAt: "label", offset: N }`      | `textAfterLabel: "label", offset: N`    |
| `source: { forEach: { ... } }`                   | `each: { ... }`                         |
| `source: { conditionalEnum: [...] }`             | `conditionalEnum: [...]`                |
| `source: { presence: <pred> }`                   | `presence: <pred>`                      |
| `source: { any: [...] }`                         | `coalesce: [...]`                       |
| `source: { combineFields: [...] }`               | `join: [...]` (array, `separator` as a sibling key) |
| `transform: "regexGroup:pat:N"`                  | `transform: { regex: { pattern: "pat", group: N } }` |
| `transform: "stripPrefix:s"`                     | `transform: { stripPrefix: "s" }`       |

The interpreter can support both vocabularies during migration (Phase A3). Once all rules are
migrated and the agreement test (#213) is green, v1 support is dropped.

---

## Tasks Completed by This ADR

- [x] Define JSON schema for matcher rules (screens, clicks, notifications)
- [x] Define versioning strategy (`format_version`, `engine_version`)
- [x] Define fallback behavior (DataStore cache -> bundled default)
- [x] Estimate server-side requirements (static file, zero cost)
- [x] Define 5-phase evaluation pipeline (bind -> reject -> require -> parse -> validate)
- [x] Define parse sub-language (find, read, transform, each, navigate, join, coalesce)
- [x] Define TransformRegistry (engine-owned, closed vocabulary)
- [x] Define platform envelope header
- [x] Validate DSL completeness against all 31 matchers and 17 parsers
- [x] Define data model enrichment (`UiNode.allTextLowerJoined` — shipped; `UiNode.idIndex` —
      **NOT IMPLEMENTED**, see the "Not implemented" note under Data Model Enrichment above, #241)

## Implementation Issues

- **#87** (this issue) -- upgraded from RFC to spec by this ADR
- **Phase A1**: schema definition <- this document
- **Phase A2**: build the in-app interpreter (shipped via PR #210 -- uses v1 vocabulary)
- **Phase A3**: migrate to v2 DSL; `JsonVsKotlinAgreementTest` (#213) passes all snapshots
- **Phase A4**: hosting + Ed25519 signing + signature verification on client
- **Phase C1+**: `giglog-matchers` repo, CI/CD, community contribution model
