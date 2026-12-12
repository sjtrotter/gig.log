package cloud.trotter.log.gig.core.location

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * #1729 — the API 30-32 geocoder path: blocking calls queue on one thread, and each reads the switch on that thread
 * immediately before it runs, so a call queued behind a slow one never leaves the phone once the switch closed.
 */
class GatedSerialCallsTest {

    private val executor = Executors.newSingleThreadExecutor()
    private val dispatcher = QueueSignallingDispatcher(executor.asCoroutineDispatcher())
    private val calls = GatedSerialCalls(dispatcher)

    /**
     * The single thread's dispatcher, releasing one [queued] permit each time a task is handed to it — AFTER the
     * hand-off, so a permit means that task sits in the executor's queue (#1783: replaces a sleep that assumed it).
     */
    private class QueueSignallingDispatcher(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        val queued = Semaphore(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            inner.dispatch(context, block)
            queued.release()
        }
    }

    @After fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `a call queued behind a slow one is skipped when the switch closes meanwhile`() = runBlocking {
        val switch = AtomicBoolean(true)
        val sent = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        val first = async(Dispatchers.Default) {
            calls.call({ switch.get() }) {
                sent.incrementAndGet()
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                "first"
            }
        }
        assertTrue("the first call is running", firstStarted.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.Default) {
            calls.call({ switch.get() }) {
                sent.incrementAndGet()
                "second"
            }
        }
        // Two hand-offs: the first call (blocked in its body, so it queues nothing else) and the second, now waiting in
        // the queue behind it. Only then does the switch close.
        assertTrue("the second call is queued", dispatcher.queued.tryAcquire(2, 5, TimeUnit.SECONDS))
        switch.set(false)
        releaseFirst.countDown()

        assertEquals("first", first.await())
        assertNull("the queued call never runs", second.await())
        assertEquals("only the first reached the geocoder", 1, sent.get())
    }

    @Test
    fun `a queued call whose caller stopped waiting never runs`() = runBlocking {
        val sent = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        val first = async(Dispatchers.Default) {
            calls.call({ true }) {
                sent.incrementAndGet()
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                "first"
            }
        }
        assertTrue("the first call is running", firstStarted.await(5, TimeUnit.SECONDS))
        val second = withTimeoutOrNull(100) {
            calls.call({ true }) {
                sent.incrementAndGet()
                "second"
            }
        }
        assertNull("the caller timed out", second)
        releaseFirst.countDown()
        assertEquals("first", first.await())
        // A queued call would run right after the first; a probe queued behind it proves the queue drained.
        assertEquals("probe", calls.call({ true }) { "probe" })
        assertEquals("only the first reached the geocoder", 1, sent.get())
    }

    @Test
    fun `a call whose switch is open runs, a closed one never does`() = runBlocking {
        val sent = AtomicInteger(0)
        assertEquals("ran", calls.call({ true }) { sent.incrementAndGet(); "ran" })
        assertNull(calls.call({ false }) { sent.incrementAndGet(); "ran" })
        assertEquals(1, sent.get())
    }
}
