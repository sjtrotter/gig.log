package cloud.trotter.log.gig.domain.pipeline

import cloud.trotter.log.gig.domain.state.Platform

/**
 * Lets the effect engine ask the accessibility pipeline to look at a platform's screen again (#1056).
 *
 * The pipeline's frame gate drops a screen frame identical to the last one it admitted, so after a
 * confirmed resume the unchanged idle screen never reaches the state machine and a running total parked
 * before the pause cannot be confirmed. [readmit] re-reads the window and admits [platform]'s first frame
 * READ strictly after [after] once, even if identical. [after] is the resume instant, the `since` the settle
 * gate re-based the park to, so the gate and the park's confirmation share one strict boundary. The
 * notification gate is untouched.
 * `AccessibilityPipeline` (`:core:pipeline`) owns it.
 */
fun interface ScreenReadmission {
    fun readmit(platform: Platform, after: Long)
}
