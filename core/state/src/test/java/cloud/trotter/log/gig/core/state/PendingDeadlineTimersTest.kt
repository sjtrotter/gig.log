package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.pipeline.Observation
import cloud.trotter.log.gig.domain.pipeline.ObservationPayload
import cloud.trotter.log.gig.domain.state.ParsedFields
import cloud.trotter.log.gig.domain.pipeline.TimeoutType
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.DestructiveKind
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.PendingDestructive
import cloud.trotter.log.gig.domain.state.PendingModeResume
import cloud.trotter.log.gig.domain.state.PendingSessionPay
import cloud.trotter.log.gig.domain.state.PendingWake
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.domain.state.mintWakeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1054 part 2 — [pendingDeadlineTimers], the enumeration of what crash recovery RE-ARMS.
 *
 * The destructive grace, the pause-safety net, the store-less hold and (since #1076) the presented
 * offer's expiry. Everything else deadline-bearing is dropped as stale evidence by [recoveryHygiene]
 * (the settle park, the graced resume) or lives only in a timer's payload and is not recovered
 * (`SETTLE_UI`). These tests
 * pin the boundary in both directions, because the tempting
 * mistake in either is silent: enumerate one more and a phantom dash gets minted, enumerate one
 * fewer and a dash never ends.
 *
 * Pure and platform-agnostic: it states deadlines and never durations (a duration is a wall-clock
 * question, answered where the timer is actually scheduled), and every platform it names comes from
 * the region itself.
 */
class PendingDeadlineTimersTest {

    private fun region(
        platform: Platform,
        destructive: PendingDestructive? = null,
        modeResume: PendingModeResume? = null,
        park: PendingSessionPay? = null,
        session: Session? = Session("live", startedAt = 100L),
        pauseSafety: PendingWake? = null,
    ) = PlatformRegion(
        platform = platform,
        mode = Mode.Online,
        session = session,
        pendingDestructive = destructive,
        pendingModeResume = modeResume,
        pendingSessionPay = park,
        pauseSafety = pauseSafety,
    )

    private fun state(vararg regions: PlatformRegion) = AppState(
        regions = Regions(platforms = regions.associateBy { it.platform }),
        // The newest observation this state has seen — `recoveryHygiene`'s `lastSeen` anchor. Set
        // to the graces' arm time so `observed == 0` and a full window is served live by default;
        // the serve-live cases below move it deliberately.
        timestamp = 10_500L,
    )

    private val destructive = PendingDestructive(
        kind = DestructiveKind.SESSION_END, since = 10_500L, deadline = 20_500L,
        wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second,
    )
    private val modeResume = PendingModeResume(since = 11_000L, deadline = 19_000L, wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second)
    private val park = PendingSessionPay(16.70, 12_000L, 15_000L, Flow.Idle, wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second)

    /** "Now" at the moment of the restore — far past every deadline above. */
    private val NOW = 1_000_000L

    /**
     * (type, platform, deadline) — what an enumeration test is actually about. The `wakeId` is
     * MINTED by the hygiene, so it is not a fixture value; it gets its own test below.
     */
    private fun List<PendingDeadline>.described() = map { Triple(it.type, it.platform, it.deadline) }

    @Test
    fun `a state with no pendings enumerates nothing`() {
        assertTrue(state(region(Platform.DoorDash)).pendingDeadlineTimers().isEmpty())
        assertTrue("and an empty state is total, not an error", AppState().pendingDeadlineTimers().isEmpty())
    }

    @Test
    fun `a restored destructive grace enumerates its GRACE_COMMIT deadline`() {
        assertEquals(
            listOf(Triple(TimeoutType.GRACE_COMMIT, Platform.DoorDash, 20_500L)),
            state(region(Platform.DoorDash, destructive = destructive)).pendingDeadlineTimers().described(),
        )
    }

    @Test
    fun `job abandon hygiene re-arms full partial and elapsed windows with original provenance`() {
        val platform = Platform.entries.first { it != Platform.Unknown }
        val pending = PendingDestructive(DestructiveKind.JOB_ABANDON,
            since = 10_500L, deadline = 15_500L, armedFromFlow = Flow.TaskUnassigned,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = (1L) - 1L).mintWakeId().second, windowFrom = 10_500L)
        for ((lastSeen, remaining) in listOf(10_500L to 5_000L, 12_500L to 3_000L, 16_500L to 0L)) {
            val original = state(region(platform, destructive = pending).copy(wakeSeq = 1L))
                .copy(timestamp = lastSeen)
            val cleaned = original.recoveryHygiene(nowMs = NOW)
            val kept = cleaned.regions.platforms.getValue(platform).pendingDestructive!!
            assertEquals(pending.kind, kept.kind)
            assertEquals(pending.since, kept.since)
            assertEquals(pending.armedFromFlow, kept.armedFromFlow)
            assertEquals(pending.windowFrom, kept.windowFrom)
            assertEquals(NOW, kept.servedFrom)
            assertEquals(NOW + remaining, kept.deadline)
            assertTrue(kept.wakeId.value != pending.wakeId.value)
            val timer = cleaned.pendingDeadlineTimers().single()
            assertEquals(TimeoutType.GRACE_COMMIT, timer.type)
            assertEquals(platform, timer.platform)
            assertEquals(kept.deadline, timer.deadline)
            assertEquals(ObservationPayload.GraceWake(kept.wakeId.value), timer.payload)
        }
    }

    @Test
    fun `a graced resume is NEVER enumerated, with a session or without one`() {
        // #1054 round 3. Round 2 guarded this on `session != null`, reasoning that a session-less
        // resume would MINT a phantom dash (`applyModeTransition(…, Online)` mints when there is
        // none) while one with a live session was a real commitment. Both halves were wrong: the
        // guard suppressed only the RE-ARM, leaving the resume installed for the tail's own
        // replayed timer or any later observation to commit; and even with a live session, a
        // resume's window is 8 s of UN-CONTRADICTED observation, so committing it after a restart
        // asserts that dead process time was nobody contradicting it — and the commit CANCELS the
        // `SESSION_PAUSED_SAFETY` net on its way through `diffMode`. [recoveryHygiene] drops it
        // outright now; there is nothing left here to enumerate either way.
        for (session in listOf(Session("live", startedAt = 100L), null)) {
            assertTrue(
                "a resume is evidence, not a commitment (session = $session)",
                state(region(Platform.DoorDash, modeResume = modeResume, session = session))
                    .pendingDeadlineTimers().isEmpty(),
            )
        }
    }

    @Test
    fun `a restored settle park is NOT enumerated - it is dropped, not re-armed`() {
        assertTrue(
            "a park is pre-crash evidence; re-arming its timer would wake a figure nothing can " +
                "contradict — the drop rule owns it",
            state(region(Platform.DoorDash, park = park)).pendingDeadlineTimers().isEmpty(),
        )
    }

    @Test
    fun `a destructive grace is enumerated even on a SESSION-LESS region`() {
        // The one thing that IS re-armed, and unconditionally. A `SESSION_END` with no session is
        // already a no-op at commit, so the re-arm costs one inert fire at worst — and unlike the
        // other two, its commit fails toward the SAFE side: it ends a dash that in all likelihood
        // really did end, rather than inventing one.
        assertEquals(
            listOf(Triple(TimeoutType.GRACE_COMMIT, Platform.DoorDash, 20_500L)),
            state(region(Platform.DoorDash, destructive = destructive, session = null))
                .pendingDeadlineTimers().described(),
        )
    }

    @Test
    fun `a region holding every pending enumerates only the two that are re-armed`() {
        val enumerated = state(
            region(
                Platform.DoorDash,
                destructive = destructive,
                modeResume = modeResume,
                park = park,
                pauseSafety = PendingWake(40_000L, PlatformRegion(Platform.DoorDash, wakeSeq = (3L) - 1L).mintWakeId().second),
            ),
        ).pendingDeadlineTimers().described()

        assertEquals(
            listOf(
                Triple(TimeoutType.GRACE_COMMIT, Platform.DoorDash, 20_500L),
                Triple(TimeoutType.SESSION_PAUSED_SAFETY, Platform.DoorDash, 40_000L),
            ),
            enumerated,
        )
    }

    @Test
    fun `the pause-safety net is enumerated AS-IS, dead time included`() {
        // #1054 round 4. Unlike a destructive grace — which observes nothing while the process is
        // dead, so `recoveryHygiene` serves its remaining window live — this countdown belongs to
        // the PLATFORM and ran on the platform's clock throughout. A deadline already past is a
        // real fact, and firing at once (ending the dash) is the designed outcome: it is the fix
        // for a pocketed phone whose countdown ended overnight, leaving a session the next
        // morning's dash would RESUME.
        assertEquals(
            listOf(Triple(TimeoutType.SESSION_PAUSED_SAFETY, Platform.DoorDash, 1_000L)),
            state(region(Platform.DoorDash, pauseSafety = PendingWake(1_000L, PlatformRegion(Platform.DoorDash, wakeSeq = (2L) - 1L).mintWakeId().second)))
                .pendingDeadlineTimers().described(),
        )
    }

    @Test
    fun `each platform's pendings carry that platform, never a literal`() {
        val enumerated = state(
            region(Platform.DoorDash, destructive = destructive),
            region(Platform.Uber, destructive = destructive.copy(deadline = 30_000L)),
        ).pendingDeadlineTimers().described()

        assertEquals(
            setOf(
                Triple(TimeoutType.GRACE_COMMIT, Platform.DoorDash, 20_500L),
                Triple(TimeoutType.GRACE_COMMIT, Platform.Uber, 30_000L),
            ),
            enumerated.toSet(),
        )
    }

    // =====================================================================
    // #1054 round 3 — the hygiene half of the same rule
    // =====================================================================

    @Test
    fun `recoveryHygiene drops the park and the resume on every region, keeping the destructive grace`() {
        val cleaned = state(
            region(Platform.DoorDash, destructive = destructive, modeResume = modeResume, park = park),
            region(Platform.Uber, modeResume = modeResume, park = park),
        ).recoveryHygiene(nowMs = NOW)

        for ((platform, region) in cleaned.regions.platforms) {
            assertNull("the park is stale evidence on $platform", region.pendingSessionPay)
            assertNull("so is the resume on $platform", region.pendingModeResume)
        }
        val kept = cleaned.regions.platforms.getValue(Platform.DoorDash).pendingDestructive
        assertEquals("the decision in flight survives, and its arm time is untouched (#732)", 10_500L, kept?.since)
    }

    // =====================================================================
    // #1054 round 4 — a restored destructive grace serves its REMAINING window live
    // =====================================================================

    @Test
    fun `a grace that observed none of its window is re-based to a FULL window from now`() {
        // The state's own `timestamp` (its newest observation) equals the grace's `since`, so
        // nothing was observed before the process died. Dead time is not un-contradicted time: the
        // collapsed receipt's expansion (#1033) and the misrecognized summary's contradicting task
        // frame (#431) can both still land, and before round 4 a restored grace re-armed at the
        // 1 ms floor and committed before any live frame could arrive.
        val cleaned = state(region(Platform.DoorDash, destructive = destructive))
            .recoveryHygiene(nowMs = NOW)

        val kept = cleaned.regions.platforms.getValue(Platform.DoorDash).pendingDestructive!!
        assertEquals("the full 10 s window, re-based onto now", NOW + 10_000L, kept.deadline)
        assertEquals("`since` never moves — #732 stamps the commit at it", 10_500L, kept.since)
        assertEquals(
            "and the enumerator re-arms the re-based deadline, not the stale one",
            listOf(Triple(TimeoutType.GRACE_COMMIT, Platform.DoorDash, NOW + 10_000L)),
            cleaned.pendingDeadlineTimers().described(),
        )
    }

    @Test
    fun `a partly-observed window is re-based to only what is LEFT`() {
        // 4 s of the 10 s window elapsed with frames landing before the crash; 6 s remain.
        val cleaned = state(region(Platform.DoorDash, destructive = destructive))
            .copy(timestamp = 14_500L)
            .recoveryHygiene(nowMs = NOW)

        assertEquals(
            NOW + 6_000L,
            cleaned.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    @Test
    fun `a window already fully elapsed re-bases to now, not to the past`() {
        val cleaned = state(region(Platform.DoorDash, destructive = destructive))
            .copy(timestamp = 25_000L)
            .recoveryHygiene(nowMs = NOW)

        assertEquals(
            "clamped at zero remaining — the engine's 1 ms floor then fires it immediately",
            NOW,
            cleaned.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    /** A frame at [at], for the installer's `obs` (only its timestamp is read). */
    private fun frame(at: Long) = Observation.Screen(
        timestamp = at, captureId = null, ruleId = "doordash.screen.test",
        metadata = ReplayMetadata.EMPTY, flow = Flow.Idle, modeHint = null,
        parsed = ParsedFields.None,
    )

    @Test
    fun `a tighten RE-ANCHORS servedFrom, so the next recovery serves the window it granted`() {
        // Astra's finding 4. A restored grace carries `servedFrom = 100 000` and deadline 110 000;
        // the clock steps back and a summary frame at 90 000 tightens it to 92 500, correctly
        // minting a new id. Keeping the old anchor made the NEXT recovery compute
        // `observed = max(90 000 − 100 000, 0) = 0` and `remaining = max(92 500 − 100 000, 0) = 0`,
        // committing a window that had never been served at all. A live tighten replaces the
        // window, so it re-anchors on `since`.
        val restored = PendingDestructive(
            kind = DestructiveKind.SESSION_END,
            since = 10_000L,
            deadline = 110_000L,
            servedFrom = 100_000L,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = (4L) - 1L).mintWakeId().second,
        )
        val region = region(Platform.DoorDash, destructive = restored)

        val tightened = region
            .withWakeIdIfDeadlineMoved(restored, WindowStart.Live(90_000L)) { wakeId ->
                restored.copy(deadline = 92_500L, authoritative = true, wakeId = wakeId)
            }
            .pendingDestructive!!
        assertNull("the stale anchor is cleared by the move", tightened.servedFrom)
        assertNotEquals("and the moved deadline is a new pending to its timer", 4L, tightened.wakeId.value)

        // Crash immediately; the next recovery must serve the 2.5 s the tighten granted.
        val next = state(region(Platform.DoorDash, destructive = tightened))
            .copy(timestamp = 90_000L)
            .recoveryHygiene(nowMs = 95_000L)

        assertEquals(
            "95 000 + 2 500, not an immediate commit",
            97_500L,
            next.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    @Test
    fun `a tighten that moves BEHIND since still serves its own window`() {
        // Astra's round-6 finding 1. Round 6 cleared `servedFrom` on a move and fell back to
        // `since` — which is fine while the clock runs forward, and wrong after a rollback. Here
        // `since = 100 000`, a restore at 101 000 sets deadline 111 000, and then the clock steps
        // back and a summary frame at 97 000 tightens to 99 500. Measured from `since` the next
        // recovery computes `observed = max(97 000 − 100 000, 0) = 0` and
        // `remaining = max(99 500 − 100 000, 0) = 0` — an immediate commit of an entirely UNSERVED
        // 2 500 ms window. `windowFrom` anchors it at the frame that granted it.
        val restored = PendingDestructive(
            kind = DestructiveKind.SESSION_END,
            since = 100_000L,
            deadline = 111_000L,
            servedFrom = 101_000L,
            windowFrom = 100_000L,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = (4L) - 1L).mintWakeId().second,
        )
        val tightened = region(Platform.DoorDash, destructive = restored)
            .withWakeIdIfDeadlineMoved(restored, WindowStart.Live(97_000L)) { wakeId ->
                restored.copy(deadline = 99_500L, authoritative = true, wakeId = wakeId)
            }
            .pendingDestructive!!

        assertEquals("anchored at the frame that moved it", 97_000L, tightened.windowFrom)
        assertNull(tightened.servedFrom)
        assertEquals("and `since` is untouched — #732 stamps the commit at it", 100_000L, tightened.since)

        val next = state(region(Platform.DoorDash, destructive = tightened))
            .copy(timestamp = 97_000L)
            .recoveryHygiene(nowMs = 98_000L)

        assertEquals(
            "98 000 + the full 2 500 the tighten granted, not an immediate commit",
            100_500L,
            next.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    @Test
    fun `a REPLACEMENT of a different KIND never inherits the identity, even at the same deadline`() {
        // Astra's round-6 finding 2. The receipt caller passes the standing `pendingDestructive`
        // even when its constructor has just replaced a SESSION_END with a brand-new TASK_RETIRE,
        // and after a clock rollback the two can carry the SAME deadline. Round 6 read that as
        // "unchanged" and copied the end's generation onto the retire — so the end's nearly-elapsed
        // timer matched and committed the retire after ~10 ms of its own window.
        val end = PendingDestructive(
            kind = DestructiveKind.SESSION_END,
            since = 8_000L, deadline = 12_500L, authoritative = true, wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = (2L) - 1L).mintWakeId().second,
        )
        val retire = PendingDestructive(
            kind = DestructiveKind.TASK_RETIRE,
            since = 10_000L, deadline = 12_500L, authoritative = true,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second,
        )

        val installed = region(Platform.DoorDash, destructive = end)
            .withWakeIdIfDeadlineMoved(end, WindowStart.Live(10_000L)) { wakeId ->
                retire.copy(wakeId = wakeId)
            }
            .pendingDestructive!!

        assertEquals(DestructiveKind.TASK_RETIRE, installed.kind)
        assertNotEquals("a different kind is a different pending", 2L, installed.wakeId.value)
        assertTrue("and it is a real generation", installed.wakeId.value > 0L)
        assertEquals("anchored at the frame that created it", 10_000L, installed.windowFrom)
    }

    @Test
    fun `an UNCHANGED deadline keeps both its generation and its anchor`() {
        // The other side: the tighten sites re-derive their pending on most frames without
        // changing anything, and re-minting there would cancel and re-arm the timer every frame —
        // while clearing the anchor would restart the serve-live accounting for no reason.
        // #1083 item 5: `windowFrom` is seeded distinct from `since` (the fallback anchor) and from
        // the frame's own time, and the builder hands back a pending WITHOUT the anchors, so only the
        // installer's keep branch can put them back: a dropped or re-stamped anchor fails here
        // instead of passing on a `?:` fallback.
        val restored = PendingDestructive(
            kind = DestructiveKind.SESSION_END,
            since = 10_000L,
            deadline = 110_000L,
            servedFrom = 100_000L,
            servedLastSeen = 95_000L,
            windowFrom = 12_000L,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = (4L) - 1L).mintWakeId().second,
        )
        val same = region(Platform.DoorDash, destructive = restored)
            .withWakeIdIfDeadlineMoved(restored, WindowStart.Live(90_000L)) { wakeId ->
                restored.copy(
                    authoritative = true, wakeId = wakeId,
                    servedFrom = null, servedLastSeen = null, windowFrom = null,
                )
            }
            .pendingDestructive!!

        assertEquals(4L, same.wakeId.value)
        assertEquals(100_000L, same.servedFrom)
        assertEquals("and the restore's own lastSeen", 95_000L, same.servedLastSeen)
        assertEquals("and its window anchor", 12_000L, same.windowFrom)
    }

    @Test
    fun `re-basing is a FIXED POINT — a second restart with no observation returns the same window`() {
        // Astra's finding 1. Re-basing moves the deadline but NOT `AppState.timestamp`, so a naive
        // second pass measured `observed` against a timestamp the first pass had already accounted
        // for and handed back the whole elapsed interval as fresh window: a 2.5 s grace restored at
        // 100 000 and again at 101 000 became 193 500 ms, and a crash loop stretched it without
        // bound. `servedFrom` is the anchor that closes it.
        val short = PendingDestructive(
            kind = DestructiveKind.SESSION_END, since = 10_000L, deadline = 12_500L,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second,
        )
        val crashed = state(region(Platform.DoorDash, destructive = short)).copy(timestamp = 10_000L)

        val first = crashed.recoveryHygiene(nowMs = 100_000L)
        val firstPend = first.regions.platforms.getValue(Platform.DoorDash).pendingDestructive!!
        assertEquals("the full 2.5 s window, re-based", 102_500L, firstPend.deadline)
        assertEquals("and the anchor is recorded", 100_000L, firstPend.servedFrom)

        // The second restart replays the CHECKPOINTED state, which still carries timestamp 10 000.
        val second = first.recoveryHygiene(nowMs = 101_000L)
        assertEquals(
            "the same 2.5 s again, not 92.5 s of dead time handed back as window",
            103_500L,
            second.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    @Test
    fun `a restart AFTER a live observation serves only what that observation left`() {
        // The other side of the fixed point: `servedFrom` must not freeze the accounting either.
        // A second crash at 101 000 with a live frame at 101 000 means 1 s of the window really
        // was served, so 1.5 s remain.
        val short = PendingDestructive(
            kind = DestructiveKind.SESSION_END, since = 10_000L, deadline = 12_500L,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second,
        )
        val first = state(region(Platform.DoorDash, destructive = short))
            .copy(timestamp = 10_000L)
            .recoveryHygiene(nowMs = 100_000L)

        val observed = first.copy(timestamp = 101_000L)
        val second = observed.recoveryHygiene(nowMs = 101_000L)

        assertEquals(
            101_000L + 1_500L,
            second.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    @Test
    fun `after a clock ROLLBACK a second restart with no observation serves the same window (#1083)`() {
        // The issue's numbers. Armed at 100 000 for 10 s, last observation at 102 000, so 8 s are
        // left. The clock rolls back while the app is dead and the first restore runs at 90 000:
        // `servedFrom` lands BEHIND the last observation. Before #1083 a second restart with no
        // observation in between measured `102 000 - 90 000` as observed window and committed at
        // once. (Clamping at the deadline, the issue's other option, spends it too:
        // `min(102 000, 98 000) - 90 000` is the whole 8 000 ms.)
        val grace = PendingDestructive(
            kind = DestructiveKind.SESSION_END, since = 100_000L, deadline = 110_000L, windowFrom = 100_000L,
            wakeId = PlatformRegion(Platform.DoorDash, wakeSeq = 99L).mintWakeId().second,
        )
        val crashed = state(region(Platform.DoorDash, destructive = grace)).copy(timestamp = 102_000L)

        val first = crashed.recoveryHygiene(nowMs = 90_000L)
        val firstPend = first.regions.platforms.getValue(Platform.DoorDash).pendingDestructive!!
        assertEquals("the first restore serves the 8 s left", 98_000L, firstPend.deadline)
        assertEquals(90_000L, firstPend.servedFrom)
        assertEquals("and records the observation it already counted", 102_000L, firstPend.servedLastSeen)

        val second = first.recoveryHygiene(nowMs = 90_100L)
        assertEquals(
            "the same 8 s again, not an immediate commit",
            98_100L,
            second.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
        val third = second.recoveryHygiene(nowMs = 90_200L)
        assertEquals(
            "and a crash loop keeps serving it",
            98_200L,
            third.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )

        // The anchor does not freeze the accounting: a live frame past the counted observation is
        // real observed window. 1 s observed after the first restore leaves 7 s.
        val observed = first.copy(timestamp = 103_000L).recoveryHygiene(nowMs = 104_000L)
        assertEquals(
            104_000L + 7_000L,
            observed.regions.platforms.getValue(Platform.DoorDash).pendingDestructive?.deadline,
        )
    }

    @Test
    fun `a re-based grace takes a FRESH generation, and keeps its arm time`() {
        val cleaned = state(region(Platform.DoorDash, destructive = destructive))
            .recoveryHygiene(nowMs = NOW)
        val pend = cleaned.regions.platforms.getValue(Platform.DoorDash).pendingDestructive!!

        assertTrue("never the legacy 0 — a restored arm must be identifiable", pend.wakeId.value > 0L)
        assertEquals("`since` never moves — #732 stamps the commit at it", 10_500L, pend.since)
        assertEquals(
            "and the enumerator carries that generation to the arm",
            ObservationPayload.GraceWake(pend.wakeId.value),
            cleaned.pendingDeadlineTimers().single { it.type == TimeoutType.GRACE_COMMIT }.payload,
        )
    }

    @Test
    fun `the pause-safety deadline is left exactly as it was`() {
        val cleaned = state(region(Platform.DoorDash, pauseSafety = PendingWake(1_000L, PlatformRegion(Platform.DoorDash, wakeSeq = (2L) - 1L).mintWakeId().second)))
            .recoveryHygiene(nowMs = NOW)

        assertEquals(
            1_000L,
            cleaned.regions.platforms.getValue(Platform.DoorDash).pauseSafety?.deadline,
        )
    }
}
