package cloud.trotter.log.gig.feature.bubble.hud

import cloud.trotter.log.gig.domain.model.cards.CardStack
import cloud.trotter.log.gig.domain.model.cards.FlowCardSnapshot
import cloud.trotter.log.gig.domain.state.Task
import cloud.trotter.log.gig.domain.state.TaskPhase

object WaitingAnchor {
    /**
     * [resumedAt] is the region's `lastResumedAt` (#1347), the end of the shift's latest pause, so
     * paused minutes never count. A declined or expired offer is not an edge.
     */
    fun resolve(sessionStartedAt: Long?, tasks: List<Task>, stack: CardStack, resumedAt: Long? = null): Long? {
        val start = sessionStartedAt ?: return null
        val ownJobs = tasks.mapTo(HashSet()) { it.jobId }
        val completions = tasks.asSequence()
            .mapNotNull { task ->
                task.unassignedAt ?: task.completedAt?.takeIf { task.phase == TaskPhase.DROPOFF }
            } + stack.completed.asSequence()
            .filterIsInstance<FlowCardSnapshot.PostTask>()
            // A merged two-dash stack carries the other dash's receipts; only a receipt for a job this
            // region knows (its own tasks) moves this wait.
            .filter { it.jobId in ownJobs }
            .mapNotNull { it.phaseEndedAt }
        return (completions + sequenceOf(start) + listOfNotNull(resumedAt).asSequence())
            .filter { it >= start }.maxOrNull()
    }
}
