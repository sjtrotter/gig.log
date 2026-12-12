package cloud.trotter.log.gig.domain.state

/**
 * Wire identifiers for task intents. One source of truth shared by the ruleset click
 * classification (`ClickFields.intent`) and the stepper, so parsed intent and state never drift.
 * A click rule may use only an intent in [cloud.trotter.log.gig.domain.pipeline.StateMachineContract.CLICK_INTENTS] (#1322).
 */
object TaskIntent {
    const val COMPLETE_DELIVERY = "complete_delivery"
}
