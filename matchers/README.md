# matchers/ — the JSON5 rule source + canonicalizer (N1, #635)

This directory owns the **single source of truth for gig.log recognition rules**. It is an
in-repo stand-in for the future separate, forkable, Apache-2.0 **matchers repo** (Pillar 2 /
Epic #192) — same Gradle topology, so when the repo splits out (licensing settled Apache-2.0 per
#246) this becomes a git **submodule** with no consumer-side change. See
[`docs/adr/ADR-0009-rule-distribution-channels.md`](../docs/adr/ADR-0009-rule-distribution-channels.md).

It is a self-contained plain-JVM Gradle build (`includeBuild`-ed by the app's root
`settings.gradle.kts`) that:

- owns the **JSON5 rule source** (`rules/*.json5` and `rules-unbound/*.json5`, the two source scopes below —
  comments + trailing commas for human editing), and
- **canonicalizes** it to the streamlined JSON the app consumes (`build/canonical/rules/*.json`)
  via the `canonicalizeRules` task, exposing that output as the `rulesElements` outgoing artifact.

`:core:pipeline` resolves that artifact (composite-build dependency substitution) and imports it
into **generated** `assets/rules/*.json` via `importMatchersRules`; both the APK (AGP Variant-API
asset merge) and the unit tests consume the generated output. **There are no committed
`assets/rules/*.json`.** Editing a `rules/*.json5` value flows straight into recognition tests with
**no publish step** — the local dev loop is the default.

```bash
# canonicalize standalone
JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew :matchers:canonicalizeRules

# canonicalization proof: idempotent + schema-valid (canonicalize(canonicalize(x)) == canonicalize(x))
JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew :matchers:verifyMatchersCanonical

# import into generated assets/rules/ (runs automatically before :app:testDebugUnitTest and the APK build)
JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew :core:pipeline:importMatchersRules
```

## Source scopes (#1712)

The rule source has two roots, run through the same canonicalizer, schema check, shadow split and
collision checks:

| Scope | Source | Canonical output | Outgoing artifact | Bundled by |
|---|---|---|---|---|
| baseline | `rules/` | `build/canonical/rules/` | `rulesElements` (`matchers-rules`) | every build: `:core:pipeline:importMatchersRules` adds it to every variant's assets |
| unbound | `rules-unbound/` | `build/canonical/rules-unbound/` | `rulesUnboundElements` (`matchers-rules-unbound`) | only a build whose `distribution` row in `app/build.gradle.kts` says `readsUnboundPlatforms` (the debug build): `:app` adds `:core:pipeline:importUnboundMatchersRules`'s output to those variants' assets |

The baseline scope holds the platforms in the registry's baseline set (`Platform.bound = true`:
DoorDash, Uber). The unbound scope holds rulesets for registry platforms outside it (Instacart
Shopper's first ruleset, `rules-unbound/instacart.json5`). `rules-unbound/` is a sibling root, not
`rules/unbound/`, because a subdirectory of `rules/` is a platform directory and needs a
`_manifest.json5`.

- A platform sits in **one scope only**: `canonicalizeRules` and `verifyMatchersCanonical` fail when
  a platform has sources in both (`crossScopeCollisionErrors`, proved by `verifyMatchersHardening`),
  so an unbound file can never replace a baseline one in a build's merged assets.
- `canonicalizeRules` clears each scope's output before writing it, so a removed source leaves no
  stale file. The unbound scope may be empty; the baseline may not.
- **Routing is the app's, keyed on the build table.** `:core:pipeline` never inspects its consumer;
  no build-type name gates the import. `:app:verify<Variant>BundledRules` reads each variant's
  MERGED assets (`SingleArtifact.ASSETS`) and fails unless its `rules/` tree is exactly the baseline,
  plus the unbound scope when the row reads the unbound platforms, shadow files included.
  `:app:verifyBundledRules` runs all three in PR CI (no compile, no signing); release CI also checks
  the built APKs' entries.
- **Tests read both scopes.** `:core:pipeline:rulesTestCorpus` assembles
  `core/pipeline/build/generated/rules-test-corpus/rules/` (baseline + unbound), the directory
  `TestRulesetFactory.rulesDir` and `:core:pipeline`'s whole-corpus tests read, so a debug-only
  ruleset is compiled, budgeted and scanned like any other. `reviewRuleWords` (the census screen
  review's chrome words) reads the baseline only.

## Canonicalization

JSON5 → canonical JSON is done with **kotlinx-serialization** (the same JSON library the app
compiles rules with — one canonical parse/serialize definition, not a second copy): parse leniently
enough for JSON5 authoring affordances (`allowComments`, `allowTrailingComma`; `isLenient = false`
keeps unquoted keys / single quotes out), then re-serialize deterministically (pretty, 2-space,
insertion order preserved). This is **semantically inert** — it preserves object key order, array
element order (load-bearing for equal-priority rule match order), and numeric literals verbatim; the
only change vs. a hand-authored file is cosmetic whitespace (inlined arrays expand to one element per
line). The app's `ParseOutputGoldenTest` staying green **without** a regen flag is the standing proof
that the reformat is behaviourally inert.

Full JSON-Schema validation against `docs/rules.schema.json` is deferred to the matchers repo's CI
(ADR-0009); `verifyMatchersCanonical` does a cheap schema-aware structural check (required top-level
keys, read from the schema) plus the idempotency fixed-point assertion.

## Regex pattern language: RE2, not PCRE (#1053)

Every regex a rule carries — `…MatchesRegex` predicates, parse `find`/`regex` patterns, `redact`
`match`, `nextSiblingMatchingRegex`'s argument — is compiled by the app onto **RE2J**, a
non-backtracking engine, so an accepted pattern's match time is linear in `input × pattern` **by
construction** rather than by a watchdog (the previous 200 ms budget could not fire on Android at
all). That matters most for the milestone-2 CDN channel below: an untrusted pattern language must be
one whose worst case is known.

The cost is syntax. **No lookaround** (`(?!…)`, `(?=…)`, `(?<…)`), **no backreferences**, no
possessive or atomic groups. Everything this ruleset uses is supported: character classes,
`\d\s\w\S`, `\b`, `\p{L}`, lazy quantifiers, `(?:…)`, numbered capture groups, `^`/`$`.

Write `\d`, `\s` and `\w` exactly as you always have: the app **translates them at compile toward
Android's Unicode classes** (`\d` → `\p{Nd}`, `\s` → `[\s\p{Z}\x{0B}\x{85}]`, `\w` →
`[\p{L}\p{M}\p{N}\p{Pc}\x{200C}\x{200D}]` — the join controls are there because Android's `\w`
includes `Join_Control` and a shipped merchant shape was matching ZWJ on the device), because Android's ICU-backed engine has always read them that way and
letting them narrow to ASCII silently broke two redacts on the device while every host test stayed
green. It is an **approximation, not parity** — RE2J and ART's ICU ship different Unicode table
versions — and the residual differences are listed in ADR-0010. Three that matter here: `$` matches
only at end of **text** (not before a trailing newline), `\b` is ASCII-only (no Unicode form to
translate it to, and every `\b` here sits against an ASCII word — `mi\b`, `\bby`, `\bgate`), and case
folding is *simple* where ICU's is *full* (`straße` vs `STRASSE`). `\S` and `\W` **inside** a
character class are rejected outright, since a negated union cannot be a class member.

Patterns are case-**insensitive** and bounded at load: 200 chars, no single repeat bound over
**200**, at most **16** nested groups, no `\Q…\E` quoting, no leading-zero repeat bounds
(`a{0201}` — RE2 reads that as literal text, so it is refused rather than silently meaning something
else), and — the real bound — the **compiled program** at most **1 000 instructions**, measured
after compiling. The largest program either ruleset produces today is 240, so that is a 4× margin.

Two things the program bound is and is not. It is **not** what keeps compilation affordable: it is
measured *after* the compile, so a pattern can build a large program and only then be rejected
(`a{0,200}(?i){0,198}(?i){5}` constructs 396 987 instructions before it is turned away). A separate,
deliberately crude pre-compile estimate does that job, approximately. What the program bound **is**
for is match-time stack depth: `^((.?){100}){40}$` is seventeen characters and 16 084 instructions,
and matching a five-character input with it overflows the stack on threads up to 1 MiB. Note that
depth grows with **nullable nesting**, not with instruction count alone — a 20-character
`^((((a?)?)?)?){150}$` is only 1 954 instructions and recurses about 45 % deeper than a 1 644-
instruction shape that does not overflow — so the cap bounds exposure rather than proving safety.
A pattern that gets through and still cannot be evaluated is caught at the match: recognition treats
it as no-match, a parse field goes null, and **redaction masks the whole node**.

Anything over-long, over-sized, too deep, or unsupported fails the rule LOAD loudly, and the whole
FILE is rejected — a file whose patterns exhaust the device is not one to half-load — so a bad
pattern can never degrade quietly into one that just never matches. See
`docs/adr/ADR-0010-linear-time-rule-regex.md`.

## Locale scope: this ruleset is English-only (#938)

Every anchor in `rules/` is a **literal English string** — `require` text predicates, `matchesRegex`
shapes, the `keepPrefix` markers a `redact` entry preserves, the tap-label allowlists a `RuleAction`
verifies against. So is the app-side privacy backstop these rules sit behind: both marker SSOTs
(`SensitiveTextMarkers.KEYWORDS`, `CustomerTextMarkers.MARKERS`) are English literals too.

**Consequence on a non-English device.** Recognition drops toward zero — every frame falls to
UNKNOWN, which is survivable (release builds bind `NoOpCaptureBus`, so nothing is written). What is
*not* survivable silently is that the **Pledge layers thin**: the sensitive-screen text backstop,
the UNKNOWN-capture customer-PII scrub, and the shareable-log scrub all weaken, because all three
match on English wording. `CustomerTextMarkers.ID_MARKERS` (#910 — view-id suffixes like
`customer_name` / `address_line_1`) is the **one locale-immune layer**: Android view ids do not
localize. That is the pattern to prefer whenever a defence can be anchored on structure instead of
copy.

**What the app does about it (#938):** detect and disclose, not translate. `RecognitionLocale`
(`:domain`) compares the device language against `en` at accessibility-service start; a mismatch
logs one WARN (ISO-639 code only) and posts a once-per-install dasher-visible notice. The
degradation stays real — the notice just stops it from being invisible.

**Rule authors:** a non-English vocabulary is a **corpus problem, not a rule-syntax problem**. Adding
`es` anchors without an `es` golden corpus would ship untested matches into the same priority space
as the English ones, and — because the sensitive block is `priority: 0, overrideable: false` — a bad
non-English sensitive anchor is a Pledge risk, not just a miss. So: do **not** add non-English
anchors to `rules/` until a non-English capture corpus and its `AllMatchersSuite` coverage exist.
This is a deliberate scope boundary, and it becomes load-bearing once rules ship OTA (#640/#192) to
users who never do a desk pull — the user base must not silently widen past the assumption.

## Milestone 2 (unbuilt)

The runtime OTA/CDN channel — signed JSON fetched, verified (#416), capability + sensitive-rule
survival across the swap (#419), CDN infra + signing — is greenfield. The bundled baseline here
remains the first-run seed, the offline fallback, and the fail-closed fallback when signature
verification fails.

## License

This ruleset is licensed under the **[Apache License 2.0](LICENSE)** (see [`NOTICE`](NOTICE)) —
separately from the gig.log application, which is source-available under PolyForm Shield 1.0.0.
The Apache-2.0 boundary is deliberate (Pillar 2 / Epic #192): the recognition layer is meant to be
**forkable** so that if an upstream source is compromised, drivers can switch to another via
configuration. Keeping the ruleset Apache-2.0 while in this monorepo lets it move to its own repo
(gated on nothing now that the licensing is settled) with no relicensing step.

**Framing (non-negotiable, per the project framing discipline).** This ruleset is **empirical
measurement of the visible offer surface** — it encodes the information a driver already sees on
their own screen so gig.log can present it back to them on-device. It is **not** reverse-
engineering, model recovery, or algorithm characterization of any platform, and public-facing
descriptions of it must never suggest otherwise (the DoorDash ICA §15.4 prohibits reverse-
engineering; gig.log does not do that).
