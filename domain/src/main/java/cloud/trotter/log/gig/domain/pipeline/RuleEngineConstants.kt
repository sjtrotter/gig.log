package cloud.trotter.log.gig.domain.pipeline

/**
 * Version constants for the rule engine (ADR-0003 Layer 3).
 */
object RuleEngineConstants {
    const val VERSION = 1
    const val MAX_SUPPORTED_FORMAT_VERSION = 2

    /**
     * The `format_version` a `<platform>_shadow` rules file declares (#1630). It is above
     * [MAX_SUPPORTED_FORMAT_VERSION], so a reader built before shadow files rejects the file, and only
     * the shadow reader accepts it, for `_shadow` files alone. The matchers build writes the same
     * number; `ShadowFormatVersionPinTest` (`:core:pipeline`) holds the two equal.
     */
    const val SHADOW_FORMAT_VERSION = MAX_SUPPORTED_FORMAT_VERSION + 1

    /**
     * The rules feed's `contract` number (#1568, ADR-0013): the version of the vocabulary the rule
     * compiler accepts. A rules manifest whose contract this app does not support is refused and
     * the last good rules stay. `RulesContractPinTest` (`:core:pipeline`) fails when the
     * vocabulary changes, so a change bumps this number or re-pins it on purpose.
     *
     * 2: an `offer` parse block no longer has to declare the platform's time (#1712). A rule that
     * omits it loads here and fails on an app built for contract 1.
     *
     * 3: the `isScreenReaderFocusable` node predicate and the redact entry's `keepExact` labels (#1730). A
     * rule using the predicate fails to load on a contract-2 app.
     *
     * 4: a named parse field may carry `optional` (#1049). A contract-3 compiler ignores the key, but a contract-3
     * remote admission refuses a hashed notification customer field that carries it.
     *
     * 5: the `isEditable` node predicate and the redact entry's `maskSubtree` flag (#1228). A rule using the
     * predicate fails to load on a contract-4 app, which would also ignore `maskSubtree` and mask only the input node.
     */
    const val RULES_CONTRACT = 5
}
