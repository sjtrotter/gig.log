package cloud.trotter.log.gig.core.state

import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.CrossPlatformRegion
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #438 B5 (item 9), read as a level since #917: [OdometerArbiter.demand] says which sessions are live and whether GPS
 * runs, for any installed state. One GPS feed for every platform: it runs while ANY session is live and moving, and
 * pauses only when EVERY live region is parked at an arrived task.
 */
class OdometerArbitrationTest {

    /** A live region for [platform] whose last-acted flow determines its stationary level. */
    private fun region(platform: Platform, lastActedFlow: Flow?, mode: Mode = Mode.Online): PlatformRegion =
        PlatformRegion(
            platform = platform,
            mode = mode,
            session = Session(id(platform), startedAt = 100L),
            lastActedFlow = lastActedFlow,
        )

    private fun id(platform: Platform) = "sess-${platform.wire}"

    private fun state(vararg regions: PlatformRegion): AppState =
        AppState(
            regions = Regions(
                crossPlatform = CrossPlatformRegion(activeSessionCount = regions.count { it.session != null }),
                platforms = regions.associateBy { it.platform },
            ),
        )

    private fun demand(vararg regions: PlatformRegion) = OdometerArbiter.demand(state(*regions))

    @Test
    fun `no live session is GPS off with no sessions`() {
        assertEquals(OdometerDemand(emptyList(), tracking = false), demand())
        assertEquals(
            "a region without a session holds no anchor",
            OdometerDemand(emptyList(), tracking = false),
            demand(PlatformRegion(Platform.DoorDash, Mode.Offline)),
        )
    }

    @Test
    fun `a moving live session runs GPS`() {
        assertEquals(
            OdometerDemand(listOf(id(Platform.DoorDash)), tracking = true),
            demand(region(Platform.DoorDash, Flow.Idle)),
        )
    }

    @Test
    fun `a second concurrent session joins the live set without changing the level`() {
        val one = demand(region(Platform.DoorDash, Flow.TaskPickupNavigation))
        val two = demand(region(Platform.DoorDash, Flow.TaskPickupNavigation), region(Platform.Uber, Flow.Idle))
        assertTrue(one.tracking && two.tracking)
        assertEquals(setOf(id(Platform.DoorDash), id(Platform.Uber)), two.liveSessionIds.toSet())
    }

    @Test
    fun `the first session ending while a second is live keeps GPS on`() {
        val after = demand(region(Platform.Uber, Flow.TaskPickupNavigation))
        assertEquals(OdometerDemand(listOf(id(Platform.Uber)), tracking = true), after)
    }

    @Test
    fun `a paused session is still live`() {
        val paused = demand(region(Platform.DoorDash, Flow.Idle, mode = Mode.Paused))
        assertEquals(OdometerDemand(listOf(id(Platform.DoorDash)), tracking = true), paused)
    }

    @Test
    fun `a single platform parked at an arrived task pauses GPS, its session still live`() {
        for (arrived in listOf(Flow.TaskPickupArrived, Flow.TaskDropoffArrived)) {
            assertEquals(
                OdometerDemand(listOf(id(Platform.DoorDash)), tracking = false),
                demand(region(Platform.DoorDash, arrived)),
            )
        }
    }

    @Test
    fun `PostTask after an arrived drop is moving`() {
        assertTrue(demand(region(Platform.DoorDash, Flow.PostTask)).tracking)
    }

    @Test
    fun `GPS pauses only when ALL live regions are parked`() {
        assertTrue(
            "Uber still drives",
            demand(region(Platform.DoorDash, Flow.TaskPickupArrived), region(Platform.Uber, Flow.TaskPickupNavigation)).tracking,
        )
        assertFalse(
            "both parked",
            demand(region(Platform.DoorDash, Flow.TaskPickupArrived), region(Platform.Uber, Flow.TaskDropoffArrived)).tracking,
        )
        assertTrue(
            "one leaves its arrival",
            demand(region(Platform.DoorDash, Flow.TaskDropoffNavigation), region(Platform.Uber, Flow.TaskDropoffArrived)).tracking,
        )
    }
}
