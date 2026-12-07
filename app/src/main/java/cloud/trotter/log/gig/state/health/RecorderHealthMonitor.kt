package cloud.trotter.log.gig.state.health

import cloud.trotter.log.gig.notice.RecorderHealthNotifier
import cloud.trotter.log.gig.restart.AppRelauncher
import cloud.trotter.log.gig.state.effects.EngineHealth
import cloud.trotter.log.gig.state.effects.SideEffectEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * #917: the dasher-visible half of the engine's health. One high-importance notification per incident, raised when
 * the engine stalls or stops and withdrawn once its backlog has drained; the HUD reads [health] directly. Neither the
 * alarm nor the HUD goes through the effect queue it reports on.
 */
@Singleton
class RecorderHealthMonitor internal constructor(
    override val health: StateFlow<EngineHealth>,
    private val notifier: RecorderHealthNotifier,
    private val relauncher: AppRelauncher,
) : RecorderHealth {

    @Inject
    constructor(
        engine: SideEffectEngine,
        notifier: RecorderHealthNotifier,
        relauncher: AppRelauncher,
    ) : this(engine.health, notifier, relauncher)

    /** Watch the engine from [scope], the application's own. A notice left by an earlier process is withdrawn first. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            notifier.clear()
            var open = false
            health.collect { state ->
                if (state != EngineHealth.HEALTHY && !open) {
                    open = true
                    Timber.tag(TAG).w("Recorder alarm raised: effect engine %s", state)
                    notifier.post()
                } else if (state == EngineHealth.HEALTHY && open) {
                    open = false
                    Timber.tag(TAG).i("Recorder alarm cleared: the effect backlog drained")
                    notifier.clear()
                }
            }
        }
    }

    override fun restart() {
        relauncher.relaunch()
    }

    private companion object {
        const val TAG = "Effects"
    }
}
