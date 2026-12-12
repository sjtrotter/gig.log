package cloud.trotter.log.gig.feature.bubble.formatters

import androidx.compose.ui.graphics.Color
import cloud.trotter.log.gig.core.designsystem.theme.AppColors
import cloud.trotter.log.gig.domain.state.PhaseColor

/**
 * Resolves a domain [PhaseColor] token to its concrete brand [Color] (#audit-12).
 *
 * The phase-presentation SSOT lives in pure-Kotlin `:domain` and names color
 * families as tokens; this is the single UI-side place that binds each token to
 * an `AppColors` field.
 */
fun PhaseColor.color(c: AppColors): Color = when (this) {
    PhaseColor.GOOD -> c.good
    PhaseColor.NEUTRAL -> c.neutral
    PhaseColor.OFFER -> c.stOffer
    PhaseColor.PICKUP -> c.stPickup
    PhaseColor.DROPOFF -> c.stDropoff
}
