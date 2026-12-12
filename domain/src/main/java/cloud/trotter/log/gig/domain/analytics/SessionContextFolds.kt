package cloud.trotter.log.gig.domain.analytics

import cloud.trotter.log.gig.domain.model.event.payload.SessionEndSource
import cloud.trotter.log.gig.domain.state.Platform

/*
 * The session-context helpers every fold shares (moved out of `RecordFolds.kt`, size ceiling): the context lookup,
 * the liveness advance and the mileage endpoint rule.
 */

/**
 * The in-memory/hydrated context for [sid], or a synthesized `_unknown`-platform context when a
 * session-scoped event has no known DASH_START (fold started mid-session past the watermark, or
 * a lost start). A synthesized session degrades to a null-odometer / _unknown-platform row —
 * never a wrong one. [platformName] refines an `_unknown` platform when the event itself carries
 * one (DASH_STOP's #314 stamp) — whether that `_unknown` context is being synthesized here for
 * the first time, or was already synthesized by an EARLIER event in the session and is only now
 * being hydrated/matched by [sid] (a skipped/malformed DASH_START leaves the session `_unknown`
 * until its DASH_STOP arrives with the real platform; without this, the upgrade path only fired
 * for a brand-new context and an already-`_unknown` session stayed `_unknown` forever). Never
 * clobbers a REAL platform — only an `Unknown` one is eligible — and a [platformName] that itself
 * fails to resolve (or resolves back to [Platform.Unknown]) leaves the context untouched.
 *
 * `internal` top-level (not a `RecordFolds` member) so [LegFolds]'s leg-anchor handlers share the ONE
 * definition (#688 review Fix 6 file split) — a duplicate would be an SSOT divergence bug.
 */
internal fun resolveContext(
    context: SessionFoldContext?,
    sid: String,
    occurredAt: Long,
    platformName: String? = null,
): SessionFoldContext {
    val existing = context?.takeIf { it.sessionId == sid }
    if (existing != null) {
        if (existing.platform == Platform.Unknown && platformName != null) {
            val resolved = Platform.fromName(platformName)
            if (resolved != null && resolved != Platform.Unknown) {
                return existing.copy(platform = resolved)
            }
        }
        return existing
    }
    return SessionFoldContext(
        sessionId = sid,
        platform = platformName?.let { Platform.fromName(it) } ?: Platform.Unknown,
        startedAt = occurredAt,
        lastEventAt = occurredAt,
    )
}

/**
 * Advance liveness (open-session duration + inferred-close + odometer anchors). `internal` top-level so
 * both [RecordFolds] and [LegFolds] route through one definition (#688 review Fix 6).
 */
internal fun SessionFoldContext.advance(occurredAt: Long, odometer: Double?): SessionFoldContext =
    copy(
        lastEventAt = maxOf(lastEventAt, occurredAt),
        lastOdometer = endpointAfter(odometer),
    )

/**
 * #1708: the session's mileage endpoint after an event carrying [odometer]. An ended session's endpoint never
 * advances, so driving after its stop (a later event attributed to it, in this batch or after a rehydration) is never
 * booked to it.
 */
internal fun SessionFoldContext.endpointAfter(odometer: Double?): Double? =
    if (endedAt != null) lastOdometer else odometer ?: lastOdometer

/**
 * #1708: the session ended by a real stop. An inferred close (the projector's guess for a crash-orphaned shift when the
 * next one starts) is not confirmed: that shift's own `DASH_STOP`, if it comes, still measures and sets the endpoint.
 */
internal val SessionFoldContext.endConfirmed: Boolean
    get() = endedAt != null && endSource != SessionEndSource.INFERRED
