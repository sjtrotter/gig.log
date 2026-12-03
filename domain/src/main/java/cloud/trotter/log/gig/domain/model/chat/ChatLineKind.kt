package cloud.trotter.log.gig.domain.model.chat

/**
 * What a chat line says, set by the producer that writes it, so a reader never matches its text (principle 5).
 * The bubble's log drops every kind but [NOTE], because it already shows each of the others as an event.
 */
enum class ChatLineKind {
    /** The committed offer outcome ("Offer accepted"), already an offer event in the log. */
    OFFER_OUTCOME,

    /** A tap acknowledgement ("Accepting…", "Declining…", the decline-race warning); the outcome follows. */
    ACTION_ACK,

    /** The state machine's shift-end line ("Shift ended. Earned …"), already shown by the shift's own figures. */
    SESSION_SUMMARY,

    /** Everything else. */
    NOTE,
}
