package cloud.trotter.log.gig.core.database.chat

import java.time.Duration

/** How long a bubble chat line is kept. The prune runs once per cold start (`ChatPruner`). */
object ChatRetention {
    val MAX_AGE: Duration = Duration.ofDays(30)

    /**
     * The oldest timestamp a line may carry and stay. [ChatDao.deleteOlderThan] removes lines stamped strictly before
     * it, so a line exactly [MAX_AGE] old survives until the next cold start.
     */
    fun cutoffMs(nowMs: Long): Long = nowMs - MAX_AGE.toMillis()
}
