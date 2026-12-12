package cloud.trotter.log.gig.core.pipeline.notification.input

import android.service.notification.StatusBarNotification
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One notification handed to the pipeline. [alreadyShowing] marks one read from the active notifications when the
 * listener connected or its platform was enabled, rather than delivered as a post: the pipeline classifies it but
 * never relays it to the state machine.
 */
class NotificationPost(val sbn: StatusBarNotification, val alreadyShowing: Boolean)

@Singleton
class NotificationSource @Inject constructor() {
    private val _events = MutableSharedFlow<NotificationPost>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events = _events.asSharedFlow()

    /** True while the pipeline collects; a post emitted with no collector is lost. */
    val hasSubscriber: Boolean get() = _events.subscriptionCount.value > 0

    suspend fun awaitSubscriber() {
        _events.subscriptionCount.first { it > 0 }
    }

    fun emit(event: StatusBarNotification) {
        _events.tryEmit(NotificationPost(event, alreadyShowing = false))
    }

    fun emitAlreadyShowing(event: StatusBarNotification) {
        _events.tryEmit(NotificationPost(event, alreadyShowing = true))
    }
}
