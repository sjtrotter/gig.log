package cloud.trotter.log.gig.core.data.location

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import cloud.trotter.log.gig.core.data.feed.MemoryPreferences
import cloud.trotter.log.gig.core.datastore.settings.AppPreferencesDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1729 — "Store distance lookup" fails closed: off until read, closed before an off save lands, open after an on save. */
class StoreLegSwitchTest {

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val key = booleanPreferencesKey("store_leg_lookup")

    @After fun tearDown() = scope.cancel()

    @Test
    fun `off by default`() {
        val switch = StoreLegSwitch(AppPreferencesDataSource(MemoryPreferences()), scope)
        assertFalse(switch.enabled.value)
    }

    @Test
    fun `a stored on opens it once read`() {
        val switch = StoreLegSwitch(AppPreferencesDataSource(MemoryPreferences(preferencesOf(key to true))), scope)
        assertTrue(switch.enabled.value)
    }

    @Test
    fun `turning it off closes it before the save lands`() = runBlocking {
        val store = MemoryPreferences(preferencesOf(key to true))
        val switch = StoreLegSwitch(AppPreferencesDataSource(store), scope)
        assertTrue(switch.enabled.value)
        store.holdWrites()
        val saving = launch(start = CoroutineStart.UNDISPATCHED) { switch.set(false) }
        assertTrue("the save is still held", saving.isActive)
        assertFalse("closed at once", switch.enabled.value)
        store.releaseWrites()
        saving.join()
        assertFalse(switch.enabled.value)
        assertFalse(switch.stored.first())
    }

    @Test
    fun `turning it on opens it only after the save lands`() = runBlocking {
        val store = MemoryPreferences()
        val switch = StoreLegSwitch(AppPreferencesDataSource(store), scope)
        store.holdWrites()
        val saving = launch(start = CoroutineStart.UNDISPATCHED) { switch.set(true) }
        assertFalse("not open while the save is held", switch.enabled.value)
        store.releaseWrites()
        saving.join()
        assertTrue(switch.enabled.value)
        assertTrue(switch.stored.first())
    }

    @Test
    fun `a failed save leaves it closed`() = runBlocking {
        val store = MemoryPreferences().apply { failWrites = true }
        val switch = StoreLegSwitch(AppPreferencesDataSource(store), scope)
        runCatching { switch.set(true) }
        assertFalse(switch.enabled.value)
    }
}
