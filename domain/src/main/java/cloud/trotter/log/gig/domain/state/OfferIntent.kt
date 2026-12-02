package cloud.trotter.log.gig.domain.state

/**
 * Wire identifiers for the offer **accept / decline** intents. One source of truth shared by:
 * the ruleset click classification (`ClickFields.intent`), the HUD + notification action
 * dispatch ([cloud.trotter.log.gig.domain.pipeline.Observation.UiInput]), and the EffectMap
 * routing. Keep them here so a UI-dispatched intent and a rule-parsed intent never drift; a click rule may use
 * only an intent in [cloud.trotter.log.gig.domain.pipeline.StateMachineContract.CLICK_INTENTS] (#1322).
 */
object OfferIntent {
    const val ACCEPT = "accept_offer"
    const val DECLINE = "decline_offer"
}
