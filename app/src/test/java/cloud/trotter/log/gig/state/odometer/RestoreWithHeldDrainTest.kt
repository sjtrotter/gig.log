package cloud.trotter.log.gig.state.odometer

import cloud.trotter.log.gig.core.database.observation.ObservationDao
import cloud.trotter.log.gig.core.database.observation.ObservationEntity
import cloud.trotter.log.gig.core.database.snapshot.AppStateSnapshotDao
import cloud.trotter.log.gig.core.database.snapshot.AppStateSnapshotEntity
import cloud.trotter.log.gig.core.datastore.odometer.OdometerLocalDataSource
import cloud.trotter.log.gig.core.pipeline.PipelineV2
import cloud.trotter.log.gig.core.state.CrossPlatformRegionStepper
import cloud.trotter.log.gig.core.state.EffectExecutor
import cloud.trotter.log.gig.core.state.EffectMap
import cloud.trotter.log.gig.core.state.AppEffect
import cloud.trotter.log.gig.core.state.FlowRegionStepper
import cloud.trotter.log.gig.core.state.ObservationJournal
import cloud.trotter.log.gig.core.state.PlatformRegionStepper
import cloud.trotter.log.gig.core.state.SnapshotStore
import cloud.trotter.log.gig.core.state.StateMachine
import cloud.trotter.log.gig.core.state.StateManagerV2
import cloud.trotter.log.gig.core.state.TransitionPolicy
import cloud.trotter.log.gig.domain.model.state.StateEvent
import cloud.trotter.log.gig.domain.state.AppState
import cloud.trotter.log.gig.domain.state.CrossPlatformRegion
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.Mode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.domain.state.PlatformRegion
import cloud.trotter.log.gig.domain.state.Regions
import cloud.trotter.log.gig.domain.state.Session
import cloud.trotter.log.gig.test.util.RecordingTree
import cloud.trotter.log.gig.test.util.ReplayEdges
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import timber.log.Timber

/**
 * #917: a relaunch whose effect worker is wedged before the restore's drain barrier still measures the restored
 * shift. The real `StateManagerV2` restores a snapshot holding a moving shift while every barrier is held; the
 * recorder still restores the saved anchor, runs GPS and writes its heartbeat.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestoreWithHeldDrainTest {

    private val tree = RecordingTree()

    @Before
    fun plant() = Timber.plant(tree)

    @After
    fun uproot() = Timber.uproot(tree)

    /** Effects and barriers are accepted and never run: `awaitProcessed` never returns. */
    private class HeldDrain : EffectExecutor {
        override val events: SharedFlow<StateEvent> = MutableSharedFlow()
        override fun process(effect: AppEffect, recovering: Boolean, correlationVersion: Long) = Unit
        override fun afterProcessed(action: suspend () -> Unit) = Unit
    }

    private class OneSnapshot : AppStateSnapshotDao {
        private var row: AppStateSnapshotEntity? = null
        override suspend fun insert(entity: AppStateSnapshotEntity) {
            row = entity
        }

        override suspend fun latest(): AppStateSnapshotEntity? = row
        override suspend fun pruneOlderThan(cutoff: Long) = Unit
    }

    private class NoJournal : ObservationDao {
        override suspend fun insert(entity: ObservationEntity): Long = 0L
        override suspend fun since(afterVersion: Long): List<ObservationEntity> = emptyList()
        override suspend fun latest(): ObservationEntity? = null
        override suspend fun pruneOlderThan(cutoff: Long) = Unit
    }

    @Test
    fun `a held drain does not keep the restored shift's GPS off`() = runTest {
        val store = ReplayEdges.MemoryPreferences()
        OdometerLocalDataSource(store).apply {
            saveTotalMeters(4_000.0)
            saveSessionAnchor(SESSION, 1_500.0)
        }
        val snapshots = SnapshotStore(OneSnapshot())
        val driving = PlatformRegion(
            Platform.DoorDash, Mode.Online, Session(SESSION, startedAt = 100L),
            lastActedFlow = Flow.TaskDropoffNavigation,
        )
        check(
            snapshots.checkpoint(
                AppState(
                    regions = Regions(
                        crossPlatform = CrossPlatformRegion(activeSessionCount = 1),
                        platforms = mapOf(Platform.DoorDash to driving),
                    ),
                    correlationVersion = 5L,
                    stateSchema = AppState.STATE_SCHEMA,
                ),
            ),
        )
        val rig = OdometerTestRig(this, store)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = StateManagerV2(
            pipeline = mock<PipelineV2> { on { events } doReturn MutableSharedFlow<StateEvent>() },
            engine = HeldDrain(),
            stateMachine = StateMachine(
                FlowRegionStepper(), PlatformRegionStepper(), CrossPlatformRegionStepper(), TransitionPolicy(), EffectMap(),
            ),
            journal = ObservationJournal(NoJournal()),
            snapshots = snapshots,
            defaultDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            odometerControl = rig.recorder,
        )
        try {
            manager.initialize()
            runCurrent()
            assertTrue("the drain is held, so the restore has not installed its state", manager.state.value.regions.platforms.isEmpty())
            assertEquals("the saved anchor is restored", 1_500.0, rig.repo.sessionAnchorMeters(SESSION)!!, 0.0)
            assertNotNull("GPS runs for the moving shift", rig.repo.trackingRun)

            advanceTimeBy(OdometerRecorder.HEARTBEAT_MS)
            runCurrent()
            assertTrue(
                "the heartbeat runs",
                tree.records.any { it.message == "Odometer beat total_m=4000 session=$SESSION anchor_m=1500 tracking=1 expected=1" },
            )
        } finally {
            manager.close()
            rig.stop()
        }
    }

    private companion object {
        const val SESSION = "session-doordash-100-0"
    }
}
