package cloud.trotter.log.gig.core.location

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #1729: blocking calls run one at a time on [dispatcher] (one thread), each checking its gate on that thread
 * immediately before it runs. A queued call runs only while its caller still waits for it and its gate says yes at
 * that moment: once the caller stops waiting (a timeout, a cancel), the unsent call is cancelled and never runs. A
 * call already running cannot be interrupted; its late answer is dropped.
 */
internal class GatedSerialCalls(dispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** [block]'s result, or null when [allowed] said no at the moment it would have run. Rethrows [block]'s failure. */
    suspend fun <T> call(allowed: () -> Boolean, block: () -> T): T? {
        val awaited = AtomicBoolean(true)
        val work = scope.async { if (awaited.get() && allowed()) block() else null }
        try {
            return work.await()
        } finally {
            awaited.set(false)
            work.cancel()
        }
    }
}
