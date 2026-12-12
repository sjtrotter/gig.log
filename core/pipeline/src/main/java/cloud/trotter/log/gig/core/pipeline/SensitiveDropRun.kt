package cloud.trotter.log.gig.core.pipeline

import timber.log.Timber
import java.util.Locale

/**
 * #1778: bounds [CaptureWriter]'s dasher-sensitive drop WARN to one per run of drops, modelled on the odometer
 * rejection streak. A sensitive screen left open redraws for as long as it stays up, and one WARN per dropped frame
 * flooded the exported log (1,681 identical lines for one 78-minute screen).
 *
 * A run is keyed by (`what`, the marker's log-safe id, rule id). Its first drop WARNs; a repeat logs at DEBUG, with
 * a WARN reminder every [REMINDER_EVERY] drops; a drop under a different key closes the run and opens a new one; a
 * capture call for the same `what` that passes the marker check closes it. Closing writes one INFO with the frame
 * count and the span. Times are the observations' own timestamps, never a wall clock. Lines carry the `what` label
 * (our constant), the [MarkerLogId] and the rule id only, never a marker or any tree text.
 *
 * Logging only: the caller still counts and drops every frame. Synchronized, because the writer is a singleton; the
 * clean-frame path reads one volatile field when no run is open.
 */
internal class SensitiveDropRun {

    private data class Key(val what: String, val markerId: String, val ruleId: String)

    @Volatile private var key: Key? = null
    private var frames = 0L
    private var startedAtMs = 0L

    /** One dropped frame; [markerId] is already the [MarkerLogId]. */
    @Synchronized
    fun onDrop(what: String, markerId: String, ruleId: String?, timestampMs: Long) {
        val next = Key(what, markerId, ruleId ?: "-")
        val open = key
        if (open == next) {
            frames++
            if (frames % REMINDER_EVERY == 0L) {
                Timber.tag(TAG).w(
                    String.format(
                        Locale.ROOT,
                        "Capture drop run: %s, marker id '%s', %d frames over %d s (ruleId=%s)",
                        next.what, next.markerId, frames, seconds(timestampMs), next.ruleId,
                    )
                )
            } else {
                Timber.tag(TAG).d("Capture drop run: %s, marker id '%s', frame %d", next.what, next.markerId, frames)
            }
            return
        }
        if (open != null) close(open, timestampMs)
        key = next
        frames = 1L
        startedAtMs = timestampMs
        Timber.tag(TAG).w(
            "Capture scrubbed: %s hit sensitive marker id '%s' (ruleId=%s) — entering a drop run",
            next.what, next.markerId, next.ruleId,
        )
    }

    /** A capture call for [what] passed the marker check: the screen changed, so an open run for [what] ends. */
    fun onPass(what: String, timestampMs: Long) {
        if (key?.what != what) return
        synchronized(this) {
            val open = key ?: return
            if (open.what == what) close(open, timestampMs)
        }
    }

    private fun close(open: Key, timestampMs: Long) {
        Timber.tag(TAG).i(
            String.format(
                Locale.ROOT,
                "Capture drop run ended: %s, marker id '%s', %d frames over %d s",
                open.what, open.markerId, frames, seconds(timestampMs),
            )
        )
        key = null
        frames = 0L
    }

    private fun seconds(nowMs: Long): Long = ((nowMs - startedAtMs) / 1000L).coerceAtLeast(0L)

    private companion object {
        const val TAG = "Pipeline"

        /** A run still open after this many drops WARNs again with its count. */
        const val REMINDER_EVERY = 100L
    }
}
