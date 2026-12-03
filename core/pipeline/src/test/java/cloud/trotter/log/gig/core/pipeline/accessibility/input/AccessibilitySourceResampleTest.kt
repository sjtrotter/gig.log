package cloud.trotter.log.gig.core.pipeline.accessibility.input

import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #1056: a resume asks for a re-read of the current window. The request is one window-state envelope on the
 * source's own stream, so `StateChangedPipeline` reads the window through the same resolver as a real event,
 * after every event already queued. It names no package, so no per-platform consumer counts it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccessibilitySourceResampleTest {

    @Test
    fun `a resample is one window-state envelope with no package`() = runTest {
        val source = AccessibilitySource()
        val seen = mutableListOf<AccEvent>()
        backgroundScope.launch { source.events.collect { seen += it } }
        runCurrent()

        source.requestResample(after = 19_001L)
        runCurrent()

        val event = seen.single()
        assertEquals(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, event.type)
        assertEquals(AccessibilitySource.RESAMPLE_WINDOW_ID, event.windowId)
        assertNull(event.packageName)
        assertNull(event.source)
        assertEquals("marked as the app's own re-read, with its resume's instant", 19_001L, event.resampleAfter)
    }
}
