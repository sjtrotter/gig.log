package cloud.trotter.log.gig.domain.config

/**
 * Defines the core behavior of the gig.log automation pipeline.
 *
 * Platform-agnostic vocabulary (#762 D12): [PROTECT_STATUS] is the generic
 * "keep my acceptance-rate-based standing high" goal — not any one platform's
 * program name (DoorDash "Platinum", Uber "Pro", etc.). This enum is a
 * wizard-UI selection only; it is never persisted — the wizard maps it to the
 * Boolean `protectStatsMode` strategy pref on Finish and rebuilds it from that
 * pref on load, so renaming a constant carries no migration hazard. The two
 * choices are the two that save something different (#1479): [CHERRY_PICKER]
 * marks offers against the targets, [PROTECT_STATUS] also turns the protect mode on.
 */
enum class OfferStrategy { CHERRY_PICKER, PROTECT_STATUS }
