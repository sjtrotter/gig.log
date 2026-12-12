package cloud.trotter.log.gig.domain.pipeline

import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.NotificationIntent
import cloud.trotter.log.gig.domain.state.OfferIntent
import cloud.trotter.log.gig.domain.state.SessionIntent
import cloud.trotter.log.gig.domain.state.TaskIntent

/**
 * The contract the state machine advertises to the rule loader. Rules that
 * emit flow/mode values outside [SUPPORTED_FLOWS]/[SUPPORTED_MODES] are
 * rejected at load time. Rules that use effect verbs outside
 * [SUPPORTED_VERBS] or transition triggers outside [SUPPORTED_TRIGGERS]
 * are likewise rejected.
 *
 * [REQUIRED_FIELDS_BY_FLOW] and [EFFECT_INTENTS] extend this from "which vocabulary tokens are
 * legal" to "which parse fields a rule that uses a token must actually produce" (#762 D6/D1) —
 * the prerequisite-parsed-fields guard ADR-0002 §"What stays in Kotlin" always reserved for Kotlin.
 * They are enforced at compile time by `RuleCompiler`; see each field's doc. [CLICK_INTENTS] closes the
 * click-rule `intent` vocabulary the same way (#1322).
 */
object StateMachineContract {
    const val API_VERSION_MAJOR = 1
    const val API_VERSION_MINOR = 0

    val SUPPORTED_FLOWS: Set<String> = Flow.entries.map { it.wire }.toSet()
    val SUPPORTED_MODES: Set<String> = Mode.entries.map { it.wire }.toSet()
    /** `state.idleSurface` vocabulary (#1312). */
    val IDLE_SURFACES: Set<String> = cloud.trotter.log.gig.domain.state.IdleSurface.entries.map { it.wire }.toSet()

    /** `state.offerSurface` vocabulary (#1104/#1114) — see [cloud.trotter.log.gig.domain.state.OfferSurface]. */
    val SUPPORTED_OFFER_SURFACES: Set<String> = cloud.trotter.log.gig.domain.state.OfferSurface.entries.map { it.wire }.toSet()
    /** #1069: the `presentationIdentity` parse-literal vocabulary — how an offer rule keys a presentation when it parses no `assignmentId`. */
    const val PRESENTATION_IDENTITY_STORE = "store"
    const val PRESENTATION_IDENTITY_ECONOMICS = "economics"
    val SUPPORTED_PRESENTATION_IDENTITIES: Set<String> = setOf(PRESENTATION_IDENTITY_STORE, PRESENTATION_IDENTITY_ECONOMICS)
    const val QUOTE_BASIS_TOTAL = "total"
    const val QUOTE_BASIS_INCREMENTAL = "incremental"
    val SUPPORTED_QUOTE_BASES: Set<String> = setOf(QUOTE_BASIS_TOTAL, QUOTE_BASIS_INCREMENTAL)
    /** #1119 slice 1: rule-declared offer lifecycle vocabulary. */
    const val OFFER_SCOPE_STANDALONE = "standalone"
    const val OFFER_SCOPE_ADD_ON = "add_on"
    val SUPPORTED_OFFER_SCOPES: Set<String> = setOf(OFFER_SCOPE_STANDALONE, OFFER_SCOPE_ADD_ON)
    /**
     * #1601: a post_task rule's declaration that the receipt total it parses is the whole accepted offer's pay (the
     * platform's own statement of the offer, e.g. a receipt anchored on the platform's "This offer" label). Whole-job
     * settlement treats a receipt total as the offer's pay only on a read whose rule declares it; a platform that
     * declares nothing never settles.
     */
    const val RECEIPT_TOTAL_SCOPE_OFFER = "offer"
    val SUPPORTED_RECEIPT_TOTAL_SCOPES: Set<String> = setOf(RECEIPT_TOTAL_SCOPE_OFFER)
    /**
     * #1729: what an offer rule's parsed miles cover. `whole_trip` (also the undeclared default) is the whole route;
     * `delivery_leg` leaves out the drive to the store, which the app adds at the edge (store distance lookup) before the
     * one evaluation. The declaration alone decides it: no platform is special-cased anywhere.
     */
    const val DISTANCE_BASIS_WHOLE_TRIP = "whole_trip"
    const val DISTANCE_BASIS_DELIVERY_LEG = "delivery_leg"
    val SUPPORTED_DISTANCE_BASES: Set<String> = setOf(DISTANCE_BASIS_WHOLE_TRIP, DISTANCE_BASIS_DELIVERY_LEG)
    /**
     * Parse fields that are DECLARATIONS, not extractions (#1069): a literal whose value must come from the
     * listed vocabulary, load-validated per file by `RuleCompiler` (fail-loud, isolable) and offered as enum
     * constants by the census draft tool. A new declaration-only field is one entry here, never a compiler hook.
     */
    val PARSE_DECLARATION_LITERALS: Map<String, Set<String>> = mapOf(
        "presentationIdentity" to SUPPORTED_PRESENTATION_IDENTITIES,
        "quoteBasis" to SUPPORTED_QUOTE_BASES,
        "offerScope" to SUPPORTED_OFFER_SCOPES,
        "receiptTotalScope" to SUPPORTED_RECEIPT_TOTAL_SCOPES,
        "distanceBasis" to SUPPORTED_DISTANCE_BASES,
    )
    val SUPPORTED_VERBS: Set<String> = EffectVerb.entries.map { it.wire }.toSet()
    val SUPPORTED_TRIGGERS: Set<String> = TransitionTrigger.entries.map { it.wire }.toSet()

    /**
     * Per-flow **required parse fields** for `task:*` (and any other) flows (#762 D6). A SCREEN rule
     * (or branch, post parse-inheritance) that drives a listed [Flow] wire value must declare every
     * field named here in its `parse.fields` — the compiler enforces this even when the rule has NO
     * `parse` block at all (a missing block ⇒ empty declared set ⇒ the required fields are missing).
     * This is the field-level analog of `ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE`
     * (`:core:pipeline`), but keyed on the state-machine flow rather than the parse shape,
     * so a flow whose lifecycle handling depends on a field can't be driven by a rule that never
     * parses it.
     *
     * **Deliberately empty today, and that is the empirically correct content — not a placeholder.**
     * The map must "encode what's true, not aspirations": a field may be required for a flow ONLY if
     * **every** shipped rule that declares that flow already parses it. An audit of the fielded
     * rulesets (2026-07-14) found that **every** `task:*` flow has at least one legitimately
     * parse-less rule that declares it, so no field can be mandated without either breaking a
     * shipped rule or editing fielded rules to satisfy an aspiration (both forbidden by the #762
     * spec — prefer relaxing the set):
     *  - `task:pickup:navigation` — `doordash.screen.pickup_pre_arrival_multi` (a multi-order
     *    confirm-at-store screen with no single store name to parse) declares it with no `parse`.
     *  - `task:pickup:arrived` — many parse-less rules, incl. the GoPuff bin-scan branch of
     *    `doordash.screen.pickup_steps`, which is **deliberately** parse-less (no PII) and emits this
     *    flow; mandating a field here would break the #501 warehouse-batch anchor.
     *  - `task:dropoff:navigation` — `doordash.screen.dropoff_alcohol_id_intro` declares it with no
     *    `parse` (an instructional screen).
     *  - `task:dropoff:arrived` — many parse-less handoff/photo/pin screens.
     *  - `idle` — many parse-less "you're online" screens.
     *  - `offer:presented` / `post:task` / `session:ended` are already covered by the parse-**shape**
     *    contract (`REQUIRED_FIELDS_BY_SHAPE` for `offer`/`post_task`/`session_ended`), so a flow
     *    entry would be redundant.
     *
     * The **mechanism** is the durable deliverable: the day a flow gains a field that every rule
     * driving it parses, adding one line here makes the guard enforce it (with the no-parse-block
     * case covered). An empty set for a flow is fine; an empty map means no flow currently supports
     * a universally-satisfied requirement.
     */
    val REQUIRED_FIELDS_BY_FLOW: Map<String, Set<String>> = emptyMap()

    /**
     * **Effect-bearing** notification intents → the parse fields their effect consumer requires
     * (#762 D1). A NOTIFICATION rule (or branch) whose resolved `intent` is a key here must declare
     * every listed field in its `parse.fields`, or the compiler rejects it — closing the drift class
     * where a rule is *recognized* but then silently dropped because the Kotlin effect guard finds a
     * null field it needs (the live `uber.notification.tip_received` shape: recognized, parse block
     * with no fields, so `amount`/`storeName`/`deliveredAt` are all null and
     * `AppEffect.ProcessTipNotification` never fires).
     *
     * An intent **not** in this map is **informational by construction** and is always allowed with
     * no fields — that asymmetry is the OTA/data-driven-recognition contract ([NotificationIntent]).
     * The keys are the [NotificationIntent] SSOT constants; the field sets mirror exactly what
     * `EffectMap.diffNotification` reads before firing the effect.
     */
    val EFFECT_INTENTS: Map<String, Set<String>> = mapOf(
        NotificationIntent.ADDITIONAL_TIP to setOf("amount", "storeName", "deliveredAt"),
    )

    /**
     * The click intents the state layer branches on (#1322): offer accept and decline (`OfferLifecycle`,
     * `OfferAcceptance`, `OfferPool`, `OfferEffects`), delivery completion (`PlatformRegionStepper`) and the
     * end-of-shift requests (`SessionEndArm`). Each is the SSOT constant its consumer compares against, so a
     * rename on either side fails to compile or fails to load, never silently.
     */
    val STATE_CLICK_INTENTS: Set<String> = setOf(
        OfferIntent.ACCEPT,
        OfferIntent.DECLINE,
        TaskIntent.COMPLETE_DELIVERY,
        SessionIntent.END_SHIFT_CONFIRM,
        SessionIntent.GO_OFFLINE,
    )

    /**
     * The closed vocabulary of click-rule intents (#1322). A CLICK rule or branch whose resolved `intent` (the
     * explicit `intent`, or the name derived from the rule id when it has none) is not in this set is rejected by
     * `RuleCompiler`, and the whole file with it: a renamed intent would otherwise compile clean while the state
     * layer stops reacting to the tap. [STATE_CLICK_INTENTS] are the ones a Kotlin consumer reads; the literals
     * below are informational (recorded on the click observation, read by nothing in the state layer). A new click
     * intent is one entry here, in the editor schema's two click `intent` enums (`ClickIntentSchemaEnumPinTest`),
     * and a rules contract bump (`RulesContractPinTest`).
     */
    val CLICK_INTENTS: Set<String> = STATE_CLICK_INTENTS + setOf(
        "arrived_at_store",
        "delivered",
        "go_online",
        "initial_decline",
        "issue_with_order",
        "open_chat",
        "open_end_dash",
        "open_inbox",
        "order_verified",
        "resume_dash",
        "start_dash_set_end_time",
        "start_navigation",
        "submit_photo",
        "take_photo",
    )
}
