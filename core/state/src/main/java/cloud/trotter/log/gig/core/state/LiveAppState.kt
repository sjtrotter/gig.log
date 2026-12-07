package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.state.AppState

/**
 * #1239: the state machine's current [AppState], read at the moment an effect executes rather than the state the
 * effect was built from. `SideEffectEngine` reads it to check that an automated offer tap's offer is still the one on
 * screen. `:app` binds it to `StateManagerV2.state`.
 */
fun interface LiveAppState {
    fun current(): AppState
}
