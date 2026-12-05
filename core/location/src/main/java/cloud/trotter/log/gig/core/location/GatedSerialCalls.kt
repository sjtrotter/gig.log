package cloud.trotter.log.gig.core.location

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * #1729: blocking calls run one at a time on [dispatcher] (one thread), each checking its gate on that thread
 * immediately before it runs. A call queued behind a slow one whose gate closed meanwhile never runs: it returns null.
 * The caller may stop waiting (a timeout); the call then runs to its end on its own scope, or is skipped by its gate,
 * and its late answer is dropped. A blocking call cannot be cancelled, which is why the gate is read here.
 */
internal class GatedSerialCalls(dispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** [block]'s result, or null when [allowed] said no at the moment it would have run. Rethrows [block]'s failure. */
    suspend fun <T> call(allowed: () -> Boolean, block: () -> T): T? =
        scope.async { if (allowed()) block() else null }.await()
}
