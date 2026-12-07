package cloud.trotter.log.gig.state.effects

/**
 * #917: whether the effect engine is saving what the state machine decides. The drain worker is the only writer of
 * `app_events`, so anything but [HEALTHY] means shifts and pay are not being recorded.
 */
enum class EngineHealth {
    HEALTHY,

    /** Work is pending and nothing has drained for the stall threshold. Clears once the backlog has drained. */
    STALLED,

    /** The drain worker ended without the engine being closed: nothing will drain again in this process. */
    STOPPED,
}
