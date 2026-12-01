package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.domain.capture.CaptureFileNames
import cloud.trotter.log.gig.domain.state.Platform
import timber.log.Timber
import java.util.EnumMap

/**
 * #1722: the limit on UNKNOWN screen captures saved to disk (debug builds only), kept per platform.
 *
 * [UnknownSuppressor] (inside `FrameGate`) is one budget shared by every platform, and it also feeds recognition
 * health, the shadow worker and the census. Once one busy platform spent its 200 slots, every other platform's new
 * screens were lost from disk for hours. This limiter decides only what is SAVED: each platform gets its own
 * exact-layout dedup ([UiNode.stableHash], text-free), its own burst cap and its own quiet re-arm, so one platform
 * can never block another. `FrameGate` is unchanged and still gates everything else.
 *
 * Per platform: a [layoutMemory]-entry LRU of layout hashes (a hit refreshes recency), a [burstCap] of saved layouts,
 * and a re-arm after [quietGapMs] with no eligible attempt on THAT platform (a skipped attempt is an attempt, so a
 * flood stays closed). The anchor never moves backwards (`maxOf`), as in [UnknownSuppressor]. Driven by the
 * observation timestamp, never a wall clock.
 *
 * Callers consult it only when the capture bus is enabled, so release (the no-op bus) never touches this state.
 */
internal class UnknownCaptureLimiter(
    private val layoutMemory: Int = LAYOUT_MEMORY,
    private val burstCap: Int = BURST_CAP,
    private val quietGapMs: Long = QUIET_GAP_MS,
    private val maxLoggedSkips: Int = MAX_LOGGED_SKIPS,
) {
    enum class Decision { SAVE, SKIP_DUPLICATE, SKIP_CAP }

    private inner class Lane {
        val seen = object : LinkedHashMap<Int, Unit>(layoutMemory, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Unit>): Boolean = size > layoutMemory
        }
        var saved = 0
        var skippedNew = 0
        var capLogged = false
        var lastAttemptMs = 0L
        val loggedSkips = HashSet<Int>()
    }

    private val lanes = EnumMap<Platform, Lane>(Platform::class.java)

    /**
     * Decides whether to save an UNKNOWN screen `FrameGate` refused (sensitive vetoes already passed). A
     * [Decision.SAVE] spends a slot; give it back with [refund] when the bus writes nothing.
     */
    @Synchronized
    fun decide(platform: Platform, layoutHash: Int, nowMs: Long): Decision {
        val lane = touch(platform, nowMs)
        if (lane.seen.containsKey(layoutHash)) {
            lane.seen[layoutHash] = Unit // refresh recency
            return Decision.SKIP_DUPLICATE
        }
        if (lane.saved >= burstCap) {
            lane.skippedNew++
            logSkip(platform, lane, layoutHash)
            return Decision.SKIP_CAP
        }
        lane.seen[layoutHash] = Unit
        lane.saved++
        return Decision.SAVE
    }

    /**
     * Records an UNKNOWN screen `FrameGate` admitted, after its offer. It is never refused here: that path writes, and
     * holds its census envelope, exactly as before #1722, and the gate's own cap bounds it. Every file it [written]
     * spends a slot, a remembered layout included (the bus dedups the admitted and disk-only paths apart, so one
     * layout can produce a file on each), so the cap counts files. An unwritten frame is remembered, not charged.
     */
    @Synchronized
    fun recordAdmitted(platform: Platform, layoutHash: Int, nowMs: Long, written: Boolean) {
        val lane = touch(platform, nowMs)
        lane.seen[layoutHash] = Unit // add or refresh recency
        if (written) lane.saved++
    }

    /**
     * The bus did not write a frame [decide] answered [Decision.SAVE] for (its own seen-set deduped it): give the
     * slot back. The layout stays remembered, since the bus would refuse it again.
     */
    @Synchronized
    fun refund(platform: Platform) {
        val lane = lanes[platform] ?: return
        if (lane.saved > 0) lane.saved--
    }

    /** The platform's lane, re-armed after a quiet gap, with its quiet anchor advanced (never backwards). */
    private fun touch(platform: Platform, nowMs: Long): Lane {
        val lane = lanes.getOrPut(platform) { Lane() }
        if (lane.lastAttemptMs != 0L && nowMs - lane.lastAttemptMs > quietGapMs) rearm(platform, lane, nowMs)
        lane.lastAttemptMs = maxOf(lane.lastAttemptMs, nowMs)
        return lane
    }

    private fun rearm(platform: Platform, lane: Lane, nowMs: Long) {
        if (lane.saved > 0 || lane.skippedNew > 0) {
            Timber.tag(TAG).d(
                "UNKNOWN capture cap re-armed: platform=%s after %d min quiet (saved=%d skippedNewLayouts=%d)",
                platform.wire, (nowMs - lane.lastAttemptMs) / 60_000, lane.saved, lane.skippedNew,
            )
        }
        lane.saved = 0
        lane.skippedNew = 0
        lane.capLogged = false
        lane.loggedSkips.clear()
    }

    /** One WARN per platform per burst, then one DEBUG per distinct skipped layout, bounded; never screen text. */
    private fun logSkip(platform: Platform, lane: Lane, layoutHash: Int) {
        if (!lane.capLogged) {
            lane.capLogged = true
            Timber.tag(TAG).w(
                "UNKNOWN capture cap (%d) reached for %s — skipping its new layouts until a %d-min quiet gap",
                burstCap, platform.wire, quietGapMs / 60_000,
            )
        }
        if (lane.loggedSkips.size < maxLoggedSkips && lane.loggedSkips.add(layoutHash)) {
            Timber.tag(TAG).d(
                "UNKNOWN capture skipped (cap): platform=%s layout=%s",
                platform.wire, CaptureFileNames.hashHex(layoutHash),
            )
        }
    }

    companion object {
        private const val TAG = "Pipeline"

        /** Layout hashes remembered per platform for exact-layout dedup. */
        const val LAYOUT_MEMORY = 32

        /** Saved UNKNOWN screens per platform per burst. */
        const val BURST_CAP = 300

        /** A platform with no eligible UNKNOWN screen for this long re-arms its cap. */
        const val QUIET_GAP_MS = 30 * 60 * 1000L

        /** Distinct skipped layouts logged per platform per burst; past this they are only counted. */
        const val MAX_LOGGED_SKIPS = 512
    }
}
