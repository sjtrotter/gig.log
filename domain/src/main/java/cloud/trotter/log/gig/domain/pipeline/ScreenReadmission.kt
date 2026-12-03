package cloud.trotter.log.gig.domain.pipeline

import cloud.trotter.log.gig.domain.state.Platform

/**
 * Lets the effect engine ask the accessibility pipeline to look at a platform's screen again (#1056).
 *
 * The pipeline's frame gate drops a screen frame identical to the last one it admitted, so after a
 * confirmed resume the unchanged idle screen never reaches the state machine and a running total parked
 * before the pause cannot be confirmed. [readmit] forgets that last screen identity when it is
 * [platform]'s, so the next identical frame is admitted once. The notification gate is untouched.
 * `AccessibilityPipeline` (`:core:pipeline`) owns it.
 */
fun interface ScreenReadmission {
    fun readmit(platform: Platform)
}
