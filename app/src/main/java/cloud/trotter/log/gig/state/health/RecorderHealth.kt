package cloud.trotter.log.gig.state.health

import cloud.trotter.log.gig.state.effects.EngineHealth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** #917: what the bubble HUD reads about the recorder: its health, and the one restart control. */
interface RecorderHealth {
    val health: StateFlow<EngineHealth>

    /** Restart gig.log's process ([cloud.trotter.log.gig.restart.AppRelauncher]). */
    fun restart()

    companion object {
        /** Always healthy, restart does nothing: for view-model tests that wire no engine. */
        val RECORDING: RecorderHealth = object : RecorderHealth {
            override val health: StateFlow<EngineHealth> = MutableStateFlow(EngineHealth.HEALTHY)
            override fun restart() = Unit
        }
    }
}
