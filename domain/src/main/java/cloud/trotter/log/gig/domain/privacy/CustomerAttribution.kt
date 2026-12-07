package cloud.trotter.log.gig.domain.privacy

/**
 * #1320 — the ONE structured detector for DoorDash's customer attribution line, the fused header the issue sub-flow
 * sheets and the stacked-order picker render (`pickup_issue_menu`, `dropoff_issue_resolution`, `dropoff_help_menu`,
 * `pickup_order_picker`): `For <customer> • <store>` and `For <customer> by <h:mm>`.
 *
 * A bare `For ` is chrome-ambiguous (#1064: `For the next 3 days`, `For loose produce, scan…`), so it is never a
 * marker on its own. The line counts only with its structural tail: a `•` followed by a non-blank store, or a final
 * ` by <h:mm>` due time (optional AM/PM). The customer slot must be non-blank and not already a mask token
 * (`For [redacted] • Store` is a rule's own output). Customer slot content is not shape-checked, so a first name
 * alone, a Unicode name or an ALL-CAPS name all count.
 *
 * Two readers, one owner: the runtime recognized-envelope belt (`CustomerTextMarkers.scrubRecognized`) masks the
 * remainder after the kept `For `, and the corpus intake (`PiiShapes.customerLeadIn`, which the committed-corpus guard
 * and the census filter also read) keeps the same `For ` and masks the same remainder. The store goes with the
 * customer: the mask covers everything after the lead-in, like every other intake lead-in.
 */
object CustomerAttribution {

    /** The kept lead-in. Matched case-insensitively; the source casing is kept. */
    const val LEAD_IN: String = "For "

    private const val BULLET = '•'
    private const val BY = " by "

    /** The due time after ` by ` — `12:28`, `7:45 PM`, `7:45pm`, `7:45 p.m.` — and nothing after it. */
    private val DUE_TIME = Regex("""\d{1,2}:\d{2}(?:\s?[AaPp]\.?[Mm]\.?)?\s*""")

    /** True when [text] opens with [LEAD_IN] and its tail is a raw attribution ([isAttributionTail]). */
    fun isRawAttribution(text: String): Boolean =
        text.startsWith(LEAD_IN, ignoreCase = true) && isAttributionTail(text.substring(LEAD_IN.length))

    /** True when [tail] (the text after `For `) is `<customer> • <store>` or `<customer> by <h:mm>` with a raw customer. */
    fun isAttributionTail(tail: String): Boolean {
        val bullet = tail.indexOf(BULLET)
        val customer = if (bullet >= 0) {
            if (tail.substring(bullet + 1).isBlank()) return false
            tail.substring(0, bullet)
        } else {
            val by = tail.lastIndexOf(BY, ignoreCase = true)
            if (by < 0 || !DUE_TIME.matches(tail.substring(by + BY.length).trimStart())) return false
            tail.substring(0, by)
        }
        val name = customer.trim()
        return name.isNotEmpty() && !MaskTokens.isMask(name)
    }

    /** [text] with everything after the kept lead-in replaced by the plain mask when it is a raw attribution; else [text]. */
    fun mask(text: String): String =
        if (isRawAttribution(text)) text.substring(0, LEAD_IN.length) + MaskTokens.REDACTED else text
}
