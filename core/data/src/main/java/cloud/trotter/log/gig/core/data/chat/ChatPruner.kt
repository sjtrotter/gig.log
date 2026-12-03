package cloud.trotter.log.gig.core.data.chat

import cloud.trotter.log.gig.core.database.chat.ChatDao
import cloud.trotter.log.gig.core.database.chat.ChatRetention
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deletes bubble chat lines older than [ChatRetention.MAX_AGE], once per cold start. Only `chat_messages` is touched;
 * the event log and the read model are not. A failure logs and leaves the lines for the next start.
 */
@Singleton
class ChatPruner @Inject constructor(
    private val chatDao: ChatDao,
    private val clock: Clock,
) {
    /** Returns how many lines were deleted, or null when the delete failed. */
    suspend fun prune(): Int? = try {
        chatDao.deleteOlderThan(ChatRetention.cutoffMs(clock.millis())).also { deleted ->
            if (deleted > 0) {
                Timber.tag(TAG).i("Pruned %d chat lines older than %d days", deleted, ChatRetention.MAX_AGE.toDays())
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.tag(TAG).w("Chat prune failed: %s", error.javaClass.simpleName)
        null
    }

    private companion object {
        const val TAG = "Chat"
    }
}
