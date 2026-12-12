package cloud.trotter.log.gig.core.pipeline.notification

import cloud.trotter.log.gig.domain.settings.GraceConfig
import cloud.trotter.log.gig.domain.settings.PlatformPreferences
import cloud.trotter.log.gig.domain.state.Platform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #356 — notification gating must track the shared enabled-platforms state
 * WITHOUT a process restart. The old filter cached the preference once via
 * runBlocking on the hot path and its refresh hook had no callers, so a
 * settings toggle never reached it.
 */
class NotificationFilterTest {

    private class FakePrefs(
        initial: Set<Platform>,
    ) : PlatformPreferences {
        override val enabledPlatforms = MutableStateFlow(initial)
        override val enabledPackages: StateFlow<Set<String>>
            get() = MutableStateFlow(
                enabledPlatforms.value.mapNotNull { it.packageName }.toSet()
            )
        override val graceConfig: StateFlow<Map<Platform, GraceConfig>> =
            MutableStateFlow(emptyMap())
    }

    @Test
    fun `gating follows the shared state without restart or refresh call`() {
        val prefs = FakePrefs(initial = setOf(Platform.DoorDash))
        val filter = NotificationFilter(prefs)
        val doordashPackage = Platform.DoorDash.packageName!!

        assertTrue(filter.isRelevant(doordashPackage))

        // Toggle the platform off — the very next gate check must see it.
        prefs.enabledPlatforms.value = emptySet()
        assertFalse(filter.isRelevant(doordashPackage))

        // And back on.
        prefs.enabledPlatforms.value = setOf(Platform.DoorDash)
        assertTrue(filter.isRelevant(doordashPackage))
    }

    @Test
    fun `unwatched packages are always irrelevant`() {
        val filter = NotificationFilter(FakePrefs(initial = Platform.entries.toSet()))
        assertFalse(filter.isRelevant("com.some.random.app"))
    }
}
